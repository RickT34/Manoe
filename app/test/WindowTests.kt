package io.droidbox.agent

internal fun checkWindowGuards() {
    val ops = setOf("info", "apps", "screenshot", "tree", "tap", "swipe", "input", "key", "open")
    for (sdk in 30..35) check(sessionCapabilities(sdk).toSet() == ops)
    check(runCatching { sessionCapabilities(29) }.isFailure)
    val screen = TargetScreen("example.calculator", 1080, 2400, 0)
    val key = WindowKey(screen, 8, 5L, Frame(0, 40, 1080, 2300), null)
    val proof = ForegroundCheck(key, 100L)
    for (op in ops) {
        check(acceptsWindow("io.droidbox.agent", op, true) == (op == "open" || op == "info"))
        check(!acceptsWindow("io.droidbox.agent", op, false))
        check(!acceptsWindow("com.android.permissioncontroller", op, true))
        check(acceptsWindow(screen.pkg, op, false))
    }
    check(proof.fresh(key, 650) && !proof.fresh(key, 99) && !proof.fresh(key, 1601))
    check(!proof.fresh(key.copy(generation = 6), 120))
    check(proof.reusable("info", key, 110L))
    for (op in ops - "info") check(!proof.reusable(op, key, 110L))
    check(!proof.reusable("info", key, 701L))
    for (other in listOf(key.copy(id = 9), key.copy(generation = 6L), key.copy(bounds = key.bounds.copy(left = 1)),
        key.copy(ime = Frame(0, 1800, 1080, 2400)), key.copy(screen = screen.copy(rotation = 2)),
        key.copy(screen = screen.copy(pkg = "other.app")))) check(!proof.reusable("info", other, 110))
    check(captureWait(1000, 1100, 2000, false) == 300L)
    check(captureWait(1000, 1100, 2000, true) == 500L)
    check(captureWait(1000, 1100, 1640, true) == null)

    fun visible(pixel: (Int, Int) -> Int?) = visibleInterior(0, 0, 1080, 2400, pixel)
    val black = 0xff000000.toInt()
    val dark = { x: Int, y: Int -> if (x in 250..700 && y in 710..750) 0xff141414.toInt() else 0xff090909.toInt() }
    for (sdk in listOf(30, 31, 33, 34, 35)) for (pixels in listOf(true, false)) {
        fun frame(pixel: (Int, Int) -> Int) = visibleCapture(sdk, pixels, key, 1080, 2400, pixel)
        check(!frame { _, _ -> black })
        check(!frame { _, _ -> 0 })
        check(!frame { x, y -> if (x == 108 && y == 266) -1 else black })
        check(frame(dark))
        val keyboard = key.copy(ime = Frame(0, 1200, 1080, 2400))
        check(!visibleCapture(sdk, pixels, keyboard, 1080, 2400) { _, y -> if (y > 1200) -1 else black })
        check(!visibleCapture(sdk, pixels, key, 1080, 2260) { _, _ -> black })
        check(visibleCapture(sdk, pixels, key, 1080, 2260, dark) == (sdk >= 34 && !pixels))
        check(!visibleCapture(sdk, pixels, key, 1080, 2259, dark))
    }
    check(!visible { _, _ -> black })
    check(!visible { _, _ -> -1 })
    check(!visible { x, _ -> if (x < 500) 0x00ffffff else black })
    check(!visible { x, y -> if (y < 120 || y > 2240 || x < 40) -1 else black })
    check(!visible { _, y -> if (y > 1300) null else black })
    check(visible { x, y -> if (x in 200..300 && y in 400..800) -1 else black })
    check(!protectedPackage("example.settingsviewer"))
    check(protectedPackage("com.android.settings") && protectedPackage("com.miui.securitycenter"))
    check(sensitive("GrantPermissionsActivity") && sensitive("授权请求"))

    // 3-tier security policy checks
    check(SecurityPolicy.fromWire(null) == SecurityPolicy.STRICT)
    check(SecurityPolicy.fromWire("unknown") == SecurityPolicy.STRICT)
    check(SecurityPolicy.fromWire("strict") == SecurityPolicy.STRICT)
    check(SecurityPolicy.fromWire("balanced") == SecurityPolicy.BALANCED)
    check(SecurityPolicy.fromWire("full-access") == SecurityPolicy.FULL_ACCESS)
    check(SecurityPolicy.fromWire("lab") == SecurityPolicy.FULL_ACCESS)
    check(SecurityPolicy.FULL_ACCESS.wire == "full-access")

    // Package & window acceptance per policy
    check(protectedPackage("com.android.systemui", SecurityPolicy.STRICT))
    check(!protectedPackage("com.android.systemui", SecurityPolicy.BALANCED))
    check(!protectedPackage("com.android.systemui", SecurityPolicy.FULL_ACCESS))
    check(protectedPackage("com.android.permissioncontroller", SecurityPolicy.STRICT))
    check(protectedPackage("com.android.permissioncontroller", SecurityPolicy.BALANCED))
    check(!protectedPackage("com.android.permissioncontroller", SecurityPolicy.FULL_ACCESS))
    for (p in SecurityPolicy.entries) {
        // Agent's own UI is always protected against remote tap/tree/screenshot
        check(protectedPackage("io.droidbox.agent", p))
        check(acceptsWindow("io.droidbox.agent", "info", true, p))
        check(acceptsWindow("io.droidbox.agent", "open", true, p))
        check(!acceptsWindow("io.droidbox.agent", "tap", true, p))
        check(!acceptsWindow("io.droidbox.agent", "tree", true, p))
        check(!acceptsWindow("io.droidbox.agent", "open", false, p))
        check(acceptsWindow("com.miui.home", "open", false, p))
    }
    for (op in listOf("info", "tree", "screenshot", "key", "open")) {
        check(!acceptsWindow("com.android.systemui", op, false, SecurityPolicy.STRICT))
        check(acceptsWindow("com.android.systemui", op, false, SecurityPolicy.BALANCED))
        check(acceptsWindow("com.android.systemui", op, false, SecurityPolicy.FULL_ACCESS))
    }
    check(!acceptsWindow("com.android.systemui", "tap", false, SecurityPolicy.BALANCED))
    check(acceptsWindow("com.android.systemui", "tap", false, SecurityPolicy.FULL_ACCESS))

    // Escape keys per policy
    for (p in SecurityPolicy.entries) check(isEscapeKey("home", p))
    check(!isEscapeKey("back", SecurityPolicy.STRICT))
    check(isEscapeKey("back", SecurityPolicy.BALANCED))
    check(isEscapeKey("back", SecurityPolicy.FULL_ACCESS))
    for (k in listOf("recent", "notifications", "quick_settings")) {
        for (p in SecurityPolicy.entries) check(!isEscapeKey(k, p))
    }

    // Window selection & overlap rules per policy
    val full = Frame(0, 0, 1080, 2400)
    val appWin = WindowInfoData(1, WIN_APPLICATION, 10, true, true, 0, false, full)
    val sysShade = WindowInfoData(2, WIN_SYSTEM, 20, true, true, 0, false, full)
    val statusBar = WindowInfoData(3, WIN_SYSTEM, 30, false, false, 0, false, Frame(0, 0, 1080, 80))
    val smallSidebar = WindowInfoData(4, WIN_ACCESSIBILITY_OVERLAY, 25, false, false, 0, false, Frame(1040, 800, 1080, 1200))
    val bigOverlay = WindowInfoData(5, WIN_ACCESSIBILITY_OVERLAY, 25, false, false, 0, false, Frame(0, 200, 1080, 2000))
    val behindWin = WindowInfoData(6, WIN_APPLICATION, 5, false, false, 0, false, full)

    val (strictShade, strictShadeDetail) = selectFocusedWindow(listOf(sysShade), SecurityPolicy.STRICT)
    check(strictShade == null && strictShadeDetail == "active_type=system")
    val (balShade, _) = selectFocusedWindow(listOf(sysShade), SecurityPolicy.BALANCED)
    check(balShade?.id == sysShade.id)
    val (labShade, _) = selectFocusedWindow(listOf(sysShade), SecurityPolicy.FULL_ACCESS)
    check(labShade?.id == sysShade.id)
    val (emptySel, emptyDetail) = selectFocusedWindow(emptyList(), SecurityPolicy.STRICT)
    check(emptySel == null && emptyDetail == "windows=0")

    val strictSmall = evaluateOverlaps(appWin, listOf(appWin, statusBar, smallSidebar), full, screen, SecurityPolicy.STRICT)
    check(strictSmall.rejectedDetail == "type=accessibility_overlay")
    val balSmall = evaluateOverlaps(appWin, listOf(appWin, statusBar, smallSidebar, behindWin), full, screen, SecurityPolicy.BALANCED)
    check(balSmall.rejectedDetail == null && balSmall.bounds == Frame(0, 80, 1080, 2400))
    val balBig = evaluateOverlaps(appWin, listOf(appWin, bigOverlay), full, screen, SecurityPolicy.BALANCED)
    check(balBig.rejectedDetail == "type=accessibility_overlay")
    val labBig = evaluateOverlaps(appWin, listOf(appWin, statusBar, bigOverlay), full, screen, SecurityPolicy.FULL_ACCESS)
    check(labBig.rejectedDetail == null && labBig.bounds == Frame(0, 80, 1080, 2400))

    // Safe diagnostic package sanitization & explicit sensitive dialogs
    check(safeDiagnosticPackage("com.android.systemui") == "com.android.systemui")
    check(safeDiagnosticPackage("com.miui.securitycenter") == "com.miui.securitycenter")
    check(safeDiagnosticPackage("io.droidbox.agent") == "io.droidbox.agent")
    check(safeDiagnosticPackage("com.agilebits.onepassword") == "redacted")
    check(safeDiagnosticPackage("com.example.mywallet") == "redacted")
    check(explicitSensitiveDialog("授权请求") && explicitSensitiveDialog("GrantPermissionsActivity"))
    check(!explicitSensitiveDialog("登录") && !explicitSensitiveDialog("Search"))

    // Permission status & available MCP tools evaluation
    val missingBoth = PermissionStatus(accessibility = false, notifications = false, batteryUnrestricted = false)
    check(!missingBoth.coreReady && missingBoth.missingCore == listOf("无障碍服务", "前台通知"))
    val toolsMissing = evaluateTools(missingBoth, SecurityPolicy.STRICT, 31)
    check(toolsMissing.size == 7 && toolsMissing.none { it.available })
    check(toolsMissing.all { "无障碍服务" in it.requirement && "前台通知" in it.requirement })

    val readyPerms = PermissionStatus(accessibility = true, notifications = true, batteryUnrestricted = true)
    check(readyPerms.coreReady && readyPerms.missingCore.isEmpty())
    val toolsReady = evaluateTools(readyPerms, SecurityPolicy.BALANCED, 31)
    check(toolsReady.size == 7 && toolsReady.all { it.available && it.requirement == "已就绪" })
    check(toolsReady.any { it.name == "key" && "home/back" in it.summary })

    // Embedded launcher widget node package & virtual window checks (e.g. MIUI desktop widgets)
    check(acceptsNodePackage("com.miui.home", "com.miui.home", SecurityPolicy.STRICT))
    check(acceptsNodePackage(null, "com.miui.home", SecurityPolicy.STRICT))
    check(!acceptsNodePackage("com.miui.weather2", "com.miui.home", SecurityPolicy.STRICT))
    check(acceptsNodePackage("com.miui.weather2", "com.miui.home", SecurityPolicy.BALANCED))
    check(acceptsNodePackage("com.android.deskclock", "com.miui.home", SecurityPolicy.BALANCED))
    check(!acceptsNodePackage("com.android.permissioncontroller", "com.miui.home", SecurityPolicy.BALANCED))
    check(acceptsNodePackage("com.miui.weather2", "com.miui.home", SecurityPolicy.FULL_ACCESS))
    check(!acceptsNodePackage("io.droidbox.agent", "com.miui.home", SecurityPolicy.BALANCED))
    check(!acceptsNodePackage("io.droidbox.agent", "com.miui.home", SecurityPolicy.FULL_ACCESS))

    check(acceptsNodeWindow(10, 10, SecurityPolicy.STRICT))
    check(!acceptsNodeWindow(-1, 10, SecurityPolicy.STRICT))
    check(acceptsNodeWindow(-1, 10, SecurityPolicy.BALANCED))
    check(acceptsNodeWindow(-1, 10, SecurityPolicy.FULL_ACCESS))
    check(!acceptsNodeWindow(11, 10, SecurityPolicy.BALANCED))
    check(!acceptsNodeWindow(11, 10, SecurityPolicy.FULL_ACCESS))

    // Unattended session defaults & reconnect backoff schedule
    val defaults = SessionSettings()
    check(defaults.autoReconnect && defaults.autoStart && defaults.keepOnLock)
    check(reconnectDelayMs(0) == 2_000L)
    check(reconnectDelayMs(1) == 4_000L)
    check(reconnectDelayMs(2) == 8_000L)
    check(reconnectDelayMs(3) == 15_000L)
    check(reconnectDelayMs(4) == 30_000L)
    check(reconnectDelayMs(99) == 30_000L)
    check(reconnectDelayMs(0, serverDisabled = true) == 30_000L)

    // Empty editor selection (-1, -1) inserts cleanly without requiring clear=true,
    // while non-empty text with unknown selection (-1, -1) still rejects safely.
    check(replacement("", -1, -1, "https://play2048.co", false) == "https://play2048.co")
    check(replacement("", 0, 0, "2048", false) == "2048")
    check(replacement("existing", -1, -1, "2048", false) == null)
    check(replacement("existing", -1, -1, "2048", true) == "2048")
}
