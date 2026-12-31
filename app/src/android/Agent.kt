package io.manoe.agent

import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import io.manoe.agent.access.AndroidDevice
import io.manoe.agent.access.AndroidDeviceBackend
import io.manoe.agent.access.AndroidRenderer
import io.manoe.agent.access.WindowReview
import io.manoe.agent.core.MANOE_VERSION
import io.manoe.agent.core.device.VisualEvent
import io.manoe.agent.core.device.policy.PendingGesture
import io.manoe.agent.core.device.policy.Rejected
import io.manoe.agent.core.device.policy.ReviewChoice
import io.manoe.agent.core.device.policy.ReviewTarget
import io.manoe.agent.core.device.policy.SecurityPolicy
import io.manoe.agent.core.device.policy.WindowReviews
import io.manoe.agent.core.diagnostics.DebugBundleStats
import io.manoe.agent.core.diagnostics.DebugTraceEnv
import io.manoe.agent.core.diagnostics.DebugTraceStore
import io.manoe.agent.core.diagnostics.traceEvent
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.llm.LlmConfig
import io.manoe.agent.core.llm.LlmProfile
import io.manoe.agent.core.llm.LlmProfileStore
import io.manoe.agent.core.mcp.ApiKeyManager
import io.manoe.agent.core.mcp.ApiKeyRecord
import io.manoe.agent.core.mcp.McpCallLog
import io.manoe.agent.core.mcp.McpHttpServer
import io.manoe.agent.core.mcp.ServerConfig
import io.manoe.agent.core.mcp.isTunnelAddress
import io.manoe.agent.core.memory.MemoryStore
import io.manoe.agent.core.runner.HarnessRunResult
import io.manoe.agent.core.runner.MiniHarness
import io.manoe.agent.core.task.HarnessStepEntry
import io.manoe.agent.core.task.TaskHistoryStore
import io.manoe.agent.core.task.TaskRecord
import io.manoe.agent.core.task.TaskTurn
import io.manoe.agent.core.tools.ToolRuntime
import io.manoe.agent.runtime.MemoryController
import io.manoe.agent.storage.Vault
import java.io.File
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

internal const val CHANNEL = "mcp_server"
internal const val NOTICE = 42
private const val RESULT_NOTICE = 43

class Stop : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val agent = context.applicationContext as Agent
        if (agent.harnessRunning && !agent.running) {
            agent.stopHarness()
        } else {
            agent.stop("已通过通知栏停止 MCP 服务。", userInitiated = true)
        }
    }
}

class PauseToggle : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val agent = context.applicationContext as Agent
        if (!agent.harnessRunning) return
        if (agent.harnessWaitingUser) {
            agent.resumeHarnessHandover("")
        } else {
            agent.pauseHarness()
        }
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

class Agent : Application() {
    internal val device = AndroidDevice()
    internal val reviewPending get() = dismissReview != null
    private val handler = Handler(Looper.getMainLooper())
    private val ioWriter = Executors.newSingleThreadExecutor { r ->
        Thread(r, "manoe-io-writer").apply { isDaemon = true }
    }
    private val historyWriteQueued = java.util.concurrent.atomic.AtomicBoolean()
    internal enum class HistoryState { LOADING, READY, FAILED }
    @Volatile internal var historyState = HistoryState.LOADING
        private set
    private val pendingKeys = java.util.concurrent.atomic.AtomicReference<List<ApiKeyRecord>?>()
    private val harnessExecutor = Executors.newSingleThreadExecutor()
    private val vault by lazy { Vault(this) }
    private val nm by lazy { getSystemService(NotificationManager::class.java) }

    internal var changed: (() -> Unit)? = null
    @Volatile internal var policy: SecurityPolicy = SecurityPolicy.BALANCED
        private set
    @Volatile internal var config: ServerConfig = ServerConfig()
        private set
    @Volatile internal var llmProfiles: LlmProfileStore = LlmProfileStore()
        private set
    @Volatile internal var llmProfilesVersion: Long = 0L
        private set
    internal val llmConfig: LlmConfig get() = llmProfiles.activeConfig
    @Volatile internal var desiredActive: Boolean = false
        private set
    @Volatile internal var onboardingDone: Boolean = false
        private set
    @Volatile internal var overlayEnabled: Boolean = true
        private set
    private fun refreshTile() {
        runCatching {
            android.service.quicksettings.TileService.requestListeningState(
                this, android.content.ComponentName(this, QuickTile::class.java))
        }
    }

    @Volatile internal var bridge: Bridge? = null
        set(value) { field = value; refreshTile() }
    @Volatile internal var dashboardFocused = false
    @Volatile private var httpServer: McpHttpServer? = null
        set(value) { field = value; refreshTile() }
    @Volatile private var activeHarness: MiniHarness? = null
    @Volatile private var dismissReview: (() -> Unit)? = null
    @Volatile internal var harnessRunning: Boolean = false
        private set(value) { field = value; refreshTile() }
    @Volatile internal var harnessWaitingUser: Boolean = false
        private set(value) { field = value; refreshTile() }
    @Volatile internal var harnessHandoverPrompt: String = ""
        private set
    @Volatile internal var harnessStatus: String = ""
        private set
    @Volatile internal var lastHarnessGoal: String = ""
        private set
    @Volatile internal var lastHarnessResult: HarnessRunResult? = null
        private set
    @Volatile internal var currentHarnessStep: Int = 0
        private set
    @Volatile internal var activeTaskId: String? = null
        private set
    @Volatile internal var pendingOpenTaskId: String? = null
    @Volatile internal var taskHistoryVersion: Long = 0L
        private set

    internal val running: Boolean get() = httpServer?.isRunning == true
    internal val boundPort: Int get() = httpServer?.boundPort ?: config.port
    internal var stopping = false
        private set
    internal var message = ""
        private set

    internal fun consumeMessage(): String = message.also { message = "" }

    private var outstanding: PendingGesture? = null
    internal lateinit var keyManager: ApiKeyManager
        private set
    internal lateinit var taskHistory: TaskHistoryStore
        private set
    internal lateinit var debugTraces: DebugTraceStore
        private set
    internal val memoryController by lazy { MemoryController(memory, ioWriter, handler) }
    private val memory by lazy { MemoryStore(vault::loadMemory, vault::saveMemory) }
    internal lateinit var toolRuntime: ToolRuntime
        private set

    private val callLogsLock = Any()
    private val callLogs = ArrayDeque<McpCallLog>()
    private val harnessLogsLock = Any()
    private val harnessLogs = ArrayDeque<HarnessStepEntry>()

    override fun onCreate() {
        super.onCreate()
        nm.cancel(NOTICE)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Manoe MCP 服务", NotificationManager.IMPORTANCE_LOW)
        )
        policy = runCatching { vault.loadPolicy() }.getOrDefault(SecurityPolicy.BALANCED)
        config = runCatching { vault.loadConfig() }.getOrDefault(ServerConfig())
        llmProfiles = runCatching { vault.loadLlmProfiles() }.getOrDefault(LlmProfileStore())
        desiredActive = runCatching { vault.loadDesiredActive() }.getOrDefault(false)
        onboardingDone = runCatching { vault.loadOnboardingDone() }.getOrDefault(false)
        overlayEnabled = runCatching { vault.loadOverlayEnabled() }.getOrDefault(true)

        val hasStoredKeys = vault.hasStoredApiKeys()
        val loadedKeys = runCatching { vault.loadApiKeys() }
        val storedKeys = loadedKeys.getOrDefault(emptyList())
        keyManager = ApiKeyManager(
            initial = storedKeys,
            onChanged = { list ->
                if (pendingKeys.getAndSet(list) == null) {
                    ioWriter.execute {
                        val snapshot = pendingKeys.getAndSet(null) ?: return@execute
                        runCatching { vault.saveApiKeys(snapshot) }
                    }
                }
            }
        )
        if (!hasStoredKeys) {
            keyManager.ensureDefault()
        } else if (loadedKeys.isFailure) {
            message = "无法解密已保存的 API 密钥，已保留原数据；请重启应用或重新创建密钥。"
        } else if (storedKeys.isEmpty()) {
            keyManager.ensureDefault()
        }

        debugTraces = DebugTraceStore(File(filesDir, "debug_traces"))

        taskHistory = TaskHistoryStore(onChanged = {
            taskHistoryVersion++
            if (historyWriteQueued.compareAndSet(false, true)) {
                ioWriter.execute {
                    historyWriteQueued.set(false)
                    if (historyState == HistoryState.READY) {
                        try {
                            vault.saveTaskHistory(taskHistory.listAll())
                        } catch (_: Exception) {
                            handler.post {
                                message = "任务历史保存失败，请检查设备剩余空间。"
                                changed?.invoke()
                            }
                        }
                    }
                }
            }
        })
        ioWriter.execute {
            try {
                taskHistory.restore(vault.loadTaskHistory())
                historyState = HistoryState.READY
            } catch (_: Exception) {
                historyState = HistoryState.FAILED
                handler.post {
                    message = "任务历史读取失败，已保留原文件。本次启动期间的新任务仅保存在内存中。"
                    changed?.invoke()
                }
                return@execute
            }
            handler.post {
                taskHistoryVersion++
                changed?.invoke()
            }
        }

        toolRuntime = ToolRuntime(
            backend = AndroidDeviceBackend(this),
            renderer = AndroidRenderer(),
            memory = memory.apply {
                onChanged = { handler.post { changed?.invoke() } }
            },
            onVisualEvent = ::onVisualEvent
        )

        val screen = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_DATE_CHANGED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED ->
                        changed?.invoke()
                    Intent.ACTION_SCREEN_OFF -> {
                        bridge?.invalidateWindow()
                        dismissReview?.invoke()
                        if (!config.keepOnLock && running) {
                            stop("屏幕已关闭，MCP 服务已暂停。", userInitiated = false)
                        }
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        if (desiredActive && config.autoStart && !running && !stopping) {
                            start(fromAuto = true)
                        }
                    }
                }
            }
        }
        registerReceiver(screen, IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        })
    }

    internal fun notifications() = nm.areNotificationsEnabled() &&
        (nm.getNotificationChannel(CHANNEL)?.importance ?: 0) >= NotificationManager.IMPORTANCE_LOW

    internal fun unlocked() = getSystemService(PowerManager::class.java).isInteractive &&
        !getSystemService(KeyguardManager::class.java).isKeyguardLocked

    internal fun recentCalls(): List<McpCallLog> = synchronized(callLogsLock) { callLogs.toList() }
    internal fun recentHarnessSteps(): List<HarnessStepEntry> = synchronized(harnessLogsLock) { harnessLogs.toList() }

    private fun recordCall(entry: McpCallLog) {
        synchronized(callLogsLock) {
            callLogs.addFirst(entry)
            while (callLogs.size > 12) callLogs.removeLast()
        }
        handler.post { changed?.invoke() }
    }

    private fun recordHarnessStep(entry: HarnessStepEntry, taskId: String? = activeTaskId, stepOffset: Int = 0) {
        val displayEntry = if (stepOffset > 0) entry.copy(step = entry.step + stepOffset) else entry
        synchronized(harnessLogsLock) {
            harnessLogs.addFirst(displayEntry)
            while (harnessLogs.size > 30) harnessLogs.removeLast()
        }
        if (taskId != null && entry.kind != "think") {
            taskHistory.appendStep(taskId, entry, stepOffset)
            taskHistoryVersion++
        }
        harnessStatus = displayEntry.summary
        currentHarnessStep = displayEntry.step
        bridge?.hud?.onAiStep(displayEntry.step, displayEntry.kind, displayEntry.summary)
        handler.post {
            if (running || harnessRunning) nm.notify(NOTICE, buildNotification())
            changed?.invoke()
        }
    }

    private fun onHarnessThought(step: Int, snippet: String) {
        if (snippet.isBlank()) return
        bridge?.hud?.onAiThought(step, snippet)
    }

    private fun onHarnessPaused(step: Int, prompt: String, fromAskUser: Boolean, resume: (String) -> Unit) {
        harnessWaitingUser = true
        harnessHandoverPrompt = prompt
        harnessStatus = if (fromAskUser) "等待你操作：$prompt" else "已暂停：$prompt"
        val wrappedResume: (String) -> Unit = { reply ->
            harnessWaitingUser = false
            harnessHandoverPrompt = ""
            harnessStatus = "AI 继续执行中…"
            handler.post {
                if (running || harnessRunning) nm.notify(NOTICE, buildNotification())
                changed?.invoke()
            }
            resume(reply)
        }
        bridge?.hud?.onAiPaused(step, prompt, fromAskUser, wrappedResume)
        handler.post {
            if (running || harnessRunning) nm.notify(NOTICE, buildNotification())
            changed?.invoke()
        }
    }

    internal fun pauseHarness() {
        val h = activeHarness ?: return
        if (!harnessRunning || harnessWaitingUser) return
        h.requestPause()
        harnessStatus = "正在暂停任务…"
        handler.post {
            if (running || harnessRunning) nm.notify(NOTICE, buildNotification())
            changed?.invoke()
        }
    }

    internal fun resumeHarnessHandover(userReply: String = "") {
        if (!harnessWaitingUser) return
        harnessWaitingUser = false
        harnessHandoverPrompt = ""
        harnessStatus = "AI 继续执行中…"
        bridge?.hud?.onAiResumed()
        activeHarness?.resume(userReply)
        if (running || harnessRunning) nm.notify(NOTICE, buildNotification())
        changed?.invoke()
    }

    private fun onVisualEvent(event: VisualEvent) {
        if (!overlayEnabled) return
        bridge?.hud?.onVisualEvent(event, fromAi = harnessRunning, step = currentHarnessStep)
    }

    internal fun setOverlayEnabled(value: Boolean) {
        overlayEnabled = value
        runCatching { vault.saveOverlayEnabled(value) }
        bridge?.hud?.setEnabled(value)
        changed?.invoke()
    }

    internal fun stopFromOverlay() {
        handler.post {
            if (harnessRunning) {
                stopHarness()
            } else if (running) {
                stop("已通过屏幕浮窗停止 MCP 服务。", userInitiated = true)
            }
        }
    }

    internal fun setPolicy(next: SecurityPolicy) {
        if (running || harnessRunning || policy == next) return
        if (runCatching { vault.savePolicy(next) }.isFailure) {
            message = "无法保存安全策略设置。"
            changed?.invoke()
            return
        }
        policy = next
        bridge?.newSession()
        changed?.invoke()
    }

    internal fun updateConfig(next: ServerConfig) {
        if (running || config == next) return
        if (!next.validPort) {
            message = "端口必须在 1024..65535 之间。"
            changed?.invoke()
            return
        }
        if (runCatching { vault.saveConfig(next) }.isFailure) {
            message = "无法保存服务设置。"
            changed?.invoke()
            return
        }
        config = next
        if (!next.autoStart && !running) {
            setDesiredActive(false)
        }
        message = ""
        changed?.invoke()
    }

    internal fun saveLlmProfile(profile: LlmProfile, activate: Boolean = true): Boolean {
        if (harnessRunning) return false
        val updated = llmProfiles.upsert(profile, activate = activate)
        if (runCatching { vault.saveLlmProfiles(updated) }.isFailure) {
            message = "无法加密保存模型 API 配置。"
            changed?.invoke()
            return false
        }
        llmProfiles = updated
        llmProfilesVersion++
        message = "模型预设「${profile.name}」已加密保存。"
        changed?.invoke()
        return true
    }

    internal fun deleteLlmProfile(id: String): Boolean {
        if (harnessRunning || llmProfiles.profiles.size <= 1) return false
        val updated = llmProfiles.delete(id)
        if (updated == llmProfiles) return false
        if (runCatching { vault.saveLlmProfiles(updated) }.isFailure) return false
        llmProfiles = updated
        llmProfilesVersion++
        message = "已删除模型预设。"
        changed?.invoke()
        return true
    }

    internal fun createApiKey(name: String): ApiKeyRecord {
        val created = keyManager.create(name)
        message = "已创建密钥「${created.name}」。"
        changed?.invoke()
        return created
    }

    internal fun revokeApiKey(id: String) {
        if (keyManager.list().size <= 1) {
            message = "至少保留一把可用 API 密钥，请先创建新密钥后再吊销。"
            changed?.invoke()
            return
        }
        if (keyManager.revoke(id)) {
            message = "已吊销 API 密钥。"
            changed?.invoke()
        }
    }

    private fun setDesiredActive(active: Boolean) {
        desiredActive = active
        runCatching { vault.saveDesiredActive(active) }
    }

    internal fun setOnboardingDone(done: Boolean) {
        onboardingDone = done
        runCatching { vault.saveOnboardingDone(done) }
        changed?.invoke()
    }

    internal fun onSystemTrigger(source: String) {
        handler.post {
            if (!desiredActive || !config.autoStart || running || stopping) return@post
            if (bridge == null || !notifications()) return@post
            if (!config.keepOnLock && !unlocked()) return@post
            message = if (source == "boot") "开机自启动：已恢复本地 MCP 服务。" else "无障碍服务已恢复：已自动启动 MCP 服务。"
            start(fromAuto = true)
        }
    }

    internal fun onBridgeLost(reason: String) {
        handler.post {
            stopHarness()
            message = if (running) "$reason（无障碍断开期间 MCP 工具暂不可用）" else reason
            if (running || harnessRunning) nm.notify(NOTICE, buildNotification())
            changed?.invoke()
        }
    }

    internal fun lanAddresses(): List<String> {
        val preferred = ArrayList<String>()
        val others = ArrayList<String>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress &&
                        (addr.isSiteLocalAddress || isTunnelAddress(iface.name, addr.address))) {
                        val ip = addr.hostAddress ?: continue
                        val n = iface.name.lowercase()
                        if (n.startsWith("wlan") || n.startsWith("eth") || n.startsWith("en")) {
                            preferred.add(ip)
                        } else {
                            others.add(ip)
                        }
                    }
                }
            }
        }
        return (preferred + others).distinct()
    }

    internal fun primaryLanUrl(): String {
        val ip = lanAddresses().firstOrNull()
        return if (ip != null) "http://$ip:$boundPort/mcp" else "http://<手机局域网IP>:$boundPort/mcp"
    }

    internal fun loopbackUrl(): String = "http://127.0.0.1:$boundPort/mcp"

    internal fun buildAgentConfigPrompt(key: ApiKeyRecord): String {
        val url = if (config.bindAll) primaryLanUrl() else loopbackUrl()
        val extra = if (config.bindAll) "\n如果是运行在这台手机本机的 Agent（如 dsh / Termux），请将 url 改为：${loopbackUrl()}" else ""
        return """请帮我把下面这台 Android 手机上的 Manoe Streamable HTTP MCP 服务器添加到你的 MCP 配置中。确认工具列表为 device、app、act、ask_user 和 memory，再调用 act({"steps":[],"observe":{"mode":"none"}}) 验收连通性。$extra

```json
{
  "url": "$url",
  "headers": {
    "Authorization": "Bearer ${key.token}"
  }
}
```"""
    }

    internal fun buildNotification(): Notification {
        val immutable = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val halt = PendingIntent.getBroadcast(this, 1, Intent(this, Stop::class.java), immutable)
        val open = PendingIntent.getActivity(this, 2, Intent(this, Dashboard::class.java), immutable)
        val pauseToggle = PendingIntent.getBroadcast(this, 3, Intent(this, PauseToggle::class.java), immutable)
        val title = when {
            harnessRunning && harnessWaitingUser -> "Manoe AI 已暂停 · 等待操作"
            harnessRunning -> "Manoe AI 任务执行中"
            bridge == null -> "Manoe MCP · 等待无障碍服务"
            else -> "Manoe MCP 服务运行中"
        }
        val text = when {
            harnessRunning && harnessStatus.isNotEmpty() -> harnessStatus
            !running -> "本地 AI 任务后台保活中（未开放 MCP 端口）"
            config.bindAll -> "${primaryLanUrl()} · 127.0.0.1:$boundPort"
            else -> loopbackUrl()
        }
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(resources.getIdentifier("mark", "drawable", packageName))
            .setContentTitle(title)
            .setContentText(text)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(open)
            .setOngoing(true)
        if (harnessRunning) {
            val toggleLabel = if (harnessWaitingUser) "继续" else "暂停"
            builder.addAction(Notification.Action.Builder(null, toggleLabel, pauseToggle).build())
        }
        builder.addAction(Notification.Action.Builder(null, "立即停止", halt).build())
        return builder.build()
    }

    private fun syncForegroundService() {
        val keepAlive = running || harnessRunning
        if (keepAlive) {
            if (notifications()) {
                runCatching { startForegroundService(Intent(this, ServerService::class.java)) }
                    .onFailure { nm.notify(NOTICE, buildNotification()) }
                nm.notify(NOTICE, buildNotification())
            }
        } else if (!stopping) {
            runCatching { stopService(Intent(this, ServerService::class.java)) }
            nm.cancel(NOTICE)
        }
    }

    internal fun start(fromAuto: Boolean = false) {
        if (running || stopping) return
        if (!notifications()) {
            message = "请先开启前台通知权限。"
            changed?.invoke()
            return
        }
        val srv = McpHttpServer(
            bindHost = config.bindHost,
            port = config.port,
            keys = keyManager,
            engine = toolRuntime,
            healthSupplier = {
                jObj(
                    "ok" to true,
                    "server" to "manoe-standalone",
                    "version" to MANOE_VERSION,
                    "accessibility_ready" to (bridge != null),
                    "policy" to policy.wire
                )
            },
            onCallLog = ::recordCall
        )
        try {
            srv.start()
        } catch (e: Exception) {
            message = "启动失败（端口 ${config.port} 可能被占用）：${e.message}"
            changed?.invoke()
            return
        }
        httpServer = srv
        bridge?.newSession()
        toolRuntime.device.clearSnapshots()
        if (!fromAuto) setDesiredActive(true)
        runCatching { startForegroundService(Intent(this, ServerService::class.java)) }
            .onFailure { nm.notify(NOTICE, buildNotification()) }
        message = if (config.bindAll) {
            "MCP 服务已启动：监听 0.0.0.0:${srv.boundPort}（本机与局域网均可直连）。"
        } else {
            "MCP 服务已启动：仅监听本机 127.0.0.1:${srv.boundPort}。"
        }
        changed?.invoke()
    }

    internal fun stop(reason: String = "MCP 服务已停止。", userInitiated: Boolean = true) {
        if (userInitiated) setDesiredActive(false)
        stopHarness()
        val srv = httpServer
        httpServer = null
        srv?.stop()
        toolRuntime.device.clearSnapshots()
        stopping = outstanding != null
        if (!stopping) {
            runCatching { stopService(Intent(this, ServerService::class.java)) }
            nm.cancel(NOTICE)
        }
        message = reason
        changed?.invoke()
    }

    internal fun openTaskResult(taskId: String?) {
        val id = taskId ?: return
        pendingOpenTaskId = id
        val intent = Intent(this, Dashboard::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(Dashboard.EXTRA_OPEN_TASK_ID, id)
        }
        // Start directly from the HUD tap while its window is still visible. Some ROMs
        // silently ignore background launches, so wait for Dashboard to acknowledge it.
        runCatching { (bridge ?: this).startActivity(intent) }
        handler.postDelayed({
            if (pendingOpenTaskId != id) return@postDelayed
            val posted = notifications() && runCatching {
                val open = PendingIntent.getActivity(this, RESULT_NOTICE, intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                nm.notify(RESULT_NOTICE, Notification.Builder(this, CHANNEL)
                    .setSmallIcon(resources.getIdentifier("mark", "drawable", packageName))
                    .setContentTitle("查看 Manoe 任务结果")
                    .setContentText("点按返回任务详情")
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setContentIntent(open).setAutoCancel(true).build())
            }.isSuccess
            bridge?.hud?.showResultFallback(id, posted)
        }, 1200L)
    }

    internal fun clearPendingResult(id: String) {
        if (pendingOpenTaskId != id) return
        pendingOpenTaskId = null
        nm.cancel(RESULT_NOTICE)
        bridge?.hud?.dismissResult(id)
    }


    internal fun deleteTaskRecords(ids: Set<String>): Int {
        val deleted = taskHistory.deleteAll(ids)
        if (deleted.isNotEmpty()) {
            pendingOpenTaskId?.takeIf { it in deleted }?.let(::clearPendingResult)
            debugTraces.deleteAll(deleted)
            changed?.invoke()
        }
        return deleted.size
    }

    private fun buildDebugTraceEnv(): DebugTraceEnv {
        val appVer = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: MANOE_VERSION
        val screen = runCatching { device.geometry(this, packageName) }.getOrNull()
        val cfg = llmConfig
        return DebugTraceEnv(
            appVersion = appVer,
            deviceModel = device.profile.model,
            manufacturer = android.os.Build.MANUFACTURER.orEmpty(),
            androidSdk = device.profile.sdk,
            screenWidth = screen?.width ?: resources.displayMetrics.widthPixels,
            screenHeight = screen?.height ?: resources.displayMetrics.heightPixels,
            securityPolicy = policy.wire,
            overlayEnabled = overlayEnabled,
            accessibilityReady = bridge != null,
            provider = cfg.provider.id,
            model = cfg.model,
            vision = cfg.vision,
            maxSteps = cfg.maxSteps,
            configuredContextWindow = cfg.contextWindow,
            customSystemPrompt = cfg.systemPrompt.isNotBlank(),
            recentMcpCalls = recentCalls()
        )
    }

    internal fun suggestedDebugZipName(taskId: String): String? {
        val record = taskHistory.get(taskId) ?: return null
        return debugTraces.suggestedZipName(record)
    }

    internal fun writeDebugBundleZip(taskId: String, output: OutputStream): DebugBundleStats? {
        val record = taskHistory.get(taskId) ?: return null
        return debugTraces.writeZipBundle(record, buildDebugTraceEnv(), output)
    }

    internal fun runHarnessTask(goal: String): String? {
        if (harnessRunning) return null
        if (bridge == null) {
            message = "请先开启无障碍服务再执行 AI 任务。"
            changed?.invoke()
            return null
        }
        if (!llmConfig.isConfigured) {
            message = "请先填写模型 API 地址和模型名称。"
            changed?.invoke()
            return null
        }
        val cleanGoal = goal.trim()
        if (cleanGoal.isEmpty()) return null
        val record = taskHistory.startTask(cleanGoal, llmConfig.model)
        launchHarnessRun(record, prompt = cleanGoal, priorTurns = emptyList(), stepOffset = 0)
        return record.id
    }

    internal fun continueHarnessTask(taskId: String, followUp: String): Boolean {
        if (harnessRunning) return false
        if (bridge == null) {
            message = "请先开启无障碍服务再执行 AI 任务。"
            changed?.invoke()
            return false
        }
        if (!llmConfig.isConfigured) {
            message = "请先填写模型 API 地址和模型名称。"
            changed?.invoke()
            return false
        }
        val cleanFollowUp = followUp.trim()
        if (cleanFollowUp.isEmpty()) return false
        val existing = taskHistory.get(taskId) ?: return false
        if (existing.status == "running") return false
        val priorTurns = existing.turns
        val stepOffset = existing.stepsUsed
        val resumed = taskHistory.resumeTask(taskId, cleanFollowUp, llmConfig.model) ?: return false
        launchHarnessRun(resumed, prompt = cleanFollowUp, priorTurns = priorTurns, stepOffset = stepOffset)
        return true
    }

    private fun askWindowReview(service: Bridge, target: ReviewTarget, tool: String,
                                harness: MiniHarness, trace: (JObj) -> Unit): ReviewChoice {
        val result = CompletableFuture<ReviewChoice?>()
        handler.post {
            if (activeHarness !== harness || harness.stopping || bridge !== service ||
                !unlocked() || outstanding != null || dismissReview != null || !service.reviewStillCurrent(target)) {
                result.complete(null)
                return@post
            }
            val status = harnessStatus
            lateinit var panel: WindowReview
            fun finish(choice: ReviewChoice?) {
                if (result.isDone) return
                runCatching { panel.dismiss() }
                dismissReview = null
                harnessStatus = status
                result.complete(if (unlocked() && bridge === service) choice else null)
                if (running || harnessRunning) nm.notify(NOTICE, buildNotification())
                changed?.invoke()
            }
            panel = WindowReview(service, target, tool, ::finish)
            dismissReview = { finish(null) }
            harnessStatus = "等待你审查窗口访问请求"
            runCatching { panel.show() }.onSuccess { trace(target.traceEvent("shown")) }
                .onFailure { finish(null) }
            if (running || harnessRunning) nm.notify(NOTICE, buildNotification())
            changed?.invoke()
        }
        while (true) {
            try {
                return result.get(250, java.util.concurrent.TimeUnit.MILLISECONDS)
                    ?: throw Rejected("window_mismatch", "review_cancelled")
            } catch (_: java.util.concurrent.TimeoutException) {
                if (!service.reviewStillCurrent(target)) {
                    handler.post { if (!result.isDone) dismissReview?.invoke() }
                    throw Rejected("window_mismatch", "review_target_changed")
                }
            }
        }
    }

    private fun launchHarnessRun(
        record: TaskRecord,
        prompt: String,
        priorTurns: List<TaskTurn>,
        stepOffset: Int
    ) {
        synchronized(harnessLogsLock) { harnessLogs.clear() }
        val taskId = record.id
        val debugSession by lazy { debugTraces.startSession(taskId, stepOffset = stepOffset) }
        val reviews = WindowReviews()
        lateinit var harness: MiniHarness
        harness = MiniHarness(
            engine = toolRuntime,
            config = llmConfig,
            reviewTool = { name, args, call ->
                val service = bridge
                val step = harness.toolStep
                val trace: (JObj) -> Unit = { event ->
                    debugSession.recordEvent(event.put("tool", name).put("step", step))
                }
                if (service == null) call() else service.withWindowReview(name, args, reviews,
                    { target -> askWindowReview(service, target, name, harness, trace) }, trace, call)
            },
            onProgress = { entry -> recordHarnessStep(entry, taskId = taskId, stepOffset = stepOffset) },
            onThought = { step, snippet -> onHarnessThought(step + stepOffset, snippet) },
            onPauseState = { step, msg, fromAsk, resume ->
                onHarnessPaused(step + stepOffset, msg, fromAsk, resume)
            },
            onDebugEvent = { event -> debugSession.recordEvent(event) },
            onDebugImage = { step, seq, toolName, mime, dataBase64 ->
                debugSession.saveFrame(step, seq, toolName, mime, dataBase64)
            }
        )
        activeHarness = harness
        activeTaskId = taskId
        harnessRunning = true
        harnessWaitingUser = false
        harnessHandoverPrompt = ""
        lastHarnessGoal = record.goal
        lastHarnessResult = null
        currentHarnessStep = stepOffset
        harnessStatus = if (stepOffset > 0) "继续执行追加指令…" else "准备执行任务…"
        bridge?.hud?.onAiStart(prompt)
        // Keep foreground service alive without silently opening the LAN MCP HTTP port
        syncForegroundService()
        changed?.invoke()

        harnessExecutor.execute {
            val gestureListener = debugSession::recordGesture
            bridge?.onGestureDebug = gestureListener
            val until = SystemClock.elapsedRealtime() + 450L
            while (dashboardFocused && !harness.stopping && SystemClock.elapsedRealtime() < until) {
                SystemClock.sleep(16L)
            }
            val result = try {
                harness.run(prompt, priorTurns = priorTurns)
            } finally {
                val b = bridge
                if (b?.onGestureDebug === gestureListener) b.onGestureDebug = null
            }
            handler.post {
                if (activeHarness === harness) {
                    activeHarness = null
                    activeTaskId = null
                    harnessRunning = false
                }
                harnessWaitingUser = false
                harnessHandoverPrompt = ""
                val finished = taskHistory.finishTask(
                    taskId = taskId,
                    ok = result.ok,
                    cancelled = result.cancelled,
                    finalText = result.finalText,
                    stepsUsedInRound = result.stepsUsed,
                    stepOffset = stepOffset,
                    promptTokensDelta = result.promptTokens,
                    completionTokensDelta = result.completionTokens,
                    keyFacts = result.keyFacts,
                    lastAppPackage = result.lastAppPackage
                )
                val totalSteps = finished?.stepsUsed ?: (stepOffset + result.stepsUsed)
                lastHarnessResult = result.copy(stepsUsed = totalSteps)
                currentHarnessStep = totalSteps
                harnessStatus = result.finalText
                bridge?.hud?.onAiEnd(result.ok, result.cancelled, totalSteps, result.finalText, taskId = taskId)
                message = if (result.ok) "AI 任务已完成（${totalSteps} 步）" else "AI 任务已结束，点击任务记录查看详情。"
                syncForegroundService()
                changed?.invoke()
            }
        }
    }

    internal fun stopHarness() {
        val h = activeHarness ?: return
        harnessWaitingUser = false
        harnessHandoverPrompt = ""
        h.cancel()
        dismissReview?.invoke()
        harnessStatus = "正在停止任务…"
        changed?.invoke()
    }

    internal fun beginGesture(gesture: PendingGesture, timeoutMs: Long) {
        outstanding = gesture
        handler.postDelayed({ endGesture(gesture, false) }, timeoutMs)
    }

    internal fun endGesture(gesture: PendingGesture, success: Boolean) {
        if (outstanding === gesture) {
            outstanding = null
            if (stopping) {
                stopping = false
                runCatching { stopService(Intent(this, ServerService::class.java)) }
                nm.cancel(NOTICE)
                changed?.invoke()
            }
        }
        gesture.complete(success)
    }

}
