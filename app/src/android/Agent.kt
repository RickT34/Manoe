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
import io.manoe.agent.access.AndroidDevice
import io.manoe.agent.access.AndroidDeviceBackend
import io.manoe.agent.access.AndroidRenderer
import io.manoe.agent.core.MANOE_VERSION
import io.manoe.agent.core.device.VisualEvent
import io.manoe.agent.core.device.policy.PendingGesture
import io.manoe.agent.core.device.policy.SecurityPolicy
import io.manoe.agent.core.diagnostics.DebugBundleStats
import io.manoe.agent.core.diagnostics.DebugTraceEnv
import io.manoe.agent.core.diagnostics.DebugTraceStore
import io.manoe.agent.core.llm.LlmConfig
import io.manoe.agent.core.llm.LlmProfile
import io.manoe.agent.core.llm.LlmProfileStore
import io.manoe.agent.core.mcp.ApiKeyManager
import io.manoe.agent.core.mcp.ApiKeyRecord
import io.manoe.agent.core.mcp.McpCallLog
import io.manoe.agent.core.mcp.ServerConfig
import io.manoe.agent.core.memory.MemoryStore
import io.manoe.agent.core.task.TaskHistoryStore
import io.manoe.agent.core.tools.ToolRuntime
import io.manoe.agent.runtime.MemoryController
import io.manoe.agent.runtime.ServerController
import io.manoe.agent.runtime.TaskController
import io.manoe.agent.runtime.buildNotification
import io.manoe.agent.storage.Vault
import java.io.File
import java.io.OutputStream
import java.util.concurrent.Executors

internal const val CHANNEL = "mcp_server"
internal const val NOTICE = 42
private const val RESULT_NOTICE = 43

class Agent : Application() {
    internal val device = AndroidDevice()
    private val tasks = TaskController(this)
    internal val reviewPending get() = tasks.reviewPending
    internal fun stopHarness() = tasks.stopHarness()
    internal fun pauseHarness() = tasks.pauseHarness()
    internal fun resumeHarnessHandover(reply: String = "") = tasks.resumeHarnessHandover(reply)
    internal fun runHarnessTask(goal: String) = tasks.runHarnessTask(goal)
    internal fun continueHarnessTask(id: String, followUp: String) = tasks.continueHarnessTask(id, followUp)
    internal val harnessRunning get() = tasks.harnessRunning
    internal val harnessWaitingUser get() = tasks.harnessWaitingUser
    internal val harnessHandoverPrompt get() = tasks.harnessHandoverPrompt
    internal val harnessStatus get() = tasks.harnessStatus
    internal val lastHarnessGoal get() = tasks.lastHarnessGoal
    internal val lastHarnessResult get() = tasks.lastHarnessResult
    internal val currentHarnessStep get() = tasks.currentHarnessStep
    internal val activeTaskId get() = tasks.activeTaskId
    internal val handler = Handler(Looper.getMainLooper())
    private val ioWriter = Executors.newSingleThreadExecutor { r ->
        Thread(r, "manoe-io-writer").apply { isDaemon = true }
    }
    private val historyWriteQueued = java.util.concurrent.atomic.AtomicBoolean()
    internal enum class HistoryState { LOADING, READY, FAILED }
    @Volatile internal var historyState = HistoryState.LOADING
        private set
    private val pendingKeys = java.util.concurrent.atomic.AtomicReference<List<ApiKeyRecord>?>()
    private val vault by lazy { Vault(this) }
    internal val nm by lazy { getSystemService(NotificationManager::class.java) }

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
    internal fun refreshTile() {
        runCatching {
            android.service.quicksettings.TileService.requestListeningState(
                this, android.content.ComponentName(this, QuickTile::class.java))
        }
    }

    @Volatile internal var bridge: Bridge? = null
        set(value) { field = value; refreshTile() }
    @Volatile internal var dashboardFocused = false
    @Volatile internal var pendingOpenTaskId: String? = null
    @Volatile internal var taskHistoryVersion: Long = 0L

    private val server = ServerController(this)
    internal val running: Boolean get() = server.running
    internal val boundPort: Int get() = server.boundPort
    internal var stopping = false
    internal var message = ""

    internal fun consumeMessage(): String = message.also { message = "" }

    internal var outstanding: PendingGesture? = null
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
                        tasks.cancelReview()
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

    internal fun recordCall(entry: McpCallLog) {
        synchronized(callLogsLock) {
            callLogs.addFirst(entry)
            while (callLogs.size > 12) callLogs.removeLast()
        }
        handler.post { changed?.invoke() }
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

    internal fun setDesiredActive(active: Boolean) {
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

    internal fun start(fromAuto: Boolean = false) = server.start(fromAuto)
    internal fun stop(reason: String = "MCP 服务已停止。", userInitiated: Boolean = true) =
        server.stop(reason, userInitiated)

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
