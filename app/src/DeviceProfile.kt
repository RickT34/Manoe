package io.manoe.agent

internal fun sessionCapabilities(sdk: Int): List<String> {
    require(sdk >= 30)
    return listOf("info", "tree", "screenshot", "apps", "tap", "swipe", "input", "key", "open")
}

internal const val DEFAULT_LAUNCH_HINT =
    "Foreground is still Manoe. Press key('home') first or check background app launch permissions."

internal enum class CaptureMode(val intervalMs: Long) {
    DISPLAY(200L), WINDOW(0L);

    fun waitMs(last: Long, now: Long, deadline: Long, retry: Boolean): Long? {
        val interval = when {
            retry -> 500L
            last == 0L -> 0L
            else -> intervalMs
        }
        val wait = maxOf(0L, last + interval - now)
        return wait.takeIf { now + it + 50 < deadline }
    }
}

// Stable build properties only. Always sample display geometry and policy at the point of use.
internal class DeviceProfile(
    model: String, val sdk: Int, manufacturer: String = "", brand: String = ""
) {
    val model = model.take(80)
    val capabilities = sessionCapabilities(sdk)
    val captureMode = if (sdk >= 34) CaptureMode.WINDOW else CaptureMode.DISPLAY

    private val vendors = listOf(manufacturer, brand).map { it.trim().lowercase() }
    private val xiaomi = vendors.any { it == "xiaomi" || it == "redmi" || it == "poco" }

    val restrictedSettingsTitle = when {
        xiaomi -> "小米 / 澎湃 OS 解除受限设置"
        sdk >= 33 -> "Android 13+ 解除受限设置"
        else -> "解除受限设置"
    }
    val launchHint = if (xiaomi || "oppo" in vendors || "vivo" in vendors)
        "Foreground is still Manoe. Check 'Display pop-up windows while running in the background' or press key('home') first."
    else DEFAULT_LAUNCH_HINT

    fun metadata(screen: TargetScreen, policy: SecurityPolicy) =
        DeviceMeta(model, sdk, screen.width, screen.height, policy, capabilities, launchHint)

    fun snapshot(screen: TargetScreen, policy: SecurityPolicy, screenOn: Boolean, pkg: String = "",
                 activity: String = "", keyboard: Boolean? = null, imeBounds: Box? = null) =
        DeviceInfoSnapshot(model, sdk, screen.width, screen.height, screen.rotation, screenOn,
            pkg, activity, policy.wire, keyboard = keyboard, imeBounds = imeBounds)
}
