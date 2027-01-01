package io.manoe.agent

import io.manoe.agent.core.device.vision.Box
import io.manoe.agent.core.device.vision.PixelImage
import io.manoe.agent.core.device.vision.TargetStability
import kotlin.random.Random

internal fun checkTargetStability() {
    fun animated(seed: Int): PixelImage {
        val random = Random(seed)
        return PixelImage(360, 720, IntArray(360 * 720) { random.nextInt() })
    }
    val button = Box(220, 380, 300, 420)
    fun dialog(seed: Int, control: Box, color: Int) = animated(seed).apply {
        fillRect(Box(30, control.top - 130, 330, control.bottom + 20), 0xff101010.toInt())
        fillRect(control, color)
        fillRect(Box(control.centerX - 5, control.centerY - 6, control.centerX + 5, control.centerY + 6), seed)
    }
    val original = dialog(1, button, 0xff0099ff.toInt())
    val flashing = dialog(-1, button, 0xffffaa00.toInt())
    val shifted = dialog(2, Box(208, 430, 280, 466), -1)
    val jitter = dialog(3, Box(222, 383, 302, 423), -1)
    check(TargetStability.settled(original, flashing))
    check(TargetStability.settled(original, jitter))
    check(!TargetStability.settled(original, shifted))
    check(!TargetStability.settled(shifted, original))
    val empty = animated(42)
    check(!TargetStability.settled(empty, original))
    check(!TargetStability.settled(original, empty))
    val sideways = dialog(4, Box(110, 380, 190, 420), -1)
    check(!TargetStability.settled(original, sideways))
    for (bounds in listOf(null, button, Box(217, 377, 303, 423))) {
        fun moved(frame: PixelImage) = TargetStability.moved(original, frame, 260, 400, bounds)
        check(!moved(flashing) && !moved(jitter))
        check(moved(shifted))
        check(moved(sideways))
        check(moved(original.copy().apply { fillRect(button, 0xff101010.toInt()) }))
    }
    check(!TargetStability.moved(original, shifted, 100, 100))
    check(!TargetStability.moved(original, shifted, 0, 719))
    val tiny = PixelImage(1, 1, intArrayOf(0))
    check(TargetStability.settled(tiny, tiny.copy()))
    check(!TargetStability.settled(original, tiny))
    check(!TargetStability.moved(tiny, tiny.copy(), 0, 0, Box(0, 0, 1, 1)))

    fun list(offset: Int) = PixelImage(360, 720, IntArray(360 * 720)).apply {
        for (row in 0..6) {
            val y = offset + row * 100
            fillRect(Box(20, y, 340, y + 64), -1)
        }
    }
    check(!TargetStability.settled(list(0), list(30)))
}
