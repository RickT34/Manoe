package io.manoe.agent

import kotlin.math.max
import kotlin.math.roundToInt

internal data class DeviceMeta(
    val model: String,
    val sdk: Int,
    val width: Int,
    val height: Int,
    val policy: SecurityPolicy,
    val capabilities: List<String>,
    val launchHint: String = DEFAULT_LAUNCH_HINT
)

internal data class DeviceInfoSnapshot(
    val model: String,
    val sdk: Int,
    val width: Int,
    val height: Int,
    val rotation: Int,
    val screenOn: Boolean,
    val pkg: String,
    val activity: String,
    val policy: String,
    val canOpen: Boolean = false,
    val protectedReason: String? = null,
    val protectedDetail: String? = null,
    val keyboard: Boolean? = null,
    val imeBounds: Box? = null
) {
    val foregroundProtected: Boolean get() = pkg.isEmpty()
    val effectivePkg: String get() = if (screenOn) pkg else ""
    val effectiveActivity: String get() = if (screenOn && pkg.isNotEmpty()) activity else ""

    fun toTargetScreen(): TargetScreen = TargetScreen(effectivePkg, width, height, rotation)
}

internal data class TouchStroke(
    val x: Int, val y: Int, val endX: Int, val endY: Int, val duration: Int, val start: Int = 0,
    val holdMs: Int = 0
) {
    // A stationary pointer may produce no MOVE events. Reserve the final pixel
    // for a slow continuation so velocity trackers actually see the stop.
    fun slowTail(): TouchStroke? {
        if (holdMs == 0) return null
        val dx = endX - x
        val dy = endY - y
        val span = max(kotlin.math.abs(dx), kotlin.math.abs(dy))
        if (span < 2) return null
        return TouchStroke(endX - (dx.toDouble() / span).roundToInt(),
            endY - (dy.toDouble() / span).roundToInt(), endX, endY, holdMs)
    }
}

internal data class CapturedFrame(val image: PixelImage, val info: DeviceInfoSnapshot, val xml: String? = null)

internal interface DeviceBackend {
    val maxGestureStrokes: Int get() = 1
    fun isAccessibilityReady(): Boolean
    fun deviceMetadata(): DeviceMeta
    fun info(deadlineMs: Long): DeviceInfoSnapshot
    // Internal geometry for planning only. The backend must check safety again at dispatch.
    fun actionTarget(deadlineMs: Long): DeviceInfoSnapshot = info(deadlineMs)
    fun dashboardFocused(): Boolean = false
    fun tree(deadlineMs: Long): Pair<String, DeviceInfoSnapshot>
    fun capturePixelImage(deadlineMs: Long): Pair<PixelImage, DeviceInfoSnapshot>
    fun captureFrameWithTree(deadlineMs: Long): CapturedFrame {
        val (image, info) = capturePixelImage(deadlineMs)
        return CapturedFrame(image, info)
    }
    fun apps(deadlineMs: Long): List<Pair<String, String>>
    fun tap(x: Int, y: Int, durationMs: Int, expected: TargetScreen, deadlineMs: Long)
    fun swipe(stroke: TouchStroke, expected: TargetScreen, deadlineMs: Long) =
        gesture(listOf(stroke), expected, deadlineMs) {}
    fun gesture(strokes: List<TouchStroke>, expected: TargetScreen, deadlineMs: Long, checkActive: () -> Unit) {
        throw McpToolError("unsupported_agent_capability")
    }
    fun input(text: String, clear: Boolean, expected: TargetScreen, deadlineMs: Long)
    fun inputWithAction(text: String, clear: Boolean, editorAction: String, expected: TargetScreen, deadlineMs: Long): Boolean {
        input(text, clear, expected, deadlineMs)
        return editorAction != "none"
    }
    fun key(keyName: String, deadlineMs: Long)
    fun openApp(pkg: String, deadlineMs: Long)
}

