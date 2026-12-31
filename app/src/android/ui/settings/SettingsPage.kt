package io.manoe.agent

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import java.io.File
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Date
import java.util.Locale

internal fun Dashboard.renderSettingsPage(
    perms: PermissionStatus,
    policy: SecurityPolicy,
    cfg: ServerConfig,
    active: Boolean,
    aiRunning: Boolean
) {
    settingsColumn.removeAllViews()
    val locked = active || aiRunning

    // Card 1: Permissions
    val permCard = kit.card()
    val readyCount = (if (perms.accessibility) 1 else 0) + (if (perms.notifications) 1 else 0)
    permCard.addView(
        kit.sectionHeader(
            "权限与运行",
            kit.pill(
                "$readyCount/2 必需",
                if (perms.coreReady) Palette.EMERALD_BG else Palette.AMBER_BG,
                if (perms.coreReady) Palette.EMERALD else Palette.AMBER
            ).root
        )
    )
    permCard.addView(
        kit.actionRow(
            iconName = "ic_accessibility",
            iconTint = if (perms.accessibility) Palette.EMERALD else Palette.CRIMSON,
            iconBg = if (perms.accessibility) Palette.EMERALD_BG else Palette.CRIMSON_BG,
            title = "无障碍服务（必需）",
            subtitle = "读取屏幕控件树并执行点击、滑动与输入",
            badgeText = if (perms.accessibility) "已连接" else "去开启",
            badgeBg = if (perms.accessibility) Palette.EMERALD_BG else Palette.CRIMSON_BG,
            badgeFg = if (perms.accessibility) Palette.EMERALD else Palette.CRIMSON
        ) { openSettings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
        kit.lpMatchWrap(10)
    )
    permCard.addView(
        kit.actionRow(
            iconName = "ic_bell",
            iconTint = if (perms.notifications) Palette.EMERALD else Palette.CRIMSON,
            iconBg = if (perms.notifications) Palette.EMERALD_BG else Palette.CRIMSON_BG,
            title = "前台通知（必需）",
            subtitle = "执行任务时可随时从通知栏一键叫停",
            badgeText = if (perms.notifications) "已开启" else "去开启",
            badgeBg = if (perms.notifications) Palette.EMERALD_BG else Palette.CRIMSON_BG,
            badgeFg = if (perms.notifications) Palette.EMERALD else Palette.CRIMSON
        ) { notificationSettings() },
        kit.lpMatchWrap(8)
    )
    permCard.addView(
        kit.actionRow(
            iconName = "ic_battery",
            iconTint = if (perms.batteryUnrestricted) Palette.EMERALD else Palette.AMBER,
            iconBg = if (perms.batteryUnrestricted) Palette.EMERALD_BG else Palette.AMBER_BG,
            title = "电池优化（推荐）",
            subtitle = "关闭省电限制，防止后台冻结本地 MCP 服务",
            badgeText = if (perms.batteryUnrestricted) "无限制" else "建议调整",
            badgeBg = if (perms.batteryUnrestricted) Palette.EMERALD_BG else Palette.AMBER_BG,
            badgeFg = if (perms.batteryUnrestricted) Palette.EMERALD else Palette.AMBER
        ) { openSettings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), appDetailsIntent()) },
        kit.lpMatchWrap(8)
    )
    permCard.addView(autoStartRow(), kit.lpMatchWrap(8))
    permCard.addView(
        kit.button("打开应用详情（允许受限设置）", Palette.SURFACE_ALT, Palette.EMERALD, "ic_settings", Palette.BORDER_BRIGHT, 42, true) {
            openSettings(appDetailsIntent())
        },
        kit.lpMatchWrap(10)
    )
    settingsColumn.addView(permCard, kit.lpMatchWrap(0))

    // Card 2: Security Policy
    val polCard = kit.card()
    val polTrailing = if (locked) {
        kit.pill("运行中锁定", Palette.AMBER_BG, Palette.AMBER).root
    } else {
        kit.pill("仅本机可改", Palette.SURFACE_ALT, Palette.TEXT_SECONDARY).root
    }
    polCard.addView(kit.sectionHeader("安全策略", polTrailing))
    if (locked) {
        polCard.addView(
            kit.text("MCP 服务或 AI 任务运行中已锁定策略，停止后可切换。", 12.5f, Palette.AMBER),
            kit.lpMatchWrap(6)
        )
    }
    for (p in SecurityPolicy.entries) {
        val selected = p == policy
        val isFull = p == SecurityPolicy.FULL_ACCESS
        val tint = when {
            selected && isFull -> Palette.CRIMSON
            selected -> Palette.EMERALD
            else -> Palette.TEXT_MUTED
        }
        val bg = when {
            selected && isFull -> Palette.CRIMSON_BG
            selected -> Palette.EMERALD_BG
            else -> Palette.SURFACE_ALT
        }
        val stroke = when {
            selected && isFull -> Palette.CRIMSON
            selected -> Palette.EMERALD_DARK
            else -> Palette.BORDER
        }
        val tag = when (p) {
            SecurityPolicy.BALANCED -> "默认"
            SecurityPolicy.FULL_ACCESS -> "高风险"
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = kit.dp(50)
            setPadding(kit.dp(12), kit.dp(10), kit.dp(12), kit.dp(10))
            isClickable = !locked
            isFocusable = !locked
            background = if (!locked) kit.ripple(bg, 12, stroke, 1) else kit.shape(bg, 12, stroke, 1)
            addView(kit.icon(if (isFull) "ic_shield_alert" else "ic_shield_check", 19, tint))
            addView(
                kit.text(policyLabel(p), 14f, if (selected) Palette.TEXT_PRIMARY else Palette.TEXT_SECONDARY, bold = selected),
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = kit.dp(10) }
            )
            addView(
                kit.pill(
                    tag,
                    if (isFull) Palette.CRIMSON_BG else Palette.TERMINAL_BG,
                    if (isFull) Palette.CRIMSON else if (selected) Palette.EMERALD else Palette.TEXT_MUTED
                ).root
            )
            if (!locked) setOnClickListener { selectPolicy(p) }
        }
        polCard.addView(row, kit.lpMatchWrap(8))
    }

    // Live Selected Policy Detail Panel
    val (detailTitle, detailBody) = policyDetailBox(policy)
    val isFull = policy == SecurityPolicy.FULL_ACCESS
    val detailPanel = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = kit.shape(
            if (isFull) Palette.CRIMSON_BG else Palette.TERMINAL_BG,
            11,
            if (isFull) Palette.CRIMSON else Palette.EMERALD_DARK,
            1
        )
        setPadding(kit.dp(13), kit.dp(11), kit.dp(13), kit.dp(11))
        addView(kit.text(detailTitle, 13f, if (isFull) Palette.CRIMSON else Palette.EMERALD, bold = true))
        addView(kit.text(detailBody, 12.5f, Palette.TEXT_PRIMARY), kit.lpMatchWrap(5))
    }
    polCard.addView(detailPanel, kit.lpMatchWrap(10))
    settingsColumn.addView(polCard, kit.lpMatchWrap(12))

    // Card 3: Service & Network
    val netCard = kit.card()
    netCard.addView(
        kit.sectionHeader(
            "服务与网络",
            if (active) kit.pill("运行中锁定", Palette.AMBER_BG, Palette.AMBER).root else null
        )
    )
    netCard.addView(
        kit.actionRow(
            iconName = "ic_sparkles",
            iconTint = if (agent.overlayEnabled) Palette.EMERALD else Palette.TEXT_MUTED,
            iconBg = if (agent.overlayEnabled) Palette.EMERALD_BG else Palette.TERMINAL_BG,
            title = "屏幕操作可视化",
            subtitle = "实时显示边缘微光、点击涟漪、滑动轨迹与 AI 思考浮窗",
            badgeText = if (agent.overlayEnabled) "已开启" else "已关闭",
            badgeBg = if (agent.overlayEnabled) Palette.EMERALD_BG else Palette.TERMINAL_BG,
            badgeFg = if (agent.overlayEnabled) Palette.EMERALD else Palette.TEXT_MUTED,
            showChevron = false,
            enabled = true
        ) { agent.setOverlayEnabled(!agent.overlayEnabled) },
        kit.lpMatchWrap(10)
    )
    netCard.addView(
        kit.actionRow(
            iconName = "ic_terminal",
            iconTint = Palette.EMERALD,
            iconBg = Palette.TERMINAL_BG,
            title = "监听端口",
            subtitle = "默认 18080，停止服务后可修改",
            badgeText = cfg.port.toString(),
            badgeBg = Palette.TERMINAL_BG,
            badgeFg = Palette.EMERALD,
            showChevron = !active,
            enabled = !active
        ) { showPortDialog() },
        kit.lpMatchWrap(8)
    )
    netCard.addView(
        kit.actionRow(
            iconName = "ic_wifi",
            iconTint = if (cfg.bindAll) Palette.EMERALD else Palette.TEXT_SECONDARY,
            iconBg = if (cfg.bindAll) Palette.EMERALD_BG else Palette.TERMINAL_BG,
            title = "监听范围",
            subtitle = if (cfg.bindAll) "0.0.0.0（本机 + 局域网）" else "127.0.0.1（仅本机回环）",
            badgeText = if (cfg.bindAll) "本机+局域网" else "仅本机",
            badgeBg = if (cfg.bindAll) Palette.EMERALD_BG else Palette.TERMINAL_BG,
            badgeFg = if (cfg.bindAll) Palette.EMERALD else Palette.TEXT_SECONDARY,
            showChevron = false,
            enabled = !active
        ) { agent.updateConfig(cfg.copy(bindAll = !cfg.bindAll)) },
        kit.lpMatchWrap(8)
    )
    netCard.addView(
        kit.actionRow(
            iconName = "ic_lock",
            iconTint = if (cfg.keepOnLock) Palette.EMERALD else Palette.TEXT_MUTED,
            iconBg = Palette.TERMINAL_BG,
            title = "息屏保持运行",
            subtitle = "锁屏期间操作仍会被安全策略拦截",
            badgeText = if (cfg.keepOnLock) "已开启" else "已关闭",
            badgeBg = if (cfg.keepOnLock) Palette.EMERALD_BG else Palette.TERMINAL_BG,
            badgeFg = if (cfg.keepOnLock) Palette.EMERALD else Palette.TEXT_MUTED,
            showChevron = false,
            enabled = !active
        ) { agent.updateConfig(cfg.copy(keepOnLock = !cfg.keepOnLock)) },
        kit.lpMatchWrap(8)
    )
    netCard.addView(
        kit.actionRow(
            iconName = "ic_play",
            iconTint = if (cfg.autoStart) Palette.EMERALD else Palette.TEXT_MUTED,
            iconBg = Palette.TERMINAL_BG,
            title = "开机 / 恢复自启动",
            subtitle = "重启手机或无障碍恢复后自动恢复 MCP 服务",
            badgeText = if (cfg.autoStart) "已开启" else "已关闭",
            badgeBg = if (cfg.autoStart) Palette.EMERALD_BG else Palette.TERMINAL_BG,
            badgeFg = if (cfg.autoStart) Palette.EMERALD else Palette.TEXT_MUTED,
            showChevron = false,
            enabled = !active
        ) { agent.updateConfig(cfg.copy(autoStart = !cfg.autoStart)) },
        kit.lpMatchWrap(8)
    )
    settingsColumn.addView(netCard, kit.lpMatchWrap(12))

    // Card 4: Tools & Guide
    val extraCard = kit.card()
    val tools = evaluateTools(perms, policy, agent.device.profile.capabilities)
    val readyGroups = tools.count { it.available }
    extraCard.addView(
        kit.actionRow(
            iconName = "ic_terminal",
            iconTint = Palette.AI_BLUE,
            iconBg = Palette.AI_BLUE_BG,
            title = "Agent 与 MCP 工具",
            subtitle = if (showToolsList) "点击收起工具能力明细" else "点击查看各工具当前权限就绪状态",
            badgeText = "$readyGroups/${tools.size} 组",
            badgeBg = if (readyGroups == tools.size) Palette.EMERALD_BG else Palette.AMBER_BG,
            badgeFg = if (readyGroups == tools.size) Palette.EMERALD else Palette.AMBER,
            showChevron = true
        ) {
            showToolsList = !showToolsList
            refreshUi(force = true)
        }
    )
    if (showToolsList) {
        for (t in tools) {
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(kit.dp(10), kit.dp(7), kit.dp(10), kit.dp(7))
                background = kit.shape(Palette.TERMINAL_BG, 9)
                addView(kit.icon(if (t.available) "ic_check_circle" else "ic_alert_triangle", 15, if (t.available) Palette.EMERALD else Palette.AMBER))
                val c = LinearLayout(this@renderSettingsPage).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(kit.text(t.name, 13f, Palette.TEXT_PRIMARY, bold = true, mono = true))
                    addView(kit.text(t.summary, 11.5f, Palette.TEXT_SECONDARY))
                }
                addView(c, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = kit.dp(8) })
            }
            extraCard.addView(r, kit.lpMatchWrap(6))
        }
    }
    extraCard.addView(
        kit.actionRow(
            iconName = "ic_book",
            iconTint = Palette.EMERALD,
            iconBg = Palette.EMERALD_BG,
            title = "新手使用引导",
            subtitle = "重新查看权限配置向导与受限设置图解",
            showChevron = true
        ) {
            showingOnboarding = true
            refreshUi(force = true)
        },
        kit.lpMatchWrap(8)
    )
    extraCard.addView(
        kit.text(
            "安全底线：不开放 Shell、文件读写、APK 安装/卸载、强停应用与剪贴板读取；Manoe 自身界面始终受保护。",
            11.5f, Palette.TEXT_MUTED
        ),
        kit.lpMatchWrap(10)
    )
    settingsColumn.addView(extraCard, kit.lpMatchWrap(12))
}


internal fun Dashboard.autoStartRow() = kit.actionRow(
    iconName = "ic_settings", iconTint = Palette.AMBER, iconBg = Palette.AMBER_BG,
    title = "允许后台自启动（推荐）",
    subtitle = "若重新打开后无障碍服务经常断开，请检查此项",
    badgeText = "查看设置", badgeBg = Palette.AMBER_BG, badgeFg = Palette.AMBER
) {
    val profile = agent.device.profile
    confirm("允许 Manoe 后台自启动",
        profile.autoStartGuide + "\n\n这有助于系统回收进程后恢复服务，不会自动开启无障碍权限或 MCP 服务。若仍断开，请检查无障碍开关，并将电池优化设为无限制。",
        "前往设置") {
        val component = profile.autoStartSettings?.let { android.content.ComponentName.unflattenFromString(it) }
        if (component != null && runCatching { startActivity(Intent().setComponent(component)) }.isSuccess)
            return@confirm
        openSettings(appDetailsIntent(), Intent(Settings.ACTION_SETTINGS))
    }
}

internal fun Dashboard.openSettings(intent: Intent, fallback: Intent? = null) {
    runCatching { startActivity(intent) }.onFailure {
        if (fallback != null) {
            runCatching { startActivity(fallback) }.onFailure {
                Toast.makeText(this, "请手动打开系统设置", Toast.LENGTH_LONG).show()
            }
        } else {
            Toast.makeText(this, "请手动打开系统设置", Toast.LENGTH_LONG).show()
        }
    }
}

internal fun Dashboard.appDetailsIntent() = Intent(
    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
    Uri.fromParts("package", packageName, null)
)

internal fun Dashboard.notificationSettings() {
    if (Build.VERSION.SDK_INT >= 33 &&
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
        !askedNotice
    ) {
        askedNotice = true
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    } else {
        openSettings(
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, CHANNEL),
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        )
    }
}


private fun Dashboard.policyLabel(policy: SecurityPolicy) = when (policy) {
    SecurityPolicy.BALANCED -> "balanced · 平衡模式"
    SecurityPolicy.FULL_ACCESS -> "full-access · 完全控制"
}

private fun Dashboard.policyDetailBox(policy: SecurityPolicy): Pair<String, String> = when (policy) {
    SecurityPolicy.BALANCED -> "当前策略详情 · balanced（平衡模式）" to (
        "· 适用场景：日常主力机或常用机的自动化任务（推荐）\n" +
            "· 放行范围：常规应用、桌面与通知栏读取、常规非全屏浮层，以及 home / back 脱困\n" +
            "· 内置 AI 遇到可识别的普通窗口遮挡时，由你选择仅允许一次、允许该会话或拒绝。选择只对本轮任务有效。\n" +
            "· 严格拦截：锁屏、权限/安装器/支付页、明确敏感授权弹窗、密码遮黑与 Manoe 自身界面"
        )
    SecurityPolicy.FULL_ACCESS -> "当前策略详情 · full-access（完全控制）" to (
        "· 适用场景：受控或专用设备，需操作设置页与系统弹窗\n" +
            "· 放行范围：跳过包名黑名单、敏感词与叠加窗拦截，放行全部系统按键，并允许在 Manoe 界面截屏\n" +
            "· 仍保留底线：锁屏校验、密码字段脱敏遮黑，以及禁止点击/读取 Manoe 自身设置与密钥弹窗"
        )
}


private fun Dashboard.selectPolicy(next: SecurityPolicy) {
    if (agent.running || agent.harnessRunning || agent.policy == next) return
    if (next == SecurityPolicy.FULL_ACCESS) {
        confirm(
            "开启完全控制（full-access）？",
            "full-access 会跳过包名黑名单、敏感词与叠加窗拦截，允许操作设置页与系统弹窗。\n\n仍保留底线：锁屏校验、密码字段脱敏遮黑与 Manoe 自身保护。\n\n请仅在受控或专用设备上开启。",
            "确认开启 full-access"
        ) { agent.setPolicy(SecurityPolicy.FULL_ACCESS) }
    } else {
        agent.setPolicy(next)
    }
}
