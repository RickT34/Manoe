package io.manoe.agent.access

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.SystemClock
import android.view.Display
import io.manoe.agent.Agent
import io.manoe.agent.Bridge
import io.manoe.agent.core.device.DeviceBackend
import io.manoe.agent.core.device.DeviceMeta
import io.manoe.agent.core.device.DeviceProfile
import io.manoe.agent.core.device.TouchStroke
import io.manoe.agent.core.device.policy.Rejected
import io.manoe.agent.core.device.policy.TargetScreen

internal class AndroidDevice {
    val profile = DeviceProfile(Build.MODEL, Build.VERSION.SDK_INT, Build.MANUFACTURER, Build.BRAND)

    @Suppress("DEPRECATION")
    fun geometry(context: Context, pkg: String): TargetScreen {
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            ?: throw Rejected("not_ready", "no_default_display")
        val size = Point().also(display::getRealSize)
        return TargetScreen(pkg, size.x, size.y, display.rotation)
    }
}

internal class AndroidDeviceBackend(private val agent: Agent) : DeviceBackend {
    override fun isAccessibilityReady() = agent.bridge != null
    override fun dashboardFocused() = agent.dashboardFocused
    override fun isForeground(pkg: String, deadlineMs: Long) = withBridge(deadlineMs) { _, live ->
        live()
        matchesForegroundApp(pkg)
    }

    override fun deviceMetadata(): DeviceMeta {
        val device = agent.device
        val screen = device.geometry(agent, agent.packageName)
        return device.profile.metadata(screen, agent.policy)
    }

    private inline fun <T> withBridge(
        deadlineMs: Long,
        block: Bridge.(Long, () -> Unit) -> T
    ): T {
        val service = agent.bridge ?: throw Rejected("not_ready", "accessibility_not_ready")
        val deadline = SystemClock.elapsedRealtime() + maxOf(1000L, deadlineMs - System.currentTimeMillis())
        return service.block(deadline) {
            checkLive(service, deadline)
        }
    }

    private fun checkLive(service: Bridge, deadline: Long) {
        if (agent.reviewPending) throw Rejected("window_review_pending")
        if (agent.bridge !== service) throw Rejected("not_ready", "accessibility_lost")
        if (!agent.config.keepOnLock && !agent.unlocked()) throw Rejected("screen_locked")
        if (SystemClock.elapsedRealtime() >= deadline) throw Rejected("timeout")
    }

    override fun info(deadlineMs: Long) = withBridge(deadlineMs) { d, live ->
        diagnostics(d, live, targetOnly = false)
    }

    override fun actionTarget(deadlineMs: Long) = withBridge(deadlineMs) { d, live ->
        diagnostics(d, live, targetOnly = true)
    }

    override fun tree(deadlineMs: Long) = withBridge(deadlineMs) { d, live -> readTree(d, live) }

    override fun capturePixelImage(deadlineMs: Long) = withBridge(deadlineMs) { d, live ->
        val frame = captureFrame(d, false, live)
        frame.image to frame.info
    }

    override fun captureFrameWithTree(deadlineMs: Long) = withBridge(deadlineMs) { d, live ->
        captureFrame(d, true, live)
    }

    override fun apps(deadlineMs: Long) = withBridge(deadlineMs) { _, live -> listApps(live) }

    override fun tap(x: Int, y: Int, durationMs: Int, expected: TargetScreen, deadlineMs: Long) =
        withBridge(deadlineMs) { d, live ->
            performTouch(listOf(TouchStroke(x, y, x, y, durationMs)), expected, d, live, tap = true)
        }

    override fun swipe(stroke: TouchStroke, expected: TargetScreen, deadlineMs: Long) =
        withBridge(deadlineMs) { d, live -> performTouch(listOf(stroke), expected, d, live, tap = false) }

    override fun gesture(paths: List<TouchStroke>, expected: TargetScreen, deadlineMs: Long) =
        withBridge(deadlineMs) { d, live -> performTouch(paths, expected, d, live, tap = false) }

    override fun input(text: String, expected: TargetScreen, deadlineMs: Long) =
        withBridge(deadlineMs) { d, live -> enterText(text, expected, d, live) }

    override fun key(keyName: String, deadlineMs: Long) =
        withBridge(deadlineMs) { d, live -> performKey(keyName, d, live) }

    override fun openApp(pkg: String, deadlineMs: Long) =
        withBridge(deadlineMs) { _, live -> launchApp(pkg, live) }
}
