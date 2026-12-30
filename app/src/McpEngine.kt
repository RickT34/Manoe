package io.manoe.agent

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlin.math.max
import kotlin.math.min

private fun sha256Bytes(text: String): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))

internal data class ApiKeyRecord(
    val id: String,
    val name: String,
    val token: String,
    val createdAt: Long,
    @Volatile var lastUsed: Long = 0L
) {
    val tokenHash: ByteArray = sha256Bytes(token)
    val prefix: String get() = if (token.length > 10) token.take(10) + "..." else token

    fun toJson(): JObj = jObj(
        "id" to id,
        "name" to name,
        "token" to token,
        "created_at" to createdAt,
        "last_used" to lastUsed
    )

    companion object {
        fun fromJson(obj: JObj): ApiKeyRecord = ApiKeyRecord(
            id = obj.str("id"),
            name = obj.str("name"),
            token = obj.str("token"),
            createdAt = (obj["created_at"] as? Number)?.toLong() ?: 0L,
            lastUsed = (obj["last_used"] as? Number)?.toLong() ?: 0L
        )
    }
}

internal class ApiKeyManager(
    initial: List<ApiKeyRecord> = emptyList(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onChanged: (List<ApiKeyRecord>) -> Unit = {}
) {
    private val rng = SecureRandom()
    private val keys = ArrayList<ApiKeyRecord>(initial)

    @Synchronized
    fun list(): List<ApiKeyRecord> = keys.toList()

    @Synchronized
    fun ensureDefault(): ApiKeyRecord {
        if (keys.isNotEmpty()) return keys[0]
        return create("default")
    }

    fun create(rawName: String): ApiKeyRecord {
        val (rec, snapshot) = synchronized(this) {
            val clean = rawName.trim().take(48).ifEmpty { "client-${keys.size + 1}" }
            val idBytes = ByteArray(4)
            rng.nextBytes(idBytes)
            val id = "key_" + idBytes.joinToString("") { "%02x".format(it) }
            val secretBytes = ByteArray(24)
            rng.nextBytes(secretBytes)
            val token = "mn_" + Base64.getUrlEncoder().withoutPadding().encodeToString(secretBytes)
            val created = ApiKeyRecord(id, clean, token, clockMs(), 0L)
            keys.add(created)
            created to keys.toList()
        }
        onChanged(snapshot)
        return rec
    }

    fun revoke(id: String): Boolean {
        val snapshot = synchronized(this) {
            if (!keys.removeAll { it.id == id }) return false
            keys.toList()
        }
        onChanged(snapshot)
        return true
    }

    fun verify(bearerToken: String): ApiKeyRecord? {
        if (bearerToken.isEmpty() || bearerToken.length > 256) return null
        val candidateHash = sha256Bytes(bearerToken)
        var snapshotToSave: List<ApiKeyRecord>? = null
        val matched = synchronized(this) {
            var hit: ApiKeyRecord? = null
            for (k in keys) {
                if (MessageDigest.isEqual(candidateHash, k.tokenHash)) {
                    hit = k
                }
            }
            if (hit != null) {
                val now = clockMs()
                val prev = hit.lastUsed
                hit.lastUsed = now
                if (now - prev >= 15_000L) {
                    snapshotToSave = keys.toList()
                }
            }
            hit
        }
        snapshotToSave?.let(onChanged)
        return matched
    }
}

private const val DEFAULT_SWIPE_HOLD_MS = 120
private const val DEFAULT_SWIPE_DURATION_MS = 500

internal data class McpCallLog(
    val timestampMs: Long,
    val keyName: String,
    val tool: String,
    val ok: Boolean,
    val durationMs: Long,
    val note: String = ""
)

internal sealed class VisualEvent {
    data class Tap(val x: Int, val y: Int, val label: String = "", val box: Box? = null, val gesture: String = "tap") : VisualEvent()
    data class Swipe(val x1: Int, val y1: Int, val x2: Int, val y2: Int, val label: String = "") : VisualEvent()
    data class Input(val charCount: Int, val cleared: Boolean = false) : VisualEvent()
    data class Action(val badge: String, val detail: String = "") : VisualEvent()
}

internal class McpToolError(val code: String, message: String = code) : Exception(message)

internal class McpEngine(
    private val backend: DeviceBackend,
    renderer: ImageRenderer,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val onVisualEvent: (VisualEvent) -> Unit = {}
) {
    companion object {
        const val VERSION = "0.9.2"
        private val SUPPORTED_KEYS = setOf("home", "back", "recent", "notifications", "quick_settings")
        private val BLOCKED_PACKAGES = setOf(
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller"
        )
    }

    private val execLock = Any()
    private val snapshots = SnapshotStore(renderer, clockMs, sleeper)
    private val batchId = ThreadLocal<String>()

    // Do not hold execLock across waits or a user window review.
    internal fun withBatch(id: String?, run: () -> JObj): JObj {
        if (id == null) return run()
        batchId.set(id)
        try {
            return run()
        } finally {
            batchId.remove()
            synchronized(execLock) { snapshots.releaseBatch(id) }
        }
    }

    fun clearSnapshots() {
        synchronized(execLock) { snapshots.clear() }
    }

    internal inner class Session {
        private var stop: () -> Boolean = { false }
        private val actions = HarnessAct(this@McpEngine, true, { stop() }, sleeper) { name, args, settle ->
            if (settle) stableScreenshot(args, stop) else executeTool(name, args, stop)
        }
        fun schemas() = actions.mcpTools()

        @Synchronized
        fun call(name: String, args: JObj, cancelled: () -> Boolean): JObj {
            stop = cancelled
            try {
                return when (name) {
                    "device", "app", "act" -> actions.execute(name, args)
                    "ask_user" -> {
                        val message = args["message"] as? String
                        if (message.isNullOrBlank() || args.size() != 1) {
                            return toolErrorResult("invalid_arguments", "Provide one nonempty message.")
                        }
                        actions.invalidate()
                        wrapDataResult(jObj("ok" to true, "needs_user" to true, "message" to message,
                            "instruction" to "Show this message to the user. Wait for their reply, then refresh with act steps=[]."))
                    }
                    else -> toolErrorResult("unknown_tool", "Use device, app, act or ask_user.")
                }
            } finally {
                stop = { false }
            }
        }
    }

    fun handleJsonRpc(rawBody: String, cancelled: () -> Boolean = { false }, session: Session = Session()): Triple<String?, String, Boolean> {
        val req = try {
            JsonCodec.parseObject(rawBody)
        } catch (e: Exception) {
            val err = rpcError(null, -32700, "Parse error: ${e.message}")
            return Triple(JsonCodec.stringify(err), "parse_error", false)
        }
        val hasId = req.has("id")
        val id = req["id"]
        val method = req.strOrNull("method")
            ?: return Triple(JsonCodec.stringify(rpcError(id, -32600, "Invalid Request: missing method")), "invalid_request", false)
        val params = req.objOrNull("params") ?: JObj()

        if (!hasId) {
            return Triple(null, method, true)
        }
        return when (method) {
            "initialize" -> {
                val clientVer = params.strOrNull("protocolVersion")
                val protocolVersion = when (clientVer) {
                    "2024-11-05", "2025-03-26", "2025-06-18" -> clientVer
                    else -> "2025-03-26"
                }
                val result = jObj(
                    "protocolVersion" to protocolVersion,
                    "capabilities" to jObj("tools" to jObj("listChanged" to false)),
                    "serverInfo" to jObj("name" to "Manoe", "version" to VERSION),
                    "instructions" to (
                        "Use `app` to open a named app (`action=\"open\"`) or search installed apps (`action=\"list\"`), " +
                            "`device` to inspect status, `act` to run ordered single-key steps with automatic observation (`steps: []` observes only), " +
                            "and `ask_user` when manual input or confirmation is needed (refresh with `steps: []` after the user replies). " +
                            "All pixel coordinates and zoomed crops use the last full screenshot's pixel space. " +
                            "On partial batch errors, check `completed` and continue from the remaining steps."
                        )
                )
                Triple(JsonCodec.stringify(rpcResult(id, result)), "initialize", true)
            }
            "ping" -> Triple(JsonCodec.stringify(rpcResult(id, JObj())), "ping", true)
            "tools/list" -> {
                val result = jObj("tools" to session.schemas())
                Triple(JsonCodec.stringify(rpcResult(id, result)), "tools/list", true)
            }
            "tools/call" -> {
                val name = params.strOrNull("name")
                    ?: return Triple(JsonCodec.stringify(rpcError(id, -32602, "Missing tool name")), "tools/call", false)
                val arguments = params.objOrNull("arguments") ?: JObj()
                val callResult = session.call(name, arguments, cancelled)
                Triple(JsonCodec.stringify(rpcResult(id, callResult)), name, callResult.boolOrNull("isError") != true)
            }
            else -> Triple(JsonCodec.stringify(rpcError(id, -32601, "Method not found: $method")), method, false)
        }
    }

    private fun rpcResult(id: Any?, result: Any?): JObj = jObj(
        "jsonrpc" to "2.0",
        "id" to id,
        "result" to result
    )

    private fun rpcError(id: Any?, code: Int, message: String): JObj = jObj(
        "jsonrpc" to "2.0",
        "id" to id,
        "error" to jObj("code" to code, "message" to message)
    )

    /** Single-pass preflight context for MiniHarness Turn 1 (avoids separate info + ui_tree calls). */
    internal fun preflight(): Pair<String, String> = synchronized(execLock) {
        if (!backend.isAccessibilityReady()) return "" to ""
        val deadline = clockMs() + 10_000L
        val treeResult = runCatching { backend.tree(deadline) }.getOrNull()
        if (treeResult != null) {
            val (parsed, info) = treeResult
            val pkg = info.effectivePkg
            val kbPart = if (info.keyboard != null) ", keyboard=${info.keyboard}" else ""
            val header = "[Device state: policy=${info.policy}, foreground=${pkg.ifEmpty { "unknown" }}$kbPart]"
            val summary = UiEngine.summary(pkg, info.effectiveActivity, info.keyboard, parsed.root, null, null, parsed.truncated)
            val targets = summary.arrOrNull("targets")
            val parts = ArrayList<String>()
            if (targets != null) {
                for (i in 0 until minOf(targets.size, 18)) {
                    val item = targets[i] as? JObj ?: continue
                    val lbl = item.strOrNull("text")?.takeIf { it.isNotBlank() }
                        ?: item.strOrNull("description")?.takeIf { it.isNotBlank() }
                        ?: item.strOrNull("hint")?.takeIf { it.isNotBlank() }
                        ?: continue
                    if ("password" !in item.arrOrNull("flags")?.items.orEmpty()) parts.add(JsonCodec.stringify(lbl.take(24)))
                }
            }
            val digest = if (parts.isEmpty()) "" else "\n[Visible UI digest: ${parts.joinToString(", ")}]"
            return (header + digest) to pkg
        }
        val info = runCatching { backend.info(deadline) }.getOrNull() ?: return "" to ""
        val pkg = info.effectivePkg
        val detail = info.protectedDetail.orEmpty()
        val reason = info.protectedReason ?: if (!info.screenOn) "screen_locked" else "protected_screen"
        val fgText = when {
            pkg.isNotEmpty() -> "foreground=$pkg"
            detail.contains("io.manoe.agent") -> "foreground=protected(Manoe screen; open an app or go home first)"
            else -> "foreground=protected($reason)"
        }
        val kbPart = if (info.keyboard != null) ", keyboard=${info.keyboard}" else ""
        return "[Device state: policy=${info.policy}, $fgText$kbPart]" to pkg
    }

    internal fun executeTool(name: String, args: JObj, cancelled: () -> Boolean = { false }): JObj =
        dispatch(name, args, cancelled, false)

    internal fun stableScreenshot(args: JObj, cancelled: () -> Boolean): JObj =
        dispatch("screenshot", args, cancelled, true)

    private fun dispatch(name: String, args: JObj, cancelled: () -> Boolean, settle: Boolean): JObj {
        val allowed = TOOL_ALLOWED_ARGS[name]
            ?: return toolErrorResult("unknown_tool", "Unknown tool: $name")
        val extra = args.keys() - allowed
        if (extra.isNotEmpty()) {
            return toolErrorResult("invalid_arguments", "Unknown argument(s): ${extra.joinToString(",")}")
        }
        return try {
            if (!backend.isAccessibilityReady()) {
                throw McpToolError("accessibility_not_ready", "accessibility_not_ready")
            }
            synchronized(execLock) {
                val worker = Thread.currentThread()
                val checkActive = {
                    if (worker.isInterrupted || cancelled()) throw McpToolError("cancelled")
                }
                checkActive()
                when (name) {
                    "ui_tree" -> runUiTree()
                    "screenshot" -> runScreenshot(args, if (settle) checkActive else null)
                    "find" -> wrapDataResult(runFind(args))
                    "wait_for" -> wrapDataResult(runWaitFor(args, checkActive))
                    "app" -> runApp(args)
                    "device" -> {
                        val info = backend.info(clockMs() + 5000L)
                        val meta = backend.deviceMetadata()
                        val status = jObj("ok" to true, "model" to meta.model, "sdk" to meta.sdk,
                            "width" to info.width, "height" to info.height, "rotation" to info.rotation,
                            "screen_on" to info.screenOn, "policy" to meta.policy.wire,
                            "capabilities" to jArrFromList(meta.capabilities))
                        if (info.effectivePkg.isEmpty()) status.put("protected_reason",
                            info.protectedReason ?: if (info.screenOn) "protected_screen" else "screen_locked")
                        else status.put("package", info.effectivePkg).put("activity", info.effectiveActivity)
                        wrapDataResult(status)
                    }
                    "click" -> runClick(args)
                    "swipe" -> runSwipe(args)
                    "gesture" -> runParallel(args)
                    "input_text" -> runInputText(args)
                    "key" -> runKey(args)
                    else -> toolErrorResult("unknown_tool", "Unknown tool: $name")
                }
            }
        } catch (e: McpToolError) {
            if (name == "input_text") inputError(e.code, e.message?.removePrefix("${e.code} (")?.removeSuffix(")"))
            else toolErrorResult(e.code, e.message ?: e.code)
        } catch (e: Rejected) {
            val code = if (!e.detail.isNullOrEmpty()) "${e.code} (${e.detail})" else e.code
            if (name == "input_text") inputError(e.code, e.detail) else toolErrorResult(e.code, code)
        } catch (e: UiEngineError) {
            toolErrorResult(e.code, e.message ?: e.code)
        } catch (e: VisionError) {
            toolErrorResult(e.code, e.code)
        } catch (e: IllegalArgumentException) {
            toolErrorResult("invalid_arguments", e.message ?: "invalid arguments")
        } catch (e: Exception) {
            toolErrorResult("internal_error", e.message ?: "internal_error")
        }
    }

    private fun inputError(code: String, detail: String?): JObj {
        val safe = detail?.takeIf { it in setOf("no_input_focus", "editor_not_ready", "focus_changed",
            "unknown_selection_use_clear", "set_text_rejected", "password_field") }
        val result = toolErrorResult(code, if (safe != null) "$code ($safe)" else code)
        result.objOrNull("structuredContent")!!.put("retry", false)
        return result
    }

    private fun toolErrorResult(code: String, text: String): JObj = jObj(
        "isError" to true,
        "content" to jArr(jObj("type" to "text", "text" to text)),
        "structuredContent" to jObj("ok" to false, "code" to code, "error" to text)
    )

    private fun wrapDataResult(data: Any): JObj {
        val text = JsonCodec.stringify(data)
        val out = jObj(
            "isError" to false,
            "content" to jArr(jObj("type" to "text", "text" to text))
        )
        if (data is JObj) {
            out.put("structuredContent", data)
        } else {
            out.put("structuredContent", jObj("result" to data))
        }
        return out
    }

    private fun wrapFrameResult(data: JObj, frame: FramePayload?): JObj {
        val merged = data.copy()
        val content = JArr()
        if (frame != null) {
            for ((k, v) in frame.meta.entries) merged.put(k, v)
            content.add(jObj("type" to "image", "mimeType" to frame.mime, "data" to frame.dataBase64))
            val includeText = merged.has("ui") || merged.has("labels") ||
                merged.has("stable") || merged.has("method") || merged.has("tapped_native")
            if (includeText) {
                content.add(jObj("type" to "text", "text" to JsonCodec.stringify(merged)))
            }
        } else {
            content.add(jObj("type" to "text", "text" to JsonCodec.stringify(merged)))
        }
        return jObj(
            "isError" to false,
            "content" to content,
            "structuredContent" to merged
        )
    }

    private fun runUiTree(): JObj {
        val deadline = clockMs() + 15_000L
        val (parsed, info) = backend.tree(deadline)
        val summary = UiEngine.summary(info.effectivePkg, info.effectiveActivity, info.keyboard, parsed.root, null, null, parsed.truncated)
        return wrapDataResult(summary)
    }

    private fun parseQuality(args: JObj): String? {
        val q = args.strOrNull("quality") ?: return null
        if (q !in Vision.PROFILES) throw IllegalArgumentException("invalid quality '$q'")
        return q
    }

    private fun makeSource(deadlineMs: Long, initial: DeviceInfoSnapshot? = null): SnapshotSource = object : SnapshotSource {
        private var cached: DeviceInfoSnapshot? = initial
        private var capturedTree: ParsedHierarchy? = null

        private fun currentInfo(): DeviceInfoSnapshot =
            cached ?: backend.info(deadlineMs).also { cached = it }

        override fun displayState(): DisplayState {
            val info = currentInfo()
            return DisplayState(info.rotation, info.effectivePkg)
        }

        override fun windowSize(): Pair<Int, Int> {
            val info = currentInfo()
            return info.width to info.height
        }

        override fun captureFrame(withTree: Boolean): CapturedFrame {
            cached = null
            capturedTree = null
            val frame = if (withTree) backend.captureFrameWithTree(deadlineMs)
                else backend.capturePixelImage(deadlineMs).let { CapturedFrame(it.first, it.second) }
            capturedTree = frame.tree
            cached = frame.info
            if (frame.info.foregroundProtected) throw protectedError(frame.info)
            return frame
        }

        override fun dumpHierarchy(): ParsedHierarchy {
            capturedTree?.let { return it }
            cached = null
            val (parsed, info) = backend.tree(deadlineMs)
            cached = info
            return parsed
        }

        override fun currentActivity(): String = currentInfo().effectiveActivity
        override fun keyboardVisible(): Boolean? = currentInfo().keyboard
    }

    private fun protectedError(info: DeviceInfoSnapshot): McpToolError {
        if (!info.screenOn) return McpToolError("screen_locked", "screen_locked")
        val reason = info.protectedReason ?: "protected_screen"
        val detail = info.protectedDetail
        val text = if (!detail.isNullOrEmpty()) "$reason ($detail)" else reason
        return McpToolError(reason, text)
    }

    private fun runScreenshot(args: JObj, settle: (() -> Unit)?): JObj {
        val quality = parseQuality(args)
        val annotate = args.boolOrNull("annotate")
        val includeUi = args.boolOrNull("include_ui")
        val snapshotId = args.strOrNull("snapshot_id")
        var regionLabel: String? = null
        var regionBox: Box? = null
        when (val r = args["region"]) {
            null -> {}
            is String -> {
                if (r.isEmpty()) throw IllegalArgumentException("empty region label")
                regionLabel = r
            }
            is JArr -> {
                if (r.size != 4) throw IllegalArgumentException("region must have 4 integers")
                val coords = (0 until 4).map { idx ->
                    val v = (r[idx] as? Long)?.toInt() ?: (r[idx] as? Int)
                        ?: throw IllegalArgumentException("region elements must be integers")
                    if (v !in 0..65535) throw IllegalArgumentException("region pixel out of range")
                    v
                }
                regionBox = Box(coords[0], coords[1], coords[2], coords[3])
            }
            else -> throw IllegalArgumentException("region must be string or [l,t,r,b]")
        }
        val deadline = clockMs() + 18_000L
        val frame = snapshots.screenshot(
            source = makeSource(deadline),
            quality = quality,
            annotateView = annotate,
            showRuler = args.boolOrNull("ruler"),
            regionLabel = regionLabel,
            regionBox = regionBox,
            snapshotId = snapshotId,
            waitStable = settle != null,
            waitMs = if (settle != null) 1200 else null,
            harnessProbe = settle,
            includeUi = includeUi
        )
        return wrapFrameResult(JObj(), frame)
    }

    private fun runFind(args: JObj): JArr {
        val selector = SelectorSpec.fromJson(args.objOrNull("selector") ?: throw IllegalArgumentException("selector required"))
        val (parsed, _) = backend.tree(clockMs() + 15_000L)
        val matches = UiEngine.match(parsed, selector)
        return jArrFromList(matches.take(100).map(UiEngine::compact))
    }

    private fun pauseFor(ms: Long, checkActive: () -> Unit) {
        var left = ms
        while (left > 0) {
            checkActive()
            val slice = min(left, 100L)
            sleeper(slice)
            left -= slice
        }
        checkActive()
    }

    private fun waitVisual(condition: String, deadline: Long, checkActive: () -> Unit): JObj {
        val source = makeSource(deadline)
        checkActive()
        val first = source.captureFrame(withTree = false)
        val firstState = DisplayState(first.info.rotation, first.info.effectivePkg)
        var previous = first.image
        if (condition == "changed") {
            val before = snapshots.batchFrame(batchId.get())
            if (before != null) {
                if (before.state != firstState || before.frame.width != first.image.width ||
                    before.frame.height != first.image.height) throw McpToolError("display_changed")
                previous = before.frame
                if (Vision.changed(previous, first.image) && clockMs() <= deadline) {
                    return jObj("ok" to true, "condition" to condition)
                }
            }
        }
        while (clockMs() < deadline) {
            pauseFor(min(250L, deadline - clockMs()), checkActive)
            if (clockMs() >= deadline) break
            val next = source.captureFrame(withTree = false)
            val state = DisplayState(next.info.rotation, next.info.effectivePkg)
            if (state != firstState || next.image.width != previous.width || next.image.height != previous.height) {
                throw McpToolError("display_changed")
            }
            if (Vision.changed(previous, next.image) == (condition == "changed") && clockMs() <= deadline) {
                return jObj("ok" to true, "condition" to condition)
            }
            if (condition == "stable") previous = next.image
        }
        throw McpToolError("wait_timeout")
    }

    private fun runWaitFor(args: JObj, checkActive: () -> Unit): JObj {
        val condition = args.str("condition")
        val timeoutSec = args.doubleOrNull("timeout") ?: 5.0
        if (timeoutSec < 0.0 || timeoutSec > 30.0) {
            throw IllegalArgumentException("timeout must be 0..30")
        }
        if (condition in setOf("changed","stable")) {
            require(timeoutSec > 0)
            return waitVisual(condition, clockMs() + (timeoutSec * 1000).toLong(), checkActive)
        }
        if (condition !in setOf("visible","focused","gone","foreground","leave")) {
            throw IllegalArgumentException("invalid condition '$condition'")
        }
        val pkg = args.strOrNull("package")
        val selector = if (condition == "foreground" || condition == "leave") {
            if (pkg.isNullOrEmpty() || !packagePattern.matches(pkg)) throw IllegalArgumentException("expected package")
            null
        } else {
            SelectorSpec.fromJson(args.objOrNull("selector") ?: throw IllegalArgumentException("expected selector"))
        }
        val timeoutMs = (timeoutSec * 1000.0).toLong()
        val deadline = clockMs() + timeoutMs
        while (true) {
            if (timeoutMs > 0 && clockMs() >= deadline) {
                throw McpToolError("wait_timeout", "wait_timeout")
            }
            val ok = try {
                if (selector == null) {
                    val active = backend.info(max(clockMs() + 4000L, deadline)).effectivePkg
                    active.isNotEmpty() && (active == pkg) == (condition == "foreground")
                } else {
                    val (parsed, info) = backend.tree(max(clockMs() + 5000L, deadline))
                    if (info.foregroundProtected) throw protectedError(info)
                    val matches = UiEngine.match(parsed, selector)
                    when (condition) {
                        "gone" -> matches.isEmpty() && !parsed.truncated
                        "focused" -> matches.any { it.attr("focused") == "true" }
                        else -> matches.isNotEmpty()
                    }
                }
            } catch (e: Rejected) {
                val transient = e.code in setOf("not_ready", "no_focused_app_window", "display_changed")
                if (transient && deadline - clockMs() > 0L) false else throw e
            }
            val remaining = deadline - clockMs()
            if (ok && (timeoutMs == 0L || remaining > 0L)) {
                return jObj("ok" to true, "condition" to condition)
            }
            if (remaining <= 0L) {
                throw McpToolError("wait_timeout", "wait_timeout")
            }
            pauseFor(min(250L, remaining), checkActive)
        }
    }

    private fun searchApps(catalog: List<Pair<String, String>>, query: String): List<Pair<String, String>> {
        val words = query.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 3 }
        val needle = query.lowercase().filterNot(Char::isWhitespace)
        if (needle.isEmpty()) return catalog
        return catalog.filter { (pkg, label) ->
            val key = label.lowercase().filterNot(Char::isWhitespace)
            key.contains(needle) || pkg.lowercase().contains(needle) || words.any { it == key }
        }
    }

    private fun resolveAppMatch(catalog: List<Pair<String, String>>, name: String): Pair<String, String> {
        val raw = name.trim()
        if (raw.isEmpty()) throw McpToolError("ambiguous_or_missing_app")
        val exact = catalog.filter { it.second == raw }
        if (exact.size == 1) return exact[0]
        val exactCi = catalog.filter { it.second.equals(raw, ignoreCase = true) }
        if (exactCi.size == 1) return exactCi[0]
        val fuzzy = searchApps(catalog, raw)
        if (fuzzy.size == 1) return fuzzy[0]
        val suggestions = fuzzy.take(6)
            .joinToString(", ") { (p, label) -> "$label ($p)" }
        val msg = if (suggestions.isNotEmpty()) {
            "ambiguous_or_missing_app: candidates=[$suggestions]"
        } else {
            "ambiguous_or_missing_app"
        }
        throw McpToolError("ambiguous_or_missing_app", msg)
    }

    private fun runApp(args: JObj): JObj {
        val action = args.str("action")
        if (action == "list") {
            require(!args.has("name") && !args.has("package")) { "Use query to filter the app list" }
            val query = args.strOrNull("query").orEmpty().trim()
            val matches = searchApps(backend.apps(clockMs() + 15_000L), query)
            return wrapDataResult(jObj("ok" to true, "total" to matches.size,
                "apps" to jArrFromList(matches.map { (p, label) -> jObj("name" to label, "package" to p) })))
        }
        require(!args.has("query")) { "Use name or package for open" }
        if (action != "open") throw IllegalArgumentException("invalid app action '$action'")
        val name = args.strOrNull("name")
        val pkg = args.strOrNull("package")
        if ((name != null) == (pkg != null)) throw IllegalArgumentException("expected one exact app target")
        val deadline = clockMs() + 15_000L
        val targetPkg = if (name != null) resolveAppMatch(backend.apps(deadline), name).first else pkg!!
        if (!packagePattern.matches(targetPkg)) throw McpToolError("invalid_package")
        val meta = backend.deviceMetadata()
        val policy = meta.policy
        if (protectedPackage(targetPkg, policy) ||
            (targetPkg in BLOCKED_PACKAGES && policy != SecurityPolicy.FULL_ACCESS)) {
            throw McpToolError("invalid_package")
        }
        val fromDashboard = backend.dashboardFocused()
        snapshots.clear()
        onVisualEvent(VisualEvent.Action("打开应用", name ?: targetPkg.substringAfterLast('.')))
        backend.openApp(targetPkg, deadline)
        val baseRes = jObj("ok" to true, "package" to targetPkg)
        if (fromDashboard) {
            sleeper(350L)
            if (backend.dashboardFocused()) {
                baseRes.put("launch_unverified", true)
                baseRes.put("hint", meta.launchHint)
            }
        }
        return wrapDataResult(baseRes)
    }

    private fun requireActiveTargetScreen(deadlineMs: Long): DeviceInfoSnapshot {
        val info = backend.actionTarget(deadlineMs)
        if (info.foregroundProtected) throw protectedError(info)
        return info
    }

    private fun runClick(args: JObj): JObj {
        val x = args.intOrNull("x")
        val y = args.intOrNull("y")
        val selectorObj = args.objOrNull("selector")
        val targetId = args.strOrNull("target_id")
        val snapshotId = args.strOrNull("snapshot_id")
        val gesture = args.strOrNull("gesture") ?: "tap"
        if (gesture !in setOf("tap","long","double")) throw IllegalArgumentException("invalid gesture")

        val deadline = clockMs() + 20_000L
        val point: Pair<Int, Int>
        val expected: TargetScreen
        var visualLabel = ""
        var visualBox: Box? = null

        if (selectorObj != null) {
            if (x != null || y != null || targetId != null || snapshotId != null) {
                throw IllegalArgumentException("ambiguous target")
            }
            val selector = SelectorSpec.fromJson(selectorObj)
            val (parsed, info) = backend.tree(deadline)
            if (info.foregroundProtected) throw protectedError(info)
            expected = info.toTargetScreen()
            val node = UiEngine.singleNode(parsed, selector)
            point = node.bounds.centerX to node.bounds.centerY
            visualBox = node.bounds
            visualLabel = node.attr("text")?.takeIf { it.isNotEmpty() }
                ?: node.attr("content-desc")?.takeIf { it.isNotEmpty() }
                ?: node.attr("hint")?.takeIf { it.isNotEmpty() }
                ?: selector.label ?: selector.text ?: selector.labelContains ?: ""
            if (point.first !in 0 until info.width || point.second !in 0 until info.height) {
                throw VisionError("pixel_outside_image")
            }
        } else if (targetId == null && x != null && y != null) {
            val info = requireActiveTargetScreen(deadline)
            expected = info.toTargetScreen()
            point = snapshots.resolve(makeSource(deadline, info), listOf(x to y), snapshotId, null)[0]
        } else if (x == null && y == null && targetId != null && snapshotId != null) {
            val info = requireActiveTargetScreen(deadline)
            expected = info.toTargetScreen()
            point = snapshots.resolve(makeSource(deadline, info), emptyList(), snapshotId, targetId)[0]
            visualLabel = targetId
        } else {
            throw IllegalArgumentException("choose exactly one complete click mode")
        }

        val baseline = snapshots.latestView(expected, batchId.get())
        snapshots.clear(batchId.get())
        val duration = if (gesture == "long") 800 else 80
        onVisualEvent(VisualEvent.Tap(point.first, point.second, visualLabel, visualBox, gesture))
        if (gesture == "double") {
            val tap = TouchStroke(point.first, point.second, point.first, point.second, 70)
            backend.gesture(listOf(tap, tap.copy(start = 150)), expected, deadline)
        } else backend.tap(point.first, point.second, duration, expected, deadline)
        val result = snapshots.recordTap(point, expected, baseline)
        result.put("ok", true)
        return wrapDataResult(result)
    }

    private fun runParallel(args: JObj): JObj {
        val deadline = clockMs() + 20_000L
        val info = requireActiveTargetScreen(deadline)
        val fingers = args.arrOrNull("fingers")!!.items
        require(fingers.size in 2..5)
        val source = makeSource(deadline, info)
        val paths = fingers.map { finger ->
            val coords = (finger as JArr).items
            require(coords.size == 2 || coords.size == 4)
            val pts = snapshots.resolve(source, coords.chunked(2).map {
                (it[0] as Number).toInt() to (it[1] as Number).toInt()
            }, args.str("snapshot_id"))
            TouchStroke(pts.first().first, pts.first().second, pts.last().first, pts.last().second,
                if (pts.size == 1) 80 else DEFAULT_SWIPE_DURATION_MS)
        }
        snapshots.clear(batchId.get())
        onVisualEvent(VisualEvent.Action("多指手势", "${paths.size} 指"))
        backend.gesture(paths, info.toTargetScreen(), deadline)
        return wrapDataResult(jObj("ok" to true))
    }

    private fun runSwipe(args: JObj): JObj {
        val x1 = args.intOrNull("x1")
        val y1 = args.intOrNull("y1")
        val x2 = args.intOrNull("x2")
        val y2 = args.intOrNull("y2")
        val snapshotId = args.strOrNull("snapshot_id")
        val direction = args.strOrNull("direction")

        val deadline = clockMs() + 25_000L
        val info = requireActiveTargetScreen(deadline)
        val expected = info.toTargetScreen()
        val first: Pair<Int, Int>
        val last: Pair<Int, Int>

        if (direction != null) {
            if (direction !in setOf("up", "down", "left", "right")) throw IllegalArgumentException("invalid direction")
            if (x1 != null || y1 != null || x2 != null || y2 != null || snapshotId != null) {
                throw IllegalArgumentException("invalid directional gesture")
            }
            val vertical = direction == "up" || direction == "down"
            val safeBottom = if (vertical && info.imeBounds != null && info.imeBounds.top > 120) {
                min(info.height, info.imeBounds.top - 12)
            } else {
                info.height
            }
            val axis = if (vertical) safeBottom else info.width
            val clampedDist = min(max(1, axis * 3 / 5), max(1, axis - 2))
            var a = (axis - clampedDist) / 2
            var b = a + clampedDist
            if (direction == "up" || direction == "left") {
                val tmp = a; a = b; b = tmp
            }
            first = if (vertical) info.width / 2 to a else a to safeBottom / 2
            last = if (vertical) info.width / 2 to b else b to safeBottom / 2
        } else {
            if (x1 == null || y1 == null || x2 == null || y2 == null) {
                throw IllegalArgumentException("expected four coordinates or direction")
            }
            val pts = snapshots.resolve(makeSource(deadline, info), listOf(x1 to y1, x2 to y2), snapshotId, null)
            first = pts[0]
            last = pts[1]
        }

        val drag = args["drag"] == true
        val swipeLabel = if (drag) "拖动" else when (direction) {
            "up" -> "向上"
            "down" -> "向下"
            "left" -> "向左"
            "right" -> "向右"
            else -> ""
        }
        val stroke = TouchStroke(first.first, first.second, last.first, last.second, DEFAULT_SWIPE_DURATION_MS,
            holdMs = if (drag) 0 else DEFAULT_SWIPE_HOLD_MS, drag = drag)
        snapshots.clear(batchId.get())
        onVisualEvent(VisualEvent.Swipe(first.first, first.second, last.first, last.second, swipeLabel))
        backend.swipe(stroke, expected, deadline)
        return wrapDataResult(jObj("ok" to true))
    }

    private fun runInputText(args: JObj): JObj {
        val text = args.str("text")
        if (text.length > 16384) throw McpToolError("invalid_length")
        val deadline = clockMs() + 15_000L
        val info = requireActiveTargetScreen(deadline)
        snapshots.clear(batchId.get())
        onVisualEvent(VisualEvent.Input(text.length, cleared = false))
        backend.input(text, info.toTargetScreen(), deadline)
        return wrapDataResult(jObj("ok" to true, "method" to "accessibility", "status" to "accepted"))
    }

    private fun runKey(args: JObj): JObj {
        val keyName = args.str("key")
        if (keyName !in SUPPORTED_KEYS) throw McpToolError("unsupported_agent_capability")
        val deadline = clockMs() + 15_000L
        snapshots.clear(batchId.get())
        val keyLabel = when (keyName) {
            "home" -> "回到桌面"
            "back" -> "返回"
            "recent" -> "最近任务"
            "notifications" -> "展开通知栏"
            "quick_settings" -> "快捷设置"
            else -> keyName
        }
        onVisualEvent(VisualEvent.Action("按键", keyLabel))
        backend.key(keyName, deadline)
        return wrapDataResult(jObj("ok" to true))
    }

    private val TOOL_ALLOWED_ARGS: Map<String, Set<String>> = mapOf(
        "ui_tree" to setOf("compact"),
        "screenshot" to setOf("quality", "annotate", "region", "snapshot_id", "include_ui", "ruler"),
        "find" to setOf("selector"),
        "wait_for" to setOf("condition", "selector", "package", "timeout"),
        "device" to emptySet(),
        "app" to setOf("action", "name", "package", "query"),
        "click" to setOf("x", "y", "target_id", "snapshot_id", "selector", "gesture"),
        "swipe" to setOf("x1", "y1", "x2", "y2", "snapshot_id", "direction", "drag"),
        "gesture" to setOf("fingers", "snapshot_id"),
        "input_text" to setOf("text"),
        "key" to setOf("key")
    )
}
