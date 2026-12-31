package io.manoe.agent

import io.manoe.agent.core.device.policy.TargetScreen
import io.manoe.agent.core.device.policy.permits
import io.manoe.agent.core.device.policy.protectedPackage
import io.manoe.agent.core.device.policy.replacement
import io.manoe.agent.core.device.policy.sensitive

fun main() {
    checkWindowGuards()
    checkStandaloneMcp()
    fun rejects(action: () -> Unit) = check(runCatching(action).isFailure)
    checkDeviceProfiles()
    checkSurfaceRetry()
    checkVisionThresholds()
    val screen = TargetScreen("test.app", 720, 1280, 0)
    check(screen.matches(screen.copy()) && !screen.matches(null))
    check(screen.permits(screen.copy(), screen) && !screen.permits(null, screen))
    for (changed in listOf(screen.copy(pkg = "test.another"), screen.copy(width = 721),
        screen.copy(height = 1279), screen.copy(rotation = 1))) {
        check(!screen.permits(changed, screen))
        check(!screen.permits(screen, changed))
    }
    rejects { screen.copy(rotation = 4) }
    rejects { screen.copy(width = 0) }
    rejects { screen.copy(pkg = "") }
    check(screen.contains(719, 1279) && !screen.contains(720, 1) && !screen.contains(-1, 0))
    check(screen.fits(720, 1280) && !screen.fits(1280, 720))
    check(replacement("左右", 1, 1, "中", false) == "左中右")
    check(replacement("abc", 2, 1, "1", false) == "a1c")
    check(replacement("abc", -1, -1, "", true) == "")
    check(replacement("a\uD83D\uDE00b", 2, 2, "z", false) == null)
    check(replacement("text", -1, -1, "x", false) == null)
    check(protectedPackage("com.google.android.permissioncontroller") && protectedPackage("io.manoe.agent"))
    check(sensitive("ConfirmPassword") && sensitive("验证码") && !sensitive("Search"))
    println("All Manoe Standalone MCP JVM tests passed")
}
