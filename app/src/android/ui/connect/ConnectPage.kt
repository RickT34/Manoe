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

internal fun Dashboard.renderConnectPage(
    perms: PermissionStatus,
    cfg: ServerConfig,
    active: Boolean,
    aiRunning: Boolean,
    keys: List<ApiKeyRecord>,
    calls: List<McpCallLog>
) {
    connectColumn.removeAllViews()

    // Card 1: MCP Service Control
    val svcCard = kit.card(
        if (active) Palette.SURFACE else Palette.SURFACE,
        if (active) Palette.EMERALD_DARK else Palette.BORDER
    )
    val statusBadge = if (active) {
        kit.pill("运行中 · :${agent.boundPort}", Palette.EMERALD_BG, Palette.EMERALD, Palette.EMERALD).root
    } else {
        kit.pill("已停止", Palette.SURFACE_ALT, Palette.TEXT_SECONDARY, Palette.TEXT_MUTED).root
    }
    svcCard.addView(kit.sectionHeader("MCP 内核服务", statusBadge))
    svcCard.addView(
        kit.text(
            if (cfg.bindAll) "监听 0.0.0.0:${agent.boundPort}（本机回环 + 局域网均可直连）"
            else "仅监听本机回环 127.0.0.1:${agent.boundPort}",
            12.5f, Palette.TEXT_SECONDARY
        ),
        kit.lpMatchWrap(5)
    )
    if (active) {
        val stopLabel = if (aiRunning) "停止 MCP 服务（同时停止 AI 任务）" else "停止 MCP 服务"
        svcCard.addView(
            kit.button(stopLabel, Palette.CRIMSON_SOLID, Palette.WHITE, "ic_stop", 0, 48, true) {
                if (aiRunning) {
                    confirm("同时停止 AI 任务？", "停止 MCP 服务也会中止当前正在执行的 AI 任务，确认停止？", "确认停止") {
                        agent.stop()
                    }
                } else {
                    agent.stop()
                }
            },
            kit.lpMatchWrap(12)
        )
    } else {
        svcCard.addView(
            kit.button("启动 MCP 服务", Palette.EMERALD, Palette.EMERALD_INK, "ic_play", 0, 48, perms.notifications) {
                agent.start()
            },
            kit.lpMatchWrap(12)
        )
        if (!perms.notifications) {
            svcCard.addView(
                kit.text("请先在「设置」中开启前台通知权限后再启动服务。", 12.5f, Palette.AMBER, bold = true),
                kit.lpMatchWrap(8)
            )
        }
    }
    connectColumn.addView(svcCard, kit.lpMatchWrap(0))

    // Card 2: Streamable HTTP Endpoint Terminal (clean, no copy buttons here per user preference)
    val epCard = kit.card()
    epCard.addView(kit.sectionHeader("Streamable HTTP 接入地址"))
    epCard.addView(
        kit.text("无需电脑后端，手机本机 dsh / Termux 或局域网电脑 Agent 均可直连。", 12.5f, Palette.TEXT_SECONDARY),
        kit.lpMatchWrap(4)
    )

    val segBar = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        background = kit.shape(Palette.TERMINAL_BG, 10, Palette.BORDER, 1)
        setPadding(kit.dp(3), kit.dp(3), kit.dp(3), kit.dp(3))
    }
    fun segOption(label: String, iconName: String, selected: Boolean, onTap: () -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isClickable = true
            setPadding(kit.dp(8), kit.dp(8), kit.dp(8), kit.dp(8))
            background = if (selected) kit.shape(Palette.EMERALD_BG, 8, Palette.EMERALD_DARK, 1) else null
            addView(kit.icon(iconName, 15, if (selected) Palette.EMERALD else Palette.TEXT_MUTED).apply {
                (layoutParams as LinearLayout.LayoutParams).marginEnd = kit.dp(6)
            })
            addView(kit.text(label, 12.5f, if (selected) Palette.EMERALD else Palette.TEXT_SECONDARY, bold = true))
            setOnClickListener { onTap() }
        }
    segBar.addView(
        segOption("局域网电脑", "ic_monitor", showLanEndpoint) {
            if (!showLanEndpoint) { showLanEndpoint = true; refreshUi(force = true) }
        },
        LinearLayout.LayoutParams(0, -2, 1f)
    )
    segBar.addView(
        segOption("手机本机 (dsh)", "ic_phone", !showLanEndpoint) {
            if (showLanEndpoint) { showLanEndpoint = false; refreshUi(force = true) }
        },
        LinearLayout.LayoutParams(0, -2, 1f)
    )
    epCard.addView(segBar, kit.lpMatchWrap(10))

    val lanIps = agent.lanAddresses()
    val termText = if (showLanEndpoint) {
        if (!cfg.bindAll) {
            "局域网访问已关闭（仅监听 127.0.0.1）\n前往「设置 → 服务与网络」可开启 0.0.0.0"
        } else if (lanIps.isEmpty()) {
            "未检测到局域网 Wi-Fi IP\n请连接 Wi-Fi 后刷新查看"
        } else {
            buildString {
                lanIps.forEachIndexed { idx, ip ->
                    if (idx > 0) append('\n')
                    append("http://$ip:${agent.boundPort}/mcp")
                }
                append("\nAuthorization: Bearer <API Key>")
            }
        }
    } else {
        "${agent.loopbackUrl()}\nAuthorization: Bearer <API Key>"
    }
    epCard.addView(kit.terminalBox(termText), kit.lpMatchWrap(10))
    connectColumn.addView(epCard, kit.lpMatchWrap(12))

    // Card 3: API Keys Management (tap any key -> 3-button dialog)
    val keyCard = kit.card()
    val addKeyBtn = kit.compactChipButton("新建", "ic_plus", Palette.EMERALD_BG, Palette.EMERALD, Palette.EMERALD_DARK) {
        showCreateKeyDialog()
    }
    keyCard.addView(kit.sectionHeader("接入密钥（${keys.size} 把）", addKeyBtn))
    keyCard.addView(
        kit.text("点击任意密钥可复制 Token、复制 Agent 配置 Prompt 或独立吊销。", 12.5f, Palette.TEXT_SECONDARY),
        kit.lpMatchWrap(4)
    )
    for (k in keys) {
        val used = k.lastUsed > 0L
        val badgeText = if (used) timeFmt.format(Date(k.lastUsed)) else "未使用"
        keyCard.addView(
            kit.actionRow(
                iconName = "ic_key",
                iconTint = if (used) Palette.EMERALD else Palette.TEXT_SECONDARY,
                iconBg = if (used) Palette.EMERALD_BG else Palette.TERMINAL_BG,
                title = k.name,
                subtitle = k.prefix,
                badgeText = badgeText,
                badgeBg = if (used) Palette.EMERALD_BG else Palette.TERMINAL_BG,
                badgeFg = if (used) Palette.EMERALD else Palette.TEXT_MUTED,
                showChevron = true
            ) { showKeyActionsDialog(k) },
            kit.lpMatchWrap(8)
        )
    }
    connectColumn.addView(keyCard, kit.lpMatchWrap(12))

    // Card 4: Recent MCP Calls
    val logCard = kit.card()
    val toggleLogBtn = if (calls.size > 4) {
        kit.compactChipButton(if (showAllLogs) "收起" else "展开 (${calls.size})") {
            showAllLogs = !showAllLogs
            refreshUi(force = true)
        }
    } else null
    logCard.addView(kit.sectionHeader("最近 MCP 调用", toggleLogBtn))
    if (calls.isEmpty()) {
        logCard.addView(
            kit.text("等待外部 Agent 发来第一次调用…", 12.5f, Palette.TEXT_MUTED),
            kit.lpMatchWrap(8)
        )
    } else {
        val visible = if (showAllLogs) calls.take(12) else calls.take(4)
        for (c in visible) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(kit.dp(10), kit.dp(8), kit.dp(10), kit.dp(8))
                background = kit.shape(Palette.TERMINAL_BG, 9, Palette.BORDER, 1)
                addView(kit.icon(if (c.ok) "ic_check_circle" else "ic_error_circle", 16, if (c.ok) Palette.EMERALD else Palette.CRIMSON))
                addView(
                    kit.text(c.tool, 13f, Palette.TEXT_PRIMARY, bold = true, mono = true, maxLines = 1),
                    LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = kit.dp(8) }
                )
                addView(kit.text("${c.keyName} · ${c.durationMs}ms", 11.5f, Palette.TEXT_MUTED, mono = true))
            }
            logCard.addView(row, kit.lpMatchWrap(7))
        }
    }
    connectColumn.addView(logCard, kit.lpMatchWrap(12))
}


private fun Dashboard.showKeyActionsDialog(key: ApiKeyRecord) {
    lateinit var dialog: AlertDialog
    val box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(kit.dp(20), kit.dp(14), kit.dp(20), kit.dp(8))
        addView(
            kit.button("复制 Token", Palette.EMERALD, Palette.EMERALD_INK, "ic_key", 0, 48, true) {
                copyText("${key.name} Token", key.token)
                dialog.dismiss()
            },
            kit.lpMatchWrap(0)
        )
        addView(
            kit.button("复制 Agent 配置 Prompt", Palette.EMERALD_BG, Palette.EMERALD, "ic_sparkles", Palette.EMERALD_DARK, 48, true) {
                copyText("${key.name} Agent 配置 Prompt", agent.buildAgentConfigPrompt(key))
                dialog.dismiss()
            },
            kit.lpMatchWrap(10)
        )
        addView(
            kit.button("吊销密钥", Palette.CRIMSON_BG, Palette.CRIMSON, "ic_stop", Palette.CRIMSON, 48, true) {
                dialog.dismiss()
                confirm("吊销密钥「${key.name}」？", "使用该密钥的客户端将立即失去访问权限。", "确认吊销") {
                    agent.revokeApiKey(key.id)
                }
            },
            kit.lpMatchWrap(10)
        )
    }
    dialog = AlertDialog.Builder(this)
        .setTitle("${key.name} · ${key.prefix}")
        .setView(box)
        .setNegativeButton("关闭", null)
        .create()
    dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    dialog.show()
}

private fun Dashboard.showCreateKeyDialog() {
    val input = kit.inputField("客户端名称（如 dsh / claude / cursor）", 48)
    val box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(kit.dp(20), kit.dp(10), kit.dp(20), kit.dp(4))
        addView(input)
    }
    AlertDialog.Builder(this)
        .setTitle("新建 MCP API 密钥")
        .setMessage("为每个接入的客户端分配独立密钥，便于审计和单独吊销。")
        .setView(box)
        .setNegativeButton("取消", null)
        .setPositiveButton("创建") { _, _ ->
            val created = agent.createApiKey(input.text.toString())
            showKeyActionsDialog(created)
        }
        .create().apply {
            window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            show()
        }
}

internal fun Dashboard.showPortDialog() {
    val cfg = agent.config
    val input = kit.inputField("端口号 (1024-65535)", 5).apply {
        inputType = InputType.TYPE_CLASS_NUMBER
        setText(cfg.port.toString())
    }
    val box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(kit.dp(20), kit.dp(10), kit.dp(20), kit.dp(4))
        addView(input)
    }
    AlertDialog.Builder(this)
        .setTitle("修改监听端口")
        .setMessage("默认 18080，重启 MCP 服务后生效。")
        .setView(box)
        .setNegativeButton("取消", null)
        .setPositiveButton("保存") { _, _ ->
            val p = input.text.toString().trim().toIntOrNull()
            if (p == null || p !in 1024..65535) {
                Toast.makeText(this, "请输入 1024..65535 的端口", Toast.LENGTH_SHORT).show()
            } else {
                agent.updateConfig(cfg.copy(port = p))
            }
        }
        .create().apply {
            window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            show()
        }
}
