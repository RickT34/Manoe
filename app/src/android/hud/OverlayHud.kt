package io.manoe.agent.hud

import android.accessibilityservice.AccessibilityService
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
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
import io.manoe.agent.ui.kit.Palette
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

private data class TapFx(val x: Float, val y: Float, val label: String, val box: Box?, val startMs: Long, val durationMs: Long = 1350L)
private data class SwipeFx(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val label: String, val startMs: Long, val durationMs: Long = 1400L)
private data class BadgeFx(val label: String, val startMs: Long, val durationMs: Long = 1300L)

internal class OverlayHud(
    private val service: AccessibilityService,
    private val onStopRequested: () -> Unit,
    private val onPauseRequested: () -> Unit = {},
    private val onOpenResultRequested: (String?) -> Unit = {}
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
    private var cardBox: LinearLayout? = null
    private var miniBall: FrameLayout? = null
    private var miniBallDot: View? = null
    private var cardLayoutParams: WindowManager.LayoutParams? = null
    private var dotView: View? = null
    private var titleView: TextView? = null
    private var minimizeBtn: TextView? = null
    private var collapseBtn: TextView? = null
    private var pauseBtn: TextView? = null
    private var resumeBtn: TextView? = null
    private var stopBtn: TextView? = null
    private var thoughtBox: LinearLayout? = null
    private var thoughtAccentBar: View? = null
    private var thoughtTextView: TextView? = null
    private var openHintView: TextView? = null
    private var replyRow: LinearLayout? = null
    private var replyInput: EditText? = null
    private var quickReplyRow: LinearLayout? = null

    @Volatile private var enabled = true
    @Volatile private var attached = false
    @Volatile private var visible = false
    private var hiddenForGesture = false
    private var lastCardStyle: Int? = null
    @Volatile private var suppressWindowEventsUntilMs = 0L

    internal fun isSuppressingWindowEvents(): Boolean =
        SystemClock.uptimeMillis() <= suppressWindowEventsUntilMs

    private fun markSelfWindowMutation(windowMs: Long = 350L) {
        suppressWindowEventsUntilMs = SystemClock.uptimeMillis() + windowMs
    }

    private var aiActive = false
    private var collapsed = false
    private var minimized = false
    private var finishedMode = false
    private var finishedTaskId: String? = null
    private var waitingUser = false
    private var pausePending = false
    private var cardFocusable = false
    private var pendingResume: ((String) -> Unit)? = null
    private var currentTitle = "AI 操控中"
    private var currentThought = ""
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

    private fun dp(v: Float): Float = v * density
    private fun dpx(v: Int): Int = (v * density + 0.5f).toInt()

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

    private fun finishHandover(reply: String) {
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

    private fun ballSizePx(): Int = dpx(46)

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

    private fun setMinimized(value: Boolean) {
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

    private fun hideImmediate() {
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
        val canvas = HudCanvasView(service).apply {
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

    private fun setCardFocusable(focusable: Boolean) {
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

    private inner class DraggableCardLayout(ctx: Context) : LinearLayout(ctx) {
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

    private fun buildFloatingCard(): LinearLayout {
        val outer = DraggableCardLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        val box = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpx(12), dpx(6), dpx(12), dpx(9))
            elevation = dp(10f)
            background = pillDrawable(0xEB0C1A23.toInt(), 15f, 0xCC34D399.toInt(), 1.3f)
        }
        cardBox = box

        // Subtle centered drag handle pill
        val handle = View(service).apply {
            background = pillDrawable(0x805C7C92.toInt(), 2f, Color.TRANSPARENT, 0f)
        }
        box.addView(
            handle,
            LinearLayout.LayoutParams(dpx(30), dpx(3)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dpx(5)
            }
        )

        val header = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val dot = View(service).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Palette.EMERALD)
            }
        }
        dotView = dot
        header.addView(dot, LinearLayout.LayoutParams(dpx(8), dpx(8)).apply {
            marginEnd = dpx(8)
        })

        val openFinishedResult = View.OnClickListener {
            if (!finishedMode) return@OnClickListener
            onOpenResultRequested(finishedTaskId)
        }
        box.setOnClickListener(openFinishedResult)

        val title = TextView(service).apply {
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Palette.TEXT_PRIMARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleView = title
        header.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val minimize = TextView(service).apply {
            text = "—"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Palette.TEXT_SECONDARY)
            gravity = Gravity.CENTER
            setPadding(dpx(7), dpx(3), dpx(7), dpx(3))
            background = pillDrawable(0x66172B38.toInt(), 8f, 0x662B4A5E.toInt(), 1f)
            contentDescription = "最小化为悬浮球"
            setOnClickListener { setMinimized(true) }
        }
        minimizeBtn = minimize
        header.addView(minimize, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dpx(6)
        })

        val collapse = TextView(service).apply {
            text = "▾"
            textSize = 13f
            setTextColor(Palette.TEXT_SECONDARY)
            gravity = Gravity.CENTER
            setPadding(dpx(8), dpx(3), dpx(8), dpx(3))
            background = pillDrawable(0x66172B38.toInt(), 8f, 0x662B4A5E.toInt(), 1f)
            setOnClickListener {
                collapsed = !collapsed
                updateCardViews()
            }
        }
        collapseBtn = collapse
        header.addView(collapse, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dpx(6)
        })

        val pause = TextView(service).apply {
            text = "⏸"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Palette.AMBER)
            gravity = Gravity.CENTER
            setPadding(dpx(8), dpx(4), dpx(8), dpx(4))
            background = pillDrawable(0x66422A08.toInt(), 8f, 0xCCFBBF24.toInt(), 1f)
            visibility = View.GONE
            setOnClickListener {
                if (!aiActive || waitingUser || pausePending) return@setOnClickListener
                pausePending = true
                currentTitle = "正在暂停，请稍候…"
                updateCardViews()
                onPauseRequested()
            }
        }
        pauseBtn = pause
        header.addView(pause, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dpx(6)
        })

        val submitResume: (String) -> Unit = { replyText ->
            val reply = replyText.trim()
            val cb = pendingResume
            finishHandover(reply)
            cb?.invoke(reply)
        }

        val resume = TextView(service).apply {
            text = "▶ 继续"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFF04221B.toInt())
            gravity = Gravity.CENTER
            setPadding(dpx(10), dpx(4), dpx(10), dpx(4))
            background = pillDrawable(Palette.EMERALD, 8f, 0xFF6EE7B7.toInt(), 1f)
            visibility = View.GONE
            setOnClickListener {
                submitResume(replyInput?.text?.toString().orEmpty())
            }
        }
        resumeBtn = resume
        header.addView(resume, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dpx(6)
        })

        val stop = TextView(service).apply {
            text = "■ 停止"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFFFFE4E6.toInt())
            gravity = Gravity.CENTER
            setPadding(dpx(9), dpx(4), dpx(9), dpx(4))
            background = pillDrawable(0xD9DC2626.toInt(), 8f, 0xFFF87171.toInt(), 1f)
            setOnClickListener {
                if (finishedMode) {
                    hideImmediate()
                } else {
                    onStopRequested()
                }
            }
        }
        stopBtn = stop
        header.addView(stop, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dpx(6)
        })

        box.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // Thought preview container (shows latest paragraph opening sentence; tapping when finished opens full result)
        val tContainer = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpx(9), dpx(7), dpx(10), dpx(7))
            background = pillDrawable(0xB8071118.toInt(), 10f, 0x661E3545.toInt(), 1f)
        }
        val accentBar = View(service).apply {
            background = pillDrawable(Palette.EMERALD, 2f, Color.TRANSPARENT, 0f)
        }
        thoughtAccentBar = accentBar
        tContainer.addView(accentBar, LinearLayout.LayoutParams(dpx(3), LinearLayout.LayoutParams.MATCH_PARENT).apply {
            marginEnd = dpx(8)
        })
        val tCol = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
        }
        val tText = TextView(service).apply {
            textSize = 12.2f
            setTextColor(0xFFD6E7F2.toInt())
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(dp(2f), 1.0f)
        }
        thoughtTextView = tText
        tCol.addView(tText, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val hintView = TextView(service).apply {
            text = "点击返回 Manoe 查看完整输出 ▸"
            textSize = 11.2f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Palette.EMERALD)
            visibility = View.GONE
        }
        openHintView = hintView
        tCol.addView(hintView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dpx(4)
        })
        tContainer.addView(tCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        thoughtBox = tContainer

        box.addView(tContainer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dpx(7)
        })

        // Optional inline reply box shown while paused so the user can attach a follow-up note
        val rRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        val rInput = EditText(service).apply {
            hint = "可选：补充回复或下一步指令…"
            textSize = 12.2f
            setTextColor(Palette.TEXT_PRIMARY)
            setHintTextColor(0xFF7D97A8.toInt())
            maxLines = 2
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dpx(10), dpx(7), dpx(10), dpx(7))
            background = pillDrawable(0xD9071118.toInt(), 9f, 0x99FBBF24.toInt(), 1f)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                    submitResume(text?.toString().orEmpty())
                    true
                } else false
            }
            setOnTouchListener { v, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                    setCardFocusable(true)
                    v.post {
                        v.requestFocus()
                        runCatching {
                            val imm = service.getSystemService(InputMethodManager::class.java)
                            imm?.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
                        }
                    }
                }
                false
            }
        }
        replyInput = rInput
        rRow.addView(rInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        replyRow = rRow
        box.addView(rRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dpx(7)
        })

        // Quick handover reply chips (one-tap resume when waiting for user)
        val qRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        for ((chipLabel, chipPayload) in listOf("已处理，继续" to "我已手动处理完成，请继续。", "跳过此步" to "请跳过当前步骤，换其他方式继续。")) {
            val chip = TextView(service).apply {
                text = chipLabel
                textSize = 11f
                setTextColor(Palette.EMERALD)
                setPadding(dpx(9), dpx(4), dpx(9), dpx(4))
                background = pillDrawable(0x8810332A.toInt(), 8f, 0x8834D399.toInt(), 1f)
                setOnClickListener { submitResume(chipPayload) }
            }
            qRow.addView(chip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dpx(6)
            })
        }
        quickReplyRow = qRow
        box.addView(qRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dpx(6)
        })

        outer.addView(box, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // Minimized floating ball (compact 46dp icon orb; tap to restore full card, drag to reposition)
        val ballSize = ballSizePx()
        val ball = FrameLayout(service).apply {
            elevation = dp(10f)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xEB0C1A23.toInt())
                setStroke(dpx(2), 0xCC34D399.toInt())
            }
            contentDescription = "展开 Manoe 浮窗"
            visibility = View.GONE
            setOnClickListener { setMinimized(false) }
        }
        val iconResId = service.resources.getIdentifier("mark", "drawable", service.packageName)
        if (iconResId != 0) {
            val icon = ImageView(service).apply {
                setImageResource(iconResId)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            ball.addView(icon, FrameLayout.LayoutParams(dpx(24), dpx(24), Gravity.CENTER))
        } else {
            val fallbackLabel = TextView(service).apply {
                text = "M"
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Palette.EMERALD)
                gravity = Gravity.CENTER
            }
            ball.addView(fallbackLabel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }
        val ballDot = View(service).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Palette.EMERALD)
                setStroke(dpx(1), 0xFF0C1A23.toInt())
            }
        }
        miniBallDot = ballDot
        ball.addView(
            ballDot,
            FrameLayout.LayoutParams(dpx(9), dpx(9), Gravity.TOP or Gravity.END).apply {
                topMargin = dpx(4)
                marginEnd = dpx(4)
            }
        )
        miniBall = ball
        outer.addView(ball, LinearLayout.LayoutParams(ballSize, ballSize))
        return outer
    }

    private fun updateCardViews() {
        if (titleView?.text != currentTitle) titleView?.text = currentTitle
        val hasThought = currentThought.isNotBlank()
        minimizeBtn?.visibility = if (!waitingUser) View.VISIBLE else View.GONE
        collapseBtn?.visibility = if (hasThought && !waitingUser && !finishedMode) View.VISIBLE else View.GONE
        val collapseIcon = if (collapsed) "▸" else "▾"
        if (collapseBtn?.text != collapseIcon) collapseBtn?.text = collapseIcon
        pauseBtn?.visibility = if (aiActive && !waitingUser && !finishedMode) View.VISIBLE else View.GONE
        pauseBtn?.alpha = if (pausePending) 0.45f else 1f
        resumeBtn?.visibility = if (waitingUser) View.VISIBLE else View.GONE
        thoughtBox?.visibility = if (hasThought && (!collapsed || waitingUser || finishedMode)) View.VISIBLE else View.GONE
        openHintView?.visibility = if (finishedMode) View.VISIBLE else View.GONE
        replyRow?.visibility = if (waitingUser) View.VISIBLE else View.GONE
        quickReplyRow?.visibility = if (waitingUser) View.VISIBLE else View.GONE
        thoughtTextView?.let { preview ->
            val lines = if (finishedMode) 5 else 3
            val minLines = if (aiActive && !waitingUser) 3 else 1
            if (preview.minLines != minLines) preview.minLines = minLines
            if (preview.maxLines != lines) preview.maxLines = lines
            if (preview.text != currentThought) preview.text = currentThought
        }
        val borderStroke = when {
            waitingUser || pausePending -> 0xE6FBBF24.toInt()
            finishedMode -> 0xCC10B981.toInt()
            else -> 0xCC34D399.toInt()
        }
        if (lastCardStyle == borderStroke) return
        lastCardStyle = borderStroke
        thoughtBox?.background = if (finishedMode) {
            pillDrawable(0xCC0A1C26.toInt(), 10f, 0x9934D399.toInt(), 1.1f)
        } else {
            pillDrawable(0xB8071118.toInt(), 10f, 0x661E3545.toInt(), 1f)
        }
        cardBox?.background = pillDrawable(0xEB0C1A23.toInt(), 15f, borderStroke, 1.4f)
        miniBall?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xEB0C1A23.toInt())
            setStroke(dpx(2), borderStroke)
        }
        thoughtAccentBar?.background = pillDrawable(
            if (waitingUser || pausePending) Palette.AMBER else Palette.EMERALD,
            2f,
            Color.TRANSPARENT,
            0f
        )
        stopBtn?.text = if (finishedMode) "关闭" else "■ 停止"
        stopBtn?.background = if (finishedMode) {
            pillDrawable(0xAA172B38.toInt(), 8f, 0xAA355B73.toInt(), 1f)
        } else {
            pillDrawable(0xD9DC2626.toInt(), 8f, 0xFFF87171.toInt(), 1f)
        }
        val dotColor = when {
            waitingUser || pausePending -> Palette.AMBER
            finishedMode -> Palette.EMERALD_DARK
            else -> Palette.EMERALD
        }
        (dotView?.background as? GradientDrawable)?.setColor(dotColor)
        (miniBallDot?.background as? GradientDrawable)?.setColor(dotColor)
        if (finishedMode) {
            dotView?.alpha = 1f
            miniBallDot?.alpha = 1f
        }
    }

    private fun pillDrawable(fill: Int, radiusDp: Float, stroke: Int, strokeDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp)
            setColor(fill)
            if (strokeDp > 0f && stroke != Color.TRANSPARENT) {
                setStroke(max(1, dp(strokeDp).toInt()), stroke)
            }
        }

    private fun compactSummary(summary: String): String {
        val clean = summary.removePrefix("调用 ").trim()
        return if (clean.length > 24) clean.take(23) + "…" else clean
    }

    // -------------------------------------------------------------------------
    // Full-screen 100% pass-through visual canvas (glow border + tap/swipe fx)
    // -------------------------------------------------------------------------
    private inner class HudCanvasView(ctx: Context) : View(ctx) {
        private val taps = ArrayList<TapFx>()
        private val swipes = ArrayList<SwipeFx>()
        private val badges = ArrayList<BadgeFx>()
        private var borderActive = true

        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val boxFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val boxStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2.2f)
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val tagBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val tagStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.1f)
        }
        private val tagTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Palette.TEXT_PRIMARY
            textSize = dp(12.2f)
            typeface = Typeface.DEFAULT_BOLD
        }
        private val arrowPath = Path()
        private val tmpRect = RectF()
        private val swipeMatrix = Matrix()
        private val swipeGlowShader = LinearGradient(
            0f, 0f, 1f, 0f,
            0x60059669, Palette.EMERALD, Shader.TileMode.CLAMP
        )
        private val swipeCoreShader = LinearGradient(
            0f, 0f, 1f, 0f,
            0x7834D399, 0xFFFFFFFF.toInt(), Shader.TileMode.CLAMP
        )

        fun setBorderActive(active: Boolean) {
            if (borderActive == active) return
            borderActive = active
            postInvalidateOnAnimation()
        }

        fun addTap(x: Float, y: Float, label: String, box: Box?) {
            taps.add(TapFx(x, y, label, box, SystemClock.uptimeMillis()))
            if (taps.size > 6) taps.removeAt(0)
            invalidate()
            postInvalidateOnAnimation()
        }

        fun addSwipe(x1: Float, y1: Float, x2: Float, y2: Float, label: String) {
            swipes.add(SwipeFx(x1, y1, x2, y2, label, SystemClock.uptimeMillis()))
            if (swipes.size > 4) swipes.removeAt(0)
            invalidate()
            postInvalidateOnAnimation()
        }

        fun addToastBadge(label: String) {
            badges.add(BadgeFx(label, SystemClock.uptimeMillis()))
            if (badges.size > 3) badges.removeAt(0)
            invalidate()
            postInvalidateOnAnimation()
        }

        fun clearAll() {
            taps.clear()
            swipes.clear()
            badges.clear()
            borderActive = false
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            if (hiddenForCapture) return
            super.onDraw(canvas)
            val now = SystemClock.uptimeMillis()
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            // 1. Keep a steady border; only active touch effects need frame callbacks.
            if (borderActive) {
                val baseAlpha = 0.6f
                val outerR = dp(24f)
                // Soft wide outer glow
                borderPaint.color = withAlpha(Palette.EMERALD, (baseAlpha * 38).toInt())
                borderPaint.strokeWidth = dp(14f)
                tmpRect.set(dp(2f), dp(2f), w - dp(2f), h - dp(2f))
                canvas.drawRoundRect(tmpRect, outerR, outerR, borderPaint)
                // Mid glow
                borderPaint.color = withAlpha(Palette.EMERALD, (baseAlpha * 88).toInt())
                borderPaint.strokeWidth = dp(5f)
                tmpRect.set(dp(1.5f), dp(1.5f), w - dp(1.5f), h - dp(1.5f))
                canvas.drawRoundRect(tmpRect, outerR, outerR, borderPaint)
                // Crisp inner hairline
                borderPaint.color = withAlpha(Palette.EMERALD, (baseAlpha * 215).toInt())
                borderPaint.strokeWidth = dp(1.8f)
                tmpRect.set(dp(1f), dp(1f), w - dp(1f), h - dp(1f))
                canvas.drawRoundRect(tmpRect, outerR, outerR, borderPaint)
            }

            // 2. Active tap ripples + target bounding box + micro-tag
            val tapIt = taps.iterator()
            while (tapIt.hasNext()) {
                val fx = tapIt.next()
                val p = (now - fx.startMs).toFloat() / fx.durationMs
                if (p >= 1f) {
                    tapIt.remove()
                    continue
                }
                val fade = (1f - p * p).coerceIn(0f, 1f)
                val ease = 1f - (1f - p) * (1f - p)

                // Target bounding box highlight (high contrast on both light & dark apps)
                fx.box?.let { b ->
                    tmpRect.set(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
                    boxFillPaint.color = withAlpha(0xFF059669.toInt(), (fade * 52).toInt())
                    canvas.drawRoundRect(tmpRect, dp(10f), dp(10f), boxFillPaint)
                    boxStrokePaint.strokeWidth = dp(4.5f)
                    boxStrokePaint.color = withAlpha(0xFF062019.toInt(), (fade * 145).toInt())
                    canvas.drawRoundRect(tmpRect, dp(10f), dp(10f), boxStrokePaint)
                    boxStrokePaint.strokeWidth = dp(2.4f)
                    boxStrokePaint.color = withAlpha(Palette.EMERALD, (fade * 245).toInt())
                    canvas.drawRoundRect(tmpRect, dp(10f), dp(10f), boxStrokePaint)
                }

                // Expanding outer ripple (with subtle dark contrast halo for light backgrounds)
                val r1 = dp(14f) + dp(46f) * ease
                ringPaint.strokeWidth = dp(5f) * (1f - p * 0.35f)
                ringPaint.color = withAlpha(0xFF062019.toInt(), (fade * 140).toInt())
                canvas.drawCircle(fx.x, fx.y, r1, ringPaint)
                ringPaint.strokeWidth = dp(2.8f) * (1f - p * 0.35f)
                ringPaint.color = withAlpha(Palette.EMERALD, (fade * 245).toInt())
                canvas.drawCircle(fx.x, fx.y, r1, ringPaint)

                // Secondary delayed inner ripple
                val p2 = ((p - 0.14f) / 0.86f).coerceIn(0f, 1f)
                if (p2 > 0f) {
                    val ease2 = 1f - (1f - p2) * (1f - p2)
                    val r2 = dp(9f) + dp(30f) * ease2
                    ringPaint.strokeWidth = dp(2.2f)
                    ringPaint.color = withAlpha(0xFF059669.toInt(), ((1f - p2) * 220).toInt())
                    canvas.drawCircle(fx.x, fx.y, r2, ringPaint)
                }

                // Precision crosshair + high-contrast center target dot
                dotPaint.color = withAlpha(0xFF062019.toInt(), (fade * 200).toInt())
                canvas.drawCircle(fx.x, fx.y, dp(9.5f), dotPaint)
                dotPaint.color = withAlpha(Palette.EMERALD, (fade * 255).toInt())
                canvas.drawCircle(fx.x, fx.y, dp(6.8f), dotPaint)
                dotPaint.color = withAlpha(0xFFFFFFFF.toInt(), (fade * 255).toInt())
                canvas.drawCircle(fx.x, fx.y, dp(2.8f), dotPaint)

                if (fx.label.isNotEmpty()) {
                    drawMicroTag(canvas, fx.label, fx.x, fx.y - dp(38f), w, h, fade)
                }
            }

            // 3. Active swipe trails + directional arrowhead
            val swipeIt = swipes.iterator()
            while (swipeIt.hasNext()) {
                val fx = swipeIt.next()
                val p = (now - fx.startMs).toFloat() / fx.durationMs
                if (p >= 1f) {
                    swipeIt.remove()
                    continue
                }
                val progress = min(1f, p / 0.55f)
                val ease = 1f - (1f - progress) * (1f - progress)
                val fade = if (p < 0.55f) 1f else ((1f - p) / 0.45f).coerceIn(0f, 1f)
                val cx = fx.x1 + (fx.x2 - fx.x1) * ease
                val cy = fx.y1 + (fx.y2 - fx.y1) * ease

                // High-contrast dark casing + emerald glow + bright core trail (zero per-frame Shader allocs)
                linePaint.shader = null
                linePaint.alpha = (fade * 140).toInt()
                linePaint.color = withAlpha(0xFF062019.toInt(), (fade * 140).toInt())
                linePaint.strokeWidth = dp(10.5f)
                canvas.drawLine(fx.x1, fx.y1, cx, cy, linePaint)

                val dx = cx - fx.x1
                val dy = cy - fx.y1
                val len = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
                val deg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
                swipeMatrix.reset()
                swipeMatrix.postScale(len, 1f)
                swipeMatrix.postRotate(deg)
                swipeMatrix.postTranslate(fx.x1, fx.y1)

                swipeGlowShader.setLocalMatrix(swipeMatrix)
                linePaint.shader = swipeGlowShader
                linePaint.alpha = (fade * 250).toInt()
                linePaint.strokeWidth = dp(6.2f)
                canvas.drawLine(fx.x1, fx.y1, cx, cy, linePaint)

                swipeCoreShader.setLocalMatrix(swipeMatrix)
                linePaint.shader = swipeCoreShader
                linePaint.alpha = (fade * 245).toInt()
                linePaint.strokeWidth = dp(2.4f)
                canvas.drawLine(fx.x1, fx.y1, cx, cy, linePaint)
                linePaint.shader = null
                linePaint.alpha = 255

                // Origin ring
                ringPaint.strokeWidth = dp(2f)
                ringPaint.color = withAlpha(Palette.EMERALD, (fade * 190).toInt())
                canvas.drawCircle(fx.x1, fx.y1, dp(7f), ringPaint)

                // Arrowhead at leading point
                val angle = atan2((fx.y2 - fx.y1).toDouble(), (fx.x2 - fx.x1).toDouble())
                val headLen = dp(15f)
                val spread = 0.52
                arrowPath.reset()
                arrowPath.moveTo(cx, cy)
                arrowPath.lineTo(
                    cx - headLen * cos(angle - spread).toFloat(),
                    cy - headLen * sin(angle - spread).toFloat()
                )
                arrowPath.lineTo(
                    cx - headLen * cos(angle + spread).toFloat(),
                    cy - headLen * sin(angle + spread).toFloat()
                )
                arrowPath.close()
                dotPaint.color = withAlpha(Palette.EMERALD, (fade * 245).toInt())
                canvas.drawPath(arrowPath, dotPaint)

                if (fx.label.isNotEmpty()) {
                    drawMicroTag(canvas, fx.label, (fx.x1 + cx) * 0.5f, min(fx.y1, cy) - dp(26f), w, h, fade)
                }
            }

            // 4. Input / action center-bottom micro-badges
            val badgeIt = badges.iterator()
            while (badgeIt.hasNext()) {
                val fx = badgeIt.next()
                val p = (now - fx.startMs).toFloat() / fx.durationMs
                if (p >= 1f) {
                    badgeIt.remove()
                    continue
                }
                val fade = if (p < 0.7f) 1f else ((1f - p) / 0.3f).coerceIn(0f, 1f)
                drawMicroTag(canvas, fx.label, w * 0.5f, h * 0.80f - dp(10f) * p, w, h, fade)
            }

            val hasActiveFx = taps.isNotEmpty() || swipes.isNotEmpty() || badges.isNotEmpty()
            if (hasActiveFx) {
                postInvalidateOnAnimation()
            }
        }

        private fun drawMicroTag(canvas: Canvas, text: String, anchorX: Float, anchorY: Float, w: Float, h: Float, fade: Float) {
            val padH = dp(10f)
            val padV = dp(5f)
            val tw = tagTextPaint.measureText(text)
            val fm = tagTextPaint.fontMetrics
            val th = fm.descent - fm.ascent
            val boxW = tw + padH * 2
            val boxH = th + padV * 2

            val left = (anchorX - boxW * 0.5f).coerceIn(dp(14f), max(dp(14f), w - boxW - dp(14f)))
            val safeTop = statusBarHeight() + dp(88f)
            val top = if (anchorY - boxH < safeTop) {
                min(h - boxH - dp(24f), anchorY + dp(56f))
            } else {
                (anchorY - boxH).coerceIn(safeTop, max(safeTop, h - boxH - dp(24f)))
            }

            tmpRect.set(left, top, left + boxW, top + boxH)
            tagBgPaint.color = withAlpha(0xFF0A1822.toInt(), (fade * 228).toInt())
            tagStrokePaint.color = withAlpha(Palette.EMERALD, (fade * 195).toInt())
            canvas.drawRoundRect(tmpRect, dp(9f), dp(9f), tagBgPaint)
            canvas.drawRoundRect(tmpRect, dp(9f), dp(9f), tagStrokePaint)

            tagTextPaint.alpha = (fade * 255).toInt()
            canvas.drawText(text, left + padH, top + padV - fm.ascent, tagTextPaint)
        }

        private fun withAlpha(color: Int, alpha: Int): Int =
            Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
    }
}
