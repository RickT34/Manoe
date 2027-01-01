package io.manoe.agent.core.device

import io.manoe.agent.core.device.policy.Rejected
import io.manoe.agent.core.device.policy.SecurityPolicy
import io.manoe.agent.core.device.policy.TargetScreen
import io.manoe.agent.core.device.policy.packagePattern
import io.manoe.agent.core.device.policy.protectedPackage
import io.manoe.agent.core.device.vision.Box
import io.manoe.agent.core.device.vision.DisplayState
import io.manoe.agent.core.device.vision.ImageRenderer
import io.manoe.agent.core.device.vision.ObservationWait
import io.manoe.agent.core.device.vision.ParsedHierarchy
import io.manoe.agent.core.device.vision.SelectorSpec
import io.manoe.agent.core.device.vision.SnapshotSource
import io.manoe.agent.core.device.vision.SnapshotStore
import io.manoe.agent.core.device.vision.UiEngine
import io.manoe.agent.core.device.vision.UiEngineError
import io.manoe.agent.core.device.vision.VisionError
import io.manoe.agent.core.json.JArr
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.JsonCodec
import io.manoe.agent.core.json.jArrFromList
import io.manoe.agent.core.json.jObj
import kotlin.math.max
import kotlin.math.min

private const val DEFAULT_SWIPE_HOLD_MS = 120
private const val DEFAULT_SWIPE_DURATION_MS = 500

internal class DeviceExecutor(
    private val backend: DeviceBackend,
    private val renderer: ImageRenderer,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onVisualEvent: (VisualEvent) -> Unit = {},
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) }
) {
    companion object {
        private val SUPPORTED_KEYS = setOf("home", "back", "recent", "notifications", "quick_settings")
        private val BLOCKED_PACKAGES = setOf(
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller"
        )
    }

    private val execLock = Any()
    @Volatile private var snapshots = SnapshotStore(renderer, clockMs)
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
        // A worker may be waiting for the main thread. Retire its store without taking execLock.
        snapshots = SnapshotStore(renderer, clockMs)
    }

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

    internal fun dashboardFocused() = backend.dashboardFocused()
    internal fun isForeground(pkg: String) = runCatching {
        backend.isForeground(pkg, clockMs() + 1000L)
    }.getOrDefault(false)

    internal fun executeTool(name: String, args: JObj, cancelled: () -> Boolean = { false }): JObj {
        val allowed = TOOL_ALLOWED_ARGS[name]
            ?: return toolErrorResult("unknown_tool", "Unknown tool: $name")
        val extra = args.keys() - allowed
        if (extra.isNotEmpty()) {
            return toolErrorResult("invalid_arguments", "Unknown argument(s): ${extra.joinToString(",")}")
        }
        return try {
            if (!backend.isAccessibilityReady()) {
                throw DeviceError("accessibility_not_ready", "accessibility_not_ready")
            }
            if (name == "screenshot" || name == "ui_tree") return observe(name, args, cancelled)
            synchronized(execLock) {
                if (Thread.currentThread().isInterrupted || cancelled()) throw DeviceError("cancelled")
                when (name) {
                    "find" -> wrapDataResult(runFind(args))
                    "app" -> runApp(args, snapshots)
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
                    "click" -> runClick(args, snapshots, cancelled)
                    "swipe" -> runSwipe(args, snapshots)
                    "gesture" -> runParallel(args, snapshots)
                    "input_text" -> runInputText(args, snapshots)
                    "key" -> runKey(args, snapshots)
                    else -> toolErrorResult("unknown_tool", "Unknown tool: $name")
                }
            }
        } catch (e: DeviceError) {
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


    private fun observe(name: String, args: JObj, cancelled: () -> Boolean): JObj {
        val wait = if (args["settle"] == true) ObservationWait(clockMs) else null
        while (true) {
            val result = synchronized(execLock) {
                if (Thread.currentThread().isInterrupted || cancelled()) throw DeviceError("cancelled")
                if (name == "ui_tree") runUiTree(wait) else runScreenshot(args, snapshots, wait)
            }
            if (result != null) {
                if (wait != null) result.put("samples", wait.samples).put("settled", wait.settled)
                return result
            }
            if (cancelled()) throw DeviceError("cancelled")
            sleeper(ObservationWait.INTERVAL_MS)
        }
    }

    private fun runUiTree(wait: ObservationWait?): JObj? {
        val deadline = clockMs() + 15_000L
        val (parsed, info) = backend.tree(deadline)
        if (wait != null && !wait.accept(DisplayState(info.rotation, info.effectivePkg),
                UiEngine.controls(parsed.root, info.width, info.height), null)) return null
        val summary = UiEngine.summary(info.effectivePkg, info.effectiveActivity, info.keyboard, parsed.root, null, null, parsed.truncated)
        return wrapDataResult(summary)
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

    private fun protectedError(info: DeviceInfoSnapshot): DeviceError {
        if (!info.screenOn) return DeviceError("screen_locked", "screen_locked")
        val reason = info.protectedReason ?: "protected_screen"
        val detail = info.protectedDetail
        val text = if (!detail.isNullOrEmpty()) "$reason ($detail)" else reason
        return DeviceError(reason, text)
    }

    private fun runScreenshot(args: JObj, snapshots: SnapshotStore, wait: ObservationWait?): JObj? {
        val annotate = args.boolOrNull("annotate")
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
        val frame = snapshots.observe(
            source = makeSource(deadline),
            annotateView = annotate,
            showRuler = args.boolOrNull("ruler"),
            regionLabel = regionLabel,
            regionBox = regionBox,
            snapshotId = snapshotId,
            wait = wait
        ) ?: return null
        return wrapDataResult(frame.meta).put("image",
            jObj("type" to "image", "mimeType" to frame.mime, "data" to frame.dataBase64))
    }

    private fun runFind(args: JObj): JArr {
        val selector = SelectorSpec.fromJson(args.objOrNull("selector") ?: throw IllegalArgumentException("selector required"))
        val (parsed, _) = backend.tree(clockMs() + 15_000L)
        val matches = UiEngine.match(parsed, selector)
        return jArrFromList(matches.take(100).map(UiEngine::compact))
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
        if (raw.isEmpty()) throw DeviceError("ambiguous_or_missing_app")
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
        throw DeviceError("ambiguous_or_missing_app", msg)
    }

    private fun runApp(args: JObj, snapshots: SnapshotStore): JObj {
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
        if (!packagePattern.matches(targetPkg)) throw DeviceError("invalid_package")
        val meta = backend.deviceMetadata()
        val policy = meta.policy
        if (protectedPackage(targetPkg, policy) ||
            (targetPkg in BLOCKED_PACKAGES && policy != SecurityPolicy.FULL_ACCESS)) {
            throw DeviceError("invalid_package")
        }
        val fromDashboard = backend.dashboardFocused()
        snapshots.clear()
        onVisualEvent(VisualEvent.Action("打开应用", name ?: targetPkg.substringAfterLast('.')))
        backend.openApp(targetPkg, deadline)
        val baseRes = jObj("ok" to true, "package" to targetPkg)
        if (fromDashboard) baseRes.put("launch_hint", meta.launchHint)
        return wrapDataResult(baseRes)
    }

    private fun requireActiveTargetScreen(deadlineMs: Long): DeviceInfoSnapshot {
        val info = backend.actionTarget(deadlineMs)
        if (info.foregroundProtected) throw protectedError(info)
        return info
    }

    private fun runClick(args: JObj, snapshots: SnapshotStore, cancelled: () -> Boolean): JObj {
        val x = args.intOrNull("x")
        val y = args.intOrNull("y")
        val selectorObj = args.objOrNull("selector")
        val rowLabel = args.strOrNull("label")
        val targetId = args.strOrNull("target_id")
        val snapshotId = args.strOrNull("snapshot_id")
        val gesture = args.strOrNull("gesture") ?: "tap"
        if (gesture !in setOf("tap","long","double")) throw IllegalArgumentException("invalid gesture")

        val deadline = clockMs() + 20_000L
        val point: Pair<Int, Int>
        val expected: TargetScreen
        var visualLabel = ""
        var visualBox: Box? = null

        if (selectorObj != null || rowLabel != null) {
            require(selectorObj == null || rowLabel == null) { "ambiguous target" }
            if (x != null || y != null || targetId != null || snapshotId != null) {
                throw IllegalArgumentException("ambiguous target")
            }
            val selector = if (selectorObj != null) SelectorSpec.fromJson(selectorObj) else SelectorSpec(label = rowLabel)
            val (parsed, info) = backend.tree(deadline)
            if (info.foregroundProtected) throw protectedError(info)
            expected = info.toTargetScreen()
            val node = UiEngine.singleNode(parsed, selector, rowLabel)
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
            point = snapshots.resolve(makeSource(deadline, info), listOf(x to y), snapshotId, verifyTap = true)[0]
        } else if (x == null && y == null && targetId != null && snapshotId != null) {
            val info = requireActiveTargetScreen(deadline)
            expected = info.toTargetScreen()
            point = snapshots.resolve(makeSource(deadline, info), emptyList(), snapshotId, targetId, verifyTap = true)[0]
            visualLabel = targetId
        } else {
            throw IllegalArgumentException("choose exactly one complete click mode")
        }

        if (Thread.currentThread().isInterrupted || cancelled()) throw DeviceError("cancelled")
        if (snapshots !== this.snapshots) throw VisionError("unknown_or_expired_snapshot")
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

    private fun runParallel(args: JObj, snapshots: SnapshotStore): JObj {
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

    private fun runSwipe(args: JObj, snapshots: SnapshotStore): JObj {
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

    private fun runInputText(args: JObj, snapshots: SnapshotStore): JObj {
        val text = args.str("text")
        if (text.length > 16384) throw DeviceError("invalid_length")
        val deadline = clockMs() + 15_000L
        val info = requireActiveTargetScreen(deadline)
        snapshots.clear(batchId.get())
        onVisualEvent(VisualEvent.Input(text.length, cleared = false))
        backend.input(text, info.toTargetScreen(), deadline)
        return wrapDataResult(jObj("ok" to true, "method" to "accessibility", "status" to "accepted"))
    }

    private fun runKey(args: JObj, snapshots: SnapshotStore): JObj {
        val keyName = args.str("key")
        if (keyName !in SUPPORTED_KEYS) throw DeviceError("unsupported_agent_capability")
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
        "ui_tree" to setOf("settle"),
        "screenshot" to setOf("annotate", "region", "snapshot_id", "ruler", "settle"),
        "find" to setOf("selector"),
        "device" to emptySet(),
        "app" to setOf("action", "name", "package", "query"),
        "click" to setOf("x", "y", "target_id", "snapshot_id", "selector", "label", "gesture"),
        "swipe" to setOf("x1", "y1", "x2", "y2", "snapshot_id", "direction", "drag"),
        "gesture" to setOf("fingers", "snapshot_id"),
        "input_text" to setOf("text"),
        "key" to setOf("key")
    )
}
