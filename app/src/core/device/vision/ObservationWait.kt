package io.manoe.agent.core.device.vision

/** Per observation. Keep only the last sample, and never publish an intermediate snapshot. */
internal class ObservationWait(private val clockMs: () -> Long) {
    companion object {
        const val INTERVAL_MS = 80L
        private const val BUDGET_MS = 800L
        private const val MAX_SAMPLES = 5
    }

    private val started = clockMs()
    private var priorDisplay: DisplayState? = null
    private var priorControls = emptyList<Box>()
    private var priorImage: PixelImage? = null
    var samples = 0
        private set
    var settled = false
        private set

    fun accept(
        display: DisplayState,
        controls: List<UiEngine.ControlSignature>,
        image: PixelImage?,
        visualSurface: Boolean = false
    ): Boolean {
        val boxes = controls.map { it.box }.sortedWith(compareBy({ it.top }, { it.left }, { it.bottom }, { it.right }))
        val before = priorImage
        samples++
        // Geometry remains meaningful even when counters, video and loading indicators keep changing.
        settled = display == priorDisplay && sameLayout(boxes) &&
            (image == null || (before != null && image.width == before.width && image.height == before.height &&
                ((!visualSurface && boxes.isNotEmpty()) || TargetStability.settled(before, image))))
        priorDisplay = display
        priorControls = boxes
        priorImage = image
        return settled || samples >= MAX_SAMPLES || clockMs() - started + INTERVAL_MS >= BUDGET_MS
    }

    private fun sameLayout(boxes: List<Box>): Boolean =
        boxes.size == priorControls.size && boxes.indices.all { i ->
            val a = boxes[i]
            val b = priorControls[i]
            a.left - b.left in -2..2 && a.top - b.top in -2..2 &&
                a.right - b.right in -2..2 && a.bottom - b.bottom in -2..2
        }
}
