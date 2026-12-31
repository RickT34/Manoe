package io.manoe.agent.core.presentation

import io.manoe.agent.core.device.policy.Frame

internal enum class HudMode { HIDDEN, RUNNING, HANDOVER }

internal fun hudMode(enabled: Boolean, waitingUser: Boolean) = when {
    waitingUser -> HudMode.HANDOVER
    enabled -> HudMode.RUNNING
    else -> HudMode.HIDDEN
}

/**
 * Pick a clamped screen coordinate for the floating HUD card that does not intersect [avoid],
 * preferring top/bottom edges and minimal movement. Returns null when no safe slot exists
 * (caller should temporarily hide the card for the gesture).
 */
internal fun findHudDodgePosition(
    currentX: Int,
    currentY: Int,
    cardW: Int,
    cardH: Int,
    minX: Int,
    maxX: Int,
    minY: Int,
    maxY: Int,
    avoid: Frame
): Pair<Int, Int>? {
    if (cardW <= 0 || cardH <= 0 || minX > maxX || minY > maxY) return null
    val curX = currentX.coerceIn(minX, maxX)
    val curY = currentY.coerceIn(minY, maxY)
    val centerX = (minX + maxX) / 2
    val midY = (minY + maxY) / 2
    val aboveY = (avoid.top - cardH).coerceIn(minY, maxY)
    val belowY = avoid.bottom.coerceIn(minY, maxY)
    val leftX = (avoid.left - cardW).coerceIn(minX, maxX)
    val rightX = avoid.right.coerceIn(minX, maxX)
    val candidates = linkedSetOf(
        curX to minY,
        curX to maxY,
        centerX to minY,
        centerX to maxY,
        minX to curY,
        maxX to curY,
        minX to minY,
        maxX to minY,
        minX to maxY,
        maxX to maxY,
        leftX to curY,
        rightX to curY,
        curX to aboveY,
        curX to belowY,
        centerX to midY,
        minX to midY,
        maxX to midY
    )
    var best: Pair<Int, Int>? = null
    var bestScore = Long.MAX_VALUE
    for ((x, y) in candidates) {
        val box = Frame(x, y, x + cardW, y + cardH)
        if (box.intersect(avoid) != null) continue
        // Always prefer top/bottom edge slots over mid-screen parking when an edge slot is free.
        val edgePenalty = if (y == minY || y == maxY) 0L else 100_000_000L
        val dx = (x - curX).toLong()
        val dy = (y - curY).toLong()
        val score = edgePenalty + dx * dx + dy * dy
        if (score < bestScore) {
            bestScore = score
            best = x to y
        }
    }
    return best
}
