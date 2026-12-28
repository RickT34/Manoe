package io.droidbox.agent

import android.app.*
import android.content.*
import android.net.ConnectivityManager
import android.net.Network
import android.os.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

internal const val CHANNEL = "remote_session"
private const val NOTICE = 42
internal val capabilities = sessionCapabilities(Build.VERSION.SDK_INT)

class Stop : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        (context.applicationContext as Agent).stop("已手动停止会话。", userInitiated = true)
    }
}

class Boot : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            (context.applicationContext as Agent).onSystemTrigger("boot")
        }
    }
}

internal class Rejected(val code: String, val detail: String? = null) : Exception()
internal fun requireSafe(ok: Boolean, code: String = "protected_screen", detail: String? = null) {
    if (!ok) throw Rejected(code, detail)
}

class Agent : Application() {
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val vault by lazy { Vault(this) }
    private val nm by lazy { getSystemService(NotificationManager::class.java) }
    private val network by lazy { getSystemService(ConnectivityManager::class.java) }
    internal var changed: (() -> Unit)? = null
    internal var credential: Credential? = null
        private set
    @Volatile internal var policy: SecurityPolicy = SecurityPolicy.STRICT
        private set
    @Volatile internal var settings: SessionSettings = SessionSettings()
        private set
    @Volatile internal var desiredActive: Boolean = false
        private set
    @Volatile internal var bridge: Bridge? = null
    @Volatile internal var dashboardFocused = false
    @Volatile private var current: Session? = null
    internal val running get() = current != null
    internal var reconnecting = false
        private set
    internal var stopping = false
        private set
    private var outstanding: PendingGesture? = null
    private var reconnectAttempts = 0
    private var reconnectTask: Runnable? = null
    internal var busy = false
        private set
    internal var message = ""
        private set

    override fun onCreate() {
        super.onCreate()
        nm.cancel(NOTICE)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "远程会话", NotificationManager.IMPORTANCE_DEFAULT))
        credential = runCatching { vault.load() }.getOrElse {
            runCatching { vault.clear() }
            message = "本地凭据不可用。请在服务器撤销旧配对后重新配对。"
            null
        }
        policy = runCatching { vault.loadPolicy() }.getOrDefault(SecurityPolicy.STRICT)
        settings = runCatching { vault.loadSettings() }.getOrDefault(SessionSettings())
        desiredActive = credential != null && runCatching { vault.loadDesiredActive() }.getOrDefault(false)

        val screen = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        if (!settings.keepOnLock) {
                            stop("屏幕已关闭，会话已暂停。", userInitiated = false)
                        }
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        if (desiredActive && (settings.autoReconnect || settings.autoStart) && !running && !stopping) {
                            reconnectAttempts = 0
                            reconnectNow()
                        }
                    }
                }
            }
        }
        registerReceiver(screen, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        })
        network.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(available: Network) {
                handler.post {
                    if (reconnecting || (desiredActive && settings.autoReconnect && !running && !stopping && bridge != null)) {
                        reconnectAttempts = 0
                        reconnectNow()
                    }
                }
            }

            override fun onLost(lost: Network) {
                handler.post {
                    val s = current ?: return@post
                    if (network.activeNetwork != null) return@post
                    if (settings.autoReconnect && desiredActive) {
                        disconnectForReconnect(s, "网络已断开，等待网络恢复后自动重连…")
                    } else {
                        stop("网络已断开，会话已停止。", userInitiated = false)
                    }
                }
            }
        })
    }

    internal fun notifications() = nm.areNotificationsEnabled() &&
        (nm.getNotificationChannel(CHANNEL)?.importance ?: 0) >= NotificationManager.IMPORTANCE_LOW

    internal fun setPolicy(next: SecurityPolicy) {
        if (running || reconnecting || busy || policy == next) return
        if (runCatching { vault.savePolicy(next) }.isFailure) {
            message = "无法保存安全策略设置。"
            changed?.invoke()
            return
        }
        policy = next
        bridge?.newSession()
        changed?.invoke()
    }

    internal fun updateSettings(next: SessionSettings) {
        if (running || reconnecting || busy || settings == next) return
        if (runCatching { vault.saveSettings(next) }.isFailure) {
            message = "无法保存后台与重连设置。"
            changed?.invoke()
            return
        }
        settings = next
        if (!next.autoStart && !running && !reconnecting) {
            setDesiredActive(false)
        }
        changed?.invoke()
    }

    private fun setDesiredActive(active: Boolean) {
        desiredActive = active
        runCatching { vault.saveDesiredActive(active) }
    }

    internal fun unlocked() = getSystemService(PowerManager::class.java).isInteractive &&
        !getSystemService(KeyguardManager::class.java).isKeyguardLocked

    internal fun onSystemTrigger(source: String) {
        handler.post {
            if (!desiredActive || !settings.autoStart || running || stopping || busy) return@post
            if (credential == null || bridge == null || !notifications()) return@post
            if (!settings.keepOnLock && !unlocked()) return@post
            reconnectAttempts = 0
            message = if (source == "boot") "开机自启动：正在恢复远程会话…" else "无障碍服务已恢复：正在自动连接…"
            start(fromAuto = true)
        }
    }

    internal fun onBridgeLost(reason: String) {
        handler.post {
            clearReconnect()
            val s = current
            if (s != null) {
                current = null
                s.http.cancel()
                stopping = outstanding != null
                if (stopping) runCatching { notice(s.cred.target.origin, pending = true) } else nm.cancel(NOTICE)
            } else {
                nm.cancel(NOTICE)
            }
            message = if (desiredActive && settings.autoStart) "$reason（无障碍服务恢复后将自动重连）" else reason
            changed?.invoke()
        }
    }

    internal fun pair(invite: Invite, name: String, trustedLan: Boolean) {
        if (busy || running || reconnecting || credential != null) return
        if (!invite.target.canPair(trustedLan)) return
        busy = true
        message = "正在配对…"
        changed?.invoke()
        worker.execute {
            val outcome = runCatching {
                val reply = Transport(network, invite.target).post("pair", json("name" to name, "code" to invite.code))
                reply.exact("device_id", "token")
                Credential(invite.target, name, reply.getString("device_id"), reply.getString("token"))
                    .also { vault.save(it) }
            }
            handler.post {
                val value = outcome.getOrNull()
                credential = value
                setDesiredActive(false)
                busy = false
                message = when (outcome.exceptionOrNull()) {
                    null -> "配对成功，尚未开始共享。"
                    is LanUnavailable -> "HTTP 配对需要可信的本地 Wi-Fi 或以太网。"
                    is javax.net.ssl.SSLException -> "证书验证失败。请核对服务器地址、证书和系统时间。"
                    is java.net.SocketTimeoutException -> "连接超时。请检查设备与服务器的网络。"
                    is java.io.IOException -> "无法连接服务器。请检查网络和端口。"
                    is java.security.GeneralSecurityException -> "安全存储不可用，请检查设备密钥库。"
                    else -> "配对失败。请核对服务器配置并获取新链接。"
                }
                changed?.invoke()
            }
        }
    }

    internal fun revoke() {
        val old = credential ?: return
        if (busy) return
        stop("已解除配对。", userInitiated = true)
        credential = null
        busy = true
        message = "正在撤销配对…"
        changed?.invoke()
        val local = runCatching { vault.clear() }.isSuccess
        worker.execute {
            val remote = runCatching {
                Transport(network, old.target, old.token).post("revoke").exact()
            }.isSuccess
            handler.post {
                busy = false
                message = when {
                    !local -> "请在系统中清除应用数据，并在服务器确认撤销。"
                    !remote -> "本机已解除配对。服务器未确认，请在服务器撤销设备 " + old.deviceId
                    else -> "已解除配对。"
                }
                changed?.invoke()
            }
        }
    }

    private fun notice(origin: String, pending: Boolean = false, waiting: Boolean = false) {
        val immutable = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val halt = PendingIntent.getBroadcast(this, 1, Intent(this, Stop::class.java), immutable)
        val open = PendingIntent.getActivity(this, 2, Intent(this, Dashboard::class.java), immutable)
        val title = when {
            pending -> "正在停止 · 等待当前手势结束"
            waiting -> "DroidBox 正在等待自动重连"
            else -> "DroidBox 正在共享屏幕和控制权"
        }
        nm.notify(NOTICE, Notification.Builder(this, CHANNEL)
            .setSmallIcon(resources.getIdentifier("mark", "drawable", packageName))
            .setContentTitle(title)
            .setContentText(origin).setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(open).setDeleteIntent(halt).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "立即停止", halt).build()).build())
    }

    private fun clearReconnect() {
        reconnectTask?.let(handler::removeCallbacks)
        reconnectTask = null
        reconnecting = false
    }

    internal fun reconnectNow() {
        if (busy || running || stopping) return
        clearReconnect()
        if (credential == null || bridge == null || !notifications()) {
            nm.cancel(NOTICE)
            changed?.invoke()
            return
        }
        if (!settings.keepOnLock && !unlocked()) {
            nm.cancel(NOTICE)
            changed?.invoke()
            return
        }
        start(fromAuto = true)
    }

    private fun scheduleReconnect(reason: String, serverDisabled: Boolean = false) {
        val cred = credential ?: return
        if (!desiredActive || !settings.autoReconnect || bridge == null || !notifications()) {
            clearReconnect()
            nm.cancel(NOTICE)
            message = reason
            changed?.invoke()
            return
        }
        clearReconnect()
        reconnecting = true
        val delay = reconnectDelayMs(reconnectAttempts++, serverDisabled)
        runCatching { notice(cred.target.origin, waiting = true) }
        val seconds = delay / 1000
        message = if (serverDisabled) "设备已在服务端停用，${seconds} 秒后自动检查重连…"
        else "$reason（${seconds} 秒后自动重连）"
        val task = Runnable {
            reconnectTask = null
            if (reconnecting && desiredActive && !running && !stopping) {
                reconnectNow()
            }
        }
        reconnectTask = task
        handler.postDelayed(task, delay)
        changed?.invoke()
    }

    private fun disconnectForReconnect(s: Session, reason: String) {
        if (current !== s) return
        current = null
        s.http.cancel()
        if (outstanding != null) {
            stopping = true
            runCatching { notice(s.cred.target.origin, pending = true) }
            message = "正在等待当前手势结束，随后自动重连…"
            changed?.invoke()
            return
        }
        scheduleReconnect(reason)
    }

    internal fun start(fromAuto: Boolean = false) {
        if (busy || running || stopping) return
        val cred = credential ?: return
        val service = bridge ?: return
        if (!notifications()) return
        if (!settings.keepOnLock && !unlocked()) return
        clearReconnect()
        if (!fromAuto) {
            setDesiredActive(true)
            reconnectAttempts = 0
        }
        if (runCatching { notice(cred.target.origin) }.isFailure) {
            message = "无法显示会话通知，未启动。"
            changed?.invoke()
            return
        }
        service.newSession()
        val s = Session(service, cred)
        current = s
        if (!fromAuto) message = "正在连接…"
        changed?.invoke()
        handler.postDelayed({ watch(s) }, 500)
        worker.execute { s.run() }
    }

    private fun watch(s: Session) {
        if (current !== s) return
        val expired = SystemClock.elapsedRealtime() >= s.deadline
        if (!s.allowed() || expired) {
            when {
                bridge !== s.service || !notifications() ->
                    onBridgeLost("无障碍服务或通知权限已失效，会话已暂停。")
                !settings.keepOnLock && !unlocked() ->
                    stop("屏幕已锁定，会话已暂停。", userInitiated = false)
                settings.autoReconnect && desiredActive ->
                    disconnectForReconnect(s, if (expired) "连接超时" else "会话状态变更")
                else ->
                    stop("权限、连接或会话已失效，已停止。", userInitiated = false)
            }
        } else handler.postDelayed({ watch(s) }, 500)
    }

    internal fun stop(reason: String = "会话已停止。", userInitiated: Boolean = true) {
        if (userInitiated) setDesiredActive(false)
        clearReconnect()
        val s = current
        if (s == null) {
            nm.cancel(NOTICE)
            message = reason
            changed?.invoke()
            return
        }
        current = null
        s.http.cancel()
        stopping = outstanding != null
        if (stopping) runCatching { notice(s.cred.target.origin, pending = true) } else nm.cancel(NOTICE)
        message = if (stopping) "已拒绝新指令，正在等待当前手势结束。" else reason
        changed?.invoke()
    }

    // Main thread only. A late callback from a timed-out gesture cannot release a newer one.
    internal fun beginGesture(gesture: PendingGesture, limit: Long) {
        check(running && outstanding == null)
        outstanding = gesture
        handler.postDelayed({ endGesture(gesture, false, true) }, limit)
    }

    internal fun endGesture(gesture: PendingGesture, completed: Boolean, timeout: Boolean = false) {
        if (outstanding !== gesture) return
        outstanding = null
        gesture.complete(completed && running)
        if (stopping) {
            stopping = false
            if (desiredActive && settings.autoReconnect && credential != null && bridge != null && notifications()) {
                scheduleReconnect(if (timeout) "手势超时，已重建会话" else "手势结束，正在重连")
            } else {
                nm.cancel(NOTICE)
                message = if (timeout) "已停止，手势结果未知。" else "会话已停止。"
                changed?.invoke()
            }
        } else if (!completed) {
            val s = current ?: return
            if (settings.autoReconnect && desiredActive) {
                disconnectForReconnect(s, "手势取消或结果未知")
            } else {
                stop("手势取消或结果未知，会话已停止。", userInitiated = false)
            }
        }
    }

    private fun onSessionClosed(s: Session, failure: Throwable?) {
        if (current !== s) return
        current = null
        s.http.cancel()
        val status = (failure as? HttpStatusError)?.code
        if (status == 401) {
            setDesiredActive(false)
            clearReconnect()
            nm.cancel(NOTICE)
            message = "设备凭据已在服务端撤销，请解除配对后重新扫码。"
            changed?.invoke()
            return
        }
        if (desiredActive && settings.autoReconnect && credential != null && bridge != null && notifications()) {
            val reason = when {
                status == 403 -> "设备已在服务端停用"
                failure is LanUnavailable -> "等待可信局域网 Wi-Fi 恢复"
                failure is java.net.SocketTimeoutException -> "服务器连接超时"
                failure is java.io.IOException -> "与服务器连接中断"
                else -> "会话已断开"
            }
            scheduleReconnect(reason, serverDisabled = status == 403)
            return
        }
        clearReconnect()
        nm.cancel(NOTICE)
        message = "会话中断。请检查网络、权限及服务器状态后手动开始。"
        changed?.invoke()
    }

    private inner class Session(val service: Bridge, val cred: Credential) {
        val http = Transport(network, cred.target, cred.token)
        @Volatile var deadline = SystemClock.elapsedRealtime() + 15000
        val ledger = Ledger()
        fun allowed() = runCatching {
            current === this && bridge === service &&
                (settings.keepOnLock || unlocked()) &&
                notifications() &&
                nm.activeNotifications.any { it.id == NOTICE }
        }.getOrDefault(false)

        fun checkLive() {
            check(allowed() && SystemClock.elapsedRealtime() < deadline)
        }

        fun run() {
            var sid: String? = null
            var failure: Throwable? = null
            deadline = SystemClock.elapsedRealtime() + 15000
            try {
                // NotificationManager.notify returns before the system posts the indicator.
                for (i in 0 until 10) {
                    if (current !== this || allowed()) break
                    Thread.sleep(40)
                }
                checkLive()
                val start = http.post("session", service.metadata().put("capabilities", JSONArray(capabilities)))
                start.exact("session_id")
                sid = start.getString("session_id").also { require(secretPattern.matches(it)) }
                checkLive()
                handler.post {
                    if (current === this) {
                        reconnectAttempts = 0
                        message = if (settings.keepOnLock)
                            "已连接。息屏保持在线（锁屏态仍拦截操作），断网自动重连。"
                        else
                            "已连接。锁屏或撤销权限将暂停会话。"
                        changed?.invoke()
                    }
                }
                while (current === this) {
                    checkLive()
                    val sent = SystemClock.elapsedRealtimeNanos()
                    deadline = sent / 1000000 + 19000
                    val task = http.post("poll", json("session_id" to sid))
                    val received = SystemClock.elapsedRealtimeNanos()
                    checkLive()
                    if (task.length() == 0) continue
                    task.exact("id", "op", "args", "timeout_ms", "poll_wait_ms")
                    val id = task.get("id") as String
                    deadline = ledger.begin(id, task.opt("timeout_ms"), task.opt("poll_wait_ms"), sent, received)
                    checkLive()
                    val reply = json("session_id" to sid, "id" to id)
                    val op = task.get("op") as String
                    val isRead = op in setOf("info", "tree", "screenshot", "apps")
                    try {
                        if (op !in capabilities) throw Rejected("unsupported")
                        val result = service.execute(op, task.getJSONObject("args"), deadline, ::checkLive)
                        reply.put("result", result)
                    } catch (e: Rejected) {
                        reply.put("error", e.code)
                        e.detail?.let { reply.put("detail", it) }
                    } catch (_: IllegalArgumentException) {
                        reply.put("error", "invalid_args")
                    } catch (e: RuntimeException) {
                        if (!isRead || !allowed() || SystemClock.elapsedRealtime() >= deadline) throw e
                        reply.put("error", "not_ready")
                    }
                    checkLive()
                    http.post("result", reply).exact()
                    checkLive()
                }
            } catch (e: Exception) {
                // Discard pending work. Never retry a poll or an ambiguous result.
                failure = e
            } finally {
                if (sid != null) {
                    val closingId = sid
                    if (failure is java.io.IOException || failure is LanUnavailable) {
                        Thread { runCatching { http.stopSession(closingId) } }.start()
                    } else {
                        runCatching { http.stopSession(closingId) }
                    }
                }
                handler.post { onSessionClosed(this, failure) }
            }
        }
    }
}
