package io.droidbox.agent

import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.security.MessageDigest

internal val secretPattern = Regex("[A-Za-z0-9_-]{43}")
internal val idPattern = Regex("[a-f0-9]{32}")

internal fun sessionCapabilities(sdk: Int): List<String> {
    require(sdk >= 30)
    return listOf("info", "tree", "screenshot", "apps", "tap", "swipe", "input", "key", "open")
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

// Only redundant foreground metadata reads can share a check. Never authorize content
// or an action from an earlier capture, even if the app has kept the same window.
internal data class WindowKey(val screen: TargetScreen, val id: Int, val generation: Long,
                              val bounds: String, val ime: String?)

internal class ForegroundCheck(val window: WindowKey, val time: Long) {
    fun fresh(current: WindowKey, now: Long) = window == current && now - time in 0L..1500L
    fun reusable(op: String, current: WindowKey, now: Long) =
        op == "info" && fresh(current, now) && now - time <= 600L
}

internal fun acceptsWindow(pkg: String, op: String, dashboardFocused: Boolean) =
    if (pkg == "io.droidbox.agent") dashboardFocused && (op == "open" || op == "info")
    else !protectedPackage(pkg)

internal fun captureWait(last: Long, now: Long, deadline: Long, retry: Boolean): Long? {
    val wait = maxOf(0L, last + (if (retry) 600 else 400) - now)
    return wait.takeIf { now + it + 50 < deadline }
}

// Some pre-34 devices return a successful capture with a black app layer. Sample only
// the inset app interior, never use system bars, the IME or a single bright dot as proof.
internal inline fun visibleInterior(left: Int, top: Int, right: Int, bottom: Int,
                                    pixel: (Int, Int) -> Int?): Boolean {
    val w = right - left
    val h = bottom - top
    if (w < 48 || h < 48) return false
    var variedRows = 0
    for (row in 0 until 48) {
        val y = top + h * (row + 6) / 60
        var low = 255
        var high = 0
        for (col in 0 until 48) {
            val p = pixel(left + w * (col + 6) / 60, y) ?: continue
            if (p ushr 24 < 240) continue
            val luminance = ((p shr 16 and 255) + 2 * (p shr 8 and 255) + (p and 255)) / 4
            low = minOf(low, luminance)
            high = maxOf(high, luminance)
        }
        if (high - low >= 20 && ++variedRows >= 3) return true
    }
    return false
}

internal fun expected(fields: Map<String, Any>): TargetScreen {
    require(fields.keys == setOf("package", "width", "height", "rotation"))
    return TargetScreen(fields["package"] as? String ?: throw IllegalArgumentException(),
        fields["width"] as? Int ?: throw IllegalArgumentException(),
        fields["height"] as? Int ?: throw IllegalArgumentException(),
        fields["rotation"] as? Int ?: throw IllegalArgumentException())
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
            require(raw.length in 1..2048 && raw.startsWith("droidbox://pair?"))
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

internal fun gestureBudget(deadline: Long, now: Long, duration: Int): Long {
    require(duration in 1..10000)
    val remaining = deadline - now
    check(remaining > duration + 100L)
    return minOf(remaining, duration + 1500L)
}

internal class PendingGesture {
    private val done = java.util.concurrent.CompletableFuture<Boolean>()
    fun complete(success: Boolean) = done.complete(success)
    fun await(timeout: Long) {
        check(done.get(timeout, java.util.concurrent.TimeUnit.MILLISECONDS))
    }
}

internal fun replacement(old: String, start: Int, end: Int, text: String, clear: Boolean): String? {
    if (text.length > 16384) return null
    if (clear) return text
    fun boundary(i: Int) = i in 0..old.length && !(i > 0 && i < old.length &&
        Character.isSurrogatePair(old[i - 1], old[i]))
    if (!boundary(start) || !boundary(end) || old.length > 65536) return null
    return old.replaceRange(minOf(start, end), maxOf(start, end), text)
}

internal fun protectedPackage(pkg: String): Boolean {
    val p = pkg.lowercase()
    return p == "android" || p == "io.droidbox.agent" || "settings" in p.split('.') ||
        listOf("permissioncontroller", "packageinstaller", "systemui", "keyguard", "credential",
            "authenticator", "password", "securitycenter", "biometric", "keychain", "wallet",
            "com.google.android.gms", "com.android.vending").any { it in p }
}

internal fun sensitive(label: String): Boolean = listOf(
    "password", "passcode", "passkey", "credential", "permission", "grantpermissions",
    "biometric", "keyguard", "confirmdevice", "twofactor", "verification code", "one-time code",
    "otp", "login", "signin", "sign in", "authorize", "授权请求", "允许访问", "密码", "口令", "验证码", "权限请求", "指纹验证", "安全验证"
).any { label.contains(it, ignoreCase = true) }
