package io.droidbox.agent

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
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
    private val white = 0xffffffff.toInt()
    private lateinit var column: LinearLayout
    private lateinit var link: EditText
    private lateinit var device: EditText
    private val update = { render() }
    private val sharing get() = if (Build.VERSION.SDK_INT >= 34)
        "屏幕、界面文本、设备信息和可启动应用列表将发送给服务器。对方可以点击、滑动、输入文字、按系统键并打开应用。"
    else "屏幕、设备信息和可启动应用列表将发送给服务器。此系统版本仅支持查看。"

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
        device = field("设备名称", 80).apply { setText(Build.MODEL.take(80)) }
    }

    override fun onResume() {
        super.onResume()
        agent.changed = update
        render()
    }

    override fun onPause() {
        agent.changed = null
        super.onPause()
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

    private fun review() {
        val parsed = runCatching { Invite.parse(link.text.toString().trim()) }
        val invite = parsed.getOrNull()
        link.text.clear()
        if (invite == null) {
            link.error = when (parsed.exceptionOrNull()) {
                is IllegalArgumentException -> "配对链接格式无效，请检查地址、证书指纹和配对码"
                is NoSuchElementException -> "链接缺少必填项，请重新复制"
                else -> "当前系统无法解析配对链接"
            }
            return
        }
        val name = device.text.toString().trim()
        if (name.isBlank() || name.any { it.isISOControl() }) {
            device.error = "请输入有效名称"
            return
        }
        val target = invite.target
        confirm("确认服务器身份", "设备名称\n$name\n\n服务器\n${target.origin}\n\n证书 SHA-256\n" +
            target.pin.chunked(16).joinToString("\n") +
            "\n\n请通过可信渠道核对地址与完整指纹。配对后仍需手动开始会话。", "确认配对") {
            agent.pair(invite, name)
        }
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
        if (cred == null && !entering) {
            line("尚未配对。只有您确认服务器身份、授予权限并手动开始会话后，才会共享设备。", top=16)
            button("输入配对链接", green) {
                window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                entering = true
                render()
            }
        } else if (cred == null) {
            line("请从可信的 DroidBox 服务器获取一次性链接。链接有效期为两分钟。", top=12)
            line("设备名称", 14, ink, 22, true)
            add(device, 6)
            line("配对链接", 14, ink, 16, true)
            add(link, 6)
            button("核对服务器和证书", green) { review() }
        } else {
            line(cred.name, 18, ink, 22, true)
            line(cred.target.origin, 15, green, 3)
            if (!active) {
                line("会话权限", 16, ink, 22, true)
                button(if (access) "无障碍服务 · 已连接" else "前往系统开启无障碍服务") {
                    settings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                button(if (notices) "会话通知 · 已开启" else "开启会话通知") { notificationSettings() }
                button("开始远程会话", green, access && notices) {
                    confirm("允许本次共享？", cred.target.origin + "\n\n" + sharing +
                        "\n\n请关闭私人内容。通知栏可立即停止。", "开始并返回上一屏") {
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
            line("证书 SHA-256", 14, ink, 22, true)
            line(cred.target.pin.chunked(16).joinToString("  "), 13)
            button("解除配对") {
                confirm("解除配对？", "删除本机凭据并通知服务器。下次连接需要新链接。", "解除配对") {
                    agent.revoke()
                }
            }
        }
    }
}
