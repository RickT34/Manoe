package io.manoe.agent

/** Per task, and reset on a foreground app change. Null delay means probe for stability. */
internal class ObservationWait {
    private var pkg: String? = null
    private var misses = 0
    private var shortWaits = 0

    fun foreground(app: String?) {
        if (!app.isNullOrBlank() && app != pkg) {
            pkg = app
            misses = 0
            shortWaits = 0
        }
    }

    fun delay(): Int? = if (misses >= 3 && shortWaits < 9) 300 else null

    fun record(stable: Boolean?, automatic: Boolean): String? {
        if (stable == null) {
            if (automatic && misses >= 3) shortWaits++
            return null
        }
        shortWaits = 0
        misses = if (stable) 0 else misses + 1
        return if (misses == 2) "Screen is still animating. Set observe.wait=300 for faster turns, and check the current state before retrying." else null
    }
}

internal class HarnessAct(
    private val vision: Boolean,
    private val cancelled: () -> Boolean,
    private val sleep: (Long) -> Unit,
    private val invoke: (name: String, args: JObj, settle: Boolean) -> JObj
) {
    private val waits = ObservationWait()
    private var snapshot: String? = null
    fun invalidate() { snapshot = null }

    fun tools(): JArr {
        val out = jArr(schema())
        out.add(jObj("type" to "function", "function" to jObj(
            "name" to "ask_user",
            "description" to "Pause automation and ask the user to perform a manual step or confirm a choice. Refresh with act steps=[] once they reply.",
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
        val delay = jObj("description" to "Milliseconds (0..5000) or 'stable'; omit for adaptive waiting.")
        val steps = jObj(
            "open" to jObj("type" to "string", "description" to "App display name or package name"),
            "tap" to jObj("description" to "Unique label, T/V ID, or [x,y] from the latest screenshot"),
            "hold" to jObj("description" to "Long-press target: unique label, T/V ID, or [x,y]"),
            "type" to jObj("type" to "string", "description" to "Text to enter into the focused field"),
            "swipe" to jObj("description" to "Direction (up/down/left/right) or [x1,y1,x2,y2]"),
            "key" to jObj("enum" to jArr("home","back","recent","notifications","quick_settings")),
            "wait" to delay,
            "find" to jObj("type" to "string", "description" to "Find visible controls containing this text")
        )
        val modes = jArr("auto","screen","ui","none")
        val options = jObj(
            "mode" to jObj("enum" to modes, "description" to "auto (default), screen, ui (controls only), or none"),
            "wait" to delay
        )
        options.put("quality", jObj("enum" to jArrFromList(Vision.PROFILES.keys.toList())))
        options.put("annotate", jObj("type" to "boolean", "description" to "Draw T/V bounding boxes on the screenshot"))
        options.put("region", jObj("description" to "Crop the last screenshot with [left,top,right,bottom], a T/V ID, or R01..R09 (use with steps=[])."))
        val params = jObj("type" to "object", "required" to jArr("steps"), "additionalProperties" to false,
            "properties" to jObj(
                "steps" to jObj("type" to "array", "maxItems" to 20, "items" to jObj("type" to "object",
                    "minProperties" to 1, "maxProperties" to 1, "additionalProperties" to false, "properties" to steps)),
                "observe" to jObj("type" to "object", "properties" to options, "additionalProperties" to false)))
        return jObj("type" to "function", "function" to jObj("name" to "act",
            "description" to "Run ordered single-key steps and automatically observe the resulting screen. Pass steps=[] to observe only. Stops on the first error and reports completed count.",
            "parameters" to params))
    }

    private data class Step(val op: String, val value: Any)
    private val target = Regex("[TV][0-9]{2,}")

    private fun coords(value: Any?, count: Int): JArr {
        require(value is JArr && value.size == count && value.items.all {
            (it is Long || it is Int) && (it as Number).toLong() in 0..65535L
        }) { "Expected $count integer screenshot coordinates" }
        return value
    }

    private fun validateWait(value: Any?) {
        require(value == "stable" || ((value is Int || value is Long) && (value as Number).toLong() in 0..5000L)) {
            "wait must be 'stable' or 0..5000 milliseconds"
        }
    }

    private fun validate(args: JObj, options: JObj): List<Step> {
        require(args.keys().all { it == "steps" || it == "observe" }) { "Use only steps and observe" }
        val raw = args.arrOrNull("steps") ?: errorArgs("steps required, use [] to observe")
        require(raw.size <= 20) { "At most 20 steps" }
        val mode = options.strOrNull("mode") ?: "auto"
        require(mode in setOf("auto","ui","none","screen") && (vision || mode != "screen")) { "Invalid observation mode" }
        val image = vision && mode in setOf("auto","screen")
        require(options.keys().all { it in setOf("mode","wait") || image && it in setOf("quality","region","annotate") }) {
            "Invalid observe options for this mode"
        }
        options.strOrNull("quality")?.let { require(it in Vision.PROFILES) { "Invalid quality" } }
        options.boolOrNull("annotate")
        if (options.has("wait")) {
            require(mode != "none" && !options.has("region")) { "Use a wait step before mode=none. Crops reuse the previous image." }
            validateWait(options["wait"])
        }
        if (options.has("region")) {
            require(raw.size == 0 && snapshot != null) { "Crop with steps=[] after a screenshot" }
            val region = options["region"]
            if (region !is String) coords(region, 4)
        }
        var mutated = false
        var budget = 0
        return raw.items.map { item ->
            require(item is JObj && item.size() == 1) { "Each step must have exactly one operation" }
            val op = item.keys().single()
            val value = item[op] ?: errorArgs("Missing $op argument")
            val byImage = when (op) {
                "tap","hold" -> if (value is String) {
                    require(value.isNotBlank()) { "Missing label" }
                    target.matches(value)
                } else { coords(value, 2); true }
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
                    budget += (value as? Number)?.toInt() ?: 1200
                    require(budget <= 15000) { "Too much waiting in one act" }
                    false
                }
                "open","find","type" -> {
                    require(value is String && value.isNotBlank()) { "$op needs text" }
                    false
                }
                else -> errorArgs("Unknown step $op")
            }
            require(!byImage || (vision && !mutated && snapshot != null)) {
                "Use only the latest screenshot's IDs/pixels before any action. Use a label or observe again."
            }
            if (op != "wait" && op != "find") mutated = true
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
                error.startsWith("matched=0 ") -> throw Failure("not_found", "No matching label. Inspect the latest observation.")
                error.startsWith("matched=") -> "Ambiguous label. Choose a unique label or an ID from the latest screenshot."
                else -> error
            })
        }
        return result
    }

    private fun step(step: Step, result: JObj) {
        val (op, value) = step
        val id = snapshot
        if (op != "wait" && op != "find") invalidate()
        when (op) {
            "open" -> {
                val key = if ((value as String).matches(Regex("[a-zA-Z_][\\w]*(\\.[\\w]+)+"))) "package" else "name"
                val app = call("app", jObj("action" to "open", key to value)).objOrNull("structuredContent")!!
                val pkg = app.str("package")
                result.put("opened", pkg)
                waits.foreground(pkg)
            }
            "tap", "hold" -> {
                val args = when {
                    value is JArr -> jObj("snapshot_id" to id, "x" to value[0], "y" to value[1])
                    target.matches(value as String) -> jObj("snapshot_id" to id, "target_id" to value)
                    else -> jObj("selector" to jObj("label" to value))
                }
                if (op == "hold") args.put("gesture", "long")
                try {
                    call("click", args)
                } catch (e: Failure) {
                    // Only retry a failed lookup. Never retry a dispatched gesture.
                    if (!args.has("selector") || e.code != "not_found") throw e
                    // Some conversation rows use "name, unread count, preview" as their description.
                    val found = call("find", jObj("selector" to jObj("description_contains" to value)))
                        .objOrNull("structuredContent")!!.arrOrNull("result")!!
                    val desc = (found.items.singleOrNull() as? JObj)?.strOrNull("description") ?: throw e
                    if (!desc.startsWith("$value,") && !desc.startsWith("$value，")) throw e
                    args.put("selector", jObj("description" to desc))
                    call("click", args)
                }
            }
            "swipe" -> call("swipe", if (value is JArr) jObj("snapshot_id" to id,
                "x1" to value[0], "y1" to value[1], "x2" to value[2], "y2" to value[3])
                else jObj("direction" to value))
            "type" -> call("input_text", jObj("text" to value))
            "key" -> call("key", jObj("key" to value))
            "wait" -> if (value is Number) pause(value.toInt()) else {
                try {
                    call("wait_for", jObj("condition" to "stable", "timeout" to 1.2))
                    result.put("stable", true)
                } catch (e: Failure) {
                    if (e.code != "wait_timeout") throw e
                    result.put("stable", false)
                }
            }
            "find" -> {
                val found = call("find", jObj("selector" to jObj("label_contains" to value)))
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

    fun execute(args: JObj): JObj {
        val result = jObj("completed" to 0)
        val options: JObj
        val steps: List<Step>
        try {
            options = args.objOrNull("observe") ?: JObj()
            steps = validate(args, options)
        } catch (e: IllegalArgumentException) {
            return response(result.put("error", e.message ?: "Invalid act"), null)
        }
        var completed = 0
        for ((index, operation) in steps.withIndex()) {
            try {
                active()
                if (index > 0 && steps[index - 1].op == "open") {
                    call("wait_for", jObj("condition" to "foreground", "package" to result.str("opened"), "timeout" to 2))
                    if (operation.op in setOf("tap", "hold", "find")) {
                        call("wait_for", jObj("condition" to "visible",
                            "selector" to jObj("label_contains" to operation.value), "timeout" to 2))
                    }
                }
                step(operation, result)
                result.put("completed", ++completed)
            } catch (e: Failure) {
                result.put("failed_step", completed + 1).put("error", e.message).put("code", e.code)
                if (e.code !in setOf("ambiguous_or_missing_target", "not_found", "target_disabled",
                        "wait_timeout", "unknown_or_expired_snapshot", "pixel_outside_image", "unknown_target")) {
                    return response(result, null)
                }
                break
            }
        }
        return try {
            observe(options, result, steps.lastOrNull()?.op == "wait" && !result.has("error"))
        } catch (e: Failure) {
            response(result.put("observation_error", e.message).put("retry", false), null)
        }
    }

    private fun observe(options: JObj, result: JObj, alreadyWaited: Boolean): JObj {
        val mode = options.strOrNull("mode") ?: "auto"
        if (mode == "none") return response(result, null)
        val uiOnly = !vision || mode == "ui"
        val crop = options.has("region")
        val auto = !options.has("wait") && !alreadyWaited && !crop
        val delay = when {
            options.has("wait") -> (options["wait"] as? Number)?.toInt()
            alreadyWaited || crop -> 0
            uiOnly -> 200
            else -> waits.delay()
        }
        if (delay != null) pause(delay)
        val raw = if (uiOnly) {
            if (delay == null) step(Step("wait","stable"), result)
            call("ui_tree", jObj("compact" to true))
        } else {
            val shot = options.copy()
            shot.remove("mode")
            shot.remove("wait")
            if (crop) shot.put("snapshot_id", snapshot)
            if (shot["annotate"] == false) shot.remove("annotate")
            call("screenshot", shot, delay == null && !crop)
        }
        val data = raw.objOrNull("structuredContent")!!
        val ui = if (uiOnly) data else data.objOrNull("ui")
        snapshot = data.strOrNull("snapshot_id")
        waits.foreground(ui?.strOrNull("package"))
        if (ui != null) result.put("ui", imageUi(ui, data))
        for (key in listOf("size","stable","waited_ms","labels","screen_changed","touch_area_changed",
                "regional_change","changed_regions","no_visual_change")) {
            if (data.has(key)) result.put(key, data[key])
        }
        if (!crop) waits.record(result.boolOrNull("stable"), auto && !uiOnly)?.let { result.put("hint", it) }
        return response(result, raw)
    }

    private fun imageUi(ui: JObj, data: JObj): JObj {
        val size = data.arrOrNull("size")
        val source = data.arrOrNull("source")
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
