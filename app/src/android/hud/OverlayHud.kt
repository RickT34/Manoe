package io.manoe.agent.hud

import android.accessibilityservice.AccessibilityService
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import io.manoe.agent.access.box
import io.manoe.agent.core.device.CaptureSequence
import io.manoe.agent.core.device.HudCaptureWait
import io.manoe.agent.core.device.VisualEvent
import io.manoe.agent.core.device.policy.Frame
import io.manoe.agent.core.device.policy.Rejected
import io.manoe.agent.core.device.vision.Box
import io.manoe.agent.core.diagnostics.HudPassThroughDebug
import io.manoe.agent.core.llm.ThoughtSummarizer
import io.manoe.agent.core.presentation.HudMode
import io.manoe.agent.core.presentation.findHudDodgePosition
import io.manoe.agent.core.presentation.hudMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

internal class OverlayHud(
    internal val service: AccessibilityService,
    internal val onStopRequested: () -> Unit,
    internal val onPauseRequested: () -> Unit = {},
    internal val onOpenResultRequested: (String?) -> Unit = {}
) {
    companion object {
        const val TITLE_CANVAS = "ManoeHudCanvas"
        const val TITLE_CARD = "ManoeHudCard"
        val TITLES = setOf(TITLE_CANVAS, TITLE_CARD)
    }

    private val wm = service.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val density = service.resources.displayMetrics.density

    private var canvasView: HudCanvasView? = null
    private var cardRoot: LinearLayout? = null
    internal var cardBox: LinearLayout? = null
    internal var miniBall: FrameLayout? = null
    internal var miniBallDot: View? = null
    private var cardLayoutParams: WindowManager.LayoutParams? = null
    internal var dotView: View? = null
    internal var titleView: TextView? = null
    internal var minimizeBtn: TextView? = null
    internal var collapseBtn: TextView? = null
    internal var pauseBtn: TextView? = null
    internal var resumeBtn: TextView? = null
    internal var stopBtn: TextView? = null
    internal var thoughtBox: LinearLayout? = null
    internal var thoughtAccentBar: View? = null
    internal var thoughtTextView: TextView? = null
    internal var openHintView: TextView? = null
    internal var replyRow: LinearLayout? = null
    internal var replyInput: EditText? = null
    internal var quickReplyRow: LinearLayout? = null

    @Volatile private var enabled = true
    @Volatile private var attached = false
    @Volatile private var visible = false
    private var hiddenForGesture = false
    internal var lastCardStyle: Int? = null
    @Volatile private var suppressWindowEventsUntilMs = 0L

    internal fun isSuppressingWindowEvents(): Boolean =
        SystemClock.uptimeMillis() <= suppressWindowEventsUntilMs

    private fun markSelfWindowMutation(windowMs: Long = 350L) {
        suppressWindowEventsUntilMs = SystemClock.uptimeMillis() + windowMs
    }

    internal var aiActive = false
    internal var collapsed = false
    private var minimized = false
    internal var finishedMode = false
    internal var finishedTaskId: String? = null
    internal var waitingUser = false
    internal var pausePending = false
    private var cardFocusable = false
    internal var pendingResume: ((String) -> Unit)? = null
    internal var currentTitle = "AI 操控中"
    internal var currentThought = ""
    private var hasCustomPos = false
    private var relX = 0.5f
    private var relY = 0f
    private var hasCustomBallPos = false
    private var ballRelX = 1f
    private var ballRelY = 0.18f

    private val autoHideRunnable = Runnable {
        if (!aiActive) hideImmediate()
    }

    private var dotPulse: ObjectAnimator? = null
    private var miniDotPulse: ObjectAnimator? = null

    private fun startDotPulse() {
        dotView?.let { v ->
            if (dotPulse == null) {
                dotPulse = ObjectAnimator.ofFloat(v, View.ALPHA, 1f, 0.45f, 1f).apply {
                    duration = 1400L
                    repeatCount = ValueAnimator.INFINITE
                }
            }
            if (dotPulse?.isStarted != true) dotPulse?.start()
        }
        miniBallDot?.let { v ->
            if (miniDotPulse == null) {
                miniDotPulse = ObjectAnimator.ofFloat(v, View.ALPHA, 1f, 0.45f, 1f).apply {
                    duration = 1400L
                    repeatCount = ValueAnimator.INFINITE
                }
            }
            if (miniDotPulse?.isStarted != true) miniDotPulse?.start()
        }
    }

    private fun stopDotPulse() {
        dotPulse?.cancel()
        miniDotPulse?.cancel()
        dotView?.alpha = 1f
        miniBallDot?.alpha = 1f
    }

    internal fun dp(v: Float): Float = v * density
    internal fun dpx(v: Int): Int = (v * density + 0.5f).toInt()

    internal fun setEnabled(value: Boolean) {
        enabled = value
        if (!value) {
            main.post { if (hudMode(enabled, waitingUser) == HudMode.HIDDEN) hideImmediate() }
        }
    }

    internal fun isVisible(): Boolean = visible

    internal fun onAiStart(goal: String) {
        if (!enabled) return
        main.post {
            main.removeCallbacks(autoHideRunnable)
            aiActive = true
            finishedMode = false
            finishedTaskId = null
            waitingUser = false
            pausePending = false
            pendingResume = null
            collapsed = false
            currentTitle = "AI 任务启动中…"
            currentThought = goal.trim().take(76)
            replyInput?.setText("")
            setCardFocusable(false)
            ensureAttachedAndVisible()
            if (minimized) setMinimized(false)
            updateCardViews()
        }
    }

    internal fun onAiPaused(step: Int, prompt: String, fromAskUser: Boolean, onResume: (String) -> Unit) {
        main.post {
            main.removeCallbacks(autoHideRunnable)
            aiActive = true
            finishedMode = false
            waitingUser = true
            pausePending = false
            collapsed = false
            pendingResume = onResume
            currentTitle = when {
                fromAskUser && step > 0 -> "⏸ 需要你配合 · 第 $step 步"
                fromAskUser -> "⏸ 需要你配合"
                step > 0 -> "⏸ 已暂停 · 第 $step 步"
                else -> "⏸ AI 已暂停"
            }
            currentThought = prompt.trim().take(120)
            ensureAttachedAndVisible()
            if (minimized) setMinimized(false)
            canvasView?.setBorderActive(false)
            updateCardViews()
        }
    }

    internal fun onAiResumed() {
        main.post { finishHandover("") }
    }

    internal fun finishHandover(reply: String) {
        if (!waitingUser && !pausePending) return
        waitingUser = false
        pausePending = false
        pendingResume = null
        if (!enabled) return hideImmediate()
        replyInput?.setText("")
        setCardFocusable(false)
        currentTitle = if (reply.isNotEmpty()) "AI 按补充指令继续…" else "AI 继续执行中…"
        canvasView?.setBorderActive(true)
        updateCardViews()
    }

    internal fun onAiStep(step: Int, kind: String, summary: String) {
        if (!enabled) return
        main.post {
            if (!aiActive || waitingUser || pausePending || kind == "done" || kind == "error") return@post
            main.removeCallbacks(autoHideRunnable)
            finishedMode = false
            currentTitle = when (kind) {
                "think" -> "AI 第 $step 步 · 思考中"
                "tool" -> "AI 第 $step 步 · ${compactSummary(summary)}"
                "note" -> "AI 第 $step 步 · 决策"
                else -> "AI 第 $step 步 · 执行中"
            }
            if (kind == "note" && summary.isNotBlank()) {
                val snippet = ThoughtSummarizer.extractOpeningSnippet(summary)
                if (snippet.isNotEmpty()) currentThought = snippet
            }
            ensureAttachedAndVisible()
            updateCardViews()
        }
    }

    internal fun onAiThought(step: Int, snippet: String) {
        if (!enabled || snippet.isBlank()) return
        main.post {
            if (!aiActive || waitingUser || pausePending) return@post
            if (currentThought == snippet && currentTitle == "AI 第 $step 步 · 思考中") return@post
            main.removeCallbacks(autoHideRunnable)
            finishedMode = false
            currentTitle = "AI 第 $step 步 · 思考中"
            currentThought = snippet
            ensureAttachedAndVisible()
            updateCardViews()
        }
    }

    internal fun onAiEnd(ok: Boolean, cancelled: Boolean, stepsUsed: Int, finalText: String, taskId: String? = null) {
        main.post {
            aiActive = false
            waitingUser = false
            pausePending = false
            pendingResume = null
            replyInput?.setText("")
            setCardFocusable(false)
            if (!enabled) {
                hideImmediate()
                return@post
            }
            finishedMode = true
            finishedTaskId = taskId
            if (minimized) setMinimized(false)
            collapsed = false
            currentTitle = when {
                cancelled -> "AI 任务已停止"
                ok -> "✓ AI 任务完成 · 共 $stepsUsed 步"
                else -> "AI 任务中止"
            }
            // Keep paragraph order. TextView ellipsizes against the actual window width.
            currentThought = finalText.trim().ifEmpty { currentTitle }
            ensureAttachedAndVisible()
            updateCardViews()
            canvasView?.setBorderActive(false)
            main.removeCallbacks(autoHideRunnable)
            main.postDelayed(autoHideRunnable, if (cancelled) 3500L else 12000L)
        }
    }

    internal fun onVisualEvent(event: VisualEvent, fromAi: Boolean, step: Int) {
        if (!enabled) return
        main.post {
            main.removeCallbacks(autoHideRunnable)
            if (fromAi) aiActive = true
            if (finishedMode) {
                currentThought = ""
                finishedTaskId = null
            }
            finishedMode = false
            val prefix = if (aiActive && step > 0) "AI 第 $step 步" else "MCP"
            when (event) {
                is VisualEvent.Tap -> {
                    val verb = when (event.gesture) {
                        "long" -> "长按"
                        "double" -> "双击"
                        else -> "点击"
                    }
                    val targetDesc = if (event.label.isNotEmpty()) "「${event.label.take(18)}」" else "(${event.x}, ${event.y})"
                    currentTitle = "$prefix · $verb $targetDesc"
                    ensureAttachedAndVisible()
                    canvasView?.addTap(event.x.toFloat(), event.y.toFloat(), "$verb $targetDesc", event.box)
                }
                is VisualEvent.Swipe -> {
                    val tag = when (event.label) {
                        "拖动" -> event.label
                        "" -> "滑动手势"
                        else -> "滑动 · ${event.label}"
                    }
                    currentTitle = "$prefix · $tag"
                    ensureAttachedAndVisible()
                    canvasView?.addSwipe(event.x1.toFloat(), event.y1.toFloat(), event.x2.toFloat(), event.y2.toFloat(), tag)
                }
                is VisualEvent.Input -> {
                    val tag = if (event.cleared) "清空并输入（${event.charCount} 字）" else "输入文本（${event.charCount} 字）"
                    currentTitle = "$prefix · $tag"
                    ensureAttachedAndVisible()
                    canvasView?.addToastBadge(tag)
                }
                is VisualEvent.Action -> {
                    val desc = if (event.detail.isNotEmpty()) "${event.badge} · ${event.detail}" else event.badge
                    currentTitle = "$prefix · $desc"
                    ensureAttachedAndVisible()
                }
            }
            updateCardViews()
            if (!aiActive) {
                main.postDelayed(autoHideRunnable, 3500L)
            }
        }
    }

    private var hiddenForCapture = false
    private var pendingCapture: HudCaptureWait? = null
    private val captures = CaptureSequence(::hideForCapture, ::restoreAfterCapture)

    internal fun <T> withHiddenForCapture(block: () -> T): T {
        if (Build.VERSION.SDK_INT >= 34) return block()
        if (Looper.myLooper() == Looper.getMainLooper()) throw Rejected("not_ready", "overlay_busy")
        return captures.run(block)
    }

    private fun hideForCapture() {
        val wait = HudCaptureWait()
        main.post {
            hiddenForCapture = true
            pendingCapture = wait
            val pending = listOfNotNull(canvasView, cardRoot).filter {
                it.isAttachedToWindow && it.isShown && it.width > 0 && it.height > 0
            }
            if (pending.isEmpty()) {
                wait.finish()
                return@post
            }
            var remaining = pending.size
            fun committed() {
                if (--remaining != 0) return
                // A buffer submitted to the renderer may still be waiting for composition.
                val frames = Choreographer.getInstance()
                frames.postFrameCallback { frames.postFrameCallback { wait.finish() } }
            }
            for (view in pending) {
                val observer = view.viewTreeObserver
                if (view.isHardwareAccelerated) {
                    val callback = Runnable { committed() }
                    observer.registerFrameCommitCallback(callback)
                    wait.onFinish { if (observer.isAlive) observer.unregisterFrameCommitCallback(callback) }
                } else {
                    // Software surfaces post their buffer after draw returns.
                    var posted = false
                    val listener = ViewTreeObserver.OnDrawListener {
                        if (!posted) {
                            posted = true
                            main.post { committed() }
                        }
                    }
                    observer.addOnDrawListener(listener)
                    wait.onFinish { if (observer.isAlive) observer.removeOnDrawListener(listener) }
                }
                view.invalidate()
            }
        }
        if (!wait.await(350L)) throw Rejected("not_ready", "overlay_busy")
    }

    private fun restoreAfterCapture() {
        main.post {
            pendingCapture?.finish()
            pendingCapture = null
            hiddenForCapture = false
            canvasView?.invalidate()
            cardRoot?.invalidate()
        }
    }

    private fun cardBoundsPair(): Pair<Box?, Box?> {
        val card = cardRoot ?: return null to null
        val lp = cardLayoutParams ?: return null to null
        val w = if (card.width > 0) card.width else lp.width
        val h = if (card.height > 0) card.height else dpx(120)
        val lpBox = Box(lp.x, lp.y, lp.x + w, lp.y + h)
        val screenBox = if (card.isLaidOut) {
            val xy = IntArray(2)
            card.getLocationOnScreen(xy)
            Box(xy[0], xy[1], xy[0] + w, xy[1] + h)
        } else null
        return lpBox to screenBox
    }

    private fun cardIntersects(targetBounds: Rect?): Boolean {
        if (targetBounds == null) return true
        val card = cardRoot ?: return true
        val lp = cardLayoutParams ?: return true
        if (!card.isLaidOut || card.isLayoutRequested) return true
        val pad = dpx(12)
        val w = if (card.width > 0) card.width else lp.width
        val h = if (card.height > 0) card.height else dpx(120)
        val lpRect = Rect(lp.x - pad, lp.y - pad, lp.x + w + pad, lp.y + h + pad)
        val xy = IntArray(2)
        card.getLocationOnScreen(xy)
        val screenRect = Rect(xy[0] - pad, xy[1] - pad, xy[0] + w + pad, xy[1] + h + pad)
        return Rect.intersects(lpRect, targetBounds) || Rect.intersects(screenRect, targetBounds)
    }

    private fun cardFlags(focusable: Boolean): Int {
        val focusFlags = if (focusable) {
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        } else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        return focusFlags or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
    }

    internal fun ballSizePx(): Int = dpx(46)

    private fun computeBallPosition(screenW: Int, screenH: Int, size: Int): Pair<Int, Int> {
        val marginX = dpx(12)
        val minX = marginX
        val maxX = max(minX, screenW - size - marginX)
        val minY = statusBarHeight() + dpx(6)
        val maxY = max(minY, screenH - size - dpx(18))
        if (!hasCustomBallPos) {
            val lp = cardLayoutParams
            val curY = lp?.y ?: minY
            val curCenterX = if (lp != null) lp.x + max(lp.width, size) / 2 else screenW
            val x = if (curCenterX < screenW / 2) minX else maxX
            return x to curY.coerceIn(minY, maxY)
        }
        val x = (minX + ((maxX - minX) * ballRelX)).toInt().coerceIn(minX, maxX)
        val y = (minY + ((maxY - minY) * ballRelY)).toInt().coerceIn(minY, maxY)
        return x to y
    }

    internal fun setMinimized(value: Boolean) {
        if (minimized == value) return
        minimized = value
        if (value) setCardFocusable(false)
        cardBox?.visibility = if (value) View.GONE else View.VISIBLE
        miniBall?.visibility = if (value) View.VISIBLE else View.GONE
        val card = cardRoot ?: return
        val lp = cardLayoutParams ?: return
        if (!attached) return
        val (screenW, screenH) = screenSize()
        if (value) {
            val size = ballSizePx()
            val (bx, by) = computeBallPosition(screenW, screenH, size)
            lp.width = size
            lp.height = size
            lp.x = bx
            lp.y = by
        } else {
            val cardW = computeCardWidth(screenW, screenH)
            val cardH = max(cardBox?.height ?: 0, dpx(90))
            val (cx, cy) = computeCardPosition(screenW, screenH, cardW, cardH)
            lp.width = cardW
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT
            lp.x = cx
            lp.y = cy
        }
        markSelfWindowMutation()
        runCatching { wm.updateViewLayout(card, lp) }
    }

    private fun moveCardTo(nx: Int, ny: Int, minX: Int, maxX: Int, minY: Int, maxY: Int) {
        val card = cardRoot ?: return
        val lp = cardLayoutParams ?: return
        lp.x = nx
        lp.y = ny
        val rx = if (maxX > minX) (nx - minX).toFloat() / (maxX - minX) else 0.5f
        val ry = if (maxY > minY) (ny - minY).toFloat() / (maxY - minY) else 0f
        if (minimized) {
            hasCustomBallPos = true
            ballRelX = rx
            ballRelY = ry
        } else {
            hasCustomPos = true
            relX = rx
            relY = ry
        }
        markSelfWindowMutation()
        wm.updateViewLayout(card, lp)
    }

    private fun setCardHiddenForGesture(hide: Boolean) {
        hiddenForGesture = hide
        val card = cardRoot ?: return
        val targetVis = if (hide) View.GONE else if (visible) View.VISIBLE else View.GONE
        if (card.visibility != targetVis) {
            markSelfWindowMutation()
            card.visibility = targetVis
        }
    }

    internal fun <T> withGesturePassThrough(
        targetBounds: Rect?,
        onDebug: ((HudPassThroughDebug) -> Unit)? = null,
        block: () -> T
    ): T {
        if (!enabled) {
            onDebug?.invoke(HudPassThroughDebug(enabled = false, visible = visible, attached = attached))
            return block()
        }
        val ready = CountDownLatch(1)
        val failed = java.util.concurrent.atomic.AtomicBoolean(false)
        val hidTemporarily = java.util.concurrent.atomic.AtomicBoolean(false)
        val t0 = SystemClock.elapsedRealtime()
        val debugRef = java.util.concurrent.atomic.AtomicReference(
            HudPassThroughDebug(enabled = true, visible = visible, attached = attached)
        )
        val prepare = Runnable {
            val (lpBox, screenBox) = cardBoundsPair()
            val hits = visible && attached && cardIntersects(targetBounds)
            if (!hits) {
                debugRef.set(
                    HudPassThroughDebug(
                        enabled = true, visible = visible, attached = attached,
                        lpRect = lpBox, screenRect = screenBox, intersected = false,
                        action = "none", waitMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(0L)
                    )
                )
                ready.countDown()
                return@Runnable
            }
            try {
                val card = cardRoot
                val lp = cardLayoutParams
                var dodge: Pair<Int, Int>? = null
                var minX = 0
                var maxX = 0
                var minY = 0
                var maxY = 0
                if (card != null && lp != null && targetBounds != null) {
                    val (screenW, screenH) = screenSize()
                    val cardW = if (card.width > 0) card.width else lp.width
                    val cardH = if (card.height > 0) card.height else dpx(120)
                    val marginX = dpx(12)
                    minX = marginX
                    maxX = max(minX, screenW - cardW - marginX)
                    minY = statusBarHeight() + dpx(6)
                    maxY = max(minY, screenH - cardH - dpx(18))
                    val pad = dpx(18)
                    val avoid = Frame(
                        targetBounds.left - pad,
                        targetBounds.top - pad,
                        targetBounds.right + pad,
                        targetBounds.bottom + pad
                    )
                    dodge = findHudDodgePosition(lp.x, lp.y, cardW, cardH, minX, maxX, minY, maxY, avoid)
                }
                if (dodge != null) {
                    moveCardTo(dodge.first, dodge.second, minX, maxX, minY, maxY)
                    // Give WindowManager / InputDispatcher time to commit the new card position.
                    main.postDelayed({
                        debugRef.set(
                            HudPassThroughDebug(
                                enabled = true, visible = visible, attached = attached,
                                lpRect = lpBox, screenRect = screenBox, intersected = true,
                                action = "moved", movedTo = dodge,
                                waitMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(0L)
                            )
                        )
                        ready.countDown()
                    }, 60L)
                } else {
                    hidTemporarily.set(true)
                    setCardHiddenForGesture(true)
                    // Give WindowManager / InputDispatcher time to drop the hidden card from hit-testing.
                    main.postDelayed({
                        debugRef.set(
                            HudPassThroughDebug(
                                enabled = true, visible = visible, attached = attached,
                                lpRect = lpBox, screenRect = screenBox, intersected = true,
                                action = "hidden",
                                waitMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(0L)
                            )
                        )
                        ready.countDown()
                    }, 64L)
                }
            } catch (_: RuntimeException) {
                failed.set(true)
                debugRef.set(
                    HudPassThroughDebug(
                        enabled = true, visible = visible, attached = attached,
                        lpRect = lpBox, screenRect = screenBox, intersected = true,
                        action = "failed", waitMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(0L)
                    )
                )
                ready.countDown()
            }
        }
        check(Looper.myLooper() != Looper.getMainLooper())
        main.post(prepare)
        try {
            if (!ready.await(300L, TimeUnit.MILLISECONDS) || failed.get()) {
                onDebug?.invoke(debugRef.get())
                throw Rejected("not_ready", "overlay_busy")
            }
            onDebug?.invoke(debugRef.get())
            return block()
        } finally {
            if (hidTemporarily.get()) {
                main.post {
                    if (hiddenForGesture) {
                        runCatching { setCardHiddenForGesture(false) }.onFailure { hideImmediate() }
                    }
                }
            }
        }
    }

    internal fun onConfigurationChanged() {
        main.post {
            val card = cardRoot
            val lp = cardLayoutParams
            if (!attached || card == null || lp == null) return@post
            val (w, h) = screenSize()
            if (minimized) {
                val size = ballSizePx()
                val (nx, ny) = computeBallPosition(w, h, size)
                if (lp.width != size || lp.height != size || lp.x != nx || lp.y != ny) {
                    lp.width = size
                    lp.height = size
                    lp.x = nx
                    lp.y = ny
                    markSelfWindowMutation()
                    runCatching { wm.updateViewLayout(card, lp) }
                }
            } else {
                val nextW = computeCardWidth(w, h)
                val cardH = max(card.height, dpx(64))
                val (nx, ny) = computeCardPosition(w, h, nextW, cardH)
                if (lp.width != nextW || lp.height != WindowManager.LayoutParams.WRAP_CONTENT || lp.x != nx || lp.y != ny) {
                    lp.width = nextW
                    lp.height = WindowManager.LayoutParams.WRAP_CONTENT
                    lp.x = nx
                    lp.y = ny
                    markSelfWindowMutation()
                    runCatching { wm.updateViewLayout(card, lp) }
                }
            }
            canvasView?.invalidate()
        }
    }

    internal fun detach() {
        main.post {
            main.removeCallbacks(autoHideRunnable)
            stopDotPulse()
            aiActive = false
            visible = false
            removeViewsLocked()
        }
    }

    internal fun dismissResult(id: String) {
        if (finishedMode && finishedTaskId == id) hideImmediate()
    }

    internal fun showResultFallback(id: String, posted: Boolean) {
        if (!finishedMode || finishedTaskId != id) return
        openHintView?.text = if (posted) "请点按通知栏的「查看 Manoe 任务结果」" else "请从桌面打开 Manoe 查看结果"
    }

    internal fun hideImmediate() {
        main.removeCallbacks(autoHideRunnable)
        stopDotPulse()
        visible = false
        finishedMode = false
        finishedTaskId = null
        waitingUser = false
        pausePending = false
        pendingResume = null
        setCardFocusable(false)
        currentThought = ""
        canvasView?.clearAll()
        removeViewsLocked()
    }

    private fun removeViewsLocked() {
        if (!attached) return
        attached = false
        hiddenForGesture = false
        minimized = false
        lastCardStyle = null
        markSelfWindowMutation()
        canvasView?.let { runCatching { wm.removeViewImmediate(it) } }
        cardRoot?.let { runCatching { wm.removeViewImmediate(it) } }
        pendingCapture?.finish()
        pendingCapture = null
        canvasView = null
        cardRoot = null
        cardBox = null
        miniBall = null
        miniBallDot = null
        cardLayoutParams = null
        dotPulse?.cancel()
        dotPulse = null
        miniDotPulse?.cancel()
        miniDotPulse = null
        dotView = null
        titleView = null
        minimizeBtn = null
        collapseBtn = null
        pauseBtn = null
        resumeBtn = null
        stopBtn = null
        thoughtBox = null
        thoughtAccentBar = null
        thoughtTextView = null
        openHintView = null
        replyRow = null
        replyInput = null
        quickReplyRow = null
        cardFocusable = false
    }

    private fun ensureAttachedAndVisible() {
        val mode = hudMode(enabled, waitingUser)
        if (mode == HudMode.HIDDEN) return hideImmediate()
        if (!attached) {
            attachViews()
        }
        if (!attached) return
        visible = true
        if (finishedMode) stopDotPulse() else startDotPulse()
        canvasView?.setBorderActive(!finishedMode && mode == HudMode.RUNNING)
    }

    private fun statusBarHeight(): Int {
        val id = service.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) service.resources.getDimensionPixelSize(id) else dpx(28)
    }

    private fun screenSize(): Pair<Int, Int> {
        val bounds = wm.currentWindowMetrics.bounds
        val w = bounds.width()
        val h = bounds.height()
        if (w > 0 && h > 0) return w to h
        val dm = service.resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    private fun computeCardWidth(screenW: Int, screenH: Int): Int {
        val margin = dpx(12)
        val avail = max(dpx(220), screenW - margin * 2)
        return if (screenW > screenH) {
            // Landscape: keep compact (~44% of screen width, capped at 360dp) so it never spans full width
            min(avail, min(dpx(360), max(dpx(280), (screenW * 0.44f).toInt())))
        } else {
            // Portrait: sleek near-full width with clean side margins, capped on wide tablets
            min(avail, dpx(400))
        }
    }

    private fun computeCardPosition(screenW: Int, screenH: Int, cardW: Int, cardH: Int): Pair<Int, Int> {
        val marginX = dpx(12)
        val minX = marginX
        val maxX = max(minX, screenW - cardW - marginX)
        val minY = statusBarHeight() + dpx(6)
        val maxY = max(minY, screenH - cardH - dpx(18))
        if (!hasCustomPos) {
            val centeredX = ((screenW - cardW) / 2).coerceIn(minX, maxX)
            return centeredX to minY
        }
        val x = (minX + ((maxX - minX) * relX)).toInt().coerceIn(minX, maxX)
        val y = (minY + ((maxY - minY) * relY)).toInt().coerceIn(minY, maxY)
        return x to y
    }

    private fun attachViews() {
        val canvas = HudCanvasView(service, { hiddenForCapture }, ::statusBarHeight).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        val canvasLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = TITLE_CANVAS
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        val (screenW, screenH) = screenSize()
        val cardW = computeCardWidth(screenW, screenH)
        val (initX, initY) = computeCardPosition(screenW, screenH, cardW, dpx(90))

        val card = buildFloatingCard()
        card.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (!minimized && hasCustomPos && bottom - top != oldBottom - oldTop) {
                val lp = cardLayoutParams ?: return@addOnLayoutChangeListener
                val (_, screenH) = screenSize()
                val limit = max(statusBarHeight() + dpx(6), screenH - (bottom - top) - dpx(18))
                if (lp.y > limit) {
                    lp.y = limit
                    markSelfWindowMutation()
                    runCatching { wm.updateViewLayout(card, lp) }
                }
            }
        }
        val cardLp = WindowManager.LayoutParams(
            cardW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            cardFlags(cardFocusable),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initX
            y = initY
            title = TITLE_CARD
        }

        markSelfWindowMutation()
        val ok = runCatching {
            wm.addView(canvas, canvasLp)
            wm.addView(card, cardLp)
        }.isSuccess
        if (ok) {
            canvasView = canvas
            cardRoot = card
            cardLayoutParams = cardLp
            attached = true
        } else {
            runCatching { wm.removeViewImmediate(canvas) }
            runCatching { wm.removeViewImmediate(card) }
        }
    }

    internal fun setCardFocusable(focusable: Boolean) {
        if (cardFocusable == focusable && !focusable) {
            replyInput?.let { ed ->
                runCatching {
                    val imm = service.getSystemService(InputMethodManager::class.java)
                    imm?.hideSoftInputFromWindow(ed.windowToken, 0)
                }
            }
            return
        }
        cardFocusable = focusable
        val card = cardRoot
        val lp = cardLayoutParams
        if (attached && card != null && lp != null) {
            val focusFlags = cardFlags(focusable)
            if (lp.flags != focusFlags) {
                lp.flags = focusFlags
                markSelfWindowMutation()
                runCatching { wm.updateViewLayout(card, lp) }
            }
        }
        if (!focusable) {
            replyInput?.let { ed ->
                ed.clearFocus()
                runCatching {
                    val imm = service.getSystemService(InputMethodManager::class.java)
                    imm?.hideSoftInputFromWindow(ed.windowToken, 0)
                }
            }
        }
    }

    internal inner class DraggableCardLayout(ctx: Context) : LinearLayout(ctx) {
        override fun dispatchDraw(canvas: Canvas) {
            if (hiddenForCapture) return
            super.dispatchDraw(canvas)
        }

        private val touchSlop = max(dpx(6), ViewConfiguration.get(ctx).scaledTouchSlop)
        private var downRawX = 0f
        private var downRawY = 0f
        private var startLpX = 0
        private var startLpY = 0
        private var dragging = false

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                setCardFocusable(false)
                return false
            }
            val lp = cardLayoutParams ?: return false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startLpX = lp.x
                    startLpY = lp.y
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!dragging && (dx * dx + dy * dy) > touchSlop * touchSlop) {
                        dragging = true
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                }
            }
            return dragging
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            val lp = cardLayoutParams ?: return false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startLpX = lp.x
                    startLpY = lp.y
                    dragging = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!dragging && (dx * dx + dy * dy) > touchSlop * touchSlop) {
                        dragging = true
                    }
                    if (dragging) {
                        val (screenW, screenH) = screenSize()
                        val marginX = dpx(12)
                        val minX = marginX
                        val maxX = max(minX, screenW - max(width, lp.width) - marginX)
                        val minY = statusBarHeight() + dpx(4)
                        val maxY = max(minY, screenH - max(height, dpx(56)) - dpx(14))
                        val nextX = (startLpX + dx).toInt().coerceIn(minX, maxX)
                        val nextY = (startLpY + dy).toInt().coerceIn(minY, maxY)
                        if (lp.x != nextX || lp.y != nextY) {
                            lp.x = nextX
                            lp.y = nextY
                            val rx = if (maxX > minX) (nextX - minX).toFloat() / (maxX - minX) else 0.5f
                            val ry = if (maxY > minY) (nextY - minY).toFloat() / (maxY - minY) else 0f
                            if (minimized) {
                                hasCustomBallPos = true
                                ballRelX = rx
                                ballRelY = ry
                            } else {
                                hasCustomPos = true
                                relX = rx
                                relY = ry
                            }
                            markSelfWindowMutation()
                            runCatching { wm.updateViewLayout(this, lp) }
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    return true
                }
            }
            return super.onTouchEvent(ev)
        }
    }

}
