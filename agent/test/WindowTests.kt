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
}
