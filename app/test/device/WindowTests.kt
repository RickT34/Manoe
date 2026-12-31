package io.manoe.agent

import io.manoe.agent.core.device.DeviceProfile
import io.manoe.agent.core.device.policy.ForegroundCheck
import io.manoe.agent.core.device.policy.Frame
import io.manoe.agent.core.device.policy.PendingGesture
import io.manoe.agent.core.device.policy.Rejected
import io.manoe.agent.core.device.policy.ReviewChoice
import io.manoe.agent.core.device.policy.ReviewTarget
import io.manoe.agent.core.device.policy.SecurityPolicy
import io.manoe.agent.core.device.policy.TargetScreen
import io.manoe.agent.core.device.policy.WIN_ACCESSIBILITY_OVERLAY
import io.manoe.agent.core.device.policy.WIN_APPLICATION
import io.manoe.agent.core.device.policy.WIN_INPUT_METHOD
import io.manoe.agent.core.device.policy.WIN_SYSTEM
import io.manoe.agent.core.device.policy.WindowGeometry
import io.manoe.agent.core.device.policy.WindowInfoData
import io.manoe.agent.core.device.policy.WindowKey
import io.manoe.agent.core.device.policy.WindowReviews
import io.manoe.agent.core.device.policy.acceptsNodePackage
import io.manoe.agent.core.device.policy.acceptsNodeWindow
import io.manoe.agent.core.device.policy.acceptsWindow
import io.manoe.agent.core.device.policy.activeWindowUnchanged
import io.manoe.agent.core.device.policy.evaluateOverlaps
import io.manoe.agent.core.device.policy.explicitSensitiveDialog
import io.manoe.agent.core.device.policy.hasAsciiToken
import io.manoe.agent.core.device.policy.isEscapeKey
import io.manoe.agent.core.device.policy.isSensitiveInputNode
import io.manoe.agent.core.device.policy.protectedPackage
import io.manoe.agent.core.device.policy.replacement
import io.manoe.agent.core.device.policy.safeDiagnosticPackage
import io.manoe.agent.core.device.policy.selectFocusedWindow
import io.manoe.agent.core.device.policy.sensitive
import io.manoe.agent.core.device.policy.shouldMaskNodeBounds
import io.manoe.agent.core.device.policy.visibleCapture
import io.manoe.agent.core.device.policy.visibleCaptureRows
import io.manoe.agent.core.device.policy.visibleInterior
import io.manoe.agent.core.device.sessionCapabilities
import io.manoe.agent.core.diagnostics.traceEvent
import io.manoe.agent.core.mcp.isSharedIpv4
import io.manoe.agent.core.mcp.isTunnelAddress
import io.manoe.agent.core.presentation.HudMode
import io.manoe.agent.core.presentation.PermissionStatus
import io.manoe.agent.core.presentation.evaluateTools
import io.manoe.agent.core.presentation.findHudDodgePosition
import io.manoe.agent.core.presentation.hudMode

internal fun checkWindowGuards() {
    val ops = setOf("info", "apps", "screenshot", "tree", "tap", "swipe", "input", "key", "open")
    for (sdk in 30..35) check(sessionCapabilities(sdk).toSet() == ops)
    check(runCatching { sessionCapabilities(29) }.isFailure)
    val screen = TargetScreen("example.calculator", 1080, 2400, 0)
    val key = WindowKey(screen, 8, 5L, Frame(0, 40, 1080, 2300), null)
    val missing = WindowGeometry(screen, key.id, WIN_APPLICATION, key.bounds, Frame(0, 0, 0, 0))
    check(missing.bounds(null) == null && missing.bounds(missing) == null)
    check(missing.copy(root = Frame(1200, 100, 1300, 200)).bounds(missing) == null)
    val recovered = missing.copy(root = Frame(0, 0, 1080, 2400))
    check(recovered.bounds(missing) == key.bounds)
    for (replacement in listOf(recovered.copy(id = 9), recovered.copy(screen = screen.copy(pkg = "another.app")),
        recovered.copy(type = WIN_SYSTEM), recovered.copy(screen = screen.copy(rotation = 1)))) {
        val failure = runCatching { replacement.bounds(missing) }.exceptionOrNull()
        check(failure is Rejected && failure.detail == "window_changed_during_refresh")
    }
    val proof = ForegroundCheck(key, 100L)
    for (op in ops) {
        check(acceptsWindow("io.manoe.agent", op, true) == (op == "open" || op == "info"))
        check(!acceptsWindow("io.manoe.agent", op, false))
        check(!acceptsWindow("com.android.permissioncontroller", op, true))
        check(acceptsWindow(screen.pkg, op, false))
    }
    check(proof.fresh(key, 8100) && !proof.fresh(key, 99) && !proof.fresh(key, 8101))
    check(!proof.fresh(key.copy(generation = 6), 120))
    check(proof.reusable("info", key, 110L))
    check(proof.reusable("target", key, 8100) && !proof.reusable("target", key, 8101))
    check(proof.reusable("tree", key, 4100) && !proof.reusable("tree", key, 4101))
    check(proof.reusable("tap", key, 4100) && !proof.reusable("tap", key, 4101))
    for (other in listOf(key.copy(id = 9), key.copy(generation = 6L), key.copy(bounds = key.bounds.copy(left = 1)),
        key.copy(ime = Frame(0, 1800, 1080, 2400)), key.copy(screen = screen.copy(rotation = 2)),
        key.copy(screen = screen.copy(pkg = "other.app")))) check(!proof.reusable("info", other, 110))
    for (sdk in 30..36) {
        val mode = DeviceProfile("test", sdk).captureMode
        check(mode.waitMs(1000, 1100, 2000, false) == if (sdk >= 34) 0L else 100L)
        check(mode.waitMs(0, 10, 1000, false) == 0L)
        check(mode.waitMs(1000, 1100, 2000, true) == 400L)
        check(mode.waitMs(1000, 1100, 1550, true) == null)
        check(mode.waitMs(1000, 1900, 2000, false) == 0L)
    }

    fun visible(pixel: (Int, Int) -> Int?) = visibleInterior(0, 0, 1080, 2400, pixel)
    val black = 0xff000000.toInt()
    val dark = { x: Int, y: Int -> if (x in 250..700 && y in 710..750) 0xff141414.toInt() else 0xff090909.toInt() }
    for (sdk in listOf(30, 31, 33, 34, 35)) for (pixels in listOf(true, false)) {
        val mode = DeviceProfile("test", sdk).captureMode
        fun frame(pixel: (Int, Int) -> Int) = visibleCapture(mode, pixels, key, 1080, 2400, pixel)
        check(!frame { _, _ -> black })
        check(!frame { _, _ -> 0 })
        check(!frame { x, y -> if (x == 108 && y == 266) -1 else black })
        check(frame(dark))
        val keyboard = key.copy(ime = Frame(0, 1200, 1080, 2400))
        check(!visibleCapture(mode, pixels, keyboard, 1080, 2400) { _, y -> if (y > 1200) -1 else black })
        check(!visibleCapture(mode, pixels, key, 1080, 2260) { _, _ -> black })
        check(visibleCapture(mode, pixels, key, 1080, 2260, dark) == (sdk >= 34 && !pixels))
        check(!visibleCapture(mode, pixels, key, 1080, 2259, dark))
        for (window in listOf(key, keyboard)) for (height in listOf(2400, 2260, 2259)) {
            var reads = 0
            val batched = visibleCaptureRows(mode, pixels, window, 1080, height) { row, y ->
                reads++
                for (x in row.indices) row[x] = dark(x, y)
            }
            check(batched == visibleCapture(mode, pixels, window, 1080, height, dark))
            check(reads <= 64 && (window.ime == null || reads < 64))
        }
    }
    check(!visible { _, _ -> black })
    check(visible { _, _ -> -1 }) // Pure-white loading screen is valid, not FLAG_SECURE
    check(!visible { x, _ -> if (x < 500) 0x00ffffff else black })
    check(!visible { x, y -> if (y < 120 || y > 2240 || x < 40) -1 else black })
    check(!visible { _, y -> if (y > 1300) null else black })
    check(visible { x, y -> if (x in 200..300 && y in 400..800) -1 else black })
    check(!protectedPackage("example.settingsviewer"))
    check(protectedPackage("com.android.settings") && protectedPackage("com.miui.securitycenter"))
    check(sensitive("GrantPermissionsActivity") && sensitive("授权请求"))

    check(SecurityPolicy.entries.map { it.wire } == listOf("balanced", "full-access"))
    for (octet in listOf(63, 64, 127, 128)) {
        check(isSharedIpv4(byteArrayOf(100, octet.toByte(), 0, 1)) == (octet in 64..127))
    }
    val shared = byteArrayOf(100, 64, 12, 1)
    for (iface in listOf("rmnet_data0", "ccmni0", "wlan0", "eth1", "pdp0"))
        check(!isTunnelAddress(iface, shared))
    for (iface in listOf("tun0", "tailscale0", "wg0", "utun1")) {
        check(isTunnelAddress(iface, shared))
        check(!isTunnelAddress(iface, byteArrayOf(100, 63, 1, 1)))
    }
    for (enabled in listOf(true, false)) {
        check(hudMode(enabled, waitingUser = true) == HudMode.HANDOVER)
        check(hudMode(enabled, waitingUser = false) == if (enabled) HudMode.RUNNING else HudMode.HIDDEN)
    }
    check(SecurityPolicy.fromWire(null) == SecurityPolicy.BALANCED)
    check(SecurityPolicy.fromWire("unknown") == SecurityPolicy.BALANCED)
    check(SecurityPolicy.fromWire("balanced") == SecurityPolicy.BALANCED)
    check(SecurityPolicy.fromWire("full-access") == SecurityPolicy.FULL_ACCESS)
    check(SecurityPolicy.fromWire("lab") == SecurityPolicy.BALANCED)
    check(SecurityPolicy.FULL_ACCESS.wire == "full-access")

    // Package & window acceptance per policy
    check(!protectedPackage("com.android.systemui", SecurityPolicy.BALANCED))
    check(!protectedPackage("com.android.systemui", SecurityPolicy.FULL_ACCESS))
    check(protectedPackage("com.android.permissioncontroller", SecurityPolicy.BALANCED))
    check(!protectedPackage("com.android.permissioncontroller", SecurityPolicy.FULL_ACCESS))
    for (p in SecurityPolicy.entries) {
        // Agent's own UI is always protected against remote tap/tree; full-access permits screenshot
        check(protectedPackage("io.manoe.agent", p))
        check(acceptsWindow("io.manoe.agent", "info", true, p))
        check(acceptsWindow("io.manoe.agent", "open", true, p))
        check(acceptsWindow("io.manoe.agent", "screenshot", true, p) == (p == SecurityPolicy.FULL_ACCESS))
        check(!acceptsWindow("io.manoe.agent", "screenshot", false, p))
        check(!acceptsWindow("io.manoe.agent", "tap", true, p))
        check(!acceptsWindow("io.manoe.agent", "tree", true, p))
        check(!acceptsWindow("io.manoe.agent", "open", false, p))
        check(acceptsWindow("com.miui.home", "open", false, p))
    }
    for (op in listOf("info", "tree", "screenshot", "key", "open")) {
        check(acceptsWindow("com.android.systemui", op, false, SecurityPolicy.BALANCED))
        check(acceptsWindow("com.android.systemui", op, false, SecurityPolicy.FULL_ACCESS))
    }
    check(!acceptsWindow("com.android.systemui", "tap", false, SecurityPolicy.BALANCED))
    check(acceptsWindow("com.android.systemui", "tap", false, SecurityPolicy.FULL_ACCESS))

    // Escape keys per policy
    check(isEscapeKey("home") && isEscapeKey("back"))
    for (k in listOf("recent", "notifications", "quick_settings")) {
        check(!isEscapeKey(k))
    }

    // Window selection & overlap rules per policy
    val full = Frame(0, 0, 1080, 2400)
    val appWin = WindowInfoData(1, WIN_APPLICATION, 10, true, true, 0, false, full)
    val sysShade = WindowInfoData(2, WIN_SYSTEM, 20, true, true, 0, false, full)
    val statusBar = WindowInfoData(3, WIN_SYSTEM, 30, false, false, 0, false, Frame(0, 0, 1080, 80))
    val smallSidebar = WindowInfoData(4, WIN_ACCESSIBILITY_OVERLAY, 25, false, false, 0, false, Frame(1040, 800, 1080, 1200))
    val bigOverlay = WindowInfoData(5, WIN_ACCESSIBILITY_OVERLAY, 25, false, false, 0, false, Frame(0, 200, 1080, 2000))
    val behindWin = WindowInfoData(6, WIN_APPLICATION, 5, false, false, 0, false, full)

    val (balShade, _) = selectFocusedWindow(listOf(sysShade), SecurityPolicy.BALANCED)
    check(balShade?.id == sysShade.id)
    val (labShade, _) = selectFocusedWindow(listOf(sysShade), SecurityPolicy.FULL_ACCESS)
    check(labShade?.id == sysShade.id)
    val (emptySel, emptyDetail) = selectFocusedWindow(emptyList(), SecurityPolicy.BALANCED)
    check(emptySel == null && emptyDetail == "windows=0")

    val balSmall = evaluateOverlaps(appWin, listOf(appWin, statusBar, smallSidebar, behindWin), full, screen, SecurityPolicy.BALANCED)
    check(balSmall.rejectedDetail == null && balSmall.bounds == Frame(0, 80, 1080, 2400))
    val balBig = evaluateOverlaps(appWin, listOf(appWin, bigOverlay), full, screen, SecurityPolicy.BALANCED)
    check(balBig.rejectedDetail == "type=accessibility_overlay")
    val balancedPolicy = SecurityPolicy.BALANCED
    val blocker = sysShade.copy(active = false, focused = false, frame = Frame(0, 480, 1080, 1920))
    val blocked = evaluateOverlaps(appWin, listOf(appWin, blocker), full, screen, balancedPolicy)
    check(blocked.blocker == blocker && blocked.rejectedDetail == "type=system")
    val request = ReviewTarget(screen, appWin.id, blocked.bounds, blocker.id, blocker.type,
        blocker.frame, screen.pkg, "Panel", "android.widget.FrameLayout")
    check(request.coverage == 60L)
    val refusedGesture = PendingGesture()
    val changed = Rejected("display_changed", "surface_changed")
    refusedGesture.rejectBeforeDispatch(changed)
    check(runCatching { refusedGesture.await(100) }.exceptionOrNull() === changed)
    val reviews = WindowReviews()
    check(reviews.allow(request, balancedPolicy) { ReviewChoice.ONCE })
    var asked = false
    check(reviews.allow(request, balancedPolicy) { asked = true; ReviewChoice.SESSION })
    check(asked && reviews.allow(request, balancedPolicy) { error("session") })
    for (different in listOf(request.copy(owner = "other.app"), request.copy(frame = full),
        request.copy(blockerId = 112), request.copy(focusId = 9), request.copy(title = "other"),
        request.copy(type = WIN_APPLICATION))) {
        check(!reviews.allow(different, balancedPolicy) { ReviewChoice.DENY })
        check(!reviews.allow(different, balancedPolicy) { error("repeat denial") })
    }
    check(!WindowReviews().allow(request, balancedPolicy) { ReviewChoice.DENY })
    val content = request.copy(type = WIN_APPLICATION, blockerId = request.focusId,
        frame = request.bounds, contentOnly = true)
    check(reviews.allow(content, balancedPolicy) { ReviewChoice.ONCE })
    check(!reviews.allow(content, balancedPolicy) { ReviewChoice.DENY })
    check(!reviews.allow(content, balancedPolicy) { error("denial must persist") })
    check(reviews.allow(content.copy(title = "Other"), balancedPolicy) { ReviewChoice.SESSION })
    check(!content.copy(owner = "other.app").eligible(balancedPolicy))
    check(!content.copy(component = "GrantPermissionsActivity").eligible(balancedPolicy))
    check(!content.copy(focusId = -1).eligible(balancedPolicy))
    val reviewed = content.copy(geometry = recovered, title = "Private window")
    val trace = reviewed.traceEvent("once", 120L)
    check(trace["event"] == "window_review" && trace["reason"] == "node_content" && trace["wait_ms"] == 120L)
    check(trace["package"] == screen.pkg && trace.arrOrNull("root_bounds")?.size == 4)
    check(!trace.toString().contains(reviewed.title))
    check(request.traceEvent("shown")["blocker_id"] == request.blockerId)
    val interrupted = WindowReviews()
    check(runCatching {
        interrupted.allow(reviewed, balancedPolicy) { throw Rejected("window_mismatch", "review_target_changed") }
    }.exceptionOrNull() is Rejected)
    check(interrupted.allow(reviewed, balancedPolicy) { ReviewChoice.SESSION })
    check(!interrupted.allow(reviewed.copy(geometry = missing), balancedPolicy) { ReviewChoice.DENY })
    check(!reviews.allow(request, SecurityPolicy.FULL_ACCESS) { error("full-access") })
    for (unsafe in listOf(request.copy(owner = "com.android.permissioncontroller"),
        request.copy(owner = "io.manoe.agent"), request.copy(owner = ""),
        request.copy(type = WIN_ACCESSIBILITY_OVERLAY), request.copy(title = "密码"),
        request.copy(component = "BiometricPrompt"))) {
        check(!reviews.allow(unsafe, balancedPolicy) { error("ineligible") })
    }
    val labBig = evaluateOverlaps(appWin, listOf(appWin, statusBar, bigOverlay), full, screen, SecurityPolicy.FULL_ACCESS)
    check(labBig.rejectedDetail == null && labBig.bounds == Frame(0, 80, 1080, 2400))

    // Safe diagnostic package sanitization & explicit sensitive dialogs
    check(safeDiagnosticPackage("com.android.systemui") == "com.android.systemui")
    check(safeDiagnosticPackage("com.miui.securitycenter") == "com.miui.securitycenter")
    check(safeDiagnosticPackage("io.manoe.agent") == "io.manoe.agent")
    check(safeDiagnosticPackage("com.agilebits.onepassword") == "redacted")
    check(safeDiagnosticPackage("com.example.mywallet") == "redacted")
    check(explicitSensitiveDialog("授权请求") && explicitSensitiveDialog("GrantPermissionsActivity"))
    check(!explicitSensitiveDialog("登录") && !explicitSensitiveDialog("Search"))

    // Permission status & available MCP tools evaluation
    val missingBoth = PermissionStatus(accessibility = false, notifications = false, batteryUnrestricted = false)
    check(!missingBoth.coreReady && missingBoth.missingCore == listOf("无障碍服务", "前台通知"))
    val toolsMissing = evaluateTools(missingBoth, SecurityPolicy.BALANCED, sessionCapabilities(31))
    check(toolsMissing.map { it.name } == listOf("act", "app", "device", "ask_user", "memory"))
    check(toolsMissing.filter { it.available }.map { it.name } == listOf("ask_user", "memory"))
    check("无障碍服务" in toolsMissing[0].requirement && "前台通知" in toolsMissing[0].requirement)

    val readyPerms = PermissionStatus(accessibility = true, notifications = true, batteryUnrestricted = true)
    check(readyPerms.coreReady && readyPerms.missingCore.isEmpty())
    val toolsReady = evaluateTools(readyPerms, SecurityPolicy.BALANCED, sessionCapabilities(31))
    check(toolsReady.size == 5 && toolsReady.all { it.available && it.requirement == "已就绪" })

    // Embedded launcher widget node package & virtual window checks (e.g. MIUI desktop widgets)
    check(acceptsNodePackage("com.miui.home", "com.miui.home", SecurityPolicy.BALANCED))
    check(acceptsNodePackage(null, "com.miui.home", SecurityPolicy.BALANCED))
    check(acceptsNodePackage("com.miui.weather2", "com.miui.home", SecurityPolicy.BALANCED))
    check(acceptsNodePackage("com.android.deskclock", "com.miui.home", SecurityPolicy.BALANCED))
    check(!acceptsNodePackage("com.android.permissioncontroller", "com.miui.home", SecurityPolicy.BALANCED))
    check(acceptsNodePackage("com.miui.weather2", "com.miui.home", SecurityPolicy.FULL_ACCESS))
    check(!acceptsNodePackage("io.manoe.agent", "com.miui.home", SecurityPolicy.BALANCED))
    check(!acceptsNodePackage("io.manoe.agent", "com.miui.home", SecurityPolicy.FULL_ACCESS))

    check(acceptsNodeWindow(10, 10))
    check(acceptsNodeWindow(-1, 10))
    check(!acceptsNodeWindow(11, 10))

    // Empty editor selection (-1, -1) inserts cleanly without requiring clear=true,
    // while non-empty text with unknown selection (-1, -1) still rejects safely.
    check(replacement("", -1, -1, "https://play2048.co", false) == "https://play2048.co")
    check(replacement("", 0, 0, "2048", false) == "2048")
    check(replacement("existing", -1, -1, "2048", false) == null)
    check(replacement("existing", -1, -1, "2048", true) == "2048")

    // Manoe's own accessibility overlay HUD is exempted from overlap rejection,
    // while large foreign overlays remain blocked in balanced mode.
    val hudAppWin = WindowInfoData(
        id = 1, type = WIN_APPLICATION, layer = 10, active = true, focused = true,
        displayId = 0, pip = false, frame = Frame(0, 0, 1080, 2400)
    )
    val selfHud = WindowInfoData(
        id = 99, type = WIN_ACCESSIBILITY_OVERLAY, layer = 50, active = false, focused = false,
        displayId = 0, pip = false, frame = Frame(0, 0, 1080, 2400), selfOverlay = true
    )
    val foreignOverlay = selfHud.copy(id = 100, selfOverlay = false)
    val targetScreen = TargetScreen("com.example.app", 1080, 2400, 0)
    val okWithSelf = evaluateOverlaps(hudAppWin, listOf(hudAppWin, selfHud), hudAppWin.frame, targetScreen, SecurityPolicy.BALANCED)
    check(okWithSelf.rejectedDetail == null)
    val blockedForeign = evaluateOverlaps(hudAppWin, listOf(hudAppWin, foreignOverlay), hudAppWin.frame, targetScreen, SecurityPolicy.BALANCED)
    check(blockedForeign.rejectedDetail == "type=accessibility_overlay")
    val (selectedWin, _) = selectFocusedWindow(listOf(hudAppWin, selfHud), SecurityPolicy.BALANCED)
    check(selectedWin?.id == 1)

    // Token-boundary OTP matching: real OTP identifiers match, while substrings like
    // RootPanel / RootPage / PhotoPicker / Footprint / DotPager must not false-positive.
    check(hasAsciiToken("otp", "otp"))
    check(hasAsciiToken("et_otp_input", "otp"))
    check(hasAsciiToken("verifyOtpCode", "otp"))
    check(hasAsciiToken("OTPInputView", "otp"))
    check(sensitive("Enter OTP code") && sensitive("com.bank:id/otp_field"))
    for (benign in listOf(
        "com.miui.home:id/rootpanel",
        "miuix.appcompat.widget.RootPageLayout",
        "com.miui.weather2:id/dotpager",
        "com.android.providers.media.PhotoPickerActivity",
        "HotPageContainer",
        "FootprintView",
        "BootstrapLayout"
    )) {
        check(!hasAsciiToken(benign, "otp"))
        check(!sensitive(benign))
    }

    // Non-editable layout containers (e.g. HyperOS/MIUI root FrameLayout) must NEVER be
    // flagged as password fields, even if their id/class contains sensitive words or OEM
    // sets accessibilityDataSensitive on a container.
    for (p in SecurityPolicy.entries) {
        check(!isSensitiveInputNode(
            isPassword = false, passwordInputType = false, accessibilityDataSensitive = true,
            supportsTextInput = false, hasChildren = true,
            resourceId = "com.miui.home:id/login_container",
            className = "android.widget.FrameLayout",
            hintText = "", policy = p
        ))
        // Explicit password inputs remain protected under every policy.
        check(isSensitiveInputNode(
            isPassword = true, passwordInputType = false, accessibilityDataSensitive = false,
            supportsTextInput = true, hasChildren = false,
            resourceId = "com.app:id/input", className = "android.widget.EditText",
            hintText = "", policy = p
        ))
        check(isSensitiveInputNode(
            isPassword = false, passwordInputType = true, accessibilityDataSensitive = false,
            supportsTextInput = true, hasChildren = false,
            resourceId = "com.app:id/pin", className = "android.widget.EditText",
            hintText = "", policy = p
        ))
        // Leaf views explicitly marked accessibilityDataSensitive remain protected.
        check(isSensitiveInputNode(
            isPassword = false, passwordInputType = false, accessibilityDataSensitive = true,
            supportsTextInput = false, hasChildren = false,
            resourceId = "com.bank:id/cvv", className = "android.widget.TextView",
            hintText = "", policy = p
        ))
    }
    // Editable custom password/OTP fields without isPassword flag are caught in balanced.
    check(isSensitiveInputNode(
        isPassword = false, passwordInputType = false, accessibilityDataSensitive = false,
        supportsTextInput = true, hasChildren = false,
        resourceId = "com.app:id/et_otp", className = "android.widget.EditText",
        hintText = "请输入验证码", policy = SecurityPolicy.BALANCED
    ))
    check(isSensitiveInputNode(
        isPassword = false, passwordInputType = false, accessibilityDataSensitive = false,
        supportsTextInput = true, hasChildren = false,
        resourceId = "com.app:id/et_password", className = "android.widget.EditText",
        hintText = "", policy = SecurityPolicy.BALANCED
    ))
    check(!isSensitiveInputNode(
        isPassword = false, passwordInputType = false, accessibilityDataSensitive = false,
        supportsTextInput = true, hasChildren = false,
        resourceId = "com.app:id/et_password", className = "android.widget.EditText",
        hintText = "", policy = SecurityPolicy.FULL_ACCESS
    ))

    // Screenshot mask guard: normal password boxes are masked, while oversized non-explicit
    // containers cannot black out the entire display.
    check(shouldMaskNodeBounds(Frame(80, 600, 1000, 740), 1080, 2400, explicitPassword = false))
    check(!shouldMaskNodeBounds(Frame(0, 0, 1080, 2400), 1080, 2400, explicitPassword = false))
    check(shouldMaskNodeBounds(Frame(0, 0, 1080, 2400), 1080, 2400, explicitPassword = true))

    // Empty op is rejected on com.android.systemui in balanced mode (verifying Bridge must
    // always forward op to secondary surface/capture calls).
    check(!acceptsWindow("com.android.systemui", "", false, SecurityPolicy.BALANCED))

    // Self-HUD TYPE_WINDOWS_CHANGED (windowId == -1) must not invalidate an unchanged active window,
    // while any simultaneous foreign overlay, focus switch, bounds shift, or IME change must invalidate.
    val hudWin = WindowInfoData(99, WIN_ACCESSIBILITY_OVERLAY, 40, false, false, 0, false,
        Frame(20, 100, 700, 320), selfOverlay = true)
    val activeKey = WindowKey(screen, appWin.id, 1L, Frame(0, 80, 1080, 2400), null, full)
    val normalWindows = listOf(appWin, statusBar, hudWin)
    check(activeWindowUnchanged(activeKey, appWin.id, screen.pkg, full, normalWindows, SecurityPolicy.BALANCED))
    check(!activeWindowUnchanged(activeKey, appWin.id, screen.pkg, full, normalWindows + bigOverlay, SecurityPolicy.BALANCED))
    check(!activeWindowUnchanged(activeKey, appWin.id, "other.app", full, normalWindows, SecurityPolicy.BALANCED))
    check(!activeWindowUnchanged(activeKey, 777, screen.pkg, full, normalWindows, SecurityPolicy.BALANCED))
    val imeWin = WindowInfoData(7, WIN_INPUT_METHOD, 35, false, false, 0, false, Frame(0, 1500, 1080, 2400))
    check(!activeWindowUnchanged(activeKey, appWin.id, screen.pkg, full, normalWindows + imeWin, SecurityPolicy.BALANCED))

    // HUD dodge placement: prefer moving to a non-overlapping edge slot, fall back to null (temporary hide)
    // when no slot avoids the gesture target.
    val portraitTopTap = findHudDodgePosition(
        currentX = 36, currentY = 90, cardW = 1008, cardH = 220,
        minX = 36, maxX = 36, minY = 90, maxY = 2120,
        avoid = Frame(480, 120, 600, 240)
    )
    check(portraitTopTap == (36 to 2120))
    val portraitBottomTap = findHudDodgePosition(
        currentX = 36, currentY = 2120, cardW = 1008, cardH = 220,
        minX = 36, maxX = 36, minY = 90, maxY = 2120,
        avoid = Frame(480, 2100, 600, 2260)
    )
    check(portraitBottomTap == (36 to 90))
    val fullHeightSwipe = findHudDodgePosition(
        currentX = 36, currentY = 90, cardW = 1008, cardH = 220,
        minX = 36, maxX = 36, minY = 90, maxY = 2120,
        avoid = Frame(500, 200, 580, 2200)
    )
    check(fullHeightSwipe == null)
    val landscapeTopCenterTap = findHudDodgePosition(
        currentX = 720, currentY = 60, cardW = 960, cardH = 200,
        minX = 36, maxX = 1404, minY = 60, maxY = 820,
        avoid = Frame(1000, 80, 1200, 220)
    )
    check(landscapeTopCenterTap != null)
    val (lx, ly) = landscapeTopCenterTap!!
    check(Frame(lx, ly, lx + 960, ly + 200).intersect(Frame(1000, 80, 1200, 220)) == null)
}
