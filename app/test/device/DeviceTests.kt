package io.manoe.agent

import io.manoe.agent.core.device.CaptureMode
import io.manoe.agent.core.device.DEFAULT_LAUNCH_HINT
import io.manoe.agent.core.device.DeviceProfile
import io.manoe.agent.core.device.policy.Rejected
import io.manoe.agent.core.device.policy.SecurityPolicy
import io.manoe.agent.core.device.policy.TargetScreen
import io.manoe.agent.core.device.policy.runWithSurfaceRetry
import io.manoe.agent.core.device.vision.Box
import io.manoe.agent.core.device.vision.PixelImage
import io.manoe.agent.core.device.vision.Vision

internal fun checkDeviceProfiles() {
    for (sdk in 30..38) {
        val profile = DeviceProfile("test", sdk)
        if (sdk >= 37) check(profile.captureMode == CaptureMode.WINDOW)
    }
    val generic = DeviceProfile("x".repeat(90), 33, "unknown", "notxiaomi")
    check(generic.model.length == 80 && generic.launchHint == DEFAULT_LAUNCH_HINT)
    check(generic.autoStartSettings == null && generic.autoStartGuide.contains("可跳过"))
    check(generic.captureMode == CaptureMode.DISPLAY)
    val device = DeviceProfile("test", 34, "Unknown", " ReDmi ")
    check(device.captureMode == CaptureMode.WINDOW && device.restrictedSettingsTitle.contains("小米"))
    check(device.autoStartSettings!!.startsWith("com.miui.securitycenter/"))
    check(DeviceProfile("test", 33, "Huawei").autoStartGuide.contains("自动管理"))
    val screen = TargetScreen("test.app", 900, 2100, 0)
    val wide = screen.copy(width = 2100, height = 1800, rotation = 1)
    val policy = SecurityPolicy.BALANCED
    val meta = device.metadata(screen, policy)
    check(meta.width == 900 && meta.launchHint != DEFAULT_LAUNCH_HINT)
    check(device.metadata(wide, policy).height == 1800)
    check(device.snapshot(wide, policy, true, wide.pkg).toTargetScreen() == wide)
    check(device.snapshot(wide, policy, false).effectivePkg.isEmpty())
    check(DeviceProfile("test", 33, "ViVo").launchHint == meta.launchHint)
    check(DeviceProfile("test", 33, "OPPO").launchHint == meta.launchHint)
}

internal fun checkSurfaceRetry() {
    fun attempts(error: Rejected?, permit: Boolean = false, now: Long = 0L, failAgain: Boolean = false): Int {
        var calls = 0
        var resets = 0
        val result = runCatching {
            runWithSurfaceRetry("tap", 1000L, { now }, { permit }, { resets++ }) {
                calls++
                if (error != null && (calls == 1 || failAgain)) throw error
                42
            }
        }
        check(resets == calls - 1)
        if (error == null || (calls == 2 && !failAgain)) check(result.getOrThrow() == 42)
        else check(result.exceptionOrNull() === error)
        return calls
    }
    check(attempts(null) == 1)
    val transient = Rejected("not_ready", "window_changed")
    check(attempts(transient) == 2 && attempts(transient, failAgain = true) == 2)
    check(attempts(transient, now = 700) == 1)
    val changed = Rejected("display_changed", "surface_changed")
    check(attempts(changed) == 1 && attempts(changed, permit = true) == 2)
    check(attempts(Rejected("protected_screen"), permit = true) == 1)
}

internal fun checkVisionThresholds() {
    val a = PixelImage(50, 20, IntArray(1000))
    val b = a.copy()
    b.pixels.fill(24, 0, 18)
    check(!Vision.changed(a, b))
    b.pixels[18] = 23
    check(!Vision.changed(a, b))
    b.pixels[18] = 24 shl 16
    check(Vision.changed(a, b))
    b.pixels.fill(24, 0, 35)
    check(!Vision.changed(a, b, local = true))
    b.pixels[35] = 24 shl 8
    check(Vision.changed(a, b, local = true))
    check(!Vision.changed(a, b, region = Box(0, 1, 50, 20)))
    val shape = PixelImage(40, 40, IntArray(1600))
    shape.fillRect(Box(2, 2, 12, 12), -1)
    check(Vision.contours(shape) == listOf(Box(1, 1, 13, 13)))

    val base = PixelImage(1200, 2670, IntArray(1200 * 2670))
    val changed = base.copy()
    for (y in 0 until 100 step 4) for (x in 0 until 100 step 4) changed.pixels[y * base.width + x] = -1
    check(Vision.changedRegions(base, changed).isEmpty())
    // A narrow digit crossing tile boundaries is too small for the global threshold.
    val digit = Box(636, 176, 644, 208)
    changed.fillRect(digit, -1)
    check(!Vision.changed(base, changed))
    check(Vision.changedRegions(base, changed).single().intersect(digit) == digit)
    check(Vision.changedRegions(base, changed, setOf(digit)).isEmpty())
    changed.fillRect(Box(1180, 2650, 1200, 2670), -1)
    check(Vision.changedRegions(base, changed).first() == Box(1152, 2624, 1200, 2670))
}
