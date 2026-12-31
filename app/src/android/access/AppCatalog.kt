package io.manoe.agent.access

import android.content.Intent
import android.graphics.*
import android.os.*
import android.view.Display
import io.manoe.agent.Bridge
import io.manoe.agent.core.device.policy.Rejected
import io.manoe.agent.core.device.policy.WIN_APPLICATION
import io.manoe.agent.core.device.policy.packagePattern
import io.manoe.agent.core.device.policy.protectedPackage
import io.manoe.agent.core.device.policy.requireSafe

internal fun Bridge.catalogEntries(): List<Bridge.CatalogEntry> {
    val policy = agent.policy
    val now = SystemClock.elapsedRealtime()
    cachedCatalog?.let { (cachedPolicy, ts, list) ->
        if (cachedPolicy == policy && now - ts in 0L..30_000L) return list
    }
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val launchable = linkedMapOf<String, Bridge.CatalogEntry>()
    for (item in packageManager.queryIntentActivities(intent, 0)) {
        val activity = item.activityInfo
        val pkg = activity.packageName
        if (!activity.exported || !activity.enabled || protectedPackage(pkg, policy) || !packagePattern.matches(pkg)) continue
        if (pkg in launchable) continue
        val label = runCatching { item.loadLabel(packageManager).toString() }.getOrDefault(pkg).take(256)
        val launchIntent = Intent.makeMainActivity(android.content.ComponentName(pkg, activity.name))
        launchable[pkg] = Bridge.CatalogEntry(pkg, label, launchIntent)
        if (launchable.size >= 2048) break
    }
    val list = launchable.values.toList()
    cachedCatalog = Triple(policy, now, list)
    return list
}

internal fun Bridge.catalogIntent(pkg: String): Intent? =
    catalogEntries().firstOrNull { it.pkg == pkg }?.intent


internal fun Bridge.listApps(live: () -> Unit): List<Pair<String, String>> {
    live()
    return catalogEntries().map { it.pkg to it.label }
}

// Only confirm an already requested app. No screenshot or protected window data.
internal fun Bridge.matchesForegroundApp(pkg: String): Boolean {
    if (!agent.unlocked() || protectedPackage(pkg, agent.policy)) return false
    val root = rootInActiveWindow ?: return false
    return root.packageName?.toString() == pkg && windows.any {
        it.id == root.windowId && it.isFocused && it.isActive && it.type == WIN_APPLICATION &&
            it.displayId == Display.DEFAULT_DISPLAY && !it.isInPictureInPictureMode
    }
}

internal fun Bridge.launchApp(pkg: String, live: () -> Unit) {
    live()
    requireSafe(packagePattern.matches(pkg) && !protectedPackage(pkg, agent.policy), "protected_package")
    val intent = catalogIntent(pkg) ?: throw Rejected("unsupported")
    surface(op = "open")
    live()
    invalidateWindow()
    startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
}
