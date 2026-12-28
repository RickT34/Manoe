package io.droidbox.agent

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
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
import android.view.*
import android.widget.*

class Dashboard : Activity() {
    private val agent get() = application as Agent
    private val green = 0xff076954.toInt()
    private val ink = 0xff192931.toInt()
    private val muted = 0xff50616c.toInt()
    private val danger = 0xffaf3226.toInt()
    private val plainWarning = "HTTP 明文连接。网络中的其他人可能读取或篡改配对码、令牌、屏幕内容和操作指令。仅在可信的隔离局域网中使用。"
    private val white = 0xffffffff.toInt()
    private lateinit var column: LinearLayout
    private lateinit var link: EditText
    private var scanner: Scanner? = null
    private var scanning = false
    private var awaitingCamera = false
    private var reviewing: AlertDialog? = null
    private var feedback = ""
    private val update = { render() }
    private val sharing = "屏幕、界面文本、设备信息和可启动应用列表将发送给服务器。对方可以点击、滑动、输入文字、按系统键并打开应用。" +
        if (Build.VERSION.SDK_INT < 34) "此系统无法直接核验窗口保护标记，请勿打开敏感页面。" else ""

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (agent.credential != null) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setDecorFitsSystemWindows(false)
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or
                    WindowInsets.Type.ime() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(12), dp(22), dp(28))
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        scroll.addView(column)
        setContentView(scroll)
        link = field("粘贴 droidbox://pair 链接", 2048).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        scanning = lastNonConfigurationInstance == true
        receive(intent, state == null)
    }

    override fun onNewIntent(incoming: Intent) {
        super.onNewIntent(incoming)
        receive(incoming, true)
    }

    private fun receive(incoming: Intent, fresh: Boolean) {
        // Never forward, persist or return a link, including a launch from history.
        setIntent(Intent(this, Dashboard::class.java))
        if (incoming.action != Intent.ACTION_VIEW || !fresh ||
            incoming.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val raw = incoming.dataString
        incoming.data = null
        if (!available()) return
        scanning = false
        scanner?.close()
        scanner = null
        review(raw.orEmpty())
    }

    private fun available() = agent.credential == null && !agent.running && !agent.reconnecting &&
        !agent.stopping && !agent.busy && reviewing == null && !awaitingCamera && !isFinishing && !isDestroyed

    override fun onRetainNonConfigurationInstance(): Any = scanning

    override fun onResume() {
        super.onResume()
        agent.changed = update
        render()
        if (scanning) openCamera()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        agent.dashboardFocused = hasFocus && agent.changed === update
    }

    override fun onPause() {
        agent.dashboardFocused = false
        agent.changed = null
        scanner?.close()
        scanner = null
        super.onPause()
    }

    override fun onStop() {
        if (!isChangingConfigurations) scanning = false
        super.onStop()
    }

    override fun onDestroy() {
        reviewing?.dismiss()
        super.onDestroy()
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun background(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(8).toFloat()
    }

    private fun field(label: String, max: Int) = EditText(this).apply {
        hint = label
        textSize = 16f
        setTextColor(ink)
        setHintTextColor(muted)
        setSingleLine()
        isSaveEnabled = false
        filters = arrayOf(InputFilter.LengthFilter(max))
        setPadding(dp(14),dp(12),dp(14),dp(12))
        background = background(white)
    }

    private fun add(v: View, margin: Int) {
        column.addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(margin) })
    }

    private fun line(value: String, size: Int = 14, color: Int = muted, top: Int = 8, bold: Boolean = false) {
        add(TextView(this).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setLineSpacing(0f, 1.16f)
        }, top)
    }

    private fun button(title: String, fill: Int = white, enabled: Boolean = true, action: () -> Unit) {
        add(Button(this).apply {
            text = title
            textSize = 16f
            isEnabled = enabled && !agent.busy
            background = background(if (isEnabled) fill else 0xffe1e6e9.toInt())
            setTextColor(if (!isEnabled) muted else if (fill == white) green else white)
            minHeight = dp(50)
            filterTouchesWhenObscured = true
            setOnClickListener { action() }
        }, 12)
    }

    private fun confirm(title: String, details: String, accept: String, action: () -> Unit) {
        val dialog = AlertDialog.Builder(this).setTitle(title).setMessage(details)
            .setNegativeButton("取消", null).setPositiveButton(accept) { _, _ -> action() }.create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
    }

    private fun paste() {
        if (!available()) return
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val text = runCatching {
            val clip = getSystemService(ClipboardManager::class.java).primaryClip
            if (clip?.itemCount == 1) clip.getItemAt(0).text?.toString()?.trim() else null
        }.getOrNull()
        if (!text.isNullOrEmpty() && text.startsWith("droidbox://pair?")) review(text)
        else manual("请在下方输入或粘贴配对链接。")
    }

    private fun manual(message: String) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        feedback = message
        entering = true
        render()
    }

    private fun review(raw: String) {
        if (!available()) return
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        link.text.clear()
        val invite = runCatching { Invite.parse(raw) }.getOrNull() ?: run {
            return manual("无效的配对码。请重新扫码或粘贴完整链接。")
        }
        feedback = ""
        val target = invite.target
        val name = field("设备名称", 80).apply {
            setText(Build.MODEL.trim().take(80).ifBlank { "Android" })
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val plain = target.mode == Mode.LAN_HTTP
        val trust = CheckBox(this).apply {
            text = "我信任此局域网，并接受明文传输风险"
            filterTouchesWhenObscured = true
            isSaveEnabled = false
        }
        val details = when (target.mode) {
            Mode.LAN_HTTP -> plainWarning
            Mode.HTTPS -> "请核对域名。Android 将验证服务器证书和主机名。"
            Mode.PINNED_HTTPS -> "请核对证书 SHA-256 指纹\n" + target.pin!!.chunked(16).joinToString("\n")
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (plain) "警告：HTTP 未加密" else "确认服务器身份")
            .setMessage("${target.origin}\n\n$details\n\n配对后仍需手动开始共享。\n\n设备名称")
            .setView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(22), 0, dp(22), dp(8))
                addView(name, LinearLayout.LayoutParams(-1, -2))
                if (plain) addView(trust)
            })
            .setNegativeButton("取消", null)
            .setPositiveButton(if (plain) "允许 HTTP 配对" else "确认配对", null).create()
        reviewing = dialog
        dialog.setOnDismissListener { if (reviewing === dialog) reviewing = null }
        dialog.window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            filterTouchesWhenObscured = true
            if (plain) {
                isEnabled = false
                trust.setOnCheckedChangeListener { _, checked -> isEnabled = checked }
            }
            setOnClickListener {
                val label = name.text.toString().trim()
                if (label.isBlank() || label.any { it.isISOControl() }) {
                    name.error = "请输入有效名称"
                    return@setOnClickListener
                }
                if (reviewing !== dialog || isFinishing || isDestroyed) return@setOnClickListener
                isEnabled = false
                dialog.dismiss()
                agent.pair(invite, label, trust.isChecked)
            }
        }
    }

    private fun scan() {
        if (!available()) return
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY))
            return manual("未检测到相机，请粘贴配对链接。")
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            awaitingCamera = true
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 2)
        } else openCamera()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == 1 || code == 3) {
            render()
            return
        }
        if (code != 2) return
        awaitingCamera = false
        if (!available()) return
        if (results.firstOrNull() != PackageManager.PERMISSION_GRANTED)
            return manual("未获得相机权限，仍可粘贴链接配对。")
        scanning = true
        if (agent.changed === update) openCamera()
    }

    private fun openCamera() {
        if (scanner != null || !available()) return
        scanning = true
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        scanner = Scanner(this) { value, error ->
            scanner = null
            scanning = false
            when {
                value != null -> review(value)
                error == "" -> paste()
                error != null -> manual(error)
            }
        }
        scanner?.show()
    }

    private fun settings(intent: Intent, fallback: Intent? = null) {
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
            !asked) {
            asked = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        } else settings(
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, CHANNEL),
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        )
    }

    private fun permissionStatus(): PermissionStatus {
        val pm = getSystemService(PowerManager::class.java)
        val hasCamera = packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
        val camera = hasCamera &&
            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        return PermissionStatus(
            accessibility = agent.bridge != null,
            notifications = agent.notifications(),
            camera = camera,
            hasCamera = hasCamera,
            batteryUnrestricted = runCatching { pm.isIgnoringBatteryOptimizations(packageName) }.getOrDefault(false)
        )
    }

    private fun renderPermissionsAndTools(perms: PermissionStatus, policy: SecurityPolicy, active: Boolean) {
        val coreCount = (if (perms.accessibility) 1 else 0) + (if (perms.notifications) 1 else 0)
        line("权限状态与引导", 16, ink, 22, true)
        line(
            if (perms.coreReady) "必需权限已就绪（$coreCount/2），可开启远程会话。"
            else "必需权限未完整开启（$coreCount/2）：还需开启 ${perms.missingCore.joinToString("、")}。",
            14, if (perms.coreReady) green else danger, 6, true
        )
        if (!active) {
            button(
                if (perms.accessibility) "✓ 无障碍服务 · 已连接（必需）" else "✗ 无障碍服务 · 未开启（点击前往开启）",
                white
            ) { settings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            button(
                if (perms.notifications) "✓ 会话通知 · 已开启（必需）" else "✗ 会话通知 · 未开启（点击前往开启）",
                white
            ) { notificationSettings() }
            button(
                if (perms.batteryUnrestricted) "✓ 电池优化 · 已关闭省电限制（建议）"
                else "○ 电池优化 · 建议关闭（防断连 / 支持后台打开应用）",
                white
            ) { settings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), appDetailsIntent()) }
            if (perms.hasCamera) {
                button(
                    if (perms.camera) "✓ 相机权限 · 已授权（可选 · 扫码配对）"
                    else "○ 相机权限 · 未授权（可选 · 点击授权扫码）",
                    white
                ) {
                    if (perms.camera) settings(appDetailsIntent())
                    else requestPermissions(arrayOf(Manifest.permission.CAMERA), 3)
                }
            }
            if (!perms.accessibility || !perms.batteryUnrestricted) {
                line("提示：Android 13+ 或小米/MIUI 若提示「受限设置」或无法后台打开应用，请点击下方打开应用详情，启用「允许受限设置」「自启动」与「后台弹出界面」。", 13, muted, 10)
                button("打开应用详情（受限设置 / 后台权限）") { settings(appDetailsIntent()) }
            }
        } else {
            line("· 无障碍服务：${if (perms.accessibility) "已连接" else "未连接"}", 13, if (perms.accessibility) green else danger, 6)
            line("· 会话通知：${if (perms.notifications) "已开启" else "未开启"}", 13, if (perms.notifications) green else danger, 4)
            line("· 电池优化：${if (perms.batteryUnrestricted) "已无限制" else "受系统省电策略限制（建议停止后调整）"}", 13, muted, 4)
            if (perms.hasCamera) {
                line("· 相机权限：${if (perms.camera) "已授权" else "未授权（仅扫码需要）"}", 13, muted, 4)
            }
        }

        val tools = evaluateTools(perms, policy, Build.VERSION.SDK_INT)
        val readyTools = tools.count { it.available }
        line("可用 MCP 工具（$readyTools/${tools.size}）", 16, ink, 22, true)
        line(
            if (perms.coreReady) "当前已开放 ${capabilities.size} 项底层能力（${policyLabel(policy)}）："
            else "开启无障碍服务与会话通知后，将开放以下 ${tools.size} 组 MCP 工具：",
            13, muted, 6
        )
        for (tool in tools) {
            val mark = if (tool.available) "●" else "○"
            val suffix = if (tool.available) "" else " [${tool.requirement}]"
            line("$mark ${tool.name}$suffix", 14, if (tool.available) ink else muted, 8, true)
            line("   ${tool.summary}", 13, muted, 2)
        }
        line("明确不开放：Shell 命令、文件传输、APK 安装/卸载、强制停止应用、剪贴板读取。", 13, muted, 10)
    }
    private var asked = false
    private var entering = false

    private fun policyLabel(policy: SecurityPolicy) = when (policy) {
        SecurityPolicy.STRICT -> "严格模式 (strict · 默认)"
        SecurityPolicy.BALANCED -> "平衡模式 (balanced · 推荐)"
        SecurityPolicy.LAB -> "测试机模式 (lab · 仅限测试机)"
    }

    private fun policyDescription(policy: SecurityPolicy) = when (policy) {
        SecurityPolicy.STRICT -> "日常主力机：拦截系统/支付/敏感词与叠加窗，仅在解锁态放行 home 脱困。"
        SecurityPolicy.BALANCED -> "推荐预设：放行桌面、常规非全屏叠加窗与通知栏读取，允许 home/back 脱困；仍拦截锁屏与明确敏感页，密码框自动脱敏遮黑。"
        SecurityPolicy.LAB -> "测试机模式：跳过包名黑名单、敏感词与叠加窗拦截；保留锁屏校验、密码字段脱敏与本应用防远程操控。"
    }

    private fun selectPolicy(next: SecurityPolicy) {
        if (agent.running || agent.reconnecting || agent.busy || agent.policy == next) return
        if (next == SecurityPolicy.LAB) {
            confirm(
                "开启测试机模式？",
                "测试机模式（lab）会跳过包名黑名单、敏感词拦截与叠加窗拦截，仅保留锁屏基础校验、密码字段脱敏和本应用保护。\n\n仅限专用测试机，切勿在主力机开启。此设置仅可在本机修改。",
                "确认开启测试机模式"
            ) {
                agent.setPolicy(SecurityPolicy.LAB)
            }
        } else {
            agent.setPolicy(next)
        }
    }

    private fun renderSessionSettings(s: SessionSettings, locked: Boolean) {
        line("后台保持与自启动（仅本机可配）", 16, ink, 22, true)
        if (!locked) {
            button(
                if (s.keepOnLock) "● 息屏/锁屏保持在线：已开启" else "○ 息屏/锁屏保持在线：已关闭",
                if (s.keepOnLock) green else white
            ) { agent.updateSettings(s.copy(keepOnLock = !s.keepOnLock)) }
            button(
                if (s.autoReconnect) "● 断线自动重连：已开启" else "○ 断线自动重连：已关闭",
                if (s.autoReconnect) green else white
            ) { agent.updateSettings(s.copy(autoReconnect = !s.autoReconnect)) }
            button(
                if (s.autoStart) "● 开机/重启后自启动：已开启" else "○ 开机/重启后自启动：已关闭",
                if (s.autoStart) green else white
            ) { agent.updateSettings(s.copy(autoStart = !s.autoStart)) }
            line("开启后：息屏不断连（锁屏期间操作仍会被拦截）；断网、服务端重启或手机重启后自动恢复会话；点击「立即停止」后彻底停止且不再自启。", 13, muted, 6)
        } else {
            line("· 息屏保持在线：${if (s.keepOnLock) "已开启" else "已关闭"}", 13, muted, 6)
            line("· 断线自动重连：${if (s.autoReconnect) "已开启" else "已关闭"}", 13, muted, 4)
            line("· 开机/重启自启动：${if (s.autoStart) "已开启" else "已关闭"}", 13, muted, 4)
        }
    }

    private fun render() {
        column.removeAllViews()
        val cred = agent.credential
        val active = agent.running
        val waiting = agent.reconnecting
        val engaged = active || waiting
        val perms = permissionStatus()
        val access = perms.accessibility
        val notices = perms.notifications
        val policy = agent.policy
        val cfg = agent.settings
        line("DroidBox   /   Agent", 15, green, 4, true)
        line(when {
            agent.stopping -> "正在停止"
            active -> "远程会话已开启"
            waiting -> "等待自动重连"
            cred != null -> "已配对 · 未共享"
            else -> "连接服务器"
        }, 26, ink, 14, true)
        if (engaged) button("立即停止", danger) { agent.stop() }
        if (waiting) button("立即重连", green, access && notices) { agent.reconnectNow() }
        if (agent.message.isNotBlank()) line(agent.message, 15, ink, 12)
        if (agent.stopping) return
        if (cred == null) {
            line("配对后不会自动共享。请只连接您信任的服务器。", top=16)
            button("扫码配对", green) { scan() }
            button("粘贴配对链接") { paste() }
            if (entering) {
                if (feedback.isNotBlank()) line(feedback, 14, ink, 16)
                add(link, 8)
                button("核对服务器") { review(link.text.toString().trim()) }
            }
            renderPermissionsAndTools(perms, policy, false)
        } else {
            line(cred.name, 18, ink, 22, true)
            line(cred.target.origin, 15, green, 3)
            val plain = cred.target.mode == Mode.LAN_HTTP
            if (plain) line(plainWarning, 14, danger, 10, true)
            if (engaged) {
                line("当前安全策略：${policyLabel(policy)}", 15, if (policy == SecurityPolicy.LAB) danger else ink, 14, true)
                line(policyDescription(policy), 13, muted, 4)
                renderSessionSettings(cfg, true)
            } else {
                renderPermissionsAndTools(perms, policy, false)
                line("安全策略（仅本机可配）", 16, ink, 22, true)
                line(policyDescription(policy), 14, if (policy == SecurityPolicy.LAB) danger else muted, 6)
                button(
                    if (policy == SecurityPolicy.STRICT) "● ${policyLabel(SecurityPolicy.STRICT)}" else policyLabel(SecurityPolicy.STRICT),
                    if (policy == SecurityPolicy.STRICT) green else white
                ) { selectPolicy(SecurityPolicy.STRICT) }
                button(
                    if (policy == SecurityPolicy.BALANCED) "● ${policyLabel(SecurityPolicy.BALANCED)}" else policyLabel(SecurityPolicy.BALANCED),
                    if (policy == SecurityPolicy.BALANCED) green else white
                ) { selectPolicy(SecurityPolicy.BALANCED) }
                button(
                    if (policy == SecurityPolicy.LAB) "● ${policyLabel(SecurityPolicy.LAB)}" else policyLabel(SecurityPolicy.LAB),
                    if (policy == SecurityPolicy.LAB) danger else white
                ) { selectPolicy(SecurityPolicy.LAB) }
                renderSessionSettings(cfg, false)
                button("开始远程会话", green, access && notices) {
                    val warning = if (plain) "$plainWarning\n\n" else ""
                    val policyNote = "当前安全策略：${policyLabel(policy)}\n${policyDescription(policy)}\n\n"
                    val modeNote = "后台策略：息屏保持${if (cfg.keepOnLock) "开" else "关"} · 断线重连${if (cfg.autoReconnect) "开" else "关"} · 自启动${if (cfg.autoStart) "开" else "关"}\n\n"
                    confirm("允许本次共享？", cred.target.origin + "\n\n" + warning + policyNote + modeNote + sharing +
                        "\n\n请关闭私人内容。通知栏可随时点「立即停止」彻底终止会话。", if (plain) "信任并开始" else "开始并返回上一屏") {
                        if (agent.credential === cred && !isFinishing && !agent.running) {
                            agent.start()
                            if (agent.running) moveTaskToBack(true)
                        }
                    }
                }
            }
            if (engaged) renderPermissionsAndTools(perms, policy, true)
        }
        line("共享范围", 16, ink, 22, true)
        line(sharing)
        line("服务器可能保存收到的内容。请勿打开敏感页面。通知栏或应用内点击「立即停止」可随时彻底终止会话与自动重连。")
        if (cred != null && !engaged) {
            cred.target.pin?.let { pin ->
                line("证书 SHA-256", 14, ink, 22, true)
                line(pin.chunked(16).joinToString("  "), 13)
            }
            button("解除配对") {
                val warning = if (cred.target.mode == Mode.LAN_HTTP) "撤销时会通过明文 HTTP 发送令牌。\n\n" else ""
                confirm("解除配对？", warning + "删除本机凭据并通知服务器。下次连接需要新链接。", "解除配对") {
                    agent.revoke()
                }
            }
        }
    }
}
