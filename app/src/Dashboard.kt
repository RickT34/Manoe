package io.droidbox.agent

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class Dashboard : Activity() {
    private val agent get() = application as Agent

    // Palette
    private val pageBg = 0xffF2F5F7.toInt()
    private val cardBg = 0xffFFFFFF.toInt()
    private val cardBorder = 0xffE2E8EE.toInt()
    private val teal = 0xff0A7C66.toInt()
    private val tealSoft = 0xffE6F4F1.toInt()
    private val blue = 0xff1565C0.toInt()
    private val blueSoft = 0xffE8F1FC.toInt()
    private val ink = 0xff14222B.toInt()
    private val muted = 0xff5A6B77.toInt()
    private val danger = 0xffC62828.toInt()
    private val dangerSoft = 0xffFDECEC.toInt()
    private val warn = 0xffB26A00.toInt()
    private val warnSoft = 0xffFFF4E0.toInt()
    private val slateSoft = 0xffEDF1F4.toInt()
    private val terminalBg = 0xff111B24.toInt()
    private val terminalInk = 0xffDFF2EC.toInt()
    private val white = 0xffffffff.toInt()

    private enum class Tab(val label: String) {
        OVERVIEW("概览"),
        AI("AI 任务"),
        CONFIG("密钥与设置"),
        TOOLS("权限与工具")
    }

    private var activeTab = Tab.OVERVIEW
    private lateinit var rootColumn: LinearLayout
    private lateinit var taskInput: EditText
    private var askedNotice = false
    private val update = { render() }
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setDecorFitsSystemWindows(false)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(pageBg)
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or
                        WindowInsets.Type.ime() or
                        WindowInsets.Type.displayCutout()
                )
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        rootColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(28))
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        scroll.addView(rootColumn)
        setContentView(scroll)

        taskInput = inputField("输入自然语言任务（例如：打开计算器算 365 乘以 24）", 1000).apply {
            setSingleLine(false)
            minLines = 2
            maxLines = 4
            gravity = Gravity.TOP or Gravity.START
        }
    }

    override fun onResume() {
        super.onResume()
        agent.changed = update
        render()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        agent.dashboardFocused = hasFocus && agent.changed === update
    }

    override fun onPause() {
        agent.dashboardFocused = false
        agent.changed = null
        super.onPause()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        render()
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun shape(fill: Int, radiusDp: Int = 12, strokeColor: Int = 0, strokeDp: Int = 0) =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
        }

    private fun inputField(hintText: String, max: Int) = EditText(this).apply {
        hint = hintText
        textSize = 14f
        setTextColor(ink)
        setHintTextColor(muted)
        setSingleLine()
        isSaveEnabled = false
        filters = arrayOf(InputFilter.LengthFilter(max))
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = shape(slateSoft, 10, cardBorder, 1)
    }

    private fun card(marginTop: Int = 12, block: LinearLayout.() -> Unit) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = shape(cardBg, 14, cardBorder, 1)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            elevation = dp(1).toFloat()
        }
        box.block()
        rootColumn.addView(box, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(marginTop) })
    }

    private fun LinearLayout.title(text: String, top: Int = 0) {
        addView(TextView(this@Dashboard).apply {
            this.text = text
            textSize = 16f
            setTextColor(ink)
            setTypeface(typeface, Typeface.BOLD)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
    }

    private fun LinearLayout.body(text: String, color: Int = muted, size: Float = 13f, top: Int = 6, bold: Boolean = false) {
        addView(TextView(this@Dashboard).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setLineSpacing(0f, 1.2f)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
    }

    private fun badgeView(text: String, bg: Int, fg: Int): TextView = TextView(this).apply {
        this.text = text
        textSize = 12f
        setTextColor(fg)
        setTypeface(typeface, Typeface.BOLD)
        setPadding(dp(10), dp(4), dp(10), dp(4))
        background = shape(bg, 20)
    }

    private fun LinearLayout.terminal(text: String, top: Int = 10) {
        addView(TextView(this@Dashboard).apply {
            this.text = text
            textSize = 12.5f
            setTextColor(terminalInk)
            typeface = Typeface.MONOSPACE
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = shape(terminalBg, 10)
            setLineSpacing(0f, 1.24f)
            setTextIsSelectable(true)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
    }

    private fun makeButton(
        title: String,
        fill: Int,
        fg: Int,
        enabled: Boolean = true,
        border: Int = 0,
        action: () -> Unit
    ): Button = Button(this).apply {
        text = title
        textSize = 14f
        isAllCaps = false
        isEnabled = enabled && !agent.busy
        val activeFill = if (isEnabled) fill else slateSoft
        val activeFg = if (isEnabled) fg else muted
        background = shape(activeFill, 10, if (isEnabled) border else 0, if (border != 0) 1 else 0)
        setTextColor(activeFg)
        setTypeface(typeface, Typeface.BOLD)
        minHeight = dp(44)
        minimumHeight = dp(44)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        filterTouchesWhenObscured = true
        setOnClickListener { action() }
    }

    private fun LinearLayout.primaryButton(title: String, fill: Int = teal, enabled: Boolean = true, top: Int = 10, action: () -> Unit) {
        addView(makeButton(title, fill, white, enabled, 0, action), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
    }

    private fun LinearLayout.softButton(
        title: String,
        fill: Int = slateSoft,
        fg: Int = ink,
        enabled: Boolean = true,
        border: Int = cardBorder,
        top: Int = 8,
        action: () -> Unit
    ) {
        addView(makeButton(title, fill, fg, enabled, border, action), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
    }

    private fun LinearLayout.buttonRow(top: Int = 8, items: List<Triple<String, Int, () -> Unit>>) {
        val row = LinearLayout(this@Dashboard).apply { orientation = LinearLayout.HORIZONTAL }
        items.forEachIndexed { idx, (label, fill, onClick) ->
            val fg = if (fill == teal || fill == blue || fill == danger) white else ink
            val border = if (fill == white || fill == slateSoft) cardBorder else 0
            val btn = makeButton(label, fill, fg, true, border, onClick)
            row.addView(btn, LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (idx > 0) marginStart = dp(8)
            })
        }
        addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
    }

    private fun copyText(label: String, text: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "已复制：$label", Toast.LENGTH_SHORT).show()
    }

    private fun confirm(title: String, details: String, accept: String, action: () -> Unit) {
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(details)
            .setNegativeButton("取消", null)
            .setPositiveButton(accept) { _, _ -> action() }
            .create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
    }

    private fun openSettings(intent: Intent, fallback: Intent? = null) {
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

    private fun appDetailsIntent() = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", packageName, null)
    )

    private fun notificationSettings() {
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

    private fun permissionStatus(): PermissionStatus {
        val pm = getSystemService(PowerManager::class.java)
        return PermissionStatus(
            accessibility = agent.bridge != null,
            notifications = agent.notifications(),
            batteryUnrestricted = runCatching { pm.isIgnoringBatteryOptimizations(packageName) }.getOrDefault(false)
        )
    }

    private fun policyLabel(policy: SecurityPolicy) = when (policy) {
        SecurityPolicy.STRICT -> "strict · 严格模式（主力机默认）"
        SecurityPolicy.BALANCED -> "balanced · 平衡模式（推荐）"
        SecurityPolicy.FULL_ACCESS -> "full-access · 完全控制"
    }

    private fun policyDetailBox(policy: SecurityPolicy): Pair<String, String> = when (policy) {
        SecurityPolicy.STRICT -> "当前策略详情 · strict（严格模式）" to (
            "· 适用场景：日常主力机，最高隐私保护\n" +
                "· 放行范围：常规第三方应用；解锁状态下放行 home 脱困\n" +
                "· 严格拦截：锁屏、系统设置/权限/支付等受保护包、通知栏、敏感词页面、叠加浮层、密码框与 DroidBox 自身界面"
            )
        SecurityPolicy.BALANCED -> "当前策略详情 · balanced（平衡模式）" to (
            "· 适用场景：日常主力机或常用机的自动化任务（推荐）\n" +
                "· 放行范围：常规应用、桌面与通知栏读取、常规非全屏浮层，以及 home / back 脱困\n" +
                "· 严格拦截：锁屏、权限/安装器/支付等受保护包、明确敏感授权弹窗、密码框脱敏遮黑与 DroidBox 自身界面"
            )
        SecurityPolicy.FULL_ACCESS -> "当前策略详情 · full-access（完全控制）" to (
            "· 适用场景：专用测试机或完全受控环境，需要操作设置页/系统弹窗等场景\n" +
                "· 放行范围：跳过应用包名黑名单、敏感词检查与叠加窗拦截，放行全部系统按键\n" +
                "· 仍保留底线：锁屏基础校验、密码字段自动脱敏遮黑、以及 DroidBox 自身界面防操控保护"
            )
    }

    private fun selectPolicy(next: SecurityPolicy) {
        if (agent.running || agent.harnessRunning || agent.policy == next) return
        if (next == SecurityPolicy.FULL_ACCESS) {
            confirm(
                "开启完全控制（full-access）？",
                "full-access 会跳过包名黑名单、敏感词与叠加窗拦截，允许操作设置页与系统弹窗。\n\n仍保留底线：锁屏校验、密码字段脱敏遮黑与 DroidBox 自身保护。\n\n请仅在受控或专用设备上开启。",
                "确认开启 full-access"
            ) { agent.setPolicy(SecurityPolicy.FULL_ACCESS) }
        } else {
            agent.setPolicy(next)
        }
    }

    private fun showPortDialog() {
        val cfg = agent.config
        val input = inputField("端口号 (1024-65535)", 5).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(cfg.port.toString())
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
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

    private fun showCreateKeyDialog() {
        val input = inputField("客户端名称（如 dsh / claude / cursor）", 48)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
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

    private fun showKeyActionsDialog(key: ApiKeyRecord) {
        lateinit var dialog: AlertDialog
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
            addView(
                makeButton("复制 Token", teal, white, true, 0) {
                    copyText("${key.name} Token", key.token)
                    dialog.dismiss()
                },
                LinearLayout.LayoutParams(-1, -2)
            )
            addView(
                makeButton("复制 Agent 配置 Prompt", tealSoft, teal, true, 0) {
                    copyText("${key.name} Agent 配置 Prompt", agent.buildAgentConfigPrompt(key))
                    dialog.dismiss()
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
            )
            addView(
                makeButton("吊销密钥", dangerSoft, danger, true, danger) {
                    dialog.dismiss()
                    confirm("吊销密钥「${key.name}」？", "使用该密钥的客户端将立即失去访问权限。", "确认吊销") {
                        agent.revokeApiKey(key.id)
                    }
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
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

    private fun showLlmConfigDialog() {
        val cur = agent.llmConfig
        val urlField = inputField("Base URL（如 https://api.openai.com/v1）", 512).apply {
            setText(cur.baseUrl)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val keyField = inputField("API Key（本地 Ollama 可留空）", 512).apply {
            setText(cur.apiKey)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val modelField = inputField("模型名称（如 gpt-4o-mini / qwen-vl-max）", 128).apply {
            setText(cur.model)
        }
        val stepsField = inputField("最大步数（0 或留空为无限制）", 4).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            if (cur.maxSteps > 0) setText(cur.maxSteps.toString())
        }
        val visionCheck = CheckBox(this).apply {
            text = "启用多模态视觉（自动向支持看图的模型发送截图）"
            isChecked = cur.vision
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
            addView(urlField, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
            addView(keyField, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            addView(modelField, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            addView(stepsField, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            addView(visionCheck, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
        AlertDialog.Builder(this)
            .setTitle("配置模型 API（OpenAI 兼容）")
            .setMessage("支持 OpenAI、DeepSeek、通义千问、OpenRouter、Ollama 等。密钥由 Android Keystore 加密保存。")
            .setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                val url = urlField.text.toString().trim()
                val model = modelField.text.toString().trim()
                val steps = stepsField.text.toString().trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
                if (url.isNotEmpty() && !url.startsWith("http://") && !url.startsWith("https://")) {
                    Toast.makeText(this, "Base URL 需以 http:// 或 https:// 开头", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                agent.updateLlmConfig(
                    LlmConfig(
                        baseUrl = url,
                        apiKey = keyField.text.toString().trim(),
                        model = model,
                        vision = visionCheck.isChecked,
                        maxSteps = steps
                    )
                )
            }
            .create().apply {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                show()
            }
    }

    private fun render() {
        (taskInput.parent as? LinearLayout)?.removeView(taskInput)
        rootColumn.removeAllViews()

        val active = agent.running
        val perms = permissionStatus()
        val policy = agent.policy
        val cfg = agent.config

        // Header Row
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val brandCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        brandCol.addView(TextView(this).apply {
            text = "DroidBox"
            textSize = 22f
            setTextColor(ink)
            setTypeface(typeface, Typeface.BOLD)
        })
        brandCol.addView(TextView(this).apply {
            text = "Agent 手机操控 · v${McpEngine.VERSION}"
            textSize = 12f
            setTextColor(muted)
        })
        header.addView(brandCol, LinearLayout.LayoutParams(0, -2, 1f))
        val statusBadge = when {
            agent.harnessRunning -> badgeView("● AI 执行中", blueSoft, blue)
            active -> badgeView("● 运行中 :${agent.boundPort}", tealSoft, teal)
            else -> badgeView("○ 已停止", slateSoft, muted)
        }
        header.addView(statusBadge)
        rootColumn.addView(header, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })

        // Hero Control Card
        card(12) {
            val chips = LinearLayout(this@Dashboard).apply { orientation = LinearLayout.HORIZONTAL }
            chips.addView(
                badgeView(
                    if (perms.accessibility) "✓ 无障碍已连" else "✗ 无障碍未开",
                    if (perms.accessibility) tealSoft else dangerSoft,
                    if (perms.accessibility) teal else danger
                )
            )
            chips.addView(
                badgeView(
                    if (perms.notifications) "✓ 通知已开" else "✗ 通知未开",
                    if (perms.notifications) tealSoft else dangerSoft,
                    if (perms.notifications) teal else danger
                ),
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) }
            )
            chips.addView(
                badgeView(
                    "策略: ${policy.wire}",
                    if (policy == SecurityPolicy.FULL_ACCESS) warnSoft else slateSoft,
                    if (policy == SecurityPolicy.FULL_ACCESS) warn else ink
                ),
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) }
            )
            addView(chips)

            if (active) {
                primaryButton("停止 MCP 服务", danger, top = 12) { agent.stop() }
            } else {
                primaryButton("启动 MCP 服务", teal, enabled = perms.notifications, top = 12) { agent.start() }
            }
            val statusHint = when {
                !perms.coreReady -> "尚缺权限：${perms.missingCore.joinToString("、")}（前往「权限与工具」开启）"
                agent.message.isNotBlank() -> agent.message
                active -> "本机 127.0.0.1:${agent.boundPort} 与局域网均可直连"
                else -> "点击上方按钮在手机本地启动 MCP 服务器"
            }
            addView(TextView(this@Dashboard).apply {
                text = statusHint
                textSize = 12.5f
                setTextColor(if (!perms.coreReady) danger else muted)
                if (!perms.coreReady) setTypeface(typeface, Typeface.BOLD)
                setSingleLine(true)
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }

        // Segmented 4-Tab Bar
        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = shape(cardBg, 12, cardBorder, 1)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        for (tab in Tab.entries) {
            val selected = tab == activeTab
            val tv = TextView(this).apply {
                text = tab.label
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(if (selected) white else muted)
                if (selected) setTypeface(typeface, Typeface.BOLD)
                background = if (selected) shape(teal, 9) else null
                setPadding(dp(4), dp(9), dp(4), dp(9))
                setOnClickListener {
                    if (activeTab != tab) {
                        activeTab = tab
                        render()
                    }
                }
            }
            tabBar.addView(tv, LinearLayout.LayoutParams(0, -2, 1f))
        }
        rootColumn.addView(tabBar, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        // Tab Content
        when (activeTab) {
            Tab.OVERVIEW -> renderOverviewTab(cfg, perms)
            Tab.AI -> renderAiTab(perms)
            Tab.CONFIG -> renderConfigTab(active, cfg, policy)
            Tab.TOOLS -> renderToolsTab(perms, policy)
        }
    }

    private fun renderOverviewTab(cfg: ServerConfig, perms: PermissionStatus) {
        val lanIps = agent.lanAddresses()

        card(12) {
            title("Streamable HTTP 接入地址")
            body("手机本地 Harness（如 dsh / Termux）与局域网电脑 Agent 均可直连，无需电脑端后端。", muted, 12.5f, 4)
            val endpointText = buildString {
                append("本机回环 (dsh / Termux)\n  ${agent.loopbackUrl()}\n")
                if (cfg.bindAll) {
                    append("局域网直连 (电脑 Agent)\n")
                    if (lanIps.isEmpty()) append("  未检测到 Wi-Fi IP")
                    else lanIps.forEachIndexed { idx, ip ->
                        if (idx > 0) append('\n')
                        append("  http://$ip:${agent.boundPort}/mcp")
                    }
                } else {
                    append("局域网直连\n  已关闭（仅监听 127.0.0.1）")
                }
                append("\n鉴权\n  Authorization: Bearer <API Key>")
            }
            terminal(endpointText, 10)
        }

        card(12) {
            title("首次使用指南")
            val step1Done = perms.coreReady
            val step2Done = agent.running
            body(
                if (step1Done) "✓ 1. 开启必需权限（已完成）" else "1. 开启必需权限",
                if (step1Done) teal else ink, 13.5f, 8, true
            )
            body(
                "前往「权限与工具」开启无障碍服务与前台通知（Android 13+ 或小米手机如提示受限，先点「打开应用详情」→ 右上角允许受限设置），建议关闭电池优化防止后台冻结。",
                muted, 12.5f, 2
            )
            body(
                if (step2Done) "✓ 2. 选择安全策略并启动服务（运行中）" else "2. 选择安全策略并启动服务",
                if (step2Done) teal else ink, 13.5f, 10, true
            )
            body(
                "在「密钥与设置」选择策略（主力机用 strict，日常自动化推荐 balanced，全权操控可选 full-access），然后点击顶部「启动 MCP 服务」。",
                muted, 12.5f, 2
            )
            body("3. 连接 AI 助手或直接运行任务", ink, 13.5f, 10, true)
            body(
                "· 连接外部 Agent（电脑 / 手机 dsh）：在「密钥与设置」点击密钥 →「复制 Agent 配置 Prompt」发给 AI 即可自动接入。\n" +
                    "· 免外部客户端：切到「AI 任务」填入任意 OpenAI 兼容模型 API，直接输入自然语言任务自主操控手机。",
                muted, 12.5f, 2
            )
            buttonRow(
                10,
                listOf(
                    Triple(if (step1Done) "查看权限与工具" else "第 1 步：去开权限", if (step1Done) slateSoft else teal) {
                        activeTab = Tab.TOOLS
                        render()
                    },
                    Triple("去复制密钥 / 配置", slateSoft) {
                        activeTab = Tab.CONFIG
                        render()
                    }
                )
            )
        }

        val logs = agent.recentCalls()
        card(12) {
            title("最近 MCP 调用日志")
            if (logs.isEmpty()) {
                body("尚无调用记录。启动服务并用 dsh 或电脑 Agent 连接后将实时显示。", muted, 13f, 6)
            } else {
                val text = logs.take(10).joinToString("\n") { c ->
                    val st = if (c.ok) "✓" else "✗"
                    "[${timeFmt.format(Date(c.timestampMs))}] $st ${c.tool} · ${c.keyName} · ${c.durationMs}ms"
                }
                terminal(text, 8)
            }
        }
    }

    private fun renderAiTab(perms: PermissionStatus) {
        val llm = agent.llmConfig
        card(12) {
            val row = LinearLayout(this@Dashboard).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val infoCol = LinearLayout(this@Dashboard).apply { orientation = LinearLayout.VERTICAL }
            infoCol.title("内置 AI 执行器（OpenAI 兼容）")
            if (llm.isConfigured) {
                val stepInfo = if (llm.maxSteps == 0) "不限步数" else "上限 ${llm.maxSteps} 步"
                infoCol.body(
                    "${llm.model} · ${if (llm.vision) "多模态视觉开" else "仅控件树"} · $stepInfo",
                    teal, 12.5f, 3, true
                )
            } else {
                infoCol.body("填入模型 API，免外部客户端直接自主控机", muted, 12.5f, 3)
            }
            row.addView(infoCol, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(
                makeButton(if (llm.isConfigured) "修改 API" else "配置 API", slateSoft, blue, !agent.harnessRunning, cardBorder) {
                    showLlmConfigDialog()
                },
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) }
            )
            addView(row)
        }

        card(12) {
            title("下达自主任务")
            addView(taskInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            if (agent.harnessRunning) {
                primaryButton("停止 AI 任务", danger, top = 10) { agent.stopHarness() }
            } else {
                primaryButton(
                    "执行 AI 任务（切回后台自动操控）",
                    blue,
                    enabled = perms.accessibility && llm.isConfigured,
                    top = 10
                ) {
                    val goal = taskInput.text.toString().trim()
                    if (goal.isEmpty()) {
                        Toast.makeText(this@Dashboard, "请先输入任务内容", Toast.LENGTH_SHORT).show()
                    } else {
                        agent.runHarnessTask(goal)
                        moveTaskToBack(true)
                    }
                }
            }
            if (!perms.accessibility) {
                body("请先在「权限与工具」中开启无障碍服务。", danger, 12.5f, 6)
            }
        }

        val steps = agent.recentHarnessSteps()
        card(12) {
            title("任务执行轨迹")
            if (steps.isEmpty()) {
                body("任务开始后，每一步决策与 MCP 工具调用会实时记录在这里。", muted, 13f, 6)
            } else {
                val trace = steps.take(12).reversed().joinToString("\n") { s ->
                    val icon = when (s.kind) {
                        "tool" -> "⚙"
                        "done" -> "✓"
                        "error" -> "✗"
                        else -> "·"
                    }
                    "$icon ${s.summary}"
                }
                terminal(trace, 8)
            }
        }
    }

    private fun renderConfigTab(active: Boolean, cfg: ServerConfig, policy: SecurityPolicy) {
        val keys = agent.keyManager.list()
        card(12) {
            title("API 密钥管理（${keys.size} 把）")
            body("所有 MCP 请求强制验证 Bearer Token，密钥经 Android Keystore AES-256-GCM 加密存储。", muted, 12.5f, 4)
            for (k in keys) {
                val used = if (k.lastUsed > 0L) "最近 ${timeFmt.format(Date(k.lastUsed))}" else "未使用"
                softButton("🔑 ${k.name} · ${k.prefix} ($used)", white, ink, top = 8) {
                    showKeyActionsDialog(k)
                }
            }
            primaryButton("+ 创建新 API 密钥", teal, top = 10) { showCreateKeyDialog() }
        }

        card(12) {
            title("服务与网络设置")
            if (active) {
                body("服务运行中已锁定配置，请先在顶部停止 MCP 服务后再修改。", warn, 13f, 6, true)
                body(
                    "端口：${cfg.port} · 监听：${cfg.bindHost}\n" +
                        "息屏保持：${if (cfg.keepOnLock) "开" else "关"} · 开机/恢复自启：${if (cfg.autoStart) "开" else "关"}",
                    muted, 13f, 6
                )
            } else {
                softButton("监听端口：${cfg.port}（点击修改）", white, ink, top = 8) { showPortDialog() }
                softButton(
                    if (cfg.bindAll) "● 监听范围：本机 + 局域网 (0.0.0.0 · 默认)" else "○ 监听范围：仅本机回环 (127.0.0.1)",
                    if (cfg.bindAll) tealSoft else white,
                    if (cfg.bindAll) teal else ink,
                    top = 8
                ) { agent.updateConfig(cfg.copy(bindAll = !cfg.bindAll)) }
                softButton(
                    if (cfg.keepOnLock) "● 息屏保持运行：已开启（锁屏态仍拦截操作）" else "○ 息屏保持运行：已关闭",
                    if (cfg.keepOnLock) tealSoft else white,
                    if (cfg.keepOnLock) teal else ink,
                    top = 8
                ) { agent.updateConfig(cfg.copy(keepOnLock = !cfg.keepOnLock)) }
                softButton(
                    if (cfg.autoStart) "● 开机 / 无障碍恢复自动启动：已开启" else "○ 开机 / 无障碍恢复自动启动：已关闭",
                    if (cfg.autoStart) tealSoft else white,
                    if (cfg.autoStart) teal else ink,
                    top = 8
                ) { agent.updateConfig(cfg.copy(autoStart = !cfg.autoStart)) }
            }
        }

        card(12) {
            title("安全策略（仅本机可改 · MCP 不可修改）")
            if (!active && !agent.harnessRunning) {
                for (p in SecurityPolicy.entries) {
                    val selected = p == policy
                    val bg = when {
                        selected && p == SecurityPolicy.FULL_ACCESS -> danger
                        selected -> teal
                        else -> white
                    }
                    val fg = if (selected) white else ink
                    addView(
                        makeButton((if (selected) "● " else "○ ") + policyLabel(p), bg, fg, true, if (selected) 0 else cardBorder) {
                            selectPolicy(p)
                        },
                        LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
                    )
                }
            } else {
                body("当前生效：${policyLabel(policy)}（停止服务后可切换）", ink, 13f, 6, true)
            }
            val (detailTitle, detailBody) = policyDetailBox(policy)
            val isFull = policy == SecurityPolicy.FULL_ACCESS
            val detailBox = LinearLayout(this@Dashboard).apply {
                orientation = LinearLayout.VERTICAL
                background = shape(
                    if (isFull) dangerSoft else tealSoft,
                    10,
                    if (isFull) danger else teal,
                    1
                )
                setPadding(dp(12), dp(10), dp(12), dp(10))
                addView(TextView(this@Dashboard).apply {
                    text = detailTitle
                    textSize = 13f
                    setTextColor(if (isFull) danger else teal)
                    setTypeface(typeface, Typeface.BOLD)
                })
                addView(TextView(this@Dashboard).apply {
                    text = detailBody
                    textSize = 12.5f
                    setTextColor(ink)
                    setLineSpacing(0f, 1.24f)
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
            }
            addView(detailBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        }
    }

    private fun renderToolsTab(perms: PermissionStatus, policy: SecurityPolicy) {
        val coreCount = (if (perms.accessibility) 1 else 0) + (if (perms.notifications) 1 else 0)
        card(12) {
            title("权限状态与引导（$coreCount/2 必需）")
            softButton(
                if (perms.accessibility) "✓ 无障碍服务 · 已连接（必需）" else "✗ 无障碍服务 · 未开启（点击前往开启）",
                if (perms.accessibility) tealSoft else dangerSoft,
                if (perms.accessibility) teal else danger,
                top = 8
            ) { openSettings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            softButton(
                if (perms.notifications) "✓ 前台通知 · 已开启（必需）" else "✗ 前台通知 · 未开启（点击前往开启）",
                if (perms.notifications) tealSoft else dangerSoft,
                if (perms.notifications) teal else danger,
                top = 8
            ) { notificationSettings() }
            softButton(
                if (perms.batteryUnrestricted) "✓ 电池优化 · 已无限制（推荐）" else "○ 电池优化 · 建议关闭（防后台冻结 HTTP 服务）",
                if (perms.batteryUnrestricted) tealSoft else slateSoft,
                if (perms.batteryUnrestricted) teal else ink,
                top = 8
            ) { openSettings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), appDetailsIntent()) }
            if (!perms.accessibility || !perms.batteryUnrestricted) {
                body("Android 13+ 或小米/MIUI 若提示「受限设置」或后台无法启动应用，请点击下方进入应用详情，打开「允许受限设置」「自启动」「后台弹出界面」。", muted, 12.5f, 8)
                softButton("打开应用详情（受限设置 / 后台权限）", white, teal, top = 8) {
                    openSettings(appDetailsIntent())
                }
            }
        }

        val tools = evaluateTools(perms, policy, Build.VERSION.SDK_INT)
        val ready = tools.count { it.available }
        card(12) {
            title("内置 12 个 MCP 工具（$ready/${tools.size} 组就绪）")
            for (t in tools) {
                val mark = if (t.available) "●" else "○"
                val suffix = if (t.available) "" else " [${t.requirement}]"
                body("$mark ${t.name}$suffix", if (t.available) ink else muted, 13.5f, 8, true)
                body("   ${t.summary}", muted, 12.5f, 2)
            }
            body("安全红线：不开放 Shell 执行、文件读写、APK 安装/卸载、强制停止应用与剪贴板读取，且始终保护 DroidBox 自身界面。", muted, 12f, 10)
        }
    }
}
