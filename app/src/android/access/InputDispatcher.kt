package io.manoe.agent.access

import android.accessibilityservice.AccessibilityService

import android.accessibilityservice.GestureDescription
import android.graphics.*
import android.os.*
import android.view.accessibility.AccessibilityNodeInfo as Node
import io.manoe.agent.Bridge
import io.manoe.agent.core.device.TouchStroke
import io.manoe.agent.core.device.policy.MAX_GESTURE_MS
import io.manoe.agent.core.device.policy.MAX_SWIPE_HOLD_MS
import io.manoe.agent.core.device.policy.PendingGesture
import io.manoe.agent.core.device.policy.Rejected
import io.manoe.agent.core.device.policy.TargetScreen
import io.manoe.agent.core.device.policy.gestureBudget
import io.manoe.agent.core.device.policy.isEscapeKey
import io.manoe.agent.core.device.policy.replacement
import io.manoe.agent.core.device.policy.requireSafe
import io.manoe.agent.core.device.vision.Box
import io.manoe.agent.core.diagnostics.GestureDebugEvent
import io.manoe.agent.core.diagnostics.HudPassThroughDebug

internal fun Bridge.performKey(keyName: String, deadline: Long, live: () -> Unit) {
    live()
    val action = when (keyName) {
        "home" -> AccessibilityService.GLOBAL_ACTION_HOME
        "back" -> AccessibilityService.GLOBAL_ACTION_BACK
        "recent" -> AccessibilityService.GLOBAL_ACTION_RECENTS
        "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
        "quick_settings" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
        else -> throw Rejected("unsupported")
    }
    if (isEscapeKey(keyName)) {
        requireSafe(agent.unlocked(), "screen_locked")
        live()
        invalidateWindow()
        if (!performGlobalAction(action)) throw Rejected("unsupported")
        return
    }
    withSurface("key", deadline, live) { _, dispatch ->
        dispatch()
        if (!performGlobalAction(action)) throw Rejected("unsupported")
    }
}


internal fun Bridge.performTouch(paths: List<TouchStroke>, target: TargetScreen, deadline: Long,
                          live: () -> Unit, tap: Boolean) {
    require(paths.size in 1..5)
    val stroke = paths.first()
    val op = if (tap) "tap" else "swipe"
    val startedWallMs = System.currentTimeMillis()
    val startedElapsedMs = SystemClock.elapsedRealtime()
    val gestureRect = if (tap) {
        Rect(stroke.x - 1, stroke.y - 1, stroke.x + 1, stroke.y + 1)
    } else {
        Rect(paths.minOf { minOf(it.x, it.endX) }, paths.minOf { minOf(it.y, it.endY) },
            paths.maxOf { maxOf(it.x, it.endX) } + 1, paths.maxOf { maxOf(it.y, it.endY) } + 1)
    }
    var hudDebug: HudPassThroughDebug? = null
    var surfaceBounds: Box? = null
    var imeBounds: Box? = null
    var screenUsed = target
    var outcome = "completed"
    var errCode = ""
    var errDetail = ""
    try {
        withSurface(op, deadline, live, target, gestureRect, { hudDebug = it }) { s, dispatch ->
            val screen = s.screen
            screenUsed = screen
            surfaceBounds = s.bounds.box()
            imeBounds = s.ime?.box()
            fun inside(a: Int, b: Int) = screen.contains(a, b) && s.bounds.contains(a, b) &&
                s.ime?.contains(a, b) != true
            val builder = GestureDescription.Builder()
            var release: GestureDescription? = null
            val dragDelay = 600L
            for (finger in paths) {
                val (x, y, tx, ty, duration, start) = finger
                require(finger.holdMs in 0..MAX_SWIPE_HOLD_MS)
                require(start in 0 until MAX_GESTURE_MS && duration in 1..(MAX_GESTURE_MS - start))
                requireSafe(inside(x, y) && inside(tx, ty), "invalid_args", "outside_interactive_bounds")
                val pathBox = Rect(minOf(x, tx), minOf(y, ty), maxOf(x, tx) + 1, maxOf(y, ty) + 1)
                requireSafe(s.ime?.let { Rect.intersects(pathBox, it) } != true, "invalid_args", "intersects_ime")
                val tail = if (finger.drag) finger else finger.slowTail()
                require(tail == null || paths.size == 1)
                val path = Path().apply {
                    moveTo(x.toFloat(), y.toFloat())
                    if (!finger.drag && (x != tx || y != ty)) lineTo((tail?.x ?: tx).toFloat(), (tail?.y ?: ty).toFloat())
                }
                val move = GestureDescription.StrokeDescription(path, start.toLong(),
                    if (finger.drag) dragDelay else duration.toLong(), tail != null)
                builder.addStroke(move)
                if (tail != null) {
                    val finish = Path().apply {
                        moveTo(tail.x.toFloat(), tail.y.toFloat())
                        lineTo(tx.toFloat(), ty.toFloat())
                    }
                    release = GestureDescription.Builder().addStroke(
                        move.continueStroke(finish, 0L, tail.duration.toLong(), false)
                    ).build()
                }
            }
            val gesture = builder.build()
            val hold = paths.maxOf { it.start + it.duration + it.holdMs + if (it.drag) dragDelay.toInt() else 0 }
            val pending = PendingGesture()
            val limit = gestureBudget(deadline, SystemClock.elapsedRealtime(), hold)
            val expires = SystemClock.elapsedRealtime() + limit
            val dispatchOutcome = java.util.concurrent.atomic.AtomicReference("completed")
            mainExecutor.execute {
                try {
                    try {
                        dispatch()
                    } catch (e: Rejected) {
                        dispatchOutcome.set("rejected")
                        pending.rejectBeforeDispatch(e)
                        return@execute
                    }
                    val budget = gestureBudget(minOf(deadline, expires), SystemClock.elapsedRealtime(), hold)
                    agent.beginGesture(pending, budget)
                    val completion = object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(g: GestureDescription) {
                            dispatchOutcome.set("completed")
                            agent.endGesture(pending, true)
                        }
                        override fun onCancelled(g: GestureDescription) {
                            dispatchOutcome.set("cancelled")
                            agent.endGesture(pending, false)
                        }
                    }
                    val callback = release?.let { finish ->
                        object : AccessibilityService.GestureResultCallback() {
                            override fun onCompleted(g: GestureDescription) {
                                val sent = runCatching { dispatchGesture(finish, completion, null) }.getOrDefault(false)
                                if (!sent) {
                                    dispatchOutcome.set("dispatch_failed")
                                    agent.endGesture(pending, false)
                                }
                            }
                            override fun onCancelled(g: GestureDescription) {
                                dispatchOutcome.set("cancelled")
                                agent.endGesture(pending, false)
                            }
                        }
                    } ?: completion
                    if (!dispatchGesture(gesture, callback, null)) {
                        dispatchOutcome.set("dispatch_failed")
                        agent.endGesture(pending, false)
                    }
                } catch (_: Exception) {
                    dispatchOutcome.set("error")
                    agent.endGesture(pending, false)
                    pending.complete(false)
                }
            }
            try {
                pending.await(limit)
                outcome = dispatchOutcome.get()
            } catch (e: Exception) {
                outcome = dispatchOutcome.get().takeIf { it != "completed" } ?: "error"
                throw e
            }
            live()
        }
    } catch (e: Rejected) {
        outcome = "rejected"
        errCode = e.code
        errDetail = e.detail.orEmpty()
        throw e
    } catch (e: Exception) {
        if (outcome == "completed") outcome = "error"
        errCode = e.javaClass.simpleName
        errDetail = e.message.orEmpty()
        throw e
    } finally {
        val cb = onGestureDebug
        if (cb != null) {
            runCatching {
                cb(
                    GestureDebugEvent(
                        timestampMs = startedWallMs,
                        op = op,
                        pkg = screenUsed.pkg,
                        width = screenUsed.width,
                        height = screenUsed.height,
                        rotation = screenUsed.rotation,
                        surfaceBounds = surfaceBounds,
                        imeBounds = imeBounds,
                        gestureRect = gestureRect.box(),
                        hud = hudDebug,
                        strokes = paths,
                        result = outcome,
                        errorCode = errCode,
                        errorDetail = errDetail,
                        totalMs = (SystemClock.elapsedRealtime() - startedElapsedMs).coerceAtLeast(0L)
                    )
                )
            }
        }
    }
}

internal fun Bridge.enterText(text: String, target: TargetScreen, deadline: Long, live: () -> Unit) {
    withSurface("input", deadline, live, target) { s, dispatch ->
        val policy = agent.policy
        val node = findFocusedEditor(s.root) ?: throw Rejected("no_focus", "no_input_focus")
        val supportsInput = node.supportsTextInput()
        requireSafe(!node.isSensitiveInput(policy, supportsInput), "sensitive_field", "password_field")
        requireSafe(supportsInput && node.isEnabled && node.isVisibleToUser && node.windowId == s.root.windowId,
            "no_focus", "editor_not_ready")
        val showingHint = node.isShowingHintText
        val effectiveOld = if (showingHint) "" else node.text?.toString().orEmpty()
        val start = if (showingHint) 0 else node.textSelectionStart
        val end = if (showingHint) 0 else node.textSelectionEnd
        val value = replacement(effectiveOld, start, end, text, clear = false)
            ?: throw Rejected("no_focus", "unknown_selection_use_clear")
        val bundle = Bundle().apply { putCharSequence(Node.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
        dispatch()
        if (!node.performAction(Node.ACTION_SET_TEXT, bundle)) {
            throw Rejected("no_focus", "set_text_rejected")
        }
    }
}
