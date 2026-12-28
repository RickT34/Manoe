package io.droidbox.agent

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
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

    private fun available() = agent.credential == null && !agent.running && !agent.stopping &&
        !agent.busy && reviewing == null && !awaitingCamera && !isFinishing && !isDestroyed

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

    private fun settings(intent: Intent) {
        runCatching { startActivity(intent) }.onFailure {
            Toast.makeText(this, "请手动打开系统设置", Toast.LENGTH_LONG).show()
        }
    }

    private fun notificationSettings() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !asked) {
            asked = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        } else settings(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName).putExtra(Settings.EXTRA_CHANNEL_ID, CHANNEL))
    }
    private var asked = false
    private var entering = false

    private fun render() {
        column.removeAllViews()
        val cred = agent.credential
        val active = agent.running
        val access = agent.bridge != null
        val notices = agent.notifications()
        line("DroidBox   /   Agent", 15, green, 4, true)
        line(when { agent.stopping -> "正在停止"; active -> "远程会话已开启"; cred != null -> "已配对 · 未共享"; else -> "连接服务器" },
            26, ink, 14, true)
        if (active) button("立即停止", danger) { agent.stop() }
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
        } else {
            line(cred.name, 18, ink, 22, true)
            line(cred.target.origin, 15, green, 3)
            val plain = cred.target.mode == Mode.LAN_HTTP
            if (plain) line(plainWarning, 14, danger, 10, true)
            if (!active) {
                line("会话权限", 16, ink, 22, true)
                button(if (access) "无障碍服务 · 已连接" else "前往系统开启无障碍服务") {
                    settings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                button(if (notices) "会话通知 · 已开启" else "开启会话通知") { notificationSettings() }
                button("开始远程会话", green, access && notices) {
                    val warning = if (plain) "$plainWarning\n\n" else ""
                    confirm("允许本次共享？", cred.target.origin + "\n\n" + warning + sharing +
                        "\n\n请关闭私人内容。通知栏可立即停止。", if (plain) "信任并开始" else "开始并返回上一屏") {
                        if (agent.credential === cred && !isFinishing && !agent.running) {
                            agent.start()
                            if (agent.running) moveTaskToBack(true)
                        }
                    }
                }
            }
        }
        line("共享范围", 16, ink, 22, true)
        line(sharing)
        line("服务器可能保存收到的内容。请勿打开敏感页面。锁屏或断网后需重新开始。")
        if (cred != null && !active) {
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
