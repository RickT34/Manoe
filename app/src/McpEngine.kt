package io.manoe.agent

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal data class ApiKeyRecord(
    val id: String,
    val name: String,
    val token: String,
    val createdAt: Long,
    @Volatile var lastUsed: Long = 0L
) {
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

    @Synchronized
    fun create(rawName: String): ApiKeyRecord {
        val clean = rawName.trim().take(48).ifEmpty { "client-${keys.size + 1}" }
        val idBytes = ByteArray(4)
        rng.nextBytes(idBytes)
        val id = "key_" + idBytes.joinToString("") { "%02x".format(it) }
        val secretBytes = ByteArray(24)
        rng.nextBytes(secretBytes)
        val token = "mn_" + Base64.getUrlEncoder().withoutPadding().encodeToString(secretBytes)
        val rec = ApiKeyRecord(id, clean, token, clockMs(), 0L)
        keys.add(rec)
        onChanged(keys.toList())
        return rec
    }

    @Synchronized
    fun revoke(id: String): Boolean {
        val removed = keys.removeAll { it.id == id }
        if (removed) onChanged(keys.toList())
        return removed
    }

    @Synchronized
    fun verify(bearerToken: String): ApiKeyRecord? {
        if (bearerToken.isEmpty() || bearerToken.length > 256) return null
        val candidateHash = sha256(bearerToken)
        var matched: ApiKeyRecord? = null
        for (k in keys) {
            if (MessageDigest.isEqual(candidateHash, sha256(k.token))) {
                matched = k
            }
        }
        if (matched != null) {
            val now = clockMs()
            val prev = matched.lastUsed
            matched.lastUsed = now
            if (now - prev >= 15_000L) {
                onChanged(keys.toList())
            }
        }
        return matched
    }

    private fun sha256(text: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
}

internal data class DeviceMeta(
    val model: String,
    val sdk: Int,
    val width: Int,
    val height: Int,
    val policy: SecurityPolicy,
    val capabilities: List<String>
)

internal data class DeviceInfoSnapshot(
    val model: String,
    val sdk: Int,
    val width: Int,
    val height: Int,
    val rotation: Int,
    val screenOn: Boolean,
    val pkg: String,
    val activity: String,
    val policy: String,
    val canOpen: Boolean = false,
    val protectedReason: String? = null,
    val protectedDetail: String? = null,
    val keyboard: Boolean? = null,
    val imeBounds: Box? = null
) {
    val foregroundProtected: Boolean get() = pkg.isEmpty()
    val effectivePkg: String get() = if (screenOn) pkg else ""
    val effectiveActivity: String get() = if (screenOn && pkg.isNotEmpty()) activity else ""

    fun toTargetScreen(): TargetScreen = TargetScreen(effectivePkg, width, height, rotation)

    fun toDeviceInfoJson(): JObj {
        val obj = jObj(
            "width" to width,
            "height" to height,
            "displayRotation" to rotation,
            "currentPackageName" to effectivePkg,
            "model" to model,
            "sdkInt" to sdk,
            "current_app" to jObj("package" to effectivePkg, "activity" to effectiveActivity),
            "foregroundProtected" to effectivePkg.isEmpty(),
            "canOpenFromDashboard" to (effectivePkg.isEmpty() && screenOn && canOpen),
            "screenOn" to screenOn,
            "securityPolicy" to policy
        )
        if (keyboard != null) obj.put("keyboard", keyboard)
        if (imeBounds != null) obj.put("imeBounds", imeBounds.toJsonArray())
        if (effectivePkg.isEmpty()) {
            val reason = protectedReason ?: if (!screenOn) "screen_locked" else "protected_screen"
            obj.put("protectedReason", reason)
            if (!protectedDetail.isNullOrEmpty()) obj.put("protectedDetail", protectedDetail)
        }
        return obj
    }
}

internal interface DeviceBackend {
    fun isAccessibilityReady(): Boolean
    fun deviceMetadata(): DeviceMeta
    fun info(deadlineMs: Long): DeviceInfoSnapshot
    fun tree(deadlineMs: Long): Pair<String, DeviceInfoSnapshot>
    fun capturePixelImage(deadlineMs: Long): Pair<PixelImage, DeviceInfoSnapshot>
    fun apps(deadlineMs: Long): List<Pair<String, String>>
    fun tap(x: Int, y: Int, durationMs: Int, expected: TargetScreen, deadlineMs: Long)
    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int, expected: TargetScreen, deadlineMs: Long)
    fun input(text: String, clear: Boolean, expected: TargetScreen, deadlineMs: Long)
    fun inputWithAction(text: String, clear: Boolean, editorAction: String, expected: TargetScreen, deadlineMs: Long): Boolean {
        input(text, clear, expected, deadlineMs)
        return editorAction != "none"
    }
    fun key(keyName: String, deadlineMs: Long)
    fun openApp(pkg: String, deadlineMs: Long)
}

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
        const val VERSION = "0.8.0"
        const val DEVICE_ID = "local"
        private val DYNAMIC_TEXT_RE = Regex("^[\\d:.,%/\\-\\s]+$")
        private val KEY_PATTERN = Regex("^[a-z0-9_]{1,48}$")
        private val SUPPORTED_KEYS = setOf("home", "back", "recent", "notifications", "quick_settings")
        private val BLOCKED_PACKAGES = setOf(
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller"
        )
        private val OBSERVE_MODES = setOf("none", "screenshot", "annotated", "grid")
        private val COORD_SPACES = setOf("native", "norm1000")
        private val EDITOR_ACTIONS = setOf("none", "search", "done", "next", "go", "send", "enter")
    }

    private val execLock = Any()
    private val snapshots = SnapshotStore(renderer, clockMs, sleeper)

    fun clearSnapshots() {
        synchronized(execLock) { snapshots.clear() }
    }

    fun handleJsonRpc(rawBody: String): Pair<String?, String> {
        val req = try {
            JsonCodec.parseObject(rawBody)
        } catch (e: Exception) {
            val err = rpcError(null, -32700, "Parse error: ${e.message}")
            return JsonCodec.stringify(err) to "parse_error"
        }
        val hasId = req.has("id")
        val id = req["id"]
        val method = req.strOrNull("method")
            ?: return JsonCodec.stringify(rpcError(id, -32600, "Invalid Request: missing method")) to "invalid_request"
        val params = req.objOrNull("params") ?: JObj()

        if (!hasId) {
            // Notification (e.g. notifications/initialized) -> HTTP 202 with empty body.
            return null to method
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
                        "Manoe Standalone Android MCP Server (device_id='$DEVICE_ID', may be omitted). " +
                            "Do not retry uncertain actions automatically."
                        )
                )
                JsonCodec.stringify(rpcResult(id, result)) to "initialize"
            }
            "ping" -> JsonCodec.stringify(rpcResult(id, JObj())) to "ping"
            "tools/list" -> {
                val result = jObj("tools" to buildToolSchemas())
                JsonCodec.stringify(rpcResult(id, result)) to "tools/list"
            }
            "tools/call" -> {
                val name = params.strOrNull("name")
                    ?: return JsonCodec.stringify(rpcError(id, -32602, "Missing tool name")) to "tools/call"
                val arguments = params.objOrNull("arguments") ?: JObj()
                val callResult = executeTool(name, arguments)
                JsonCodec.stringify(rpcResult(id, callResult)) to name
            }
            else -> JsonCodec.stringify(rpcError(id, -32601, "Method not found: $method")) to method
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

    private fun executeTool(name: String, args: JObj): JObj {
        val allowed = TOOL_ALLOWED_ARGS[name]
            ?: return toolErrorResult("unknown_tool", "Unknown tool: $name")
        val extra = args.keys() - allowed
        if (extra.isNotEmpty()) {
            return toolErrorResult("invalid_arguments", "Unknown argument(s): ${extra.joinToString(",")}. Use the exact names from tools/list.")
        }
        return try {
            val deviceId = args.strOrNull("device_id")
            if (deviceId != null && deviceId.isNotEmpty() && deviceId != DEVICE_ID) {
                throw McpToolError("unknown_device", "unknown device_id '$deviceId'; use '$DEVICE_ID' or omit device_id")
            }
            if (name == "device_list") {
                val list = buildDeviceList()
                return wrapDataResult(list)
            }
            if (!backend.isAccessibilityReady()) {
                throw McpToolError("accessibility_not_ready", "accessibility_not_ready")
            }
            synchronized(execLock) {
                when (name) {
                    "device_info" -> wrapDataResult(runDeviceInfo())
                    "ui_tree" -> runUiTree(args)
                    "screenshot" -> runScreenshot(args)
                    "find" -> wrapDataResult(runFind(args))
                    "wait_for" -> wrapDataResult(runWaitFor(args))
                    "app" -> runApp(args)
                    "click" -> runClick(args)
                    "swipe" -> runSwipe(args)
                    "input_text" -> runInputText(args)
                    "key" -> runKey(args)
                    "batch" -> runBatch(args)
                    else -> toolErrorResult("unknown_tool", "Unknown tool: $name")
                }
            }
        } catch (e: McpToolError) {
            if (name == "input_text") {
                val data = jObj("ok" to false, "code" to e.code, "retry" to false)
                jObj(
                    "isError" to true,
                    "structuredContent" to data,
                    "content" to jArr(jObj("type" to "text", "text" to e.code))
                )
            } else {
                toolErrorResult(e.code, e.message ?: e.code)
            }
        } catch (e: Rejected) {
            val code = if (!e.detail.isNullOrEmpty()) "${e.code} (${e.detail})" else e.code
            if (name == "input_text") {
                val data = jObj("ok" to false, "code" to e.code, "retry" to false)
                jObj(
                    "isError" to true,
                    "structuredContent" to data,
                    "content" to jArr(jObj("type" to "text", "text" to e.code))
                )
            } else {
                toolErrorResult(e.code, code)
            }
        } catch (e: UiEngineError) {
            toolErrorResult(e.code, e.code)
        } catch (e: VisionError) {
            toolErrorResult(e.code, e.code)
        } catch (e: IllegalArgumentException) {
            toolErrorResult("invalid_arguments", e.message ?: "invalid arguments")
        } catch (e: Exception) {
            toolErrorResult("internal_error", e.message ?: "internal_error")
        }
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
            val includeText = merged.has("ui") || merged.has("labels") || merged.has("coord_grid") ||
                merged.has("stable") || merged.has("completed") || merged.has("found") ||
                merged.has("observation_error") || merged.has("method") || merged.has("tapped_native")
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

    private fun buildDeviceList(): JArr {
        val meta = backend.deviceMetadata()
        val ready = backend.isAccessibilityReady()
        val caps = meta.capabilities.toSet()
        val toolCaps = jObj(
            "input" to jObj(
                "auto" to ("input" in caps),
                "a11y" to ("input" in caps),
                "ime" to false,
                "clipboard" to false,
                "editor_action" to ("input" in caps)
            ),
            "app" to jObj(
                "list" to ("apps" in caps),
                "current" to ("info" in caps),
                "info" to ("apps" in caps),
                "open" to ("open" in caps),
                "running" to false,
                "stop" to false,
                "restart" to false,
                "install" to false
            ),
            "key" to jArr("home", "back", "recent", "notifications", "quick_settings"),
            "batch" to ("tap" in caps && "swipe" in caps),
            "coord_spaces" to jArr("native", "norm1000"),
            "observe" to jArr("none", "screenshot", "annotated", "grid")
        )
        return jArr(
            jObj(
                "id" to DEVICE_ID,
                "name" to meta.model,
                "driver" to "standalone",
                "online" to ready,
                "enabled" to true,
                "manual_control" to false,
                "model" to meta.model,
                "sdk" to meta.sdk,
                "width" to meta.width,
                "height" to meta.height,
                "security_policy" to meta.policy.wire,
                "capabilities" to jArrFromList(meta.capabilities),
                "tool_capabilities" to toolCaps
            )
        )
    }

    private fun runDeviceInfo(): JObj = backend.info(clockMs() + 10_000L).toDeviceInfoJson()

    private fun runUiTree(args: JObj): JObj {
        val compact = args.boolOrNull("compact") ?: false
        val deadline = clockMs() + 15_000L
        val (xml, info) = backend.tree(deadline)
        val parsed = UiEngine.parseHierarchy(xml)
        return if (compact) {
            val summary = UiEngine.summary(info.effectivePkg, info.effectiveActivity, info.keyboard, parsed.root, null)
            wrapDataResult(summary)
        } else {
            jObj(
                "isError" to false,
                "content" to jArr(jObj("type" to "text", "text" to xml))
            )
        }
    }

    private fun parseQuality(args: JObj): String? {
        val q = args.strOrNull("quality") ?: return null
        if (q !in Vision.PROFILES) throw IllegalArgumentException("invalid quality '$q'")
        return q
    }

    private fun parseObserve(args: JObj): ObservationSpec? {
        val observe = args.strOrNull("observe") ?: "none"
        if (observe !in OBSERVE_MODES) throw IllegalArgumentException("invalid observe '$observe'")
        val includeUi = args.boolOrNull("include_ui") ?: false
        val waitStable = args.boolOrNull("wait_stable") ?: false
        if ((includeUi || waitStable) && observe == "none") {
            throw IllegalArgumentException("include_ui and wait_stable require observation")
        }
        val waitMs = args.intOrNull("wait_ms") ?: 500
        if (waitMs !in 0..5000) throw IllegalArgumentException("wait_ms must be 0..5000")
        val quality = parseQuality(args)
        if (observe == "none") return null
        return ObservationSpec(
            annotateView = observe == "annotated",
            grid = observe == "grid",
            quality = quality,
            waitMs = waitMs,
            includeUi = includeUi,
            waitStable = waitStable
        )
    }

    private data class ObservationSpec(
        val annotateView: Boolean,
        val grid: Boolean,
        val quality: String?,
        val waitMs: Int,
        val includeUi: Boolean,
        val waitStable: Boolean
    )

    private fun makeSource(deadlineMs: Long): SnapshotSource = object : SnapshotSource {
        private var cached: DeviceInfoSnapshot? = null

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

        override fun captureFrame(): Pair<PixelImage, DisplayState> {
            cached = null
            val (img, info) = backend.capturePixelImage(deadlineMs)
            cached = info
            if (info.foregroundProtected) throw protectedError(info)
            return img to DisplayState(info.rotation, info.effectivePkg)
        }

        override fun dumpHierarchy(): ParsedHierarchy {
            cached = null
            val (xml, info) = backend.tree(deadlineMs)
            cached = info
            return UiEngine.parseHierarchy(xml)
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

    private fun runScreenshot(args: JObj): JObj {
        val quality = parseQuality(args)
        val annotate = args.boolOrNull("annotate") ?: false
        val includeUi = args.boolOrNull("include_ui") ?: false
        val grid = args.boolOrNull("grid") ?: false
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
            regionLabel = regionLabel,
            regionBox = regionBox,
            snapshotId = snapshotId,
            includeUi = includeUi,
            grid = grid
        )
        return wrapFrameResult(JObj(), frame)
    }

    private fun parseSelection(args: JObj): Pair<SelectorSpec?, String?> {
        val selectorObj = args.objOrNull("selector")
        val xpath = args.strOrNull("xpath")
        if ((selectorObj == null) == (xpath == null)) {
            throw IllegalArgumentException("choose exactly one of selector or xpath")
        }
        if (xpath != null && (xpath.isEmpty() || xpath.length > 4096)) {
            throw IllegalArgumentException("xpath must be 1..4096 chars")
        }
        return selectorObj?.let(SelectorSpec::fromJson) to xpath
    }

    private fun runFind(args: JObj): JArr {
        val (selector, xpath) = parseSelection(args)
        val (xml, _) = backend.tree(clockMs() + 15_000L)
        val parsed = UiEngine.parseHierarchy(xml)
        val matches = UiEngine.match(parsed, selector, xpath)
        return jArrFromList(matches.take(100).map(UiEngine::compact))
    }

    private fun runWaitFor(args: JObj): JObj {
        val condition = args.str("condition")
        if (condition !in setOf("visible", "gone", "focused", "foreground", "leave")) {
            throw IllegalArgumentException("invalid condition '$condition'")
        }
        val timeoutSec = args.doubleOrNull("timeout") ?: 5.0
        if (timeoutSec < 0.0 || timeoutSec > 30.0) {
            throw IllegalArgumentException("timeout must be 0..30")
        }
        val pkg = args.strOrNull("package")
        val selectorObj = args.objOrNull("selector")
        val xpath = args.strOrNull("xpath")
        val selector: SelectorSpec?
        if (condition == "foreground" || condition == "leave") {
            if (pkg.isNullOrEmpty() || !packagePattern.matches(pkg) || selectorObj != null || xpath != null) {
                throw IllegalArgumentException("expected package only")
            }
            selector = null
        } else {
            if (pkg != null) throw IllegalArgumentException("unexpected package")
            val sel = parseSelection(args)
            selector = sel.first
        }
        val timeoutMs = (timeoutSec * 1000.0).toLong()
        val deadline = clockMs() + timeoutMs
        while (true) {
            if (timeoutMs > 0 && clockMs() >= deadline) {
                throw McpToolError("wait_timeout", "wait_timeout")
            }
            val ok = try {
                if (pkg != null) {
                    val active = backend.info(max(clockMs() + 4000L, deadline)).effectivePkg
                    active.isNotEmpty() && ((active == pkg) == (condition == "foreground"))
                } else {
                    val (xml, _) = backend.tree(max(clockMs() + 5000L, deadline))
                    val parsed = UiEngine.parseHierarchy(xml)
                    if (parsed.root.iterNodes().none(UiEngine::visible)) {
                        false
                    } else {
                        val nodes = UiEngine.match(parsed, selector, xpath)
                        when (condition) {
                            "visible" -> nodes.isNotEmpty()
                            "gone" -> nodes.isEmpty()
                            "focused" -> nodes.any { it.attr("focused") == "true" }
                            else -> false
                        }
                    }
                }
            } catch (e: Rejected) {
                val transient = e.code in setOf("not_ready", "no_focused_app_window", "display_changed")
                if (transient && deadline - clockMs() > 0L) {
                    false
                } else {
                    throw e
                }
            }
            val remaining = deadline - clockMs()
            if (ok && (timeoutMs == 0L || remaining > 0L)) {
                return jObj("ok" to true, "condition" to condition)
            }
            if (remaining <= 0L) {
                throw McpToolError("wait_timeout", "wait_timeout")
            }
            sleeper(min(250L, remaining))
        }
    }

    private fun observeAfterAction(result: JObj, obs: ObservationSpec?): JObj {
        if (obs == null) return wrapFrameResult(result, null)
        var lastError: String? = null
        for (attempt in 0..1) {
            try {
                val deadline = clockMs() + 18_000L + obs.waitMs
                val frame = snapshots.screenshot(
                    source = makeSource(deadline),
                    quality = obs.quality,
                    annotateView = obs.annotateView,
                    waitMs = if (attempt == 0) obs.waitMs else 0,
                    includeUi = obs.includeUi,
                    grid = obs.grid,
                    waitStable = if (attempt == 0) obs.waitStable else false
                )
                return wrapFrameResult(result, frame)
            } catch (e: Exception) {
                val detail = when (e) {
                    is Rejected -> if (!e.detail.isNullOrEmpty()) "${e.code} (${e.detail})" else e.code
                    is McpToolError -> e.message ?: e.code
                    is VisionError -> e.code
                    is UiEngineError -> e.code
                    else -> e.message ?: "unavailable"
                }
                lastError = detail
                val transient = detail.startsWith("not_ready") ||
                    detail.startsWith("display_changed") ||
                    detail.startsWith("screen_changed") ||
                    detail.startsWith("timeout")
                if (attempt == 0 && transient) {
                    sleeper(250L)
                    continue
                }
                break
            }
        }
        val out = result.copy()
        out.put("action_completed", true)
        out.put("observation_error", "unavailable")
        if (!lastError.isNullOrEmpty()) out.put("observation_detail", lastError)
        out.put("retry", false)
        return wrapFrameResult(out, null)
    }

    private fun resolveAppMatch(
        catalog: List<Pair<String, String>>,
        name: String?,
        pkg: String?
    ): Pair<String, String> {
        if (pkg != null) {
            val exact = catalog.filter { it.first == pkg }
            if (exact.size == 1) return exact[0]
            throw McpToolError("ambiguous_or_missing_app")
        }
        val raw = name?.trim().orEmpty()
        if (raw.isEmpty()) throw McpToolError("ambiguous_or_missing_app")
        val exact = catalog.filter { it.second == raw }
        if (exact.size == 1) return exact[0]
        val exactCi = catalog.filter { it.second.equals(raw, ignoreCase = true) }
        if (exactCi.size == 1) return exactCi[0]
        val normNeedle = raw.lowercase().replace(Regex("\\s+"), "")
        val fuzzy = catalog.filter { (p, label) ->
            val normLabel = label.lowercase().replace(Regex("\\s+"), "")
            normLabel.contains(normNeedle) || p.lowercase().contains(normNeedle)
        }
        if (fuzzy.size == 1) return fuzzy[0]
        val suggestions = (if (fuzzy.isNotEmpty()) fuzzy else catalog).take(6)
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
        val query = args.strOrNull("query")
        val name = args.strOrNull("name")
        val pkg = args.strOrNull("package")
        val obs = parseObserve(args)
        if (action in setOf("list", "running", "current")) {
            if (name != null || pkg != null || (query != null && action == "current") || obs != null) {
                throw IllegalArgumentException("unexpected app filter or observation")
            }
        } else {
            if (query != null || (name != null) == (pkg != null) || (action == "install" && pkg == null)) {
                throw IllegalArgumentException("expected one exact app target")
            }
        }
        val deadline = clockMs() + 15_000L
        return when (action) {
            "current" -> {
                val info = backend.info(deadline)
                val out = jObj(
                    "package" to info.effectivePkg,
                    "activity" to info.effectiveActivity,
                    "foregroundProtected" to info.effectivePkg.isEmpty()
                )
                if (info.effectivePkg.isEmpty()) {
                    out.put("protectedReason", info.protectedReason ?: if (!info.screenOn) "screen_locked" else "protected_screen")
                    if (!info.protectedDetail.isNullOrEmpty()) out.put("protectedDetail", info.protectedDetail)
                }
                wrapDataResult(out)
            }
            "list" -> {
                val catalog = backend.apps(deadline)
                val needle = (query ?: "").lowercase()
                val matches = catalog.filter { (p, label) ->
                    needle.isEmpty() || p.lowercase().contains(needle) || label.lowercase().contains(needle)
                }
                val rows = jArrFromList(matches.take(200).map { (p, label) ->
                    jObj("package" to p, "labels" to jArr(label))
                })
                wrapDataResult(jObj("apps" to rows, "total" to matches.size))
            }
            "info" -> {
                val catalog = backend.apps(deadline)
                val resolved = resolveAppMatch(catalog, name, pkg)
                wrapDataResult(jObj("package" to resolved.first, "labels" to jArr(resolved.second)))
            }
            "open" -> {
                val targetPkg = if (name != null) {
                    resolveAppMatch(backend.apps(deadline), name, null).first
                } else {
                    pkg!!
                }
                if (!packagePattern.matches(targetPkg)) throw McpToolError("invalid_package")
                val info = backend.info(deadline)
                if (targetPkg in BLOCKED_PACKAGES && info.policy != SecurityPolicy.FULL_ACCESS.wire) {
                    throw McpToolError("invalid_package")
                }
                snapshots.clear()
                onVisualEvent(VisualEvent.Action("打开应用", name ?: targetPkg.substringAfterLast('.')))
                backend.openApp(targetPkg, deadline)
                val baseRes = jObj("ok" to true, "package" to targetPkg)
                if (obs == null && info.effectivePkg == "io.manoe.agent") {
                    sleeper(350L)
                    val after = runCatching { backend.info(clockMs() + 3_000L) }.getOrNull()
                    if (after != null && after.protectedDetail == "package=io.manoe.agent") {
                        baseRes.put("launch_unverified", true)
                        baseRes.put("hint", "Foreground is still Manoe; on Xiaomi/OPPO/vivo please grant 'Display pop-up windows while running in the background' or press key('home') first.")
                    }
                }
                observeAfterAction(baseRes, obs)
            }
            "running", "stop", "restart", "install" ->
                throw McpToolError("unsupported_agent_capability")
            else -> throw IllegalArgumentException("invalid app action '$action'")
        }
    }

    private fun normalizePoint(x: Int, y: Int, w: Int, h: Int, coordSpace: String): Pair<Int, Int> {
        if (coordSpace == "norm1000") {
            if (x !in 0..1000 || y !in 0..1000) throw VisionError("pixel_outside_image", "norm1000 must be 0..1000")
            val nx = min(w - 1, (x * (w - 1) / 1000.0).roundToInt())
            val ny = min(h - 1, (y * (h - 1) / 1000.0).roundToInt())
            return nx to ny
        }
        if (x !in 0 until w || y !in 0 until h) throw VisionError("pixel_outside_image", "pixel outside image")
        return x to y
    }

    private fun requireActiveTargetScreen(deadlineMs: Long): DeviceInfoSnapshot {
        val info = backend.info(deadlineMs)
        if (info.foregroundProtected) throw protectedError(info)
        return info
    }

    private fun runClick(args: JObj): JObj {
        val obs = parseObserve(args)
        val x = args.intOrNull("x")
        val y = args.intOrNull("y")
        val xpath = args.strOrNull("xpath")
        val selectorObj = args.objOrNull("selector")
        val targetId = args.strOrNull("target_id")
        val snapshotId = args.strOrNull("snapshot_id")
        val strictSnapshot = args.boolOrNull("strict_snapshot") ?: false
        val gesture = args.strOrNull("gesture") ?: "tap"
        if (gesture !in setOf("tap", "long", "double")) throw IllegalArgumentException("invalid gesture")
        val holdMs = args.intOrNull("hold_ms") ?: 800
        if (holdMs !in 500..5000) throw IllegalArgumentException("hold_ms must be 500..5000")
        val coordSpace = args.strOrNull("coord_space") ?: "native"
        if (coordSpace !in COORD_SPACES) throw IllegalArgumentException("invalid coord_space")

        if (strictSnapshot && snapshotId == null) throw IllegalArgumentException("strict_snapshot requires snapshot_id")
        if (coordSpace == "norm1000" && (snapshotId != null || xpath != null || selectorObj != null || targetId != null)) {
            throw IllegalArgumentException("norm1000 requires x,y without snapshot_id, target_id, selector or xpath")
        }

        val deadline = clockMs() + 20_000L
        val point: Pair<Int, Int>
        val expected: TargetScreen
        var visualLabel = ""
        var visualBox: Box? = null

        if (xpath != null || selectorObj != null) {
            if (x != null || y != null || targetId != null || snapshotId != null) {
                throw IllegalArgumentException("ambiguous target")
            }
            val (selector, xp) = parseSelection(args)
            val (xml, info) = backend.tree(deadline)
            if (info.foregroundProtected) throw protectedError(info)
            expected = info.toTargetScreen()
            val parsed = UiEngine.parseHierarchy(xml)
            val node = UiEngine.singleNode(parsed, selector, xp)
            point = node.bounds.centerX to node.bounds.centerY
            visualBox = node.bounds
            visualLabel = node.attr("text")?.takeIf { it.isNotEmpty() }
                ?: node.attr("content-desc")?.takeIf { it.isNotEmpty() }
                ?: node.attr("hint")?.takeIf { it.isNotEmpty() }
                ?: selector?.label ?: selector?.text ?: selector?.labelContains ?: ""
            if (point.first !in 0 until info.width || point.second !in 0 until info.height) {
                throw VisionError("pixel_outside_image")
            }
        } else if (targetId == null && x != null && y != null) {
            if (coordSpace == "norm1000" && (x > 1000 || y > 1000)) {
                throw IllegalArgumentException("norm1000 coordinates must be 0..1000")
            }
            val info = requireActiveTargetScreen(deadline)
            expected = info.toTargetScreen()
            point = if (coordSpace == "norm1000") {
                normalizePoint(x, y, info.width, info.height, "norm1000")
            } else if (snapshotId != null) {
                snapshots.resolve(makeSource(deadline), listOf(x to y), snapshotId, null, strictSnapshot)[0]
            } else {
                normalizePoint(x, y, info.width, info.height, "native")
            }
        } else if (x == null && y == null && targetId != null && snapshotId != null) {
            val info = requireActiveTargetScreen(deadline)
            expected = info.toTargetScreen()
            point = snapshots.resolve(makeSource(deadline), emptyList(), snapshotId, targetId, strictSnapshot)[0]
            visualLabel = targetId
        } else {
            throw IllegalArgumentException("choose exactly one complete click mode")
        }

        val preFrame = snapshots.latestFrame(expected)
        snapshots.clear()
        val duration = if (gesture == "long") holdMs else 80
        onVisualEvent(VisualEvent.Tap(point.first, point.second, visualLabel, visualBox, gesture))
        backend.tap(point.first, point.second, duration, expected, deadline)
        if (gesture == "double") {
            sleeper(80L)
            onVisualEvent(VisualEvent.Tap(point.first, point.second, visualLabel, visualBox, gesture))
            backend.tap(point.first, point.second, 80, expected, deadline)
        }
        val result = snapshots.recordTap(point, expected, preFrame)
        result.put("ok", true)
        return observeAfterAction(result, obs)
    }

    private fun runSwipe(args: JObj): JObj {
        val obs = parseObserve(args)
        val x1 = args.intOrNull("x1")
        val y1 = args.intOrNull("y1")
        val x2 = args.intOrNull("x2")
        val y2 = args.intOrNull("y2")
        val durationSec = args.doubleOrNull("duration") ?: 0.5
        if (durationSec <= 0.0 || durationSec > 10.0) throw IllegalArgumentException("duration must be (0, 10]")
        val snapshotId = args.strOrNull("snapshot_id")
        val strictSnapshot = args.boolOrNull("strict_snapshot") ?: false
        val direction = args.strOrNull("direction")
        val distance = args.intOrNull("distance")
        val drag = args.boolOrNull("drag") ?: false
        val scrollToObj = args.objOrNull("scroll_to")
        val maxSwipes = args.intOrNull("max_swipes") ?: 4
        if (maxSwipes !in 1..8) throw IllegalArgumentException("max_swipes must be 1..8")
        val coordSpace = args.strOrNull("coord_space") ?: "native"
        if (coordSpace !in COORD_SPACES) throw IllegalArgumentException("invalid coord_space")

        if (strictSnapshot && snapshotId == null) throw IllegalArgumentException("strict_snapshot requires snapshot_id")
        if (coordSpace == "norm1000" && (direction != null || snapshotId != null)) {
            throw IllegalArgumentException("norm1000 requires four coordinates without direction or snapshot_id")
        }

        val deadline = clockMs() + 25_000L
        val info = requireActiveTargetScreen(deadline)
        val expected = info.toTargetScreen()
        val first: Pair<Int, Int>
        val last: Pair<Int, Int>
        val scrollSelector = scrollToObj?.let(SelectorSpec::fromJson)

        if (direction != null) {
            if (direction !in setOf("up", "down", "left", "right")) throw IllegalArgumentException("invalid direction")
            if (x1 != null || y1 != null || x2 != null || y2 != null || snapshotId != null || (scrollSelector != null && drag)) {
                throw IllegalArgumentException("invalid directional gesture")
            }
            val vertical = direction == "up" || direction == "down"
            val safeBottom = if (vertical && info.imeBounds != null && info.imeBounds.top > 120) {
                min(info.height, info.imeBounds.top - 12)
            } else {
                info.height
            }
            val axis = if (vertical) safeBottom else info.width
            val dist = distance ?: max(1, axis * 3 / 5)
            if (dist !in 1 until (if (vertical) info.height else info.width)) throw McpToolError("distance_outside_display")
            val clampedDist = min(dist, max(1, axis - 2))
            var a = (axis - clampedDist) / 2
            var b = a + clampedDist
            if (direction == "up" || direction == "left") {
                val tmp = a; a = b; b = tmp
            }
            first = if (vertical) info.width / 2 to a else a to safeBottom / 2
            last = if (vertical) info.width / 2 to b else b to safeBottom / 2
        } else {
            if (x1 == null || y1 == null || x2 == null || y2 == null || distance != null || scrollSelector != null) {
                throw IllegalArgumentException("expected four coordinates or direction")
            }
            val pts = if (coordSpace == "norm1000") {
                listOf(
                    normalizePoint(x1, y1, info.width, info.height, "norm1000"),
                    normalizePoint(x2, y2, info.width, info.height, "norm1000")
                )
            } else {
                snapshots.resolve(makeSource(deadline), listOf(x1 to y1, x2 to y2), snapshotId, null, strictSnapshot)
            }
            first = pts[0]
            last = pts[1]
        }

        val swipeLabel = when (direction) {
            "up" -> "向上"
            "down" -> "向下"
            "left" -> "向左"
            "right" -> "向右"
            else -> ""
        }
        val durationMs = max(10, min(10_000, (durationSec * 1000.0).roundToInt()))
        if (scrollSelector == null) {
            snapshots.clear()
            onVisualEvent(VisualEvent.Swipe(first.first, first.second, last.first, last.second, swipeLabel))
            backend.swipe(first.first, first.second, last.first, last.second, durationMs, expected, deadline)
            return observeAfterAction(jObj("ok" to true), obs)
        }

        var previousSig: String? = null
        for (count in 0..maxSwipes) {
            val (xml, curInfo) = backend.tree(deadline)
            if (curInfo.effectivePkg != info.effectivePkg || curInfo.rotation != info.rotation) {
                throw McpToolError("screen_changed_during_scroll")
            }
            val parsed = UiEngine.parseHierarchy(xml)
            val found = UiEngine.match(parsed, scrollSelector, null)
            if (found.isNotEmpty()) {
                val res = jObj("ok" to true, "found" to true, "swipes" to count, "target" to UiEngine.compact(found[0]))
                return observeAfterAction(res, obs)
            }
            val sig = parsed.root.iter()
                .filter(UiEngine::visible)
                .mapNotNull { n ->
                    val rawText = n.attr("text").orEmpty().trim()
                    val stableText = if (rawText.isEmpty() || DYNAMIC_TEXT_RE.matches(rawText)) "" else rawText
                    val stableDesc = n.attr("content-desc").orEmpty().trim().let {
                        if (it.isEmpty() || DYNAMIC_TEXT_RE.matches(it)) "" else it
                    }
                    val rid = n.attr("resource-id").orEmpty()
                    if (stableText.isEmpty() && stableDesc.isEmpty() && rid.isEmpty()) null
                    else "$rid:${n.attr("bounds").orEmpty()}:$stableText:$stableDesc"
                }
                .joinToString("|")
            if (count == maxSwipes || sig == previousSig) {
                val res = jObj("ok" to true, "found" to false, "swipes" to count)
                return observeAfterAction(res, obs)
            }
            snapshots.clear()
            onVisualEvent(VisualEvent.Swipe(first.first, first.second, last.first, last.second, swipeLabel))
            backend.swipe(first.first, first.second, last.first, last.second, durationMs, expected, deadline)
            previousSig = sig
            sleeper(350L)
        }
        return observeAfterAction(jObj("ok" to true, "found" to false, "swipes" to maxSwipes), obs)
    }

    private fun runInputText(args: JObj): JObj {
        val text = args.str("text")
        if (text.length > 16384) throw McpToolError("invalid_length")
        val clear = args.boolOrNull("clear") ?: false
        val method = args.strOrNull("method") ?: "auto"
        if (method !in setOf("auto", "ime", "clipboard")) throw IllegalArgumentException("invalid method")
        val editorAction = args.strOrNull("editor_action") ?: "none"
        if (editorAction !in EDITOR_ACTIONS) throw IllegalArgumentException("invalid editor_action")
        val obs = parseObserve(args)
        if (method != "auto") {
            throw McpToolError("unsupported_agent_capability")
        }
        val deadline = clockMs() + 15_000L
        val info = requireActiveTargetScreen(deadline)
        snapshots.clear()
        onVisualEvent(VisualEvent.Input(text.length, clear))
        val editorActionSent = backend.inputWithAction(text, clear, editorAction, info.toTargetScreen(), deadline)
        val out = jObj("ok" to true, "method" to "accessibility", "status" to "accepted")
        if (editorAction != "none") {
            out.put("editor_action", editorAction)
            out.put("editor_action_sent", editorActionSent)
        }
        return observeAfterAction(out, obs)
    }

    private fun runKey(args: JObj): JObj {
        val obs = parseObserve(args)
        val rawKey = args["key"] ?: throw IllegalArgumentException("key is required")
        val keyName = when (rawKey) {
            is String -> {
                if (!KEY_PATTERN.matches(rawKey)) throw IllegalArgumentException("invalid key format")
                if (rawKey == "notification") "notifications" else rawKey
            }
            is Long, is Int -> throw McpToolError("unsupported_agent_capability")
            else -> throw IllegalArgumentException("key must be string or integer")
        }
        if (keyName !in SUPPORTED_KEYS) throw McpToolError("unsupported_agent_capability")
        val deadline = clockMs() + 15_000L
        snapshots.clear()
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
        return observeAfterAction(jObj("ok" to true), obs)
    }

    private fun runBatch(args: JObj): JObj {
        val obs = parseObserve(args)
        val stepsArr = args.arrOrNull("steps") ?: throw IllegalArgumentException("steps is required")
        if (stepsArr.size !in 1..20) throw IllegalArgumentException("steps must have 1..20 items")
        var totalSleep = 0
        val parsedSteps = ArrayList<JObj>(stepsArr.size)
        for (i in 0 until stepsArr.size) {
            val step = stepsArr[i] as? JObj ?: throw IllegalArgumentException("step[$i] must be object")
            val action = step.str("action")
            val cs = step.strOrNull("coord_space") ?: "native"
            if (cs !in COORD_SPACES) throw IllegalArgumentException("step[$i] invalid coord_space")
            when (action) {
                "tap" -> {
                    val x = step.intOrNull("x") ?: throw IllegalArgumentException("tap requires x")
                    val y = step.intOrNull("y") ?: throw IllegalArgumentException("tap requires y")
                    if (cs == "norm1000" && (x !in 0..1000 || y !in 0..1000)) {
                        throw IllegalArgumentException("norm1000 coordinates must be 0..1000")
                    }
                    val dur = step.intOrNull("duration_ms") ?: 80
                    if (dur !in 1..5000) throw IllegalArgumentException("duration_ms must be 1..5000")
                }
                "swipe" -> {
                    val coords = listOf("x1", "y1", "x2", "y2").map {
                        step.intOrNull(it) ?: throw IllegalArgumentException("swipe requires $it")
                    }
                    if (cs == "norm1000" && coords.any { it !in 0..1000 }) {
                        throw IllegalArgumentException("norm1000 coordinates must be 0..1000")
                    }
                    val dur = step.intOrNull("duration_ms") ?: 300
                    if (dur !in 1..5000) throw IllegalArgumentException("duration_ms must be 1..5000")
                }
                "sleep" -> {
                    val ms = step.intOrNull("ms") ?: throw IllegalArgumentException("sleep requires ms")
                    if (ms !in 0..5000) throw IllegalArgumentException("sleep ms must be 0..5000")
                    totalSleep += ms
                }
                "key" -> {
                    val k = step.strOrNull("key") ?: throw IllegalArgumentException("key step requires string key")
                    val norm = if (k == "notification") "notifications" else k
                    if (norm !in SUPPORTED_KEYS) throw McpToolError("unsupported_agent_capability")
                }
                "input_text" -> {
                    val t = step.strOrNull("text") ?: throw IllegalArgumentException("input_text step requires text")
                    if (t.length > 16384) throw McpToolError("invalid_length")
                    val ea = step.strOrNull("editor_action") ?: "none"
                    if (ea !in EDITOR_ACTIONS) throw IllegalArgumentException("invalid editor_action")
                }
                else -> throw IllegalArgumentException("invalid batch action '$action'")
            }
            parsedSteps.add(step)
        }
        if (totalSleep > 15_000) throw IllegalArgumentException("total batch sleep exceeds 15000ms")

        val deadline = clockMs() + 30_000L + totalSleep
        val initialInfo = requireActiveTargetScreen(deadline)
        val expected = initialInfo.toTargetScreen()
        snapshots.clear()

        var completed = 0
        for ((idx, step) in parsedSteps.withIndex()) {
            val action = step.str("action")
            val cs = step.strOrNull("coord_space") ?: "native"
            try {
                when (action) {
                    "sleep" -> {
                        val ms = step.intOrNull("ms") ?: 0
                        if (ms > 0) sleeper(ms.toLong())
                    }
                    "tap" -> {
                        val (px, py) = normalizePoint(step.intOrNull("x")!!, step.intOrNull("y")!!, initialInfo.width, initialInfo.height, cs)
                        val dur = step.intOrNull("duration_ms") ?: 80
                        onVisualEvent(VisualEvent.Tap(px, py, "连招 ${idx + 1}/${parsedSteps.size}"))
                        backend.tap(px, py, dur, expected, deadline)
                    }
                    "swipe" -> {
                        val (x1, y1) = normalizePoint(step.intOrNull("x1")!!, step.intOrNull("y1")!!, initialInfo.width, initialInfo.height, cs)
                        val (x2, y2) = normalizePoint(step.intOrNull("x2")!!, step.intOrNull("y2")!!, initialInfo.width, initialInfo.height, cs)
                        val dur = step.intOrNull("duration_ms") ?: 300
                        onVisualEvent(VisualEvent.Swipe(x1, y1, x2, y2, "连招 ${idx + 1}/${parsedSteps.size}"))
                        backend.swipe(x1, y1, x2, y2, dur, expected, deadline)
                    }
                    "key" -> {
                        val k = step.str("key").let { if (it == "notification") "notifications" else it }
                        backend.key(k, deadline)
                    }
                    "input_text" -> {
                        val t = step.str("text")
                        val clr = step.boolOrNull("clear") ?: false
                        val ea = step.strOrNull("editor_action") ?: "none"
                        onVisualEvent(VisualEvent.Input(t.length, clr))
                        backend.inputWithAction(t, clr, ea, expected, deadline)
                    }
                }
                completed++
            } catch (e: Exception) {
                if (completed == 0) throw e
                val errCode = when (e) {
                    is Rejected -> if (!e.detail.isNullOrEmpty()) "${e.code} (${e.detail})" else e.code
                    is McpToolError -> e.message ?: e.code
                    is VisionError -> e.code
                    else -> e.message ?: "batch_step_failed"
                }
                val partial = jObj(
                    "ok" to false,
                    "completed" to completed,
                    "total" to parsedSteps.size,
                    "failed_step" to idx,
                    "error" to errCode,
                    "retry" to false
                )
                return observeAfterAction(partial, obs)
            }
        }
        return observeAfterAction(jObj("ok" to true, "completed" to completed, "total" to parsedSteps.size), obs)
    }

    private val TOOL_ALLOWED_ARGS: Map<String, Set<String>> = mapOf(
        "device_list" to emptySet(),
        "device_info" to setOf("device_id"),
        "ui_tree" to setOf("device_id", "compact"),
        "screenshot" to setOf("device_id", "quality", "annotate", "region", "snapshot_id", "include_ui", "grid"),
        "find" to setOf("device_id", "selector", "xpath"),
        "wait_for" to setOf("device_id", "condition", "selector", "xpath", "package", "timeout"),
        "app" to setOf("device_id", "action", "query", "name", "package", "observe", "quality", "wait_ms", "include_ui", "wait_stable"),
        "click" to setOf(
            "device_id", "x", "y", "xpath", "target_id", "snapshot_id", "observe", "quality",
            "wait_ms", "strict_snapshot", "selector", "gesture", "hold_ms", "include_ui", "coord_space", "wait_stable"
        ),
        "swipe" to setOf(
            "device_id", "x1", "y1", "x2", "y2", "duration", "snapshot_id", "observe", "quality",
            "wait_ms", "strict_snapshot", "direction", "distance", "drag", "scroll_to", "max_swipes",
            "include_ui", "coord_space", "wait_stable"
        ),
        "input_text" to setOf(
            "device_id", "text", "clear", "method", "observe", "quality", "wait_ms",
            "include_ui", "wait_stable", "editor_action"
        ),
        "key" to setOf("device_id", "key", "observe", "quality", "wait_ms", "include_ui", "wait_stable"),
        "batch" to setOf("device_id", "steps", "observe", "quality", "wait_ms", "include_ui", "wait_stable")
    )

    private fun selectorSchema(): JObj = jObj(
        "type" to "object",
        "additionalProperties" to false,
        "properties" to jObj(
            "text" to jObj("type" to "string"),
            "text_contains" to jObj("type" to "string"),
            "description" to jObj("type" to "string"),
            "description_contains" to jObj("type" to "string"),
            "label" to jObj("type" to "string"),
            "label_contains" to jObj("type" to "string"),
            "resource_id" to jObj("type" to "string"),
            "class_name" to jObj("type" to "string"),
            "index" to jObj("type" to "integer", "minimum" to 0, "maximum" to 65535)
        )
    )

    private fun qualityProp() = "quality" to jObj(
        "type" to "string", "enum" to jArr("tiny", "low", "standard", "high", "original"),
        "description" to "Omit for tiny with UI controls or low on control-free screens."
    )

    private fun observeProps(): List<Pair<String, JObj>> = listOf(
        "observe" to jObj("type" to "string", "enum" to jArr("none", "screenshot", "annotated", "grid"), "default" to "none"),
        qualityProp(),
        "wait_ms" to jObj("type" to "integer", "minimum" to 0, "maximum" to 5000, "default" to 500),
        "include_ui" to jObj("type" to "boolean", "default" to false),
        "wait_stable" to jObj("type" to "boolean", "default" to false)
    )

    private fun toolDef(name: String, description: String, properties: JObj, required: List<String> = emptyList()): JObj {
        val schema = jObj(
            "type" to "object",
            "properties" to properties,
            "additionalProperties" to false
        )
        if (required.isNotEmpty()) schema.put("required", jArrFromList(required))
        return jObj("name" to name, "description" to description, "inputSchema" to schema)
    }

    private fun buildToolSchemas(): JArr {
        val devId = "device_id" to jObj("type" to "string", "description" to "Optional; defaults to '$DEVICE_ID'.")
        val pixel = jObj("type" to "integer", "minimum" to 0, "maximum" to 65535)
        val coordSpace = "coord_space" to jObj("type" to "string", "enum" to jArr("native", "norm1000"), "default" to "native")

        fun props(vararg pairs: Pair<String, Any?>): JObj = jObj(*pairs)
        fun withObs(vararg pairs: Pair<String, Any?>): JObj {
            val obj = jObj(*pairs)
            for ((k, v) in observeProps()) obj.put(k, v)
            return obj
        }

        val batchStepSchema = jObj(
            "type" to "object",
            "additionalProperties" to false,
            "required" to jArr("action"),
            "properties" to jObj(
                "action" to jObj("type" to "string", "enum" to jArr("tap", "swipe", "sleep", "key", "input_text")),
                "x" to pixel, "y" to pixel, "x1" to pixel, "y1" to pixel, "x2" to pixel, "y2" to pixel,
                "duration_ms" to jObj("type" to "integer", "minimum" to 1, "maximum" to 5000),
                "ms" to jObj("type" to "integer", "minimum" to 0, "maximum" to 5000),
                "key" to jObj("type" to "string"),
                "text" to jObj("type" to "string"),
                "clear" to jObj("type" to "boolean", "default" to false),
                "editor_action" to jObj("type" to "string", "enum" to jArr("none", "search", "done", "next", "go", "send", "enter"), "default" to "none"),
                coordSpace
            )
        )

        return jArr(
            toolDef(
                "device_list",
                "List this standalone Android device, readiness, capabilities and security policy.",
                JObj()
            ),
            toolDef(
                "device_info",
                "Get current_app, width and height in native pixels, securityPolicy and Android information.",
                props(devId)
            ),
            toolDef(
                "ui_tree",
                "Redacted XML or compact targets in native pixels (with bounds and center) plus app, focus and dialog cues.",
                props(devId, "compact" to jObj("type" to "boolean", "default" to false))
            ),
            toolDef(
                "screenshot",
                "Native image + snapshot_id. Zoom by parent label or [left,top,right,bottom]. T=UI, V=visual, R=zoom only. grid=true overlays a fast 0-1000 normalized coordinate ruler.",
                props(
                    devId,
                    qualityProp(),
                    "annotate" to jObj("type" to "boolean", "default" to false),
                    "region" to jObj("description" to "Parent label (e.g. R05) or [left,top,right,bottom] pixels."),
                    "snapshot_id" to jObj("type" to "string"),
                    "include_ui" to jObj("type" to "boolean", "default" to false),
                    "grid" to jObj("type" to "boolean", "default" to false)
                )
            ),
            toolDef(
                "find",
                "Return up to 100 visible nodes matching all selector filters (label/label_contains match text, content-desc or hint) or XML XPath.",
                props(devId, "selector" to selectorSchema(), "xpath" to jObj("type" to "string"))
            ),
            toolDef(
                "wait_for",
                "Poll reads only until condition holds (timeout 0..30s). foreground/leave require package; visible/gone/focused require selector or xpath.",
                props(
                    devId,
                    "condition" to jObj("type" to "string", "enum" to jArr("visible", "gone", "focused", "foreground", "leave")),
                    "selector" to selectorSchema(),
                    "xpath" to jObj("type" to "string"),
                    "package" to jObj("type" to "string"),
                    "timeout" to jObj("type" to "number", "minimum" to 0, "maximum" to 30, "default" to 5)
                ),
                required = listOf("condition")
            ),
            toolDef(
                "app",
                "List, inspect, check current foreground app, or open an installed app by exact package or localized name.",
                withObs(
                    devId,
                    "action" to jObj("type" to "string", "enum" to jArr("list", "current", "running", "info", "open", "stop", "restart", "install")),
                    "query" to jObj("type" to "string"),
                    "name" to jObj("type" to "string"),
                    "package" to jObj("type" to "string")
                ),
                required = listOf("action")
            ),
            toolDef(
                "click",
                "Tap, long-press or double-tap a unique selector/xpath, snapshot_id + target_id (T/V), or x,y coordinates (native, snapshot, or norm1000). Observe the magenta tap marker and check no_visual_change against the previous screenshot.",
                withObs(
                    devId,
                    "x" to pixel, "y" to pixel,
                    "selector" to selectorSchema(),
                    "xpath" to jObj("type" to "string"),
                    "target_id" to jObj("type" to "string"),
                    "snapshot_id" to jObj("type" to "string"),
                    "strict_snapshot" to jObj("type" to "boolean", "default" to false),
                    "gesture" to jObj("type" to "string", "enum" to jArr("tap", "long", "double"), "default" to "tap"),
                    "hold_ms" to jObj("type" to "integer", "minimum" to 500, "maximum" to 5000, "default" to 800),
                    coordSpace
                )
            ),
            toolDef(
                "swipe",
                "Swipe or drag between native/norm1000/snapshot coordinates, or by finger direction and optional scroll_to selector.",
                withObs(
                    devId,
                    "x1" to pixel, "y1" to pixel, "x2" to pixel, "y2" to pixel,
                    "duration" to jObj("type" to "number", "exclusiveMinimum" to 0, "maximum" to 10, "default" to 0.5),
                    "snapshot_id" to jObj("type" to "string"),
                    "strict_snapshot" to jObj("type" to "boolean", "default" to false),
                    "direction" to jObj("type" to "string", "enum" to jArr("up", "down", "left", "right")),
                    "distance" to jObj("type" to "integer", "minimum" to 1, "maximum" to 65535),
                    "drag" to jObj("type" to "boolean", "default" to false),
                    "scroll_to" to selectorSchema(),
                    "max_swipes" to jObj("type" to "integer", "minimum" to 1, "maximum" to 8, "default" to 4),
                    coordSpace
                )
            ),
            toolDef(
                "input_text",
                "Insert text at focused editor or replace with clear=true via Android Accessibility ACTION_SET_TEXT (password fields protected).",
                withObs(
                    devId,
                    "text" to jObj("type" to "string"),
                    "clear" to jObj("type" to "boolean", "default" to false),
                    "method" to jObj("type" to "string", "enum" to jArr("auto", "ime", "clipboard"), "default" to "auto"),
                    "editor_action" to jObj("type" to "string", "enum" to jArr("none", "search", "done", "next", "go", "send", "enter"), "default" to "none")
                ),
                required = listOf("text")
            ),
            toolDef(
                "key",
                "Press a named system key (home, back, recent, notifications, quick_settings).",
                withObs(
                    devId,
                    "key" to jObj("type" to "string", "description" to "home, back, recent, notifications, or quick_settings")
                ),
                required = listOf("key")
            ),
            toolDef(
                "batch",
                "Run 1..20 tap/swipe/sleep/key/input_text steps in one round trip with optional final observation. Prefer this for deterministic multi-step sequences on a known screen (e.g. tapping multiple buttons using center [x, y] coordinates from ui_tree, tap->sleep->input_text with editor_action, repeated swipes, or tap->sleep->tap combos) to cut round trips. Stops safely on first error without replaying completed steps.",
                withObs(
                    devId,
                    "steps" to jObj("type" to "array", "minItems" to 1, "maxItems" to 20, "items" to batchStepSchema)
                ),
                required = listOf("steps")
            )
        )
    }
}
