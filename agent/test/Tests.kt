package io.droidbox.agent

import java.net.URLEncoder
import java.security.MessageDigest
import java.nio.ByteBuffer
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter

private fun decodeQr(text: String, turns: Int = 0, inverted: Boolean = false): String? {
    val size = 456
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
    repeat(turns) { matrix.rotate90() }
    val stride = size + 32
    val buffer = ByteBuffer.allocate(5 + stride * (size - 1) + size)
    for (y in 0 until size) for (x in 0 until size) {
        val dark = matrix[x, y] xor inverted
        buffer.put(5 + y * stride + x, (if (dark) 16 else 235).toByte())
    }
    buffer.position(5)
    return readQr(luminance(buffer, size, size, stride), size, size)
}

fun main() {
    checkHttpPost()
    checkPreviewGeometry()
    checkWindowGuards()
    fun rejects(action: () -> Unit) = check(runCatching(action).isFailure)
    val der = byteArrayOf(1,2,3)
    val pin = MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }
    val code = "a".repeat(43)
    fun link(host: String) = "droidbox://pair?url=" + URLEncoder.encode(host, "UTF-8") + "&pin=$pin&code=$code"
    val valid = link("https://192.0.2.1:8000")
    val target = Invite.parse(valid).target
    check(target.mode == Mode.PINNED_HTTPS && target.canPair(false))
    fun direct(host: String) = link(host).replace("&pin=$pin", "")
    val modes = mapOf(
        "http://192.168.0.12:8080" to Mode.LAN_HTTP, "http://10.1.2.3" to Mode.LAN_HTTP,
        "http://172.16.0.1" to Mode.LAN_HTTP, "http://172.31.254.2:65535" to Mode.LAN_HTTP,
        "http://127.0.0.1:18080" to Mode.LAN_HTTP, "https://proxy.example.org" to Mode.HTTPS,
        "https://proxy.example.org:8443" to Mode.HTTPS, "https://[2001:db8::1]" to Mode.HTTPS
    )
    for ((host, mode) in modes) {
        val parsed = Invite.parse(checkNotNull(decodeQr(direct(host))))
        check(parsed.target.origin == host && parsed.target.mode == mode && parsed.code == code)
        check(parsed.target.pin == null && !parsed.target.matches(der))
        check(parsed.target.canPair(true))
        check(parsed.target.canPair(false) == (mode == Mode.HTTPS))
        check(parsed.target.loopback == host.startsWith("http://127."))
        for (path in listOf("pair", "session", "poll", "result", "stop", "revoke"))
            check(parsed.target.endpoint(path).toString() == "$host/agent/v1/$path")
    }
    rejects { target.endpoint("../ui/") }
    rejects { target.endpoint("poll?url=http://example.org") }
    for (bad in listOf("https://user@proxy.example.org", "https://0.0.0.0",
        "http://0.0.0.0", "http://localhost", "http://127.1", "http://2130706433",
        "http://10.0.0.01", "http://10.0.1", "http://10.0.0.256", "http://10.0.0.1.",
        "http://172.15.1.1", "http://172.32.0.1", "http://192.169.1.1", "http://8.8.8.8",
        "http://169.254.169.254", "http://192.168.1.1.example.org", "http://[::1]",
        "http://0x0a.1.2.3", "http://10.0.0.1:80@public.example.org", "http://10.0.0.1/ui/",
        "http://10.0.0.1?x", "http://10.0.0.1#x", "http://10.0.0.1:0", "http://10.0.0.1:65536",
        "http://10.0.0.1\\@host", "ftp://10.0.0.1")) {
        rejects { Invite.parse(direct(bad)) }
    }
    rejects { Invite.parse(link("http://10.0.0.1")) }
    rejects { Invite.parse(valid.replace(pin, "")) }
    rejects { Invite.parse(direct("https://example.org") + "&code=$code") }
    rejects { Invite.parse(direct("http://192.168.1.1") + "&other=x") }
    val realFormat = valid.replace("a".repeat(43), "bZ-_".repeat(10) + "YQw")
    for (turn in 0..3) for (inverted in listOf(true, false)) {
        val text = decodeQr(realFormat, turn, inverted)
        check(text == realFormat)
        val scan = Invite.parse(text)
        check(scan.target.origin == target.origin && scan.target.pin == pin && scan.code == realFormat.takeLast(43))
    }
    check(readQr(ByteArray(640 * 480), 640, 480) == null)
    rejects { luminance(ByteBuffer.allocate(10), 4, 4, 4) }
    for (invalid in listOf("https://example.org", link("http://localhost"), valid + "#foo",
            valid.replace("pair?", "pair/path?"), valid.replace("pair?", "pair:80?"),
            valid.replace("pin=", "url="), valid.replace("pair?", "pair@other?"),
            valid.replace("%3A", "%XX"), valid.replace("code=", "code=\n"))) {
        val raw = decodeQr(invalid)
        check(raw == invalid)
        rejects { Invite.parse(raw) }
    }
    check(target.matches(der) && !target.matches(byteArrayOf(3,2,1)))
    for (bad in listOf("http://host", "https://u@host", "https://host/a", "https://host/",
        "https://host:0", "https://host:99999", "https://host?x", "https://host#x", "https://host%2fpath")) {
        rejects { Invite.parse(link(bad)) }
    }
    rejects { Invite.parse(valid + "&pin=$pin") }
    rejects { Invite.parse(valid.dropLast(1)) }
    rejects { Invite.parse(valid.replace(pin, pin.uppercase())) }
    val ledger = Ledger()
    val id = "b".repeat(32)
    check(ledger.begin(id, 100, 12000, 40000000L, 12051000001L) == 12139L)
    rejects { ledger.begin(id, 200, 0, 0, 1) }
    for (wait in listOf(null, -1, 12.0, "1", 1000))
        rejects { Ledger().begin(id, 100, wait, 0, 5000000L) }
    rejects { Ledger().begin(id, 5, 0, 0, 4999999L) }
    rejects { Ledger().begin(id, 0, 0, 0, 1) }
    rejects { gestureBudget(1500, 1000, 500) }
    rejects { gestureBudget(1500, 1600, 50) }
    check(gestureBudget(1601, 1000, 500) == 601L)
    val cancel = PendingGesture()
    check(cancel.complete(false) && !cancel.complete(true))
    rejects { cancel.await(30) }
    rejects { PendingGesture().await(1) }
    val pending = PendingGesture()
    val callback = Thread { Thread.sleep(15); pending.complete(true) }
    callback.start()
    pending.await(1000)
    check(!pending.complete(false))
    val fields = mapOf("package" to "test.app", "width" to 720, "height" to 1280, "rotation" to 0)
    val screen = expected(fields)
    check(screen.matches(expected(fields)) && !screen.matches(null))
    check(screen.permits(expected(fields), screen) && !screen.permits(null, screen))
    for (k in fields.keys) rejects { expected(fields - k) }
    for ((key, value) in mapOf("package" to "test.another", "width" to 721, "height" to 1279, "rotation" to 1)) {
        val changed = expected(fields + (key to value))
        check(!screen.permits(changed, screen))
        check(!screen.permits(expected(fields), changed))
    }
    rejects { expected(fields + ("rotation" to "0")) }
    rejects { expected(fields + ("width" to 0)) }
    rejects { expected(fields + ("extra" to 1)) }
    check(screen.contains(719,1279) && !screen.contains(720,1) && !screen.contains(-1,0))
    check(screen.fits(720,1280) && !screen.fits(1280,720))
    check(replacement("左右", 1, 1, "中", false) == "左中右")
    check(replacement("abc", 2, 1, "1", false) == "a1c")
    check(replacement("abc", -1, -1, "", true) == "")
    check(replacement("a\uD83D\uDE00b", 2, 2, "z", false) == null)
    check(replacement("text", -1, -1, "x", false) == null)
    check(protectedPackage("com.google.android.permissioncontroller") && protectedPackage("io.droidbox.agent"))
    check(sensitive("ConfirmPassword") && sensitive("验证码") && !sensitive("Search"))
    println("Offline QR, LAN HTTP, proxy and pinned HTTPS, dispatch, focus, privacy and replay tests passed")
}
