package io.manoe.agent

import android.view.accessibility.AccessibilityEvent
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.security.MessageDigest

internal val secretPattern = Regex("[A-Za-z0-9_-]{43}")
internal val idPattern = Regex("[a-f0-9]{32}")

internal class Rejected(val code: String, val detail: String? = null) : Exception()
internal fun requireSafe(ok: Boolean, code: String = "protected_screen", detail: String? = null) {
    if (!ok) throw Rejected(code, detail)
}

internal data class TargetScreen(val pkg: String, val width: Int, val height: Int, val rotation: Int) {
    init {
        require(packagePattern.matches(pkg) && width in 1..16384 && height in 1..16384 && rotation in 0..3)
    }

    fun matches(other: TargetScreen?) = other != null && pkg == other.pkg &&
        width == other.width && height == other.height && rotation == other.rotation

    fun contains(x: Int, y: Int) = x in 0 until width && y in 0 until height
    fun fits(w: Int, h: Int) = w == width && h == height && w.toLong() * h <= 16_777_216
}

internal enum class SecurityPolicy(val wire: String) {
    BALANCED("balanced"),
    FULL_ACCESS("full-access");

    companion object {
        fun fromWire(value: String?): SecurityPolicy = when (value) {
            "full-access", "lab" -> FULL_ACCESS
            else -> BALANCED
        }
    }
}

internal const val WIN_APPLICATION = 1
internal const val WIN_INPUT_METHOD = 2
internal const val WIN_SYSTEM = 3
internal const val WIN_ACCESSIBILITY_OVERLAY = 4
internal const val WIN_SPLIT_SCREEN_DIVIDER = 5
internal const val WIN_MAGNIFICATION_OVERLAY = 6

internal fun windowTypeName(type: Int): String = when (type) {
    WIN_APPLICATION -> "application"
    WIN_INPUT_METHOD -> "input_method"
    WIN_SYSTEM -> "system"
    WIN_ACCESSIBILITY_OVERLAY -> "accessibility_overlay"
    WIN_SPLIT_SCREEN_DIVIDER -> "split_screen_divider"
    WIN_MAGNIFICATION_OVERLAY -> "magnification_overlay"
    else -> "type_$type"
}

// Only redundant foreground metadata reads can share a check. Never authorize content
// or an action from an earlier capture, even if the app has kept the same window.
internal data class Frame(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
    val isEmpty get() = left >= right || top >= bottom
    val area get() = if (isEmpty) 0L else width.toLong() * height.toLong()

    fun intersect(other: Frame): Frame? {
        val l = maxOf(left, other.left)
        val t = maxOf(top, other.top)
        val r = minOf(right, other.right)
        val b = minOf(bottom, other.bottom)
        return if (l < r && t < b) Frame(l, t, r, b) else null
    }

    fun union(other: Frame) = Frame(
        minOf(left, other.left), minOf(top, other.top),
        maxOf(right, other.right), maxOf(bottom, other.bottom)
    )
}

internal data class WindowInfoData(
    val id: Int,
    val type: Int,
    val layer: Int,
    val active: Boolean,
    val focused: Boolean,
    val displayId: Int,
    val pip: Boolean,
    val frame: Frame,
    val selfOverlay: Boolean = false
)

internal data class OverlapResult(
    val bounds: Frame,
    val ime: Frame?,
    val rejectedDetail: String? = null,
    val blocker: WindowInfoData? = null
)

internal enum class ReviewChoice { ONCE, SESSION, DENY }

// Window IDs and geometry bind consent to the actual foreground/overlay pair.
internal data class ReviewTarget(
    val screen: TargetScreen, val focusId: Int, val bounds: Frame,
    val blockerId: Int, val type: Int, val frame: Frame,
    val owner: String, val title: String, val component: String
) {
    val coverage get() = (frame.intersect(bounds)?.area ?: 0L) * 100 / bounds.area.coerceAtLeast(1)

    fun eligible(policy: SecurityPolicy): Boolean =
        policy == SecurityPolicy.BALANCED && type in listOf(WIN_APPLICATION, WIN_SYSTEM) &&
            packagePattern.matches(owner) && !protectedPackage(owner) && !protectedPackage(screen.pkg) &&
            !isSystemUiPackage(owner) && !isSystemUiPackage(screen.pkg) &&
            !sensitive(title) && !sensitive(component) && coverage >= 35
}

// Owned by one MiniHarness run. Only the current tool gets a one-shot permit.
internal class WindowReviews {
    private val decisions = mutableMapOf<ReviewTarget, ReviewChoice>()

    fun allow(target: ReviewTarget, policy: SecurityPolicy, ask: () -> ReviewChoice): Boolean {
        if (!target.eligible(policy)) return false
        val choice = decisions[target] ?: ask().also {
            if (it != ReviewChoice.ONCE) decisions[target] = it
        }
        return choice != ReviewChoice.DENY
    }
}

internal fun selectFocusedWindow(
    windows: List<WindowInfoData>,
    policy: SecurityPolicy = SecurityPolicy.BALANCED
): Pair<WindowInfoData?, String?> {
    val candidates = windows.filterNot { it.type == WIN_ACCESSIBILITY_OVERLAY && it.selfOverlay }
    val focusedApp = candidates.singleOrNull { it.active && it.focused && it.type == WIN_APPLICATION }
    if (focusedApp != null) return focusedApp to null
    if (policy == SecurityPolicy.BALANCED) {
        candidates.singleOrNull { it.active && it.focused && it.type == WIN_SYSTEM }?.let { return it to null }
        candidates.singleOrNull { it.focused && it.type == WIN_APPLICATION }?.let { return it to null }
    } else if (policy == SecurityPolicy.FULL_ACCESS) {
        val fallback = candidates.singleOrNull { it.active && it.focused && it.type == WIN_SYSTEM }
            ?: candidates.singleOrNull { it.active && it.type == WIN_APPLICATION }
            ?: candidates.singleOrNull { it.focused && it.type == WIN_APPLICATION }
        if (fallback != null) return fallback to null
    }
    val active = candidates.firstOrNull { it.active && it.focused } ?: candidates.firstOrNull { it.active }
    val detail = if (active != null) "active_type=${windowTypeName(active.type)}" else "windows=${candidates.size}"
    return null to detail
}

internal fun evaluateOverlaps(
    window: WindowInfoData,
    others: List<WindowInfoData>,
    initialBounds: Frame,
    screen: TargetScreen,
    policy: SecurityPolicy = SecurityPolicy.BALANCED
): OverlapResult {
    var left = initialBounds.left
    var top = initialBounds.top
    var right = initialBounds.right
    var bottom = initialBounds.bottom
    var ime: Frame? = null

    fun currentBounds() = Frame(left, top, right, bottom)

    for (other in others) {
        if (other.id == window.id) continue
        if (other.type == WIN_ACCESSIBILITY_OVERLAY && other.selfOverlay) continue
        val rect = other.frame
        if (other.type == WIN_INPUT_METHOD) {
            if (!rect.isEmpty) {
                ime = ime?.union(rect) ?: rect
            }
            continue
        }
        if (other.type == WIN_SYSTEM && !rect.isEmpty) {
            when {
                rect.top == 0 && rect.height < screen.height / 10 ->
                    top = maxOf(top, rect.bottom)
                rect.bottom == screen.height && rect.height < screen.height / 10 ->
                    bottom = minOf(bottom, rect.top)
                rect.left == 0 && rect.width < screen.width / 10 ->
                    left = maxOf(left, rect.right)
                rect.right == screen.width && rect.width < screen.width / 10 ->
                    right = minOf(right, rect.left)
                else -> {
                    if (policy == SecurityPolicy.FULL_ACCESS) continue
                    val cur = currentBounds()
                    val hit = rect.intersect(cur) ?: continue
                    if (other.layer >= window.layer && hit.area * 100 >= cur.area * 35) {
                        return OverlapResult(cur, ime, "type=system", other)
                    }
                }
            }
            continue
        }
        if (policy == SecurityPolicy.FULL_ACCESS) continue
        val cur = currentBounds()
        val hit = rect.intersect(cur)
        if (other.layer >= window.layer && hit != null && hit.area * 100 >= cur.area * 35) {
            return OverlapResult(cur, ime, "type=${windowTypeName(other.type)}", other)
        }
    }
    return OverlapResult(currentBounds(), ime, null)
}

internal data class WindowKey(val screen: TargetScreen, val id: Int, val generation: Long,
                              val bounds: Frame, val ime: Frame?, val window: Frame = bounds)

internal fun invalidatesWindow(type: Int, pkg: String?, id: Int, current: WindowKey?): Boolean {
    if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || type == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
        type == AccessibilityEvent.TYPE_VIEW_FOCUSED || type == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED ||
        type == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED) return true
    return current != null && ((id >= 0 && id != current.id) || (pkg != null && pkg != current.screen.pkg))
}

internal fun activeWindowUnchanged(
    current: WindowKey,
    activeRootWindowId: Int?,
    activeRootPkg: String?,
    activeRootBounds: Frame?,
    windows: List<WindowInfoData>,
    policy: SecurityPolicy
): Boolean {
    if (activeRootWindowId != current.id || activeRootPkg != current.screen.pkg || activeRootBounds == null) return false
    val (selected, _) = selectFocusedWindow(windows, policy)
    if (selected == null || selected.id != current.id || selected.frame != current.window) return false
    val initial = selected.frame.intersect(activeRootBounds) ?: return false
    val overlap = evaluateOverlaps(selected, windows, initial, current.screen, policy)
    val clipped = overlap.bounds.intersect(Frame(0, 0, current.screen.width, current.screen.height)) ?: return false
    return overlap.rejectedDetail == null && clipped == current.bounds && overlap.ime == current.ime
}

internal class ForegroundCheck(val window: WindowKey, val time: Long) {
    @Volatile private var dispatched = false
    fun onDispatch() { dispatched = true }
    // Window identity is useful for planning. FLAG_SECURE can change without a window event.
    fun fresh(current: WindowKey, now: Long) = window == current && now - time in 0L..8_000L
    fun reusable(op: String, current: WindowKey, now: Long) = fresh(current, now) && when (op) {
        "target" -> true
        "tree" -> !dispatched && now - time <= 1500L
        "info", "tap", "swipe", "input", "key" -> !dispatched && now - time <= 600L
        else -> false
    }
}

// Accessibility events and screen-off arrive on the main thread while probes run on a worker.
internal class WindowProofs {
    @Volatile var generation = 0L
        private set
    @Volatile var active: WindowKey? = null
        private set
    @Volatile var verified: ForegroundCheck? = null
        private set

    @Synchronized fun invalidate() {
        generation++
        active = null
        verified = null
    }

    @Synchronized fun select(key: WindowKey) {
        requireSafe(key.generation == generation, "not_ready", "window_changed")
        if (active != key) clearProof()
        active = key
    }

    @Synchronized fun record(key: WindowKey, time: Long) {
        requireSafe(key == active && key.generation == generation, "not_ready", "window_changed")
        verified = ForegroundCheck(key, time)
    }

    fun clearProof() { verified = null }
}

internal fun isSystemUiPackage(pkg: String): Boolean {
    val p = pkg.lowercase()
    return p == "com.android.systemui" || p.endsWith(".systemui")
}

internal fun isEscapeKey(key: String) = key == "home" || key == "back"

internal fun acceptsWindow(
    pkg: String,
    op: String,
    dashboardFocused: Boolean,
    policy: SecurityPolicy = SecurityPolicy.BALANCED
): Boolean = when {
    pkg == "io.manoe.agent" -> dashboardFocused && (
        op == "open" || op == "info" ||
            (policy == SecurityPolicy.FULL_ACCESS && op == "screenshot")
        )
    policy == SecurityPolicy.FULL_ACCESS -> true
    policy == SecurityPolicy.BALANCED && isSystemUiPackage(pkg) ->
        op in setOf("info", "tree", "screenshot", "key", "open")
    else -> !protectedPackage(pkg, policy)
}

internal fun acceptsNodePackage(
    nodePkg: String?,
    rootPkg: String,
    policy: SecurityPolicy = SecurityPolicy.BALANCED
): Boolean {
    if (nodePkg == null || nodePkg == rootPkg) return true
    return when (policy) {
        SecurityPolicy.BALANCED -> !protectedPackage(nodePkg, policy)
        SecurityPolicy.FULL_ACCESS -> nodePkg.lowercase() != "io.manoe.agent"
    }
}

internal fun acceptsNodeWindow(nodeWindowId: Int, rootWindowId: Int) =
    nodeWindowId == rootWindowId || nodeWindowId < 0

internal data class SessionSettings(
    val autoReconnect: Boolean = true,
    val autoStart: Boolean = true,
    val keepOnLock: Boolean = true
)

internal fun reconnectDelayMs(attempt: Int, serverDisabled: Boolean = false): Long {
    if (serverDisabled) return 30_000L
    return when {
        attempt <= 0 -> 2_000L
        attempt == 1 -> 4_000L
        attempt == 2 -> 8_000L
        attempt == 3 -> 15_000L
        else -> 30_000L
    }
}

// Keep the exact sample grid, including skipped IME rows and window-local coordinates.
internal inline fun visibleCaptureRows(mode: CaptureMode, pixels: Boolean, key: WindowKey, width: Int, height: Int,
                                       read: (IntArray, Int) -> Unit): Boolean {
    var lastRow = -1
    val row = IntArray(width)
    return visibleCapture(mode, pixels, key, width, height) { x, y ->
        if (y != lastRow) {
            read(row, y)
            lastRow = y
        }
        row[x]
    }
}

// Window captures can be window-local. Only probes may accept that exact geometry.
internal inline fun visibleCapture(mode: CaptureMode, pixels: Boolean, key: WindowKey, width: Int, height: Int,
                                   pixel: (Int, Int) -> Int): Boolean {
    val local = !key.screen.fits(width, height)
    val frame = key.window
    if (local && (mode != CaptureMode.WINDOW || pixels || width != frame.right - frame.left ||
            height != frame.bottom - frame.top || width.toLong() * height > 16_777_216)) return false
    val x0 = if (local) frame.left else 0
    val y0 = if (local) frame.top else 0
    val r = key.bounds
    if (r.left < x0 || r.top < y0 || r.right - x0 > width || r.bottom - y0 > height) return false
    val ime = key.ime
    return visibleInterior(r.left, r.top, r.right, r.bottom) { x, y ->
        if (ime != null && x in ime.left until ime.right && y in ime.top until ime.bottom) null
        else pixel(x - x0, y - y0)
    }
}

// A successful capture can still be blank on either API. Compare relative intensity
// within the app, trimming isolated pixels so dark themes and sparse text work.
internal inline fun visibleInterior(left: Int, top: Int, right: Int, bottom: Int,
                                    pixel: (Int, Int) -> Int?): Boolean {
    val w = right - left
    val h = bottom - top
    if (w < 48 || h < 48) return false
    val histogram = IntArray(256)
    var samples = 0
    for (row in 0 until 64) {
        val y = top + h * (row + 8) / 80
        for (col in 0 until 64) {
            val p = pixel(left + w * (col + 8) / 80, y) ?: continue
            if (p ushr 24 < 240) continue
            histogram[maxOf(p shr 16 and 255, p shr 8 and 255, p and 255)]++
            samples++
        }
    }
    if (samples < 64) return false
    var low = 0
    var high = 255
    var below = 0
    var above = 0
    while (below + histogram[low] < 6) below += histogram[low++]
    while (above + histogram[high] < 6) above += histogram[high--]
    return high - low >= 8
}

internal inline fun <T> runWithSurfaceRetry(
    op: String, deadline: Long, now: () -> Long, hasPermit: () -> Boolean,
    beforeRetry: () -> Unit, runOnce: () -> T
): T {
    try {
        return runOnce()
    } catch (e: Rejected) {
        val transient = e.code == "not_ready" && when (e.detail) {
            "window_changed", "no_active_root", "node_recycled", "no_root_package" -> true
            else -> false
        }
        val reviewedTouch = (op == "tap" || op == "swipe") && e.code == "display_changed" &&
            e.detail == "surface_changed" && hasPermit()
        if ((!transient && !reviewedTouch) || now() + 300 >= deadline) throw e
    }
    beforeRetry()
    return runOnce()
}

internal fun TargetScreen.permits(request: TargetScreen?, current: TargetScreen) =
    matches(request) && matches(current)
internal val packagePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)*")

internal enum class Mode { LAN_HTTP, HTTPS, PINNED_HTTPS }

private fun localIPv4(host: String): Boolean {
    val parts = host.split('.')
    if (parts.size != 4) return false
    val octets = parts.map {
        val value = it.toIntOrNull() ?: return false
        if (value !in 0..255 || it != value.toString()) return false
        value
    }
    return when (octets[0]) {
        10, 127 -> true
        172 -> octets[1] in 16..31
        192 -> octets[1] == 168
        else -> false
    }
}

internal class Target(val origin: String, val pin: String? = null) {
    val mode: Mode
    val loopback: Boolean

    init {
        require(origin.all { it in '!'..'~' } && '%' !in origin)
        require(pin == null || pin.matches(Regex("[0-9a-f]{64}")))
        val uri = URI(origin)
        val host = requireNotNull(uri.host)
        require(uri.rawUserInfo == null && host != "0.0.0.0")
        require(uri.port == -1 || uri.port in 1..65535)
        require(origin == uri.scheme + "://" + host +
            (if (uri.port == -1) "" else ":" + uri.port))
        mode = when (uri.scheme) {
            "http" -> {
                require(pin == null && localIPv4(host))
                Mode.LAN_HTTP
            }
            "https" -> if (pin == null) Mode.HTTPS else Mode.PINNED_HTTPS
            else -> throw IllegalArgumentException()
        }
        loopback = mode == Mode.LAN_HTTP && host.startsWith("127.")
    }

    fun matches(der: ByteArray): Boolean {
        val pin = pin ?: return false
        val expected = pin.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        return MessageDigest.isEqual(expected, MessageDigest.getInstance("SHA-256").digest(der))
    }

    fun endpoint(route: String): URL {
        require(route in setOf("pair", "session", "poll", "result", "stop", "revoke"))
        return URL("$origin/agent/v1/$route")
    }

    fun canPair(trustedLan: Boolean) = mode != Mode.LAN_HTTP || trustedLan
}

internal class Invite(val target: Target, val code: String) {
    companion object {
        fun parse(raw: String): Invite {
            require(raw.length in 1..2048 && raw.startsWith("manoe://pair?"))
            require(raw.all { it in '!'..'~' } && '#' !in raw && raw.count { it == '?' } == 1)
            val parts = raw.substringAfter('?').split('&')
            require(parts.size in 2..3 && parts.all { '=' in it })
            val fields = parts.associate { it.substringBefore('=') to it.substringAfter('=', "") }
            require(fields.size == parts.size)
            require(fields.keys == setOf("url", "code") || fields.keys == setOf("url", "pin", "code"))
            val code = fields.getValue("code")
            require(secretPattern.matches(code))
            val url = URLDecoder.decode(fields.getValue("url"), "UTF-8")
            return Invite(Target(url, fields["pin"]), code)
        }
    }
}

internal class Ledger {
    private val seen = HashSet<String>()
    fun begin(id: String, timeoutMs: Any?, waitMs: Any?, sent: Long, received: Long): Long {
        check(idPattern.matches(id) && timeoutMs is Int && timeoutMs in 1..45000)
        check(waitMs is Int && waitMs in 0..19000 && received >= sent && sent >= 0)
        // Timestamps in ns. Round the round trip up and accept only the server's
        // floored idle interval. Charge both network directions against the budget.
        val rtt = (received - sent + 999999) / 1000000
        check(waitMs <= rtt && rtt <= 19000)
        val remaining = timeoutMs - (rtt - waitMs)
        check(remaining > 0)
        // End the session at capacity. Eviction would permit re-execution.
        check(seen.size < 16384 && seen.add(id))
        return received / 1000000 + remaining
    }
}

internal const val MAX_GESTURE_MS = 10_000
internal const val MAX_SWIPE_HOLD_MS = 500

internal fun gestureBudget(deadline: Long, now: Long, duration: Int): Long {
    require(duration in 1..(MAX_GESTURE_MS + MAX_SWIPE_HOLD_MS))
    val remaining = deadline - now
    check(remaining > duration + 100L)
    return minOf(remaining, duration + 1500L)
}

internal class PendingGesture {
    private val done = java.util.concurrent.CompletableFuture<Boolean>()
    fun complete(success: Boolean) = done.complete(success)
    fun rejectBeforeDispatch(error: Rejected) = done.completeExceptionally(error)
    fun await(timeout: Long) {
        try {
            check(done.get(timeout, java.util.concurrent.TimeUnit.MILLISECONDS))
        } catch (e: java.util.concurrent.ExecutionException) {
            throw (e.cause as? Rejected ?: e)
        }
    }
}

internal fun replacement(old: String, start: Int, end: Int, text: String, clear: Boolean): String? {
    if (text.length > 16384) return null
    if (clear) return text
    // On Android 11+, empty/hint-only EditTexts frequently report selection (-1, -1).
    if (old.isEmpty() && ((start == -1 && end == -1) || (start == 0 && end == 0))) return text
    fun boundary(i: Int) = i in 0..old.length && !(i > 0 && i < old.length &&
        Character.isSurrogatePair(old[i - 1], old[i]))
    if (!boundary(start) || !boundary(end) || old.length > 65536) return null
    return old.replaceRange(minOf(start, end), maxOf(start, end), text)
}

private val protectedPackageFragments = arrayOf(
    "permissioncontroller", "packageinstaller", "systemui", "keyguard", "credential",
    "authenticator", "password", "securitycenter", "biometric", "keychain", "wallet",
    "com.google.android.gms", "com.android.vending"
)

internal fun protectedPackage(pkg: String, policy: SecurityPolicy = SecurityPolicy.BALANCED): Boolean {
    val p = pkg.lowercase()
    if (p == "io.manoe.agent") return true
    if (policy == SecurityPolicy.FULL_ACCESS) return false
    if (policy == SecurityPolicy.BALANCED && isSystemUiPackage(p)) return false
    return p == "android" || p == "settings" || p.startsWith("settings.") ||
        p.endsWith(".settings") || ".settings." in p || protectedPackageFragments.any { it in p }
}

internal fun safeDiagnosticPackage(pkg: String): String {
    val p = pkg.lowercase()
    if (!packagePattern.matches(pkg)) return "redacted"
    val nonSensitivePrefixes = listOf(
        "android", "com.android.", "com.google.android.", "com.miui.", "com.xiaomi.",
        "com.lbe.", "io.manoe."
    )
    val privateHints = listOf("password", "wallet", "authenticator", "keychain", "credential", "bank")
    return if (nonSensitivePrefixes.any { p == it || p.startsWith(it) } &&
        privateHints.none { it in p }) pkg else "redacted"
}

internal fun hasAsciiToken(label: String, token: String): Boolean {
    if (label.isEmpty() || token.isEmpty()) return false
    var start = 0
    for (i in label.indices) {
        val c = label[i]
        val separator = !c.isLetterOrDigit()
        if (!separator) {
            if (i == start) continue
            val prev = label[i - 1]
            if (prev.isDigit() == c.isDigit() && !(c.isUpperCase() && (prev.isLowerCase() ||
                    prev.isUpperCase() && i + 1 < label.length && label[i + 1].isLowerCase()))) continue
        }
        if (i - start == token.length && label.regionMatches(start, token, 0, token.length, true)) return true
        start = if (separator) i + 1 else i
    }
    return label.length - start == token.length && label.regionMatches(start, token, 0, token.length, true)
}

private val sensitiveTerms = arrayOf(
    "password", "passcode", "passkey", "credential", "permission", "grantpermissions",
    "biometric", "keyguard", "confirmdevice", "twofactor", "verification code", "one-time code",
    "login", "signin", "sign in", "authorize", "授权请求", "允许访问", "密码", "口令", "验证码", "权限请求", "指纹验证", "安全验证"
)

internal fun sensitive(label: String): Boolean = label.isNotEmpty() &&
    (hasAsciiToken(label, "otp") || sensitiveTerms.any { label.contains(it, ignoreCase = true) })

internal fun isSensitiveInputNode(
    isPassword: Boolean,
    passwordInputType: Boolean,
    accessibilityDataSensitive: Boolean,
    supportsTextInput: Boolean,
    hasChildren: Boolean,
    resourceId: String,
    className: String,
    hintText: String,
    policy: SecurityPolicy
): Boolean {
    if (isPassword || passwordInputType) return true
    if (accessibilityDataSensitive && (supportsTextInput || !hasChildren)) return true
    if (policy == SecurityPolicy.FULL_ACCESS) return false
    if (!supportsTextInput) return false
    return sensitive(resourceId) || sensitive(className) || sensitive(hintText)
}

internal fun shouldMaskNodeBounds(
    nodeBounds: Frame,
    screenWidth: Int,
    screenHeight: Int,
    explicitPassword: Boolean
): Boolean {
    if (nodeBounds.isEmpty) return false
    if (explicitPassword) return true
    val screenArea = screenWidth.toLong() * screenHeight.toLong()
    if (screenArea <= 0L) return false
    return nodeBounds.area * 100L <= screenArea * 40L
}

private val dialogTerms = arrayOf(
    "grantpermissions", "confirmdevice", "biometric", "keyguard",
    "授权请求", "允许访问", "权限请求", "指纹验证", "安全验证"
)

internal fun explicitSensitiveDialog(label: String): Boolean =
    label.isNotEmpty() && dialogTerms.any { label.contains(it, ignoreCase = true) }

// Shared address space (100.64.0.0/10) used by Tailscale and some carriers.
internal fun isSharedIpv4(bytes: ByteArray): Boolean =
    bytes.size == 4 && bytes[0].toInt() == 100 && bytes[1].toInt() in 64..127

internal fun isTunnelAddress(iface: String, bytes: ByteArray): Boolean =
    isSharedIpv4(bytes) && listOf("tun", "tailscale", "wg", "utun").any { iface.startsWith(it, ignoreCase = true) }

internal enum class HudMode { HIDDEN, RUNNING, HANDOVER }

internal fun hudMode(enabled: Boolean, waitingUser: Boolean) = when {
    waitingUser -> HudMode.HANDOVER
    enabled -> HudMode.RUNNING
    else -> HudMode.HIDDEN
}

/**
 * Pick a clamped screen coordinate for the floating HUD card that does not intersect [avoid],
 * preferring top/bottom edges and minimal movement. Returns null when no safe slot exists
 * (caller should temporarily hide the card for the gesture).
 */
internal fun findHudDodgePosition(
    currentX: Int,
    currentY: Int,
    cardW: Int,
    cardH: Int,
    minX: Int,
    maxX: Int,
    minY: Int,
    maxY: Int,
    avoid: Frame
): Pair<Int, Int>? {
    if (cardW <= 0 || cardH <= 0 || minX > maxX || minY > maxY) return null
    val curX = currentX.coerceIn(minX, maxX)
    val curY = currentY.coerceIn(minY, maxY)
    val centerX = (minX + maxX) / 2
    val midY = (minY + maxY) / 2
    val aboveY = (avoid.top - cardH).coerceIn(minY, maxY)
    val belowY = avoid.bottom.coerceIn(minY, maxY)
    val leftX = (avoid.left - cardW).coerceIn(minX, maxX)
    val rightX = avoid.right.coerceIn(minX, maxX)
    val candidates = linkedSetOf(
        curX to minY,
        curX to maxY,
        centerX to minY,
        centerX to maxY,
        minX to curY,
        maxX to curY,
        minX to minY,
        maxX to minY,
        minX to maxY,
        maxX to maxY,
        leftX to curY,
        rightX to curY,
        curX to aboveY,
        curX to belowY,
        centerX to midY,
        minX to midY,
        maxX to midY
    )
    var best: Pair<Int, Int>? = null
    var bestScore = Long.MAX_VALUE
    for ((x, y) in candidates) {
        val box = Frame(x, y, x + cardW, y + cardH)
        if (box.intersect(avoid) != null) continue
        // Always prefer top/bottom edge slots over mid-screen parking when an edge slot is free.
        val edgePenalty = if (y == minY || y == maxY) 0L else 100_000_000L
        val dx = (x - curX).toLong()
        val dy = (y - curY).toLong()
        val score = edgePenalty + dx * dx + dy * dy
        if (score < bestScore) {
            bestScore = score
            best = x to y
        }
    }
    return best
}

internal data class ServerConfig(
    val port: Int = 18080,
    val bindAll: Boolean = true,
    val autoStart: Boolean = true,
    val keepOnLock: Boolean = true
) {
    val bindHost: String get() = if (bindAll) "0.0.0.0" else "127.0.0.1"
    val validPort: Boolean get() = port in 1024..65535
}

internal data class PermissionStatus(
    val accessibility: Boolean,
    val notifications: Boolean,
    val batteryUnrestricted: Boolean,
    val camera: Boolean = false,
    val hasCamera: Boolean = false
) {
    val coreReady get() = accessibility && notifications
    val missingCore: List<String> get() = buildList {
        if (!accessibility) add("无障碍服务")
        if (!notifications) add("前台通知")
    }
}

internal data class ToolAvailability(
    val name: String,
    val summary: String,
    val available: Boolean,
    val requirement: String
)

internal fun evaluateTools(
    perms: PermissionStatus,
    policy: SecurityPolicy,
    caps: List<String>
): List<ToolAvailability> {
    val ready = perms.coreReady
    val requirement = when {
        !perms.accessibility && !perms.notifications -> "需开启无障碍服务和前台通知"
        !perms.accessibility -> "需开启无障碍服务"
        !perms.notifications -> "需开启前台通知"
        else -> "已就绪"
    }
    val keySummary = when (policy) {
        SecurityPolicy.BALANCED -> "系统按键（home/back/recent/通知栏；支持 home/back 脱困）"
        SecurityPolicy.FULL_ACCESS -> "系统按键（home/back/recent/通知栏；full-access 全面放行）"
    }
    val appHint = if (perms.batteryUnrestricted) "应用列表、前台查询与打开应用"
    else "应用列表、前台查询与打开应用（建议关闭电池优化并允许后台弹出界面）"
    return listOf(
        ToolAvailability("device_list / device_info", "设备状态、分辨率、安全策略与能力清单", ready && "info" in caps, requirement),
        ToolAvailability("screenshot", "脱敏截屏、T/V/R 精准标注、0-1000 网格与多档压图", ready && "screenshot" in caps, requirement),
        ToolAvailability("ui_tree / find / wait_for", "紧凑控件树、选择器/XPath 查找与条件等待", ready && "tree" in caps, requirement),
        ToolAvailability("click / swipe / batch", "点击、长按、双击、滑动、norm1000 与多步批处理", ready && "tap" in caps && "swipe" in caps, requirement),
        ToolAvailability("input_text", "焦点输入框文字输入（密码框受保护）", ready && "input" in caps, requirement),
        ToolAvailability("key", keySummary, ready && "key" in caps, requirement),
        ToolAvailability("app (list/current/info/open)", appHint, ready && "apps" in caps && "open" in caps, requirement),
    )
}
