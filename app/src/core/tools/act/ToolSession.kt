package io.manoe.agent.core.tools.act

import io.manoe.agent.core.device.policy.Rejected
import io.manoe.agent.core.device.vision.Vision
import io.manoe.agent.core.json.JArr
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.jArr
import io.manoe.agent.core.json.jArrFromList
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.tools.ToolCatalog
import io.manoe.agent.core.tools.ToolRuntime

internal class ToolSession(
    private val engine: ToolRuntime,
    private val vision: Boolean,
    private val cancelled: () -> Boolean,
    private val sleep: (Long) -> Unit,
    private val invoke: (name: String, args: JObj) -> JObj
) {
    private companion object {
        const val APP_OPEN_MS = 520
    }

    private val loops = LoopDetector()
    var diagnostics = JObj()
        private set
    private var snapshot: String? = null
    fun invalidate() {
        snapshot = null
        loops.reset()
    }

    private val parser = StepParser(vision)
    private val catalog = ToolCatalog()
    fun tools() = catalog.tools()
    fun mcpTools() = catalog.mcpTools()

    private class Failure(val code: String, message: String) : Exception(message)

    private fun active() {
        if (cancelled() || Thread.currentThread().isInterrupted) throw Failure("cancelled", "cancelled")
    }

    private fun pause(ms: Int) {
        var left = ms
        while (left > 0) {
            active()
            val slice = minOf(left, 100)
            sleep(slice.toLong())
            left -= slice
        }
        active()
    }

    private fun call(name: String, args: JObj): JObj {
        active()
        val result = try { invoke(name, args) } catch (e: Rejected) {
            throw Failure(e.code, e.detail?.let { "${e.code} ($it)" } ?: e.code)
        }
        if (result.boolOrNull("isError") == true) {
            val data = result.objOrNull("structuredContent")
            val code = data?.strOrNull("code") ?: "tool_error"
            val error = data?.strOrNull("error") ?: code
            throw Failure(code, when {
                error.startsWith("matched=0 ") -> throw Failure("not_found", "No matching label. For pixels use a JSON array, e.g. {\"tap\":[120,300]}.")
                code == "unknown_or_ambiguous_target" -> "ID unavailable. Use pixels from a fresh screenshot or refresh with steps=[] and observe.annotate=true."
                code == "visual_target_changed" -> "Target moved or disappeared. No click sent. Locate it again in the latest observation."
                error.startsWith("matched=") -> "Ambiguous label. Choose a unique label or an ID from the latest screenshot."
                else -> error
            })
        }
        return result
    }

    private fun step(step: Step, result: JObj, id: String?) {
        val (op, value) = step
        if (id == null && (value is JArr || (op in setOf("tap","hold","double") && value is String && parser.target.matches(value)))) {
            throw Failure("unknown_or_expired_snapshot", "Observe the full screen before using pixels or IDs.")
        }
        if (op != "wait" && op != "find") snapshot = null
        when (op) {
            "tap", "hold", "double" -> {
                val args = when {
                    value is JObj -> jObj("selector" to value)
                    value is JArr -> jObj("snapshot_id" to id, "x" to value[0], "y" to value[1])
                    parser.target.matches(value as String) -> jObj("snapshot_id" to id, "target_id" to value)
                    else -> jObj("label" to value)
                }
                if (op == "hold") args.put("gesture", "long")
                if (op == "double") args.put("gesture", "double")
                call("click", args)
            }
            "parallel" -> call("gesture", jObj("snapshot_id" to id, "fingers" to value))
            "swipe","drag" -> call("swipe", if (value is JArr) jObj("snapshot_id" to id, "drag" to (op == "drag"),
                "x1" to value[0], "y1" to value[1], "x2" to value[2], "y2" to value[3])
                else jObj("direction" to value))
            "type" -> call("input_text", jObj("text" to value))
            "key" -> call("key", jObj("key" to value))
            "wait" -> pause((value as Number).toInt())
            "find" -> {
                val found = call("find", jObj("selector" to parser.selector(value)))
                    .objOrNull("structuredContent")!!.arrOrNull("result")!!
                val names = found.items.take(10).mapNotNull {
                    val item = it as JObj
                    if ("password" in item.arrOrNull("flags")?.items.orEmpty()) null
                    else (item.strOrNull("text") ?: item.strOrNull("description") ?: item.strOrNull("hint"))?.take(120)
                }
                result.put("matches", jArrFromList(names))
                if (found.size == 0) throw Failure("not_found", "No matching label")
            }
        }
    }

    fun execute(name: String, args: JObj): JObj {
        if (name == "act") return execute(args)
        diagnostics = JObj()
        if (name == "memory") return engine.executeTool(name, args, cancelled)
        if (name != "device" && name != "app") return response(jObj("error" to "Unknown tool"), null)
        val result = JObj()
        return try {
            val raw = call(name, args)
            if (name != "app" || args["action"] != "open") return raw
            val launch = raw.objOrNull("structuredContent")!!
            val pkg = launch.str("package")
            invalidate()
            result.put("requested", pkg).put("retry", false)
            autoWait(APP_OPEN_MS)
            if (launch.has("launch_hint") && engine.device.dashboardFocused()) result.put("hint", launch["launch_hint"])
            observe(JObj(), result, emptyList())
        } catch (e: Failure) {
            val requested = result.strOrNull("requested")
            if (requested != null && engine.device.isForeground(requested)) {
                result.put("opened", requested).put("observation_error", e.message).put("code", e.code)
                    .put("hint", "App is in the foreground. Do not reopen it. Observation failed. Respect any access denial.")
                return response(result, null)
            }
            response(result.put("error", e.message).put("code", e.code), null)
        }
    }

    fun execute(args: JObj): JObj {
        diagnostics = JObj()
        val result = jObj("completed" to 0)
        val options: JObj
        val steps: List<Step>
        try {
            options = args.objOrNull("observe")?.copy() ?: JObj()
            steps = parser.validate(args, options, snapshot != null)
        } catch (e: IllegalArgumentException) {
            return response(result.put("error", e.message ?: "Invalid act"), null)
        }
        val id = snapshot
        return engine.device.withBatch(id) { executeSteps(steps, options, result, id) }
    }

    private fun executeSteps(steps: List<Step>, options: JObj, result: JObj, id: String?): JObj {
        var completed = 0
        for (operation in steps) {
            try {
                active()
                if (operation.op == "wait") {
                    val start = System.nanoTime()
                    try { step(operation, result, id) } finally { time("explicit_wait_ms", start) }
                } else {
                    step(operation, result, id)
                }
                result.put("completed", ++completed)
            } catch (e: Failure) {
                result.put("failed_step", completed + 1).put("error", e.message).put("code", e.code)
                if (e.code !in setOf(
                        "ambiguous_or_missing_target", "not_found", "target_disabled",
                        "unknown_or_expired_snapshot", "pixel_outside_image",
                        "unknown_or_ambiguous_target", "expired_snapshot_or_display_changed",
                        "control_changed", "visual_target_changed", "display_changed"
                    )) {
                    return response(result, null)
                }
                break
            }
        }
        return try {
            observe(options, result, steps.take(completed))
        } catch (e: Failure) {
            if (!result.has("code")) result.put("code", e.code)
            response(result.put("observation_error", e.message).put("retry", false), null)
        }
    }

    private fun time(key: String, start: Long) {
        diagnostics.put(key, (diagnostics[key] as? Long ?: 0L) + (System.nanoTime() - start) / 1_000_000L)
    }

    private fun autoWait(ms: Int) {
        if (ms == 0) return
        val start = System.nanoTime()
        try { pause(ms) } finally { time("auto_wait_ms", start) }
    }

    private fun observe(options: JObj, result: JObj, completed: List<Step>): JObj {
        val mode = options.strOrNull("mode") ?: "auto"
        if (mode == "none") {
            if (completed.isNotEmpty()) loops.reset()
            return response(result, null)
        }
        val uiOnly = !vision || mode == "ui"
        val crop = options.has("region")
        val operations = completed.filter { it.op != "wait" }
        val last = completed.lastOrNull()
        val delay = if (crop || result.has("error")) 0 else last?.firstSampleDelayMs() ?: 0
        val settle = delay > 0 || result.has("requested")
        diagnostics.put("strategy", when {
            crop -> "crop"
            result.has("requested") -> "open"
            result.has("error") -> "immediate"
            last?.op == "wait" -> "explicit"
            settle -> "stable"
            else -> "immediate"
        })
        autoWait(delay)
        val shot = options.copy()
        shot.remove("mode")
        if (settle) shot.put("settle", true)
        if (crop) shot.put("snapshot_id", snapshot)
        val raw = readObservation(uiOnly, shot, crop)
        val data = raw.objOrNull("structuredContent")!!
        val ui = if (uiOnly) data else data.objOrNull("ui")
        if (!uiOnly) snapshot = data.strOrNull("snapshot_id")
        val pkg = ui?.strOrNull("package") ?: data.strOrNull("package")
        if (result.has("requested")) {
            if (pkg == result["requested"]) {
                result.put("opened", pkg).remove("retry")
                result.remove("hint")
            } else {
                result.put("code", "launch_unverified").put("error", "Target app not confirmed in foreground. Inspect before retrying.")
                if (pkg != null) result.put("foreground", pkg)
            }
        }
        val visual = data["visual_only"] == true
        if (visual) {
            result.put("visual_only", true)
            if (!pkg.isNullOrBlank()) result.put("package", pkg)
        } else if (ui != null) result.put("ui", imageUi(ui, data))
        for (key in listOf("size","screen_size","region","labels","screen_changed","touch_area_changed",
                "regional_change","changed_regions","no_visual_change")) {
            if (data.has(key)) result.put(key, data[key])
        }
        val hints = mutableListOf<String>()
        if (raw["settled"] == false) hints.add("Layout may still be moving. Recheck the target before acting.")
        result.strOrNull("hint")?.let { hints.add(it) }
        var loopWarning: LoopDetector.Warning? = null
        if (!crop && !result.has("error")) {
            loopWarning = when {
                operations.isEmpty() -> loops.record(pkg, "observe", "", data)
                operations.size == 1 -> loops.record(pkg, operations[0].op, operations[0].value, data)
                operations.any { it.op == "type" } -> {
                    loops.reset()
                    null
                }
                else -> loops.record(pkg, "batch", operations.joinToString(";") { "${it.op}:${it.value}" }, data)
            }
            loopWarning?.let { diagnostics.put("loop", it.kind) }
        }
        if (data["tap_marked"] == true && loopWarning?.kind != "miss") {
            hints.add("Last tap marked. Verify the target before retrying.")
        }
        if (visual && loopWarning?.kind == "miss" && mode == "auto") {
            val size = data.arrOrNull("size")!!
            val source = data.arrOrNull("source")!!
            val point = data.arrOrNull("tapped_native")!!
            val w = (size[0] as Number).toInt()
            val h = (size[1] as Number).toInt()
            val x = Vision.project((point[0] as Number).toInt(), 0, (source[2] as Number).toInt(), w)
            val y = Vision.project((point[1] as Number).toInt(), 0, (source[3] as Number).toInt(), h)
            val radius = maxOf(40, minOf(w, h) / 4)
            val zoom = options.copy().put("region", jArr(maxOf(0, x-radius), maxOf(0, y-radius),
                minOf(w, x+radius), minOf(h, y+radius)))
            result.remove("labels")
            result.put("hint", "Nearby taps had no effect at [$x,$y]. Zoomed in. Use full-screen pixels or a visible ID.")
            return observe(zoom, result, emptyList())
        }
        loopWarning?.let { hints.add(it.message) }
        if (hints.isNotEmpty()) result.put("hint", hints.joinToString(" "))
        return response(result, raw)
    }

    private fun readObservation(uiOnly: Boolean, shot: JObj, crop: Boolean): JObj {
        var retries = 0
        while (true) {
            try {
                val start = System.nanoTime()
                try {
                    val raw = if (uiOnly) call("ui_tree", if (shot["settle"] == true) jObj("settle" to true) else JObj())
                        else call("screenshot", shot)
                    raw["samples"]?.let { diagnostics.put("stability_samples", it) }
                    raw["settled"]?.let { diagnostics.put("settled", it) }
                    val data = raw.objOrNull("structuredContent")!!
                    data["capture_ms"]?.let { diagnostics.put("capture_ms", it) }
                    return raw
                } finally {
                    time("observation_ms", start)
                }
            } catch (e: Failure) {
                if (crop || retries >= e.observationRetryLimit(uiOnly)) throw e
                diagnostics.put("observation_retries", ++retries)
                val start = System.nanoTime()
                try { pause(200 shl (retries - 1)) } finally { time("auto_wait_ms", start) }
            }
        }
    }

    // Retry only reads. An interrupted launch or gesture may already have taken effect.
    private fun Failure.observationRetryLimit(uiOnly: Boolean): Int = when (code) {
        "secure_surface" -> if (!uiOnly && message in setOf(
            "secure_surface (blank_or_secure_capture)",
            // Android screenshot failures: internal error, invalid display, invalid window.
            // Access denied and secure windows must go straight to handover.
            "secure_surface (capture_failed_1)", "secure_surface (capture_failed_4)",
            "secure_surface (capture_failed_5)"
        )) 3 else 0
        "window_mismatch" -> if (message in setOf(
            "window_mismatch (empty_root_bounds)", "window_mismatch (window_changed_during_refresh)"
        )) 2 else 0
        "not_ready" -> if (message in setOf(
            "not_ready (window_changed)", "not_ready (no_active_root)",
            "not_ready (no_root_package)", "not_ready (node_recycled)",
            "not_ready (screenshot_interval)", "not_ready (overlay_busy)", "not_ready (empty_capture)"
        )) 2 else 0
        "display_changed", "foreground_changed_during_inspection", "no_focused_app_window" -> 2
        else -> 0
    }

    private fun imageUi(ui: JObj, data: JObj): JObj {
        val size = data.arrOrNull("screen_size") ?: data.arrOrNull("size")
        val source = data.arrOrNull("screen_source") ?: data.arrOrNull("source")
        fun project(item: JObj): JObj {
            val row = item.copy()
            row.remove("bounds")
            val center = row.remove("center") as? JArr
            if (center != null && size != null && source != null) {
                val xy = (0..1).map { axis ->
                    val start = (source[axis] as Number).toInt()
                    val end = (source[axis + 2] as Number).toInt()
                    Vision.project((center[axis] as Number).toInt(), start, end - start, (size[axis] as Number).toInt())
                }
                row.put("center", jArrFromList(xy))
            }
            return row
        }
        val output = ui.copy()
        ui.objOrNull("focus")?.let { output.put("focus", project(it)) }
        val targets = ui.arrOrNull("targets")?.items.orEmpty()
        output.put("targets", jArrFromList(targets.map { project(it as JObj) }))
        return output
    }

    private fun response(data: JObj, raw: JObj?): JObj {
        val error = data.has("error") || data.has("observation_error")
        data.put("ok", !error)
        val result = jObj("isError" to error, "structuredContent" to data)
        raw?.get("image")?.let { result.put("image", it) }
        return result
    }
}
