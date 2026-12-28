package io.droidbox.agent

import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest

internal val secretPattern = Regex("[A-Za-z0-9_-]{43}")
internal val idPattern = Regex("[a-f0-9]{32}")

internal class TargetScreen(val pkg: String, val width: Int, val height: Int, val rotation: Int) {
    init {
        require(packagePattern.matches(pkg) && width in 1..16384 && height in 1..16384 && rotation in 0..3)
    }

    fun matches(other: TargetScreen?) = other != null && pkg == other.pkg &&
        width == other.width && height == other.height && rotation == other.rotation

    fun contains(x: Int, y: Int) = x in 0 until width && y in 0 until height
    fun fits(w: Int, h: Int) = w == width && h == height && w.toLong() * h <= 16_777_216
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

internal class Target(val origin: String, val pin: String) {
    init {
        require(pin.matches(Regex("[0-9a-f]{64}")))
        val uri = URI(origin)
        require(uri.scheme == "https" && uri.host != null && uri.rawUserInfo == null)
        require(uri.port == -1 || uri.port in 1..65535)
        require('%' !in origin && origin == "https://" + uri.host +
            (if (uri.port == -1) "" else ":" + uri.port))
    }

    fun matches(der: ByteArray): Boolean {
        val expected = pin.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        return MessageDigest.isEqual(expected, MessageDigest.getInstance("SHA-256").digest(der))
    }
}

internal class Invite(val target: Target, val code: String) {
    companion object {
        fun parse(raw: String): Invite {
            require(raw.length in 1..2048 && raw.startsWith("droidbox://pair?"))
            require(raw.all { it in '!'..'~' } && '#' !in raw && raw.count { it == '?' } == 1)
            val parts = raw.substringAfter('?').split('&')
            require(parts.size == 3)
            val fields = parts.associate { it.substringBefore('=') to it.substringAfter('=', "") }
            require(fields.keys == setOf("url", "pin", "code"))
            val code = fields.getValue("code")
            require(secretPattern.matches(code))
            val url = URLDecoder.decode(fields.getValue("url"), "UTF-8")
            return Invite(Target(url, fields.getValue("pin")), code)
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
    return p == "android" || p == "io.droidbox.agent" ||
        listOf("permissioncontroller", "packageinstaller", "systemui", "keyguard", "credential",
            "authenticator", "password", "securitycenter", "biometric", "keychain", "wallet",
            "settings", "com.google.android.gms", "com.android.vending").any { it in p }
}

internal fun sensitive(label: String): Boolean = listOf(
    "password", "passcode", "passkey", "credential", "permission", "grantpermissions",
    "biometric", "keyguard", "confirmdevice", "twofactor", "verification code", "one-time code",
    "otp", "login", "signin", "sign in", "密码", "口令", "验证码", "权限请求", "指纹验证", "安全验证"
).any { label.contains(it, ignoreCase = true) }
