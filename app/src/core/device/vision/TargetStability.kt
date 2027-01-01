package io.manoe.agent.core.device.vision

import kotlin.math.abs

/** Compare control geometry on unannotated native frames. */
internal object TargetStability {
    /** Look for layout motion even on surfaces with no accessibility nodes. */
    fun settled(before: PixelImage, after: PixelImage): Boolean {
        if (before.width != after.width || before.height != after.height) return false
        if (before === after) return true
        val unit = (maxOf(before.width, before.height) + 1279) / 1280
        return !axisMoved(before, after, unit, false) && !axisMoved(before, after, unit, true)
    }

    private fun axisMoved(before: PixelImage, after: PixelImage, unit: Int, vertical: Boolean): Boolean {
        val limit = if (vertical) before.width else before.height
        val length = if (vertical) before.height else before.width
        val radius = (minOf(limit, length) / 40).coerceIn(6, 18 * unit)
        val lost = Boundaries()
        val gained = Boundaries()
        // Scan sparse strips for extended straight boundaries. Isolated changes
        // (a cursor, spinner, progress bar or changing text) carry little evidence.
        for (pos in unit until limit - unit step 2 * unit) {
            var run = 0
            for (center in radius until length - radius step radius) {
                val had = before.edge(vertical, pos, center, radius, unit, strict = true)
                val has = after.edge(vertical, pos, center, radius, unit, strict = true)
                val other = if (had) after else before
                if (had == has || other.nearEdge(vertical, pos, center, radius, unit)) {
                    run = 0
                    continue
                }
                run = if (had) minOf(0, run) - 1 else maxOf(0, run) + 1
                val edges = if (had) lost else gained
                if (edges.add(pos, abs(run), radius) || (lost.pair && gained.pair)) return true
            }
        }
        return false
    }

    // Two separated, parallel edges in both frames indicate translation.
    // A panel opening or closing leaves a pair of longer edges in just one.
    private class Boundaries {
        private var first = -1
        private var firstLong = -1
        var pair = false

        fun add(pos: Int, run: Int, radius: Int): Boolean {
            if (run == 2) {
                if (first < 0) first = pos
                pair = pos - first >= 2 * radius
            }
            if (run != 5) return false
            if (firstLong < 0) firstLong = pos
            return pos - firstLong >= 2 * radius
        }
    }

    fun moved(before: PixelImage, after: PixelImage, x: Int, y: Int, bounds: Box? = null): Boolean {
        if (before.width != after.width || before.height != after.height) return true
        if (x !in 0 until before.width || y !in 0 until before.height) return false
        val box = bounds?.intersect(Box(0, 0, before.width, before.height))
        if (box != null && (x !in box.left until box.right || y !in box.top until box.bottom)) return false

        // Work at roughly screenshot resolution even on high-density displays.
        val unit = ((maxOf(before.width, before.height) + 640) / 1280).coerceIn(1, 6)
        var found = 0
        var lost = 0
        fun side(vertical: Boolean, direction: Int, expected: Int?) {
            val origin = if (vertical) x else y
            val center = if (vertical) y else x
            val span = if (vertical) box?.height else box?.width
            val radius = if (span == null) 10 * unit else (span / 5).coerceIn(4, 24 * unit)
            // V contours include a few pixels of dilation. Without a contour, search
            // outwards from the tap for straight runs on all four sides.
            val start = if (expected == null) 5 else maxOf(2, abs(expected - origin) / unit - 5)
            val end = if (expected == null) 112 else abs(expected - origin) / unit + 5
            for (distance in start..end) {
                val pos = origin + direction * distance * unit
                if (!before.edge(vertical, pos, center, radius, unit, strict = true)) continue
                found++
                // Allow small shifts, fades and changes of edge polarity or colour.
                if (!after.nearEdge(vertical, pos, center, radius, unit)) lost++
                return
            }
        }
        side(true, -1, box?.left)
        side(true, 1, box?.right)
        side(false, -1, box?.top)
        side(false, 1, box?.bottom)
        // A single changing edge may be an animation or occlusion. Require a
        // stronger outline for bare coordinates, which may point into a game map.
        return lost >= 2 && found >= (if (box == null) 4 else 3)
    }

    private fun PixelImage.nearEdge(vertical: Boolean, pos: Int, center: Int, radius: Int, unit: Int): Boolean {
        for (offset in -5..5) {
            if (edge(vertical, pos + offset * unit, center, radius, unit, strict = false)) return true
        }
        return false
    }

    private fun PixelImage.edge(
        vertical: Boolean, pos: Int, center: Int, radius: Int, unit: Int, strict: Boolean
    ): Boolean {
        val limit = if (vertical) width else height
        val length = if (vertical) height else width
        if (pos < unit || pos >= limit - unit || center < radius || center >= length - radius) return false
        val delta = if (vertical) unit else width * unit
        val contrast = if (strict) 48 else 24
        val required = if (strict) 10 else 7
        var support = 0
        var prevA = 0
        var prevB = 0
        // Require contrast across the boundary and continuity along at least
        // one face. Random animated texture has contrast in both directions.
        for (i in -6..6) {
            val along = center + i * radius / 6
            val index = if (vertical) along * width + pos else pos * width + along
            val a = pixels[index - delta]
            val b = pixels[index + delta]
            if (i > -6 && difference(a, b) >= contrast &&
                (difference(a, prevA) < 32 || difference(b, prevB) < 32)
            ) {
                if (++support >= required) return true
            }
            if (support + 6 - i < required) return false
            prevA = a
            prevB = b
        }
        return false
    }

    private fun difference(a: Int, b: Int): Int = maxOf(
        abs((a shr 16 and 255) - (b shr 16 and 255)),
        abs((a shr 8 and 255) - (b shr 8 and 255)),
        abs((a and 255) - (b and 255))
    )
}
