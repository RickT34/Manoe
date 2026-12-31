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

internal fun Dashboard.renderOnboardingPage(perms: PermissionStatus) {
    onboardingColumn.removeAllViews()

    val doneSteps = (if (perms.accessibility) 1 else 0) + (if (perms.notifications) 1 else 0)

    // Top row: brand + skip
    val top = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(kit.icon("mark", 28, tint = null))
        addView(
            kit.text("Manoe", 19f, Palette.TEXT_PRIMARY, bold = true),
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = kit.dp(10) }
        )
        addView(kit.compactChipButton("跳过引导") {
            agent.setOnboardingDone(true)
            showingOnboarding = false
            refreshUi(force = true)
        })
    }
    onboardingColumn.addView(top, kit.lpMatchWrap(6))

    // Progress bar
    val progRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val barTrack = FrameLayout(this).apply {
        background = kit.shape(Palette.SURFACE_ALT, 6)
        layoutParams = LinearLayout.LayoutParams(0, kit.dp(8), 1f)
    }
    val barFill = View(this).apply {
        background = kit.shape(Palette.EMERALD, 6)
        layoutParams = FrameLayout.LayoutParams(0, -1)
    }
    barTrack.addView(barFill)
    barTrack.post {
        val targetW = (barTrack.width * doneSteps / 2f).toInt()
        barFill.layoutParams = FrameLayout.LayoutParams(maxOf(kit.dp(12), targetW), -1)
    }
    progRow.addView(barTrack)
    progRow.addView(
        kit.text("$doneSteps/2", 13f, Palette.EMERALD, bold = true, mono = true),
        LinearLayout.LayoutParams(-2, -2).apply { marginStart = kit.dp(10) }
    )
    onboardingColumn.addView(
        kit.text(
            if (perms.coreReady) "手机已准备好" else "先完成 2 项简单授权",
            23f, Palette.TEXT_PRIMARY, bold = true
        ),
        kit.lpMatchWrap(18)
    )
    onboardingColumn.addView(progRow, kit.lpMatchWrap(10))

    if (!perms.accessibility) {
        // Step 1: Accessibility
        val card = kit.card(Palette.SURFACE, Palette.BORDER_BRIGHT, 18, 18, 16)
        card.addView(kit.iconBadge("ic_accessibility", Palette.EMERALD, Palette.EMERALD_BG, 48, 26))
        card.addView(kit.text("第 1 步 · 让 Manoe 看懂并操作屏幕", 17f, Palette.TEXT_PRIMARY, bold = true), kit.lpMatchWrap(12))
        card.addView(
            kit.text("AI 需要通过无障碍服务读取界面控件并执行点击。密码框与敏感页面始终自动脱敏遮黑。", 13.5f, Palette.TEXT_SECONDARY),
            kit.lpMatchWrap(6)
        )
        card.addView(
            kit.terminalBox("① 打开系统无障碍设置\n② 找到「已下载的应用」\n③ 选择 Manoe 并打开开关"),
            kit.lpMatchWrap(12)
        )
        card.addView(
            kit.button("去开启无障碍服务", Palette.EMERALD, Palette.EMERALD_INK, "ic_accessibility", 0, 50, true) {
                openSettings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            },
            kit.lpMatchWrap(14)
        )
        card.addView(
            kit.button(
                if (showRestrictedDiagram) "收起受限设置图解" else "提示「受限设置」？点这里看 3 步图解",
                Palette.SURFACE_ALT, Palette.AMBER, "ic_alert_triangle", Palette.BORDER_BRIGHT, 44, true
            ) {
                showRestrictedDiagram = !showRestrictedDiagram
                refreshUi(force = true)
            },
            kit.lpMatchWrap(10)
        )
        if (showRestrictedDiagram) {
            val diag = kit.card(Palette.TERMINAL_BG, Palette.AMBER, 14, 12, 12)
            diag.addView(kit.text(agent.device.profile.restrictedSettingsTitle, 13f, Palette.AMBER, bold = true))
            diag.addView(
                kit.text(
                    "① 点击下方「打开应用详情」进入 Manoe 应用信息页\n" +
                        "② 点击页面右上角「⋮」更多菜单 → 选择「允许受限设置」\n" +
                        "③ 返回「无障碍设置」即可正常开启 Manoe",
                    12.5f, Palette.TEXT_PRIMARY
                ),
                kit.lpMatchWrap(6)
            )
            diag.addView(
                kit.button("打开应用详情", Palette.AMBER_BG, Palette.AMBER, "ic_settings", Palette.AMBER, 42, true) {
                    openSettings(appDetailsIntent())
                },
                kit.lpMatchWrap(10)
            )
            card.addView(diag, kit.lpMatchWrap(10))
        }
        card.addView(
            kit.text("开启后切回 Manoe，将自动检测并进入下一步。", 12f, Palette.TEXT_MUTED).apply { gravity = Gravity.CENTER },
            kit.lpMatchWrap(10)
        )
        onboardingColumn.addView(card, kit.lpMatchWrap(16))
    } else if (!perms.notifications) {
        // Step 2: Notifications
        val card = kit.card(Palette.SURFACE, Palette.BORDER_BRIGHT, 18, 18, 16)
        card.addView(kit.iconBadge("ic_bell", Palette.EMERALD, Palette.EMERALD_BG, 48, 26))
        card.addView(kit.text("第 2 步 · 随时从通知栏一键叫停", 17f, Palette.TEXT_PRIMARY, bold = true), kit.lpMatchWrap(12))
        card.addView(
            kit.text("无障碍服务已连接 ✓\n开启通知后，任务或 MCP 运行期间状态栏会常驻紧急「立即停止」按钮，同时防止后台服务被系统冻结。", 13.5f, Palette.TEXT_SECONDARY),
            kit.lpMatchWrap(6)
        )
        card.addView(
            kit.button("开启前台通知权限", Palette.EMERALD, Palette.EMERALD_INK, "ic_bell", 0, 50, true) {
                notificationSettings()
            },
            kit.lpMatchWrap(16)
        )
        onboardingColumn.addView(card, kit.lpMatchWrap(16))
    } else {
        // Ready! Dual-mode launch choices
        val okCard = kit.card(Palette.EMERALD_BG, Palette.EMERALD_DARK, 16, 14, 14)
        val okRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(kit.icon("ic_check_circle", 24, Palette.EMERALD))
            addView(
                kit.text("无障碍与前台通知均已就绪，选一种方式开始使用：", 14f, Palette.TEXT_PRIMARY, bold = true),
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = kit.dp(10) }
            )
        }
        okCard.addView(okRow)
        onboardingColumn.addView(okCard, kit.lpMatchWrap(14))
        onboardingColumn.addView(autoStartRow(), kit.lpMatchWrap(12))

        val policyHint = if (agent.policy == SecurityPolicy.BALANCED)
            "平衡模式 · 默认保护锁屏、密码框和敏感授权页。可在设置中更改。"
        else "完全控制已启用，系统页面可被操作。可在设置中恢复平衡模式。"
        onboardingColumn.addView(kit.text(policyHint, 13f,
            if (agent.policy == SecurityPolicy.BALANCED) Palette.TEXT_SECONDARY else Palette.AMBER),
            kit.lpMatchWrap(12))

        // Option A: Autonomous AI Tasks
        val aiCard = kit.card(Palette.SURFACE, Palette.EMERALD_DARK, 16, 16, 14)
        aiCard.addView(kit.iconBadge("ic_sparkles", Palette.EMERALD, Palette.EMERALD_BG, 40, 20))
        aiCard.addView(kit.text("方式 A · 让手机自主完成任务（推荐）", 16f, Palette.TEXT_PRIMARY, bold = true), kit.lpMatchWrap(10))
        aiCard.addView(
            kit.text("填入任意 OpenAI 兼容模型 API，无需电脑或其他客户端，直接在手机输入需求即可自主执行。", 13f, Palette.TEXT_SECONDARY),
            kit.lpMatchWrap(4)
        )
        aiCard.addView(
            kit.button("配置模型并进入任务页", Palette.EMERALD, Palette.EMERALD_INK, "ic_sparkles", 0, 48, true) {
                agent.setOnboardingDone(true)
                showingOnboarding = false
                activeTab = Dashboard.Tab.TASK
                refreshUi(force = true)
                if (!agent.llmConfig.isConfigured) showLlmConfigDialog()
            },
            kit.lpMatchWrap(12)
        )
        onboardingColumn.addView(aiCard, kit.lpMatchWrap(12))

        // Option B: External Agent via MCP
        val mcpCard = kit.card(Palette.SURFACE, Palette.BORDER_BRIGHT, 16, 16, 14)
        mcpCard.addView(kit.iconBadge("ic_link", Palette.AI_BLUE, Palette.AI_BLUE_BG, 40, 20))
        mcpCard.addView(kit.text("方式 B · 连接已有的 AI Agent（MCP）", 16f, Palette.TEXT_PRIMARY, bold = true), kit.lpMatchWrap(10))
        mcpCard.addView(
            kit.text("启动本机 MCP 内核，一键复制配置 Prompt 接入手机本机 dsh / Termux 或局域网电脑端 Agent。", 13f, Palette.TEXT_SECONDARY),
            kit.lpMatchWrap(4)
        )
        mcpCard.addView(
            kit.button("前往 MCP 连接页", Palette.AI_BLUE_BG, Palette.AI_BLUE, "ic_link", Palette.AI_BLUE, 48, true) {
                agent.setOnboardingDone(true)
                showingOnboarding = false
                activeTab = Dashboard.Tab.CONNECT
                refreshUi(force = true)
            },
            kit.lpMatchWrap(12)
        )
        onboardingColumn.addView(mcpCard, kit.lpMatchWrap(12))

        // Optional battery tip
        if (!perms.batteryUnrestricted) {
            onboardingColumn.addView(
                kit.actionRow(
                    iconName = "ic_battery",
                    iconTint = Palette.AMBER,
                    iconBg = Palette.AMBER_BG,
                    title = "推荐：关闭电池优化（可稍后设置）",
                    subtitle = "避免息屏后系统冻结本地 MCP 服务",
                    badgeText = "可选",
                    badgeBg = Palette.AMBER_BG,
                    badgeFg = Palette.AMBER
                ) { openSettings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), appDetailsIntent()) },
                kit.lpMatchWrap(12)
            )
        }
    }
}
