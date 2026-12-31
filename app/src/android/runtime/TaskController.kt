package io.manoe.agent.runtime

import android.os.SystemClock
import io.manoe.agent.Agent
import io.manoe.agent.Bridge
import io.manoe.agent.NOTICE
import io.manoe.agent.access.WindowReview
import io.manoe.agent.access.reviewStillCurrent
import io.manoe.agent.access.withWindowReview
import io.manoe.agent.core.device.policy.Rejected
import io.manoe.agent.core.device.policy.ReviewChoice
import io.manoe.agent.core.device.policy.ReviewTarget
import io.manoe.agent.core.device.policy.WindowReviews
import io.manoe.agent.core.diagnostics.traceEvent
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.runner.HarnessRunResult
import io.manoe.agent.core.runner.MiniHarness
import io.manoe.agent.core.task.HarnessStepEntry
import io.manoe.agent.core.task.TaskRecord
import io.manoe.agent.core.task.TaskTurn
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

internal class TaskController(private val app: Agent) {
    val reviewPending get() = dismissReview != null
    fun cancelReview() { dismissReview?.invoke() }

    private val harnessExecutor = Executors.newSingleThreadExecutor()

    @Volatile private var activeHarness: MiniHarness? = null
    @Volatile private var dismissReview: (() -> Unit)? = null
    @Volatile internal var harnessRunning: Boolean = false
        private set(value) { field = value; app.refreshTile() }
    @Volatile internal var harnessWaitingUser: Boolean = false
        private set(value) { field = value; app.refreshTile() }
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
    private fun recordHarnessStep(entry: HarnessStepEntry, taskId: String? = activeTaskId, stepOffset: Int = 0) {
        val displayEntry = if (stepOffset > 0) entry.copy(step = entry.step + stepOffset) else entry
        if (taskId != null && entry.kind != "think") {
            app.taskHistory.appendStep(taskId, entry, stepOffset)
            app.taskHistoryVersion++
        }
        harnessStatus = displayEntry.summary
        currentHarnessStep = displayEntry.step
        app.bridge?.hud?.onAiStep(displayEntry.step, displayEntry.kind, displayEntry.summary)
        app.handler.post {
            if (app.running || harnessRunning) app.nm.notify(NOTICE, app.buildNotification())
            app.changed?.invoke()
        }
    }

    private fun onHarnessThought(step: Int, snippet: String) {
        if (snippet.isBlank()) return
        app.bridge?.hud?.onAiThought(step, snippet)
    }

    private fun onHarnessPaused(step: Int, prompt: String, fromAskUser: Boolean, resume: (String) -> Unit) {
        harnessWaitingUser = true
        harnessHandoverPrompt = prompt
        harnessStatus = if (fromAskUser) "等待你操作：$prompt" else "已暂停：$prompt"
        val wrappedResume: (String) -> Unit = { reply ->
            harnessWaitingUser = false
            harnessHandoverPrompt = ""
            harnessStatus = "AI 继续执行中…"
            app.handler.post {
                if (app.running || harnessRunning) app.nm.notify(NOTICE, app.buildNotification())
                app.changed?.invoke()
            }
            resume(reply)
        }
        app.bridge?.hud?.onAiPaused(step, prompt, fromAskUser, wrappedResume)
        app.handler.post {
            if (app.running || harnessRunning) app.nm.notify(NOTICE, app.buildNotification())
            app.changed?.invoke()
        }
    }

    internal fun pauseHarness() {
        val h = activeHarness ?: return
        if (!harnessRunning || harnessWaitingUser) return
        h.requestPause()
        harnessStatus = "正在暂停任务…"
        app.handler.post {
            if (app.running || harnessRunning) app.nm.notify(NOTICE, app.buildNotification())
            app.changed?.invoke()
        }
    }

    internal fun resumeHarnessHandover(userReply: String = "") {
        if (!harnessWaitingUser) return
        harnessWaitingUser = false
        harnessHandoverPrompt = ""
        harnessStatus = "AI 继续执行中…"
        app.bridge?.hud?.onAiResumed()
        activeHarness?.resume(userReply)
        if (app.running || harnessRunning) app.nm.notify(NOTICE, app.buildNotification())
        app.changed?.invoke()
    }

    internal fun runHarnessTask(goal: String): String? {
        if (harnessRunning) return null
        if (app.bridge == null) {
            app.message = "请先开启无障碍服务再执行 AI 任务。"
            app.changed?.invoke()
            return null
        }
        if (!app.llmConfig.isConfigured) {
            app.message = "请先填写模型 API 地址和模型名称。"
            app.changed?.invoke()
            return null
        }
        val cleanGoal = goal.trim()
        if (cleanGoal.isEmpty()) return null
        val record = app.taskHistory.startTask(cleanGoal, app.llmConfig.model)
        launchHarnessRun(record, prompt = cleanGoal, priorTurns = emptyList(), stepOffset = 0)
        return record.id
    }

    internal fun continueHarnessTask(taskId: String, followUp: String): Boolean {
        if (harnessRunning) return false
        if (app.bridge == null) {
            app.message = "请先开启无障碍服务再执行 AI 任务。"
            app.changed?.invoke()
            return false
        }
        if (!app.llmConfig.isConfigured) {
            app.message = "请先填写模型 API 地址和模型名称。"
            app.changed?.invoke()
            return false
        }
        val cleanFollowUp = followUp.trim()
        if (cleanFollowUp.isEmpty()) return false
        val existing = app.taskHistory.get(taskId) ?: return false
        if (existing.status == "running") return false
        val priorTurns = existing.turns
        val stepOffset = existing.stepsUsed
        val resumed = app.taskHistory.resumeTask(taskId, cleanFollowUp, app.llmConfig.model) ?: return false
        launchHarnessRun(resumed, prompt = cleanFollowUp, priorTurns = priorTurns, stepOffset = stepOffset)
        return true
    }

    private fun askWindowReview(service: Bridge, target: ReviewTarget, tool: String,
                                harness: MiniHarness, trace: (JObj) -> Unit): ReviewChoice {
        val result = CompletableFuture<ReviewChoice?>()
        app.handler.post {
            if (activeHarness !== harness || harness.stopping || app.bridge !== service ||
                !app.unlocked() || app.outstanding != null || dismissReview != null || !service.reviewStillCurrent(target)) {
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
                result.complete(if (app.unlocked() && app.bridge === service) choice else null)
                if (app.running || harnessRunning) app.nm.notify(NOTICE, app.buildNotification())
                app.changed?.invoke()
            }
            panel = WindowReview(service, target, tool, ::finish)
            dismissReview = { finish(null) }
            harnessStatus = "等待你审查窗口访问请求"
            runCatching { panel.show() }.onSuccess { trace(target.traceEvent("shown")) }
                .onFailure { finish(null) }
            if (app.running || harnessRunning) app.nm.notify(NOTICE, app.buildNotification())
            app.changed?.invoke()
        }
        while (true) {
            try {
                return result.get(250, java.util.concurrent.TimeUnit.MILLISECONDS)
                    ?: throw Rejected("window_mismatch", "review_cancelled")
            } catch (_: java.util.concurrent.TimeoutException) {
                if (!service.reviewStillCurrent(target)) {
                    app.handler.post { if (!result.isDone) dismissReview?.invoke() }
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
        val taskId = record.id
        val debugSession by lazy { app.debugTraces.startSession(taskId, stepOffset = stepOffset) }
        val reviews = WindowReviews()
        lateinit var harness: MiniHarness
        harness = MiniHarness(
            engine = app.toolRuntime,
            config = app.llmConfig,
            reviewTool = { name, args, call ->
                val service = app.bridge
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
        app.bridge?.hud?.onAiStart(prompt)
        // Keep foreground service alive without silently opening the LAN MCP HTTP port
        app.syncForegroundService()
        app.changed?.invoke()

        harnessExecutor.execute {
            val gestureListener = debugSession::recordGesture
            app.bridge?.onGestureDebug = gestureListener
            val until = SystemClock.elapsedRealtime() + 450L
            while (app.dashboardFocused && !harness.stopping && SystemClock.elapsedRealtime() < until) {
                SystemClock.sleep(16L)
            }
            val result = try {
                harness.run(prompt, priorTurns = priorTurns)
            } finally {
                val b = app.bridge
                if (b?.onGestureDebug === gestureListener) b.onGestureDebug = null
            }
            app.handler.post {
                if (activeHarness === harness) {
                    activeHarness = null
                    activeTaskId = null
                    harnessRunning = false
                }
                harnessWaitingUser = false
                harnessHandoverPrompt = ""
                val finished = app.taskHistory.finishTask(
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
                app.bridge?.hud?.onAiEnd(result.ok, result.cancelled, totalSteps, result.finalText, taskId = taskId)
                app.message = if (result.ok) "AI 任务已完成（${totalSteps} 步）" else "AI 任务已结束，点击任务记录查看详情。"
                app.syncForegroundService()
                app.changed?.invoke()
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
        app.changed?.invoke()
    }

}
