package io.manoe.agent.core.tools.act

import io.manoe.agent.core.json.JObj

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
