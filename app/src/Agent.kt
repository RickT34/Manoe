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
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.CompletableFuture

internal const val CHANNEL = "mcp_server"
internal const val NOTICE = 42
internal val capabilities = sessionCapabilities(Build.VERSION.SDK_INT)

class Stop : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val agent = context.applicationContext as Agent
        if (agent.harnessRunning && !agent.running) {
            agent.stopHarness()
        } else {
            agent.stopHarness()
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
    private val handler = Handler(Looper.getMainLooper())
    private val historyWriter = Executors.newSingleThreadExecutor()
    private val pendingHistory = java.util.concurrent.atomic.AtomicReference<List<TaskRecord>?>()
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
    internal var busy = false
        private set
    internal var message = ""
        private set

    internal fun consumeMessage(): String = message.also { message = "" }

    private var outstanding: PendingGesture? = null
    internal lateinit var keyManager: ApiKeyManager
        private set
    internal lateinit var taskHistory: TaskHistoryStore
        private set
    internal lateinit var mcpEngine: McpEngine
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

        val storedKeys = runCatching { vault.loadApiKeys() }.getOrDefault(emptyList())
        keyManager = ApiKeyManager(
            initial = storedKeys,
            onChanged = { list -> runCatching { vault.saveApiKeys(list) } }
        )
        keyManager.ensureDefault()

        val storedHistory = runCatching { vault.loadTaskHistory() }.getOrDefault(emptyList())
        taskHistory = TaskHistoryStore(
            initial = storedHistory,
            onChanged = { list ->
                taskHistoryVersion++
                if (pendingHistory.getAndSet(list) == null) {
                    historyWriter.execute {
                        val snapshot = pendingHistory.getAndSet(null) ?: return@execute
                        runCatching { vault.saveTaskHistory(snapshot) }.onFailure {
                            handler.post {
                                message = "任务历史保存失败，请检查设备剩余空间。"
                                changed?.invoke()
                            }
                        }
                    }
                }
            }
        )

        mcpEngine = McpEngine(
            backend = LocalBackend(),
            renderer = AndroidRenderer(),
            onVisualEvent = ::onVisualEvent
        )

        val screen = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> {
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
        if (running || harnessRunning || busy || policy == next) return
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
        if (running || busy || config == next) return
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

    internal fun updateLlmConfig(next: LlmConfig): Boolean {
        val active = llmProfiles.activeProfile
        val nextName = if (active.name == "默认模型" && next.model.isNotBlank()) next.model.trim().take(28) else active.name
        return saveLlmProfile(active.copy(name = nextName, config = next), activate = true)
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
            if (!desiredActive || !config.autoStart || running || stopping || busy) return@post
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
        return """请帮我把下面这台 Android 手机上的 Manoe Streamable HTTP MCP 服务器添加到你的 MCP 配置中，并用 device_list 验收连通性：$extra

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
        if (running || stopping || busy) return
        if (!notifications()) {
            message = "请先开启前台通知权限。"
            changed?.invoke()
            return
        }
        val srv = McpHttpServer(
            bindHost = config.bindHost,
            port = config.port,
            keys = keyManager,
            engine = mcpEngine,
            healthSupplier = {
                jObj(
                    "ok" to true,
                    "server" to "manoe-standalone",
                    "version" to McpEngine.VERSION,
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
        mcpEngine.clearSnapshots()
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
        mcpEngine.clearSnapshots()
        stopping = outstanding != null
        if (!stopping) {
            runCatching { stopService(Intent(this, ServerService::class.java)) }
            nm.cancel(NOTICE)
        }
        message = reason
        changed?.invoke()
    }

    internal fun openTaskResult(taskId: String?) {
        handler.post {
            val targetId = taskId ?: taskHistory.listAll().firstOrNull()?.id
            pendingOpenTaskId = targetId
            val intent = Intent(this, Dashboard::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
                if (targetId != null) putExtra(Dashboard.EXTRA_OPEN_TASK_ID, targetId)
            }
            val startedViaBridge = runCatching {
                val b = bridge ?: return@runCatching false
                b.startActivity(intent)
                true
            }.getOrDefault(false)
            if (!startedViaBridge) {
                runCatching { startActivity(intent) }
            }
        }
    }

    internal fun deleteTaskRecord(taskId: String): Boolean {
        val deleted = taskHistory.delete(taskId)
        if (deleted) {
            taskHistoryVersion++
            changed?.invoke()
        }
        return deleted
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
                                harness: MiniHarness): ReviewChoice {
        val result = CompletableFuture<ReviewChoice>()
        handler.post {
            if (activeHarness !== harness || harness.stopping || bridge !== service ||
                !unlocked() || outstanding != null || dismissReview != null) {
                result.complete(ReviewChoice.DENY)
                return@post
            }
            val status = harnessStatus
            lateinit var panel: WindowReview
            fun finish(choice: ReviewChoice) {
                if (result.isDone) return
                runCatching { panel.dismiss() }
                dismissReview = null
                harnessStatus = status
                result.complete(if (unlocked() && bridge === service) choice else ReviewChoice.DENY)
                if (running || harnessRunning) nm.notify(NOTICE, buildNotification())
                changed?.invoke()
            }
            panel = WindowReview(service, target, tool, ::finish)
            dismissReview = { finish(ReviewChoice.DENY) }
            harnessStatus = "等待你审查窗口访问请求"
            runCatching { panel.show() }.onFailure { finish(ReviewChoice.DENY) }
            if (running || harnessRunning) nm.notify(NOTICE, buildNotification())
            changed?.invoke()
        }
        return result.get()
    }

    private fun launchHarnessRun(
        record: TaskRecord,
        prompt: String,
        priorTurns: List<TaskTurn>,
        stepOffset: Int
    ) {
        synchronized(harnessLogsLock) { harnessLogs.clear() }
        val taskId = record.id
        val reviews = WindowReviews()
        lateinit var harness: MiniHarness
        harness = MiniHarness(
            engine = mcpEngine,
            config = llmConfig,
            reviewTool = { name, args, call ->
                val service = bridge
                if (service == null) call() else service.withWindowReview(name, args, reviews,
                    { target -> askWindowReview(service, target, name, harness) }, call)
            },
            onProgress = { entry -> recordHarnessStep(entry, taskId = taskId, stepOffset = stepOffset) },
            onThought = { step, snippet -> onHarnessThought(step + stepOffset, snippet) },
            onPauseState = { step, msg, fromAsk, resume ->
                onHarnessPaused(step + stepOffset, msg, fromAsk, resume)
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
            val until = SystemClock.elapsedRealtime() + 450L
            while (dashboardFocused && !harness.stopping && SystemClock.elapsedRealtime() < until) {
                SystemClock.sleep(16L)
            }
            val result = harness.run(prompt, priorTurns = priorTurns)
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

    private inner class LocalBackend : DeviceBackend {
        override val maxGestureStrokes = android.accessibilityservice.GestureDescription.getMaxStrokeCount()

        private fun activeBridge(): Bridge =
            bridge ?: throw Rejected("not_ready", "accessibility_not_ready")

        private fun checkLive(service: Bridge, elapsedDeadline: Long) {
            if (dismissReview != null) throw Rejected("window_review_pending")
            if (bridge !== service) throw Rejected("not_ready", "accessibility_lost")
            if (!config.keepOnLock && !unlocked()) throw Rejected("screen_locked")
            if (SystemClock.elapsedRealtime() >= elapsedDeadline) throw Rejected("timeout")
        }

        private fun toElapsedDeadline(wallDeadlineMs: Long): Long {
            val remaining = maxOf(1000L, wallDeadlineMs - System.currentTimeMillis())
            return SystemClock.elapsedRealtime() + remaining
        }

        private fun parseInfoObj(obj: JSONObject): DeviceInfoSnapshot = DeviceInfoSnapshot(
            model = obj.optString("model", Build.MODEL.take(80)),
            sdk = obj.optInt("sdk", Build.VERSION.SDK_INT),
            width = obj.optInt("width", 1080),
            height = obj.optInt("height", 2400),
            rotation = obj.optInt("rotation", 0),
            screenOn = obj.optBoolean("screenOn", unlocked()),
            pkg = obj.optString("package", ""),
            activity = obj.optString("activity", ""),
            policy = obj.optString("policy", policy.wire),
            canOpen = obj.optBoolean("canOpen", false),
            protectedReason = if (obj.has("protectedReason")) obj.optString("protectedReason") else null,
            protectedDetail = if (obj.has("protectedDetail")) obj.optString("protectedDetail") else null,
            keyboard = if (obj.has("keyboard")) obj.optBoolean("keyboard") else null,
            imeBounds = obj.optJSONArray("imeBounds")?.takeIf { it.length() == 4 }?.let { arr ->
                Box(arr.optInt(0), arr.optInt(1), arr.optInt(2), arr.optInt(3))
            }
        )

        override fun isAccessibilityReady(): Boolean = bridge != null

        override fun deviceMetadata(): DeviceMeta {
            val b = bridge
            val meta = b?.metadata()
            return DeviceMeta(
                model = meta?.optString("model") ?: Build.MODEL.take(80),
                sdk = meta?.optInt("sdk") ?: Build.VERSION.SDK_INT,
                width = meta?.optInt("width") ?: resources.displayMetrics.widthPixels,
                height = meta?.optInt("height") ?: resources.displayMetrics.heightPixels,
                policy = policy,
                capabilities = capabilities
            )
        }

        override fun info(deadlineMs: Long): DeviceInfoSnapshot {
            val service = activeBridge()
            val d = toElapsedDeadline(deadlineMs)
            val res = service.execute("info", JSONObject(), d) { checkLive(service, d) }
            return parseInfoObj(res)
        }

        override fun tree(deadlineMs: Long): Pair<String, DeviceInfoSnapshot> {
            val service = activeBridge()
            val d = toElapsedDeadline(deadlineMs)
            val res = service.execute("tree", JSONObject(), d) { checkLive(service, d) }
            val xml = res.getString("xml")
            val info = res.optJSONObject("info")?.let(::parseInfoObj) ?: info(deadlineMs)
            return xml to info
        }

        override fun capturePixelImage(deadlineMs: Long): Pair<PixelImage, DeviceInfoSnapshot> =
            capture(deadlineMs, false).let { it.image to it.info }

        override fun captureFrameWithTree(deadlineMs: Long) = capture(deadlineMs, true)

        private fun capture(deadlineMs: Long, withTree: Boolean): CapturedFrame {
            val service = activeBridge()
            val d = toElapsedDeadline(deadlineMs)
            val (img, info, xml) = service.capturePixelImage(d, withTree) { checkLive(service, d) }
            return CapturedFrame(img, parseInfoObj(info), xml)
        }

        override fun apps(deadlineMs: Long): List<Pair<String, String>> {
            val service = activeBridge()
            val d = toElapsedDeadline(deadlineMs)
            val res = service.execute("apps", JSONObject(), d) { checkLive(service, d) }
            val arr = res.getJSONArray("apps")
            val out = ArrayList<Pair<String, String>>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.getJSONObject(i)
                out.add(item.getString("package") to item.getString("name"))
            }
            return out
        }

        private fun expectedJson(screen: TargetScreen): JSONObject = json(
            "package" to screen.pkg,
            "width" to screen.width,
            "height" to screen.height,
            "rotation" to screen.rotation
        )

        override fun tap(x: Int, y: Int, durationMs: Int, expected: TargetScreen, deadlineMs: Long) {
            val service = activeBridge()
            val d = toElapsedDeadline(deadlineMs)
            val args = json("expected" to expectedJson(expected), "x" to x, "y" to y, "duration_ms" to durationMs)
            service.execute("tap", args, d) { checkLive(service, d) }
        }

        override fun swipe(
            x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int, expected: TargetScreen, deadlineMs: Long
        ) {
            val service = activeBridge()
            val d = toElapsedDeadline(deadlineMs)
            val args = json(
                "expected" to expectedJson(expected),
                "x1" to x1, "y1" to y1, "x2" to x2, "y2" to y2, "duration_ms" to durationMs
            )
            service.execute("swipe", args, d) { checkLive(service, d) }
        }

        override fun gesture(strokes: List<TouchStroke>, expected: TargetScreen, deadlineMs: Long, checkActive: () -> Unit) {
            val service = activeBridge()
            val d = toElapsedDeadline(deadlineMs)
            service.execute("swipe", json("expected" to expectedJson(expected)), d, strokes) {
                checkActive()
                checkLive(service, d)
            }
        }

        override fun input(text: String, clear: Boolean, expected: TargetScreen, deadlineMs: Long) {
            inputWithAction(text, clear, "none", expected, deadlineMs)
        }

        override fun inputWithAction(
            text: String,
            clear: Boolean,
            editorAction: String,
            expected: TargetScreen,
            deadlineMs: Long
        ): Boolean {
            val service = activeBridge()
            val d = toElapsedDeadline(deadlineMs)
            val args = json("expected" to expectedJson(expected), "text" to text, "clear" to clear)
            if (editorAction != "none") args.put("editor_action", editorAction)
            val res = service.execute("input", args, d) { checkLive(service, d) }
            return res.optBoolean("editorActionSent", false)
        }

        override fun key(keyName: String, deadlineMs: Long) {
            val service = activeBridge()
            val d = toElapsedDeadline(deadlineMs)
            service.execute("key", json("key" to keyName), d) { checkLive(service, d) }
        }

        override fun openApp(pkg: String, deadlineMs: Long) {
            val service = activeBridge()
            val d = toElapsedDeadline(deadlineMs)
            service.execute("open", json("package" to pkg), d) { checkLive(service, d) }
        }
    }
}
