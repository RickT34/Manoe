package io.manoe.agent.core.tools.act

import io.manoe.agent.core.device.vision.SelectorSpec
import io.manoe.agent.core.json.JArr
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.jArrFromList
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.tools.MAX_WAIT_MS

internal data class Step(val op: String, val value: Any) {
    fun observationDelayMs(): Int = when (op) {
        "type" -> 100
        "hold" -> 150
        "tap", "double", "drag" -> 200
        "parallel" -> 250
        "swipe" -> 300
        "key" -> if (value == "back") 250 else 300
        else -> 0 // find is read-only and wait has already run.
    }
}
internal class StepParser(private val vision: Boolean) {
    val target = Regex("[TV][0-9]{2,}")

    private fun parallelFingers(raw: Any): JArr {
        require(raw is JArr && raw.size in 2..5) { "parallel requires 2..5 fingers" }
        return jArrFromList(raw.items.map { finger ->
            require(finger is JObj && finger.size() == 1 && (finger.has("tap") || finger.has("swipe"))) {
                "Each parallel finger must have exactly one tap or swipe"
            }
            val key = finger.keys().single()
            coords(finger[key], if (key == "tap") 2 else 4)
        })
    }

    private fun coords(value: Any?, count: Int): JArr {
        require(value is JArr && value.size == count && value.items.all {
            (it is Long || it is Int) && (it as Number).toLong() in 0..65535L
        }) { "Expected $count integer screenshot coordinates in 0..65535" }
        return value
    }

    fun selector(value: Any?): JObj {
        val obj = when (value) {
            is String -> jObj("label_contains" to value)
            is JObj -> value
            else -> errorArgs("Expected label or selector")
        }
        SelectorSpec.fromJson(obj)
        return obj
    }

    fun validate(args: JObj, options: JObj, hasSnapshot: Boolean): List<Step> {
        require(args.keys().all { it == "steps" || it == "observe" }) { "Use only steps and observe" }
        val raw = args.arrOrNull("steps") ?: errorArgs("steps required, use [] to observe")
        require(raw.size <= 20) { "At most 20 steps" }
        val mode = options.strOrNull("mode") ?: "auto"
        require(mode in setOf("auto","ui","none","screen") && (vision || mode != "screen")) { "Invalid observation mode" }
        val image = vision && mode in setOf("auto","screen")
        require(options.keys().all { it == "mode" || image && it in setOf("region","annotate","ruler") }) {
            "Invalid observe options for this mode"
        }
        options.boolOrNull("annotate")
        options.boolOrNull("ruler")
        if (options.has("region")) {
            require(raw.size == 0 && hasSnapshot) { "Crop with steps=[] after a screenshot" }
            val region = options["region"]
            if (region !is String) coords(region, 4)
        }
        return raw.items.map { item ->
            require(item is JObj && item.size() == 1) { "Each step must have exactly one operation" }
            val op = item.keys().single()
            val argument = item[op] ?: errorArgs("Missing $op argument")
            val value = if (op == "parallel") parallelFingers(argument) else argument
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
                    require((value is Int || value is Long) && (value as Number).toLong() in 0L..MAX_WAIT_MS.toLong()) {
                        "wait must be an integer from 0 to $MAX_WAIT_MS milliseconds"
                    }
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

}
