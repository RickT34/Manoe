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
internal val capabilities = if (Build.VERSION.SDK_INT >= 34)
    listOf("info", "tree", "screenshot", "apps", "tap", "swipe", "input", "key", "open")
else listOf("info", "screenshot", "apps")

class Stop : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        (context.applicationContext as Agent).stop()
    }
}

internal class Rejected(val code: String) : Exception()
internal fun requireSafe(ok: Boolean) { if (!ok) throw Rejected("protected_screen") }

class Agent : Application() {
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val vault by lazy { Vault(this) }
    private val nm by lazy { getSystemService(NotificationManager::class.java) }
    private val network by lazy { getSystemService(ConnectivityManager::class.java) }
    internal var changed: (() -> Unit)? = null
    internal var credential: Credential? = null
        private set
    @Volatile internal var bridge: Bridge? = null
    @Volatile private var current: Session? = null
    internal val running get() = current != null
    internal var stopping = false
        private set
    private var outstanding: PendingGesture? = null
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
        val screen = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = stop("屏幕已关闭，会话已停止。")
        }
        registerReceiver(screen, IntentFilter(Intent.ACTION_SCREEN_OFF))
        network.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onLost(lost: Network) {
                val s = current ?: return
                handler.post { if (current === s) stop("网络已断开，会话已停止。") }
            }
        })
    }

    internal fun notifications() = nm.areNotificationsEnabled() &&
        (nm.getNotificationChannel(CHANNEL)?.importance ?: 0) >= NotificationManager.IMPORTANCE_LOW

    internal fun unlocked() = getSystemService(PowerManager::class.java).isInteractive &&
        !getSystemService(KeyguardManager::class.java).isKeyguardLocked

    internal fun pair(invite: Invite, name: String, trustedLan: Boolean) {
        if (busy || running || credential != null) return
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
        stop()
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

    private fun notice(origin: String, pending: Boolean = false) {
        val immutable = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val halt = PendingIntent.getBroadcast(this, 1, Intent(this, Stop::class.java), immutable)
        val open = PendingIntent.getActivity(this, 2, Intent(this, Dashboard::class.java), immutable)
        nm.notify(NOTICE, Notification.Builder(this, CHANNEL)
            .setSmallIcon(resources.getIdentifier("mark", "drawable", packageName))
            .setContentTitle(if (pending) "正在停止 · 等待当前手势结束" else if (Build.VERSION.SDK_INT >= 34) "DroidBox 正在共享屏幕和控制权" else "DroidBox 正在共享屏幕")
            .setContentText(origin).setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(open).setDeleteIntent(halt).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "立即停止", halt).build()).build())
    }

    internal fun start() {
        if (busy || running || stopping) return
        val cred = credential ?: return
        val service = bridge ?: return
        if (!unlocked() || !notifications()) return
        if (runCatching { notice(cred.target.origin) }.isFailure) {
            message = "无法显示会话通知，未启动。"
            changed?.invoke()
            return
        }
        val s = Session(service, cred)
        current = s
        message = "正在连接…"
        changed?.invoke()
        handler.postDelayed({ watch(s) }, 500)
        worker.execute { s.run() }
    }

    private fun watch(s: Session) {
        if (current !== s) return
        if (!s.allowed() || SystemClock.elapsedRealtime() >= s.deadline) {
            stop("权限、连接或会话已失效，已停止。")
        } else handler.postDelayed({ watch(s) }, 500)
    }

    internal fun stop(reason: String = "会话已停止。") {
        val s = current ?: return
        current = null
        s.http.cancel()
        stopping = outstanding != null
        if (stopping) runCatching { notice(s.cred.target.origin, true) } else nm.cancel(NOTICE)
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
            nm.cancel(NOTICE)
            message = if (timeout) "已停止，手势结果未知。" else "会话已停止。"
            changed?.invoke()
        } else if (!completed) stop("手势取消或结果未知，会话已停止。")
    }

    private inner class Session(val service: Bridge, val cred: Credential) {
        val http = Transport(network, cred.target, cred.token)
        @Volatile var deadline = SystemClock.elapsedRealtime() + 15000
        val ledger = Ledger()
        fun allowed() = runCatching {
            current === this && bridge === service && unlocked() && notifications() &&
                nm.activeNotifications.any { it.id == NOTICE }
        }.getOrDefault(false)

        fun checkLive() {
            check(allowed() && SystemClock.elapsedRealtime() < deadline)
        }

        fun run() {
            var sid: String? = null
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
                        message = "已连接。锁屏、断网或撤销权限将结束会话。"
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
                    try {
                        if (op !in capabilities) throw Rejected("unsupported")
                        val result = service.execute(op, task.getJSONObject("args"), deadline, ::checkLive)
                        reply.put("result", result)
                    } catch (e: Rejected) {
                        reply.put("error", e.code)
                    } catch (_: IllegalArgumentException) {
                        reply.put("error", "invalid_args")
                    }
                    checkLive()
                    http.post("result", reply).exact()
                    checkLive()
                }
            } catch (_: Exception) {
                // Discard pending work. Never retry a poll or an ambiguous result.
            } finally {
                handler.post {
                    if (current === this) stop("会话中断。请检查网络、权限及服务器状态后手动开始。")
                }
                if (sid != null) runCatching {
                    http.stopSession(sid)
                }
            }
        }
    }
}
