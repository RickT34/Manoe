package io.manoe.agent

import io.manoe.agent.core.device.vision.Box
import io.manoe.agent.core.device.vision.PixelImage
import io.manoe.agent.core.device.vision.UiEngine
import io.manoe.agent.core.device.vision.Vision
import io.manoe.agent.core.json.jObj

internal fun checkVisualCandidates() {
    val screen = Box(0, 0, 216, 480)
    val menu = PixelImage(screen.width, screen.height, IntArray(screen.area.toInt()) { 0xffff908a.toInt() })
    val buttons = listOf(Box(72, 214, 144, 233), Box(64, 234, 152, 253), Box(68, 254, 148, 273))
    for (button in buttons) {
        menu.fillRect(button, 0xff0088ff.toInt())
        for (x in 85..131 step 5) menu.fillRect(Box(x, button.top + 5, x + 1, button.bottom - 5), -1)
    }
    // The original edge detector spans all three targets after dilation.
    check(Vision.contours(menu).any { it.top <= buttons.first().top && it.bottom >= buttons.last().bottom })
    val picks = Vision.propose(menu, screen, emptyList())
    check(picks.map { it.nativeBox } == buttons)
    check(picks.map { it.id }.distinct().size == buttons.size)
    val tree = UiEngine.ControlSignature(buttons[1], emptyList(), jObj("target_id" to "T08"))
    val mixed = Vision.propose(menu, screen, listOf(tree))
    check(mixed.map { it.nativeBox } == buttons)
    check(mixed[1].id == "T08" && mixed[1].kind == "T")

    val enlarged = menu.resizeBilinear(648, 1440)
    val mapped = Vision.propose(enlarged, Box(0, 0, 648, 1440), emptyList())
    check(mapped.map { it.nativeBox } == buttons.map { Box(it.left * 3, it.top * 3, it.right * 3, it.bottom * 3) })

    val dialog = PixelImage(screen.width, screen.height, IntArray(screen.area.toInt()) { 0xff000000.toInt() })
    val actions = listOf(Box(30, 250, 76, 270), Box(140, 250, 186, 270))
    dialog.fillRect(actions[0], -1)
    dialog.fillRect(actions[1], 0xff00aaff.toInt())
    for (x in 25..185 step 24) dialog.fillRect(Box(x, 206, x + 14, 213), -1)
    check(Vision.propose(dialog, screen, emptyList()).map { it.nativeBox } == actions)

    val texture = PixelImage(screen.width, screen.height, IntArray(screen.area.toInt()) { i ->
        if ((i + i / screen.width) % 2 == 0) -1 else 0xff000000.toInt()
    })
    check(Vision.propose(texture, screen, emptyList()).isEmpty())
}
