package io.droidbox.agent

import java.net.URLEncoder
import java.security.MessageDigest

fun main() {
    fun rejects(action: () -> Unit) = check(runCatching(action).isFailure)
    val der = byteArrayOf(1,2,3)
    val pin = MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }
    val code = "a".repeat(43)
    fun link(host: String) = "droidbox://pair?url=" + URLEncoder.encode(host, "UTF-8") + "&pin=$pin&code=$code"
    val valid = link("https://192.0.2.1:8000")
    val target = Invite.parse(valid).target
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
    check(ledger.begin(id, 100, 40) == 140L)
    rejects { ledger.begin(id, 200, 50) }
    rejects { ledger.begin("c".repeat(32), 0, 50) }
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
    println("Pairing, dispatch, focus, privacy and replay tests passed")
}
