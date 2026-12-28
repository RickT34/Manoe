package io.droidbox.agent

fun main() {
    checkWindowGuards()
    checkStandaloneMcp()
    fun rejects(action: () -> Unit) = check(runCatching(action).isFailure)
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
    check(screen.contains(719, 1279) && !screen.contains(720, 1) && !screen.contains(-1, 0))
    check(screen.fits(720, 1280) && !screen.fits(1280, 720))
    check(replacement("左右", 1, 1, "中", false) == "左中右")
    check(replacement("abc", 2, 1, "1", false) == "a1c")
    check(replacement("abc", -1, -1, "", true) == "")
    check(replacement("a\uD83D\uDE00b", 2, 2, "z", false) == null)
    check(replacement("text", -1, -1, "x", false) == null)
    check(protectedPackage("com.google.android.permissioncontroller") && protectedPackage("io.droidbox.agent"))
    check(sensitive("ConfirmPassword") && sensitive("验证码") && !sensitive("Search"))
    println("All DroidBox Standalone MCP JVM tests passed")
}
