package io.manoe.agent

/** Per task, and reset on a foreground app change. Null delay means probe for stability. */
internal class ObservationWait {
    private var pkg: String? = null
    private val probes = ArrayDeque<Boolean>()
    private var visual = false
    private var shortWaits = 0

    fun foreground(app: String?, visualOnly: Boolean = false) {
        if (!app.isNullOrBlank() && app != pkg) {
            pkg = app
            probes.clear()
            shortWaits = 0
        }
        visual = visualOnly
    }

    fun delay(swipe: Boolean): Int? {
        if (swipe) return 400
        if (visual) return 300
        if (shortWaits >= 9) return null
        return if (probes.count { it } >= 2) 300 else null
    }

    fun record(stable: Boolean?, elapsed: Int, fromSwipe: Boolean = false): String? {
        if (stable == null) {
            if (!fromSwipe && !visual && probes.count { it } >= 2) shortWaits++
            return null
        }
        val wasSlow = probes.count { it } >= 2
        if (shortWaits >= 9 && stable && elapsed < 1200) probes.clear()
        shortWaits = 0
        if (probes.size == 4) probes.removeFirst()
        probes.addLast(!stable || elapsed >= 1200)
        return if (!wasSlow && probes.count { it } >= 2)
            "Screen settling is slow. Automatic waits will shorten. Check progress before retrying." else null
    }
}

/** One bounded history per task/session. Store neither text inputs nor screenshots. */
internal class LoopDetector {
    data class Warning(val kind: String, val message: String)
    private data class Sample(
        val op: String, val arg: Int, val point: Pair<Int, Int>?, val frame: Long?,
        val controls: Int?, val missed: Boolean, val changed: Boolean
    ) {
        fun sameAction(other: Sample): Boolean {
            if (op != other.op || arg != other.arg) return false
            if (point == null || other.point == null) return point == other.point
            return kotlin.math.abs(point.first - other.point.first) <= 24 &&
                kotlin.math.abs(point.second - other.point.second) <= 24
        }

        fun sameView(other: Sample): Boolean {
            if (controls != other.controls) return false
            if (frame == null || other.frame == null) return frame == other.frame && controls != null
            return java.lang.Long.bitCount(frame xor other.frame) <= 3
        }
    }

    private val history = ArrayDeque<Sample>()
    private var app: String? = null
    private var cooldown = 0

    fun reset() {
        history.clear()
        cooldown = 0
    }

    private fun hashUi(ui: JObj): Int {
        var h = 17
        fun mix(v: Any?) { h = 31 * h + (v?.hashCode() ?: 0) }
        fun mixItem(item: JObj?) {
            if (item == null) { mix(0); return }
            mix(item["text"])
            mix(item["description"])
            mix(item["hint"])
            mix(item["resource_id"])
            item.arrOrNull("center")?.items?.forEach(::mix)
            item.arrOrNull("flags")?.items?.forEach(::mix)
        }
        mix(ui["package"])
        mix(ui["activity"])
        mix(ui["dialog"])
        mixItem(ui.objOrNull("focus"))
        val targets = ui.arrOrNull("targets")
        if (targets != null) {
            mix(targets.size)
            for (i in 0 until targets.size) mixItem(targets[i] as? JObj)
        }
        return h
    }

    fun record(pkg: String?, op: String?, value: Any?, data: JObj): Warning? {
        if (pkg != app) reset()
        app = pkg
        if (op == null) return null
        if (op == "type") {
            reset()
            return null
        }
        val point = if (op == "tap" || op == "hold" || op == "double") data.arrOrNull("tapped_native")?.let {
            (it[0] as Number).toInt() to (it[1] as Number).toInt()
        } else null
        val ui = data.objOrNull("ui") ?: data.takeIf { it.has("targets") }
        val controls = ui?.takeIf { it.arrOrNull("targets")?.size != 0 || it["focus"] != null }?.let(::hashUi)
        val sample = Sample(op, if (point == null) value.toString().hashCode() else 0, point,
            (data["frame_signature"] as? Number)?.toLong(), controls,
            point != null && data["no_visual_change"] == true,
            data["screen_changed"] == true || data["touch_area_changed"] == true || data["regional_change"] == true)
        if (history.size == 16) history.removeFirst()
        history.addLast(sample)
        val n = history.size
        if (cooldown > 0) {
            cooldown--
            return null
        }
        fun cycles(period: Int, repeats: Int) = n >= repeats * period &&
            (n - (repeats - 1) * period until n).all { i ->
                history[i].sameAction(history[i - period]) && history[i].sameView(history[i - period])
            }
        val warning = when {
            sample.missed && history.dropLast(1).takeLast(4).any {
                it.missed && it.point != null && sample.point != null && sample.sameView(it) &&
                    kotlin.math.abs(it.point.first - sample.point.first) <= 48 &&
                    kotlin.math.abs(it.point.second - sample.point.second) <= 48
            } ->
                Warning("miss", "Nearby taps had no visible effect. Recheck the center or crop the target before another attempt.")
            cycles(1, 3) && history.takeLast(3).none { it.changed } ->
                Warning("repeat", "Repeated action on a similar screen. Check the result and try another approach if stuck.")
            cycles(2, 3) && !cycles(1, 3) ->
                Warning("alternating", "Alternating between similar screens. Verify progress and consider another route.")
            !cycles(1, 3) && (3..5).any { cycles(it, 3) } ->
                Warning("cycle", "Action sequence repeated on similar screens. Check the goal and reconsider the strategy.")
            else -> return null
        }
        cooldown = 3
        return warning
    }
}

internal class HarnessAct(
    private val engine: McpEngine,
    private val vision: Boolean,
    private val cancelled: () -> Boolean,
    private val sleep: (Long) -> Unit,
    private val invoke: (name: String, args: JObj, settle: Boolean) -> JObj
) {
    private val waits = ObservationWait()
    private val loops = LoopDetector()
    var diagnostics = JObj()
        private set
    private var snapshot: String? = null
    fun invalidate() {
        snapshot = null
        loops.reset()
    }

    fun tools(): JArr {
        val out = jArr(schema())
        fun tool(name: String, description: String, props: JObj, required: JArr) {
            out.add(jObj("type" to "function", "function" to jObj("name" to name,
                "description" to description, "parameters" to jObj("type" to "object",
                    "properties" to props, "required" to required, "additionalProperties" to false))))
        }
        tool("app", "Open an installed app by name or package (auto-observes), or list launchable apps to resolve exact names and packages.",
            jObj("action" to jObj("enum" to jArr("list","open")),
                "query" to jObj("type" to "string", "description" to "Optional list filter"),
                "name" to jObj("type" to "string", "description" to "Open by display name"),
                "package" to jObj("type" to "string", "description" to "Open by exact Android package name")), jArr("action"))
        tool("device", "Read device, foreground app, display and local policy status.", JObj(), jArr())
        out.add(jObj("type" to "function", "function" to jObj(
            "name" to "ask_user",
            "description" to "Pause automation and ask the user for a manual step or confirmation. Refresh with act steps=[] once they reply.",
            "parameters" to jObj("type" to "object", "additionalProperties" to false,
                "required" to jArr("message"), "properties" to jObj(
                    "message" to jObj("type" to "string", "minLength" to 1, "description" to "Explain the manual step or question in the user's language."))))))
        return out
    }

    fun mcpTools(): JArr = jArrFromList(tools().items.map {
        val fn = (it as JObj).objOrNull("function")!!
        jObj("name" to fn["name"], "description" to fn["description"], "inputSchema" to fn["parameters"])
    })

    private fun schema(): JObj {
        val label = jObj("type" to "string", "minLength" to 1)
        val filters = jObj("index" to jObj("type" to "integer", "minimum" to 0))
        for (key in listOf("text","description","label","text_contains","description_contains","label_contains","resource_id","class_name")) {
            filters.put(key, label)
        }
        val selector = jObj("type" to "object", "properties" to filters, "additionalProperties" to false, "minProperties" to 1)
        val lookup = jObj("anyOf" to jArr(label, selector))
        fun pixels(count: Int) = jObj("type" to "array", "minItems" to count, "maxItems" to count,
            "items" to jObj("type" to "integer", "minimum" to 0, "maximum" to 65535))
        fun gesture(description: String, count: Int, text: JObj = lookup) =
            jObj("description" to description, "anyOf" to jArr(pixels(count), text))
        val delay = jObj("description" to "Milliseconds, 'stable', or one condition plus optional timeout_ms. A final wait replaces auto waiting.",
            "anyOf" to jArr(jObj("type" to "integer", "minimum" to 0, "maximum" to 5000), jObj("enum" to jArr("stable")),
                jObj("type" to "object", "additionalProperties" to false, "minProperties" to 1, "maxProperties" to 2,
                    "properties" to jObj("visible" to lookup, "gone" to lookup, "focused" to lookup,
                        "foreground" to label, "leave" to label, "changed" to jObj("enum" to jArr(true)),
                        "stable" to jObj("enum" to jArr(true)), "timeout_ms" to jObj("type" to "integer","minimum" to 1,"maximum" to 15000)))))
        val steps = jObj(
            "tap" to gesture("Tap a unique label, selector, T/V ID, or full-screen [x,y] array, e.g. {\"tap\":[120,300]}", 2),
            "hold" to gesture("Long-press a unique label, selector, T/V ID, or full-screen [x,y] array", 2),
            "double" to gesture("Double-tap a unique label, selector, T/V ID, or full-screen [x,y] array", 2),
            "drag" to pixels(4).put("description", "Long-press and drag using full-screen [x1,y1,x2,y2] array"),
            "parallel" to jObj("type" to "array", "minItems" to 2, "maxItems" to 5,
                "items" to jObj("type" to "object", "minProperties" to 1, "maxProperties" to 1,
                    "additionalProperties" to false, "properties" to jObj("tap" to pixels(2), "swipe" to pixels(4))),
                "description" to "Simultaneous fingers using full-screen coordinates, e.g. [{\"tap\":[10,20]},{\"swipe\":[100,200,90,80]}]"),
            "type" to jObj("type" to "string", "description" to "Text to enter into the focused field"),
            "swipe" to gesture("Swipe direction (up/down/left/right) or full-screen [x1,y1,x2,y2] array", 4,
                jObj("type" to "string", "enum" to jArr("up","down","left","right"))),
            "key" to jObj("enum" to jArr("home","back","recent","notifications","quick_settings")),
            "wait" to delay,
            "find" to lookup.copy().put("description", "Find by label substring or selector")
        )
        val modes = jArr("auto","screen","ui","none")
        val options = jObj(
            "mode" to jObj("enum" to modes, "description" to "auto (default), screen, ui (controls only), or none")
        )
        options.put("quality", jObj("enum" to jArrFromList(Vision.PROFILES.keys.toList())))
        options.put("annotate", jObj("type" to "boolean", "description" to "Draw T/V labels (enabled by default on visual surfaces)"))
        options.put("ruler", jObj("type" to "boolean", "description" to "Draw full-screen pixel ruler (enabled by default on visual surfaces and crops)"))
        options.put("region", jObj("description" to "Zoom a region of the last full screen with [left,top,right,bottom], a T/V ID, or R01..R09 (requires steps=[]). Coordinates remain in full-screen pixels."))
        val params = jObj("type" to "object", "required" to jArr("steps"), "additionalProperties" to false,
            "properties" to jObj(
                "steps" to jObj("type" to "array", "maxItems" to 20, "items" to jObj("type" to "object",
                    "minProperties" to 1, "maxProperties" to 1, "additionalProperties" to false, "properties" to steps)),
                "observe" to jObj("type" to "object", "properties" to options, "additionalProperties" to false)))
        return jObj("type" to "function", "function" to jObj("name" to "act",
            "description" to "Run ordered single-key steps (including multi-gesture batches), then automatically observe once; pass steps=[] to observe only. All pixel coordinates use the last full screenshot, including after zoom. Stops on the first error and reports completed count.",
            "parameters" to params))
    }

    private data class Step(val op: String, val value: Any)
    private val target = Regex("[TV][0-9]{2,}")

    private fun decodeCoords(raw: Any, count: Int): Any {
        if (raw !is String) return raw
        val text = raw.trim()
        if (!text.startsWith('[') || !text.endsWith(']') || ',' !in text) return raw
        val array = try { JsonCodec.parse(text) } catch (_: JsonSyntaxError) { return raw }
        if (array !is JArr || !array.items.all { it is Number }) return raw
        return coords(array, count)
    }

    // Some providers serialize the array a second time inside the step.
    // Decode before batch validation so all snapshot and mutation guards still apply.
    private fun gestureValue(op: String, raw: Any): Any = when (op) {
        "tap", "hold", "double" -> decodeCoords(raw, 2)
        "swipe", "drag" -> decodeCoords(raw, 4)
        "parallel" -> {
            require(raw is JArr && raw.size in 2..5) { "parallel requires 2..5 fingers" }
            jArrFromList(raw.items.map { finger ->
                require(finger is JObj && finger.size() == 1 && (finger.has("tap") || finger.has("swipe"))) {
                    "Each parallel finger must have exactly one tap or swipe"
                }
                val key = finger.keys().single()
                val count = if (key == "tap") 2 else 4
                coords(decodeCoords(finger[key] ?: errorArgs("Missing parallel $key coordinates"), count), count)
            })
        }
        else -> raw
    }

    private fun coords(value: Any?, count: Int): JArr {
        require(value is JArr && value.size == count && value.items.all {
            (it is Long || it is Int) && (it as Number).toLong() in 0..65535L
        }) { "Expected $count integer screenshot coordinates in 0..65535" }
        return value
    }

    private fun validateWait(value: Any?) {
        if (value is JObj) {
            val condition = (value.keys() - "timeout_ms").singleOrNull() ?: errorArgs("Specify one wait condition")
            val target = value[condition]
            require((value.intOrNull("timeout_ms") ?: 3000) in 1..15000) { "wait.timeout_ms must be 1..15000" }
            when (condition) {
                "visible","gone","focused" -> selector(target)
                "foreground","leave" -> require(target is String && packagePattern.matches(target)) {
                    "wait.$condition requires an Android package name, e.g. com.example.app"
                }
                "changed","stable" -> require(target == true) { "wait.$condition must be true" }
                else -> errorArgs("Invalid wait condition")
            }
            return
        }
        require(value == "stable" || ((value is Int || value is Long) && (value as Number).toLong() in 0..5000L)) {
            "wait must be 'stable', a condition object or 0..5000 milliseconds"
        }
    }

    private fun selector(value: Any?): JObj {
        val obj = when (value) {
            is String -> jObj("label_contains" to value)
            is JObj -> value
            else -> errorArgs("Expected label or selector")
        }
        SelectorSpec.fromJson(obj)
        return obj
    }

    private fun validate(args: JObj, options: JObj): List<Step> {
        require(args.keys().all { it == "steps" || it == "observe" }) { "Use only steps and observe" }
        val raw = args.arrOrNull("steps") ?: errorArgs("steps required, use [] to observe")
        require(raw.size <= 20) { "At most 20 steps" }
        val mode = options.strOrNull("mode") ?: "auto"
        require(mode in setOf("auto","ui","none","screen") && (vision || mode != "screen")) { "Invalid observation mode" }
        val image = vision && mode in setOf("auto","screen")
        require(options.keys().all { it == "mode" || image && it in setOf("quality","region","annotate","ruler") }) {
            "Invalid observe options for this mode"
        }
        options.strOrNull("quality")?.let { require(it in Vision.PROFILES) { "Invalid quality" } }
        options.boolOrNull("annotate")
        options.boolOrNull("ruler")
        if (options.has("region")) {
            require(raw.size == 0 && snapshot != null) { "Crop with steps=[] after a screenshot" }
            val region = decodeCoords(options["region"] ?: errorArgs("Missing region"), 4)
            if (region !is String) {
                coords(region, 4)
                options.put("region", region)
            }
        }
        var budget = 0
        return raw.items.map { item ->
            require(item is JObj && item.size() == 1) { "Each step must have exactly one operation" }
            val op = item.keys().single()
            val value = gestureValue(op, item[op] ?: errorArgs("Missing $op argument"))
            val byImage = when (op) {
                "tap","hold","double" -> if (value is JObj) {
                    selector(value)
                    false
                } else if (value is String) {
                    require(value.isNotBlank()) { "Missing label" }
                    target.matches(value)
                } else { coords(value, 2); true }
                "drag" -> { coords(value, 4); true }
                "parallel" -> true
                "swipe" -> if (value is String) {
                    require(value in setOf("up","down","left","right")) { "Invalid swipe direction" }
                    false
                } else { coords(value, 4); true }
                "key" -> {
                    require(value is String && value in setOf("home","back","recent","notifications","quick_settings")) { "Invalid key" }
                    false
                }
                "wait" -> {
                    validateWait(value)
                    budget += if (value is JObj) value.intOrNull("timeout_ms") ?: 3000 else (value as? Number)?.toInt() ?: 1200
                    require(budget <= 15000) { "Too much waiting in one act" }
                    false
                }
                "find" -> { selector(value); false }
                "type" -> {
                    require(value is String && value.isNotBlank()) { "$op needs text" }
                    false
                }
                else -> errorArgs("Unknown step $op")
            }
            require(!byImage || vision) { "Image actions require vision" }
            Step(op, value)
        }
    }

    private fun errorArgs(message: String): Nothing = throw IllegalArgumentException(message)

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

    private fun call(name: String, args: JObj, settle: Boolean = false): JObj {
        active()
        val result = try { invoke(name, args, settle) } catch (e: Rejected) {
            throw Failure(e.code, e.code)
        }
        if (result.boolOrNull("isError") == true) {
            val data = result.objOrNull("structuredContent")
            val code = data?.strOrNull("code") ?: "tool_error"
            val error = data?.strOrNull("error") ?: code
            throw Failure(code, when {
                error.startsWith("matched=0 ") -> throw Failure("not_found", "No matching label. For pixels use a JSON array, e.g. {\"tap\":[120,300]}.")
                code == "unknown_or_ambiguous_target" -> "ID unavailable. Use pixels from a fresh screenshot or refresh with steps=[] and observe.annotate=true."
                error.startsWith("matched=") -> "Ambiguous label. Choose a unique label or an ID from the latest screenshot."
                else -> error
            })
        }
        return result
    }

    private fun step(step: Step, result: JObj, id: String?) {
        val (op, value) = step
        if (id == null && (value is JArr || (op in setOf("tap","hold","double") && value is String && target.matches(value)))) {
            throw Failure("unknown_or_expired_snapshot", "Observe the full screen before using pixels or IDs.")
        }
        if (op != "wait" && op != "find") snapshot = null
        when (op) {
            "tap", "hold", "double" -> {
                val args = when {
                    value is JObj -> jObj("selector" to value)
                    value is JArr -> jObj("snapshot_id" to id, "x" to value[0], "y" to value[1])
                    target.matches(value as String) -> jObj("snapshot_id" to id, "target_id" to value)
                    else -> jObj("selector" to jObj("label" to value))
                }
                if (op == "hold") args.put("gesture", "long")
                if (op == "double") args.put("gesture", "double")
                try {
                    call("click", args)
                } catch (e: Failure) {
                    // Only retry a failed lookup. Never retry a dispatched gesture.
                    if (value !is String || !args.has("selector") || e.code != "not_found") throw e
                    // Some conversation rows use "name, unread count, preview" as their description.
                    val found = call("find", jObj("selector" to jObj("description_contains" to value)))
                        .objOrNull("structuredContent")!!.arrOrNull("result")!!
                    val desc = (found.items.singleOrNull() as? JObj)?.strOrNull("description") ?: throw e
                    if (!desc.startsWith("$value,") && !desc.startsWith("$value，")) throw e
                    args.put("selector", jObj("description" to desc))
                    call("click", args)
                }
            }
            "parallel" -> call("gesture", jObj("snapshot_id" to id, "fingers" to value))
            "swipe","drag" -> call("swipe", if (value is JArr) jObj("snapshot_id" to id, "drag" to (op == "drag"),
                "x1" to value[0], "y1" to value[1], "x2" to value[2], "y2" to value[3])
                else jObj("direction" to value))
            "type" -> call("input_text", jObj("text" to value))
            "key" -> call("key", jObj("key" to value))
            "wait" -> if (value is Number) pause(value.toInt()) else if (value is JObj) {
                val condition = (value.keys() - "timeout_ms").single()
                val args = jObj("condition" to condition, "timeout" to (value.intOrNull("timeout_ms") ?: 3000) / 1000.0)
                when (condition) {
                    "foreground","leave" -> args.put("package", value[condition])
                    "visible","gone","focused" -> args.put("selector", selector(value[condition]))
                }
                call("wait_for", args)
            } else {
                try {
                    call("wait_for", jObj("condition" to "stable", "timeout" to 1.2))
                    result.put("stable", true)
                } catch (e: Failure) {
                    if (e.code != "wait_timeout") throw e
                    result.put("stable", false)
                }
            }
            "find" -> {
                val found = call("find", jObj("selector" to selector(value)))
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
        if (name != "device" && name != "app") return response(jObj("error" to "Unknown tool"), null)
        val result = JObj()
        return try {
            val raw = call(name, args)
            if (name != "app" || args["action"] != "open") return raw
            val launch = raw.objOrNull("structuredContent")!!
            val pkg = launch.str("package")
            launch.strOrNull("hint")?.let { result.put("hint", it) }
            invalidate()
            waits.foreground(pkg)
            result.put("requested", pkg).put("retry", false)
            try {
                call("wait_for", jObj("condition" to "foreground", "package" to pkg, "timeout" to 3))
            } catch (e: Failure) {
                if (e.code != "wait_timeout") throw e
            }
            observe(JObj(), result, emptyList())
        } catch (e: Failure) {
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
            steps = validate(args, options)
        } catch (e: IllegalArgumentException) {
            return response(result.put("error", e.message ?: "Invalid act"), null)
        }
        val id = snapshot
        return engine.withBatch(id) { executeSteps(steps, options, result, id) }
    }

    private fun executeSteps(steps: List<Step>, options: JObj, result: JObj, id: String?): JObj {
        val mode = options.strOrNull("mode") ?: "auto"
        val uiOnly = !vision || mode == "ui"
        val foldFinalStable = mode != "none" && !uiOnly && !options.has("region") &&
            steps.lastOrNull()?.let { it.op == "wait" && it.value == "stable" } == true
        var completed = 0
        for ((index, operation) in steps.withIndex()) {
            try {
                active()
                if (foldFinalStable && index == steps.lastIndex) {
                    result.put("completed", ++completed)
                    break
                }
                if (operation.op == "wait") {
                    val start = System.nanoTime()
                    try { step(operation, result, id) } finally { time("explicit_wait_ms", start) }
                } else {
                    result.remove("stable")
                    step(operation, result, id)
                }
                result.put("completed", ++completed)
            } catch (e: Failure) {
                result.put("failed_step", completed + 1).put("error", e.message).put("code", e.code)
                if (e.code !in setOf(
                        "ambiguous_or_missing_target", "not_found", "target_disabled",
                        "wait_timeout", "unknown_or_expired_snapshot", "pixel_outside_image",
                        "unknown_or_ambiguous_target", "expired_snapshot_or_display_changed",
                        "control_changed", "display_changed"
                    )) {
                    return response(result, null)
                }
                break
            }
        }
        return try {
            observe(options, result, steps.take(completed), foldFinalStable && completed == steps.size)
        } catch (e: Failure) {
            response(result.put("observation_error", e.message).put("retry", false), null)
        }
    }

    private fun time(key: String, start: Long) {
        diagnostics.put(key, (diagnostics[key] as? Long ?: 0L) + (System.nanoTime() - start) / 1_000_000L)
    }

    private fun observe(options: JObj, result: JObj, completed: List<Step>, explicitStable: Boolean = false): JObj {
        val mode = options.strOrNull("mode") ?: "auto"
        if (mode == "none") {
            if (completed.isNotEmpty()) loops.reset()
            return response(result, null)
        }
        val uiOnly = !vision || mode == "ui"
        val crop = options.has("region")
        val auto = completed.lastOrNull()?.op != "wait" && !crop
        val operations = completed.filter { it.op != "wait" }
        val action = operations.lastOrNull { it.op != "find" }
        val isSwipe = action?.op in setOf("swipe","drag","parallel")
        val delay = when {
            explicitStable -> null
            !auto -> 0
            uiOnly -> 200
            else -> waits.delay(isSwipe)
        }
        val strategy = when {
            crop -> "crop"
            !auto -> "explicit"
            uiOnly -> "ui"
            delay == null -> "probe"
            isSwipe -> "swipe"
            else -> "short"
        }
        diagnostics.put("strategy", strategy)
        if (delay != null && delay > 0) {
            val start = System.nanoTime()
            try { pause(delay) } finally { time("auto_wait_ms", start) }
        }
        val shot = options.copy()
        shot.remove("mode")
        if (crop) shot.put("snapshot_id", snapshot)
        val raw = readObservation(uiOnly, shot, delay == null, crop)
        val data = raw.objOrNull("structuredContent")!!
        if (explicitStable) {
            data["waited_ms"]?.let { diagnostics.put("explicit_wait_ms", (it as Number).toLong()) }
        }
        val ui = if (uiOnly) data else data.objOrNull("ui")
        if (!uiOnly) snapshot = data.strOrNull("snapshot_id")
        val pkg = ui?.strOrNull("package")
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
        if (!crop) waits.foreground(pkg, visual)
        if (visual) {
            result.put("visual_only", true)
            if (!pkg.isNullOrBlank()) result.put("package", pkg)
        } else if (ui != null) result.put("ui", imageUi(ui, data))
        for (key in listOf("size","screen_size","region","stable","waited_ms","labels","screen_changed","touch_area_changed",
                "regional_change","changed_regions","no_visual_change")) {
            if (data.has(key)) result.put(key, data[key])
        }
        val hints = mutableListOf<String>()
        result.strOrNull("hint")?.let { hints.add(it) }
        if (auto && !uiOnly) {
            waits.record(data.boolOrNull("stable"), data.intOrNull("waited_ms") ?: 0, fromSwipe = isSwipe)?.let { hints.add(it) }
        }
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
        if (visual && loopWarning?.kind == "miss" && mode == "auto" && !options.has("quality")) {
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

    private fun readObservation(uiOnly: Boolean, shot: JObj, probe: Boolean, crop: Boolean): JObj {
        var retries = 0
        while (true) {
            try {
                val start = System.nanoTime()
                try {
                    val raw = if (uiOnly) call("ui_tree", jObj("compact" to true))
                        else call("screenshot", shot, probe && retries == 0)
                    val data = raw.objOrNull("structuredContent")!!
                    data["waited_ms"]?.let { diagnostics.put("probe_ms", it) }
                    data["capture_ms"]?.let { diagnostics.put("capture_ms", it) }
                    return raw
                } finally {
                    time("observation_ms", start)
                }
            } catch (e: Failure) {
                val transientNotReady = e.code == "not_ready" && e.message in setOf(
                    "not_ready (window_changed)", "not_ready (no_active_root)",
                    "not_ready (no_root_package)", "not_ready (node_recycled)",
                    "not_ready (screenshot_interval)"
                )
                val transient = transientNotReady || e.code in setOf(
                    "display_changed", "foreground_changed_during_inspection", "no_focused_app_window"
                )
                if (crop || !transient || retries >= 2) throw e
                diagnostics.put("observation_retries", ++retries)
                val start = System.nanoTime()
                try { pause(200 * retries) } finally { time("auto_wait_ms", start) }
            }
        }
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
        val content = jArrFromList(raw?.arrOrNull("content")?.items.orEmpty().filter { (it as? JObj)?.get("type") == "image" })
        content.add(jObj("type" to "text", "text" to data.toString()))
        return jObj("isError" to error, "structuredContent" to data, "content" to content)
    }
}
