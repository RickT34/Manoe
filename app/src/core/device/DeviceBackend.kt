package io.manoe.agent.core.device

import io.manoe.agent.core.device.policy.Rejected
import io.manoe.agent.core.device.policy.SecurityPolicy
import io.manoe.agent.core.device.policy.TargetScreen
import io.manoe.agent.core.device.vision.Box
import io.manoe.agent.core.device.vision.ParsedHierarchy
import io.manoe.agent.core.device.vision.PixelImage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
    val holdMs: Int = 0, val drag: Boolean = false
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

internal data class CapturedFrame(
    val image: PixelImage,
    val info: DeviceInfoSnapshot,
    val tree: ParsedHierarchy? = null,
    val masked: Boolean = false,
    val masks: Set<Box> = emptySet()
)

// Listeners belong to one capture. Only the worker waits, cleanup runs on the UI thread.
internal class HudCaptureWait {
    private val ready = CountDownLatch(1)
    private val cleanup = mutableListOf<() -> Unit>()

    fun onFinish(remove: () -> Unit) { cleanup.add(remove) }
    fun await(timeoutMs: Long) = ready.await(timeoutMs, TimeUnit.MILLISECONDS)
    fun finish() {
        cleanup.forEach { it() }
        cleanup.clear()
        ready.countDown()
    }
}

// Always restore the HUD, including after a failed hide or capture.
internal class CaptureSequence(private val hide: () -> Unit, private val restore: () -> Unit) {
    private var active = false

    @Synchronized
    fun <T> run(block: () -> T): T {
        if (active) return block()
        try {
            hide()
            active = true
            return block()
        } finally {
            active = false
            restore()
        }
    }
}

internal interface DeviceBackend {
    fun isAccessibilityReady(): Boolean
    fun deviceMetadata(): DeviceMeta
    fun info(deadlineMs: Long): DeviceInfoSnapshot
    // Internal geometry for planning only. The backend must check safety again at dispatch.
    fun actionTarget(deadlineMs: Long): DeviceInfoSnapshot = info(deadlineMs)
    fun dashboardFocused(): Boolean = false
    fun isForeground(pkg: String, deadlineMs: Long): Boolean = info(deadlineMs).effectivePkg == pkg
    fun tree(deadlineMs: Long): Pair<ParsedHierarchy, DeviceInfoSnapshot>
    fun capturePixelImage(deadlineMs: Long): Pair<PixelImage, DeviceInfoSnapshot>
    fun captureFrameWithTree(deadlineMs: Long): CapturedFrame {
        val (image, info) = capturePixelImage(deadlineMs)
        return CapturedFrame(image, info)
    }
    fun apps(deadlineMs: Long): List<Pair<String, String>>
    fun tap(x: Int, y: Int, durationMs: Int, expected: TargetScreen, deadlineMs: Long)
    fun swipe(stroke: TouchStroke, expected: TargetScreen, deadlineMs: Long)
    fun gesture(paths: List<TouchStroke>, expected: TargetScreen, deadlineMs: Long) {
        throw Rejected("unsupported_agent_capability")
    }
    fun input(text: String, expected: TargetScreen, deadlineMs: Long)
    fun key(keyName: String, deadlineMs: Long)
    fun openApp(pkg: String, deadlineMs: Long)
}
