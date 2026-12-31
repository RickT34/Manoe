package io.manoe.agent.access

import android.graphics.*
import android.os.*
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo as Window
import io.manoe.agent.Bridge
import io.manoe.agent.core.device.policy.Rejected
import io.manoe.agent.core.device.policy.ReviewChoice
import io.manoe.agent.core.device.policy.ReviewTarget
import io.manoe.agent.core.device.policy.SecurityPolicy
import io.manoe.agent.core.device.policy.TargetScreen
import io.manoe.agent.core.device.policy.WIN_APPLICATION
import io.manoe.agent.core.device.policy.WIN_SYSTEM
import io.manoe.agent.core.device.policy.WindowGeometry
import io.manoe.agent.core.device.policy.WindowInfoData
import io.manoe.agent.core.device.policy.WindowReviews
import io.manoe.agent.core.device.policy.acceptsWindow
import io.manoe.agent.core.device.policy.evaluateOverlaps
import io.manoe.agent.core.device.policy.explicitSensitiveDialog
import io.manoe.agent.core.device.policy.isEscapeKey
import io.manoe.agent.core.device.policy.isSystemUiPackage
import io.manoe.agent.core.device.policy.permits
import io.manoe.agent.core.device.policy.requireSafe
import io.manoe.agent.core.device.policy.runWithSurfaceRetry
import io.manoe.agent.core.device.policy.safeDiagnosticPackage
import io.manoe.agent.core.device.policy.selectFocusedWindow
import io.manoe.agent.core.diagnostics.HudPassThroughDebug
import io.manoe.agent.core.diagnostics.traceEvent
import io.manoe.agent.core.json.JObj

// Probe outside DeviceExecutor's execution lock and deadlines.
internal fun Bridge.withWindowReview(
    name: String, args: JObj, reviews: WindowReviews,
    ask: (ReviewTarget) -> ReviewChoice, trace: (JObj) -> Unit, call: () -> JObj
): JObj {
    windowTrace.set(trace)
    try {
        return reviewAndCall(name, args, reviews, ask, call)
    } finally {
        windowTrace.remove()
    }
}

internal fun Bridge.reviewAndCall(
    name: String, args: JObj, reviews: WindowReviews,
    ask: (ReviewTarget) -> ReviewChoice, call: () -> JObj
): JObj {
    if (agent.policy != SecurityPolicy.BALANCED ||
        name !in reviewTools || name == "key" && isEscapeKey((args["key"] as? String).orEmpty()) ||
        name == "app" && args["action"] != "open") return call()
    var request: ReviewTarget? = null
    val initial = try {
        surface(op = "info") { request = it }
    } catch (e: Rejected) {
        if (e.code == "window_mismatch" && e.detail in setOf("empty_root_bounds", "window_changed_during_refresh")) throw e
        if (e.code != "window_overlap") return call()
        null
    }
    // Only replay reads. A gesture or app launch may already have taken effect.
    if (initial != null && name in setOf("screenshot", "ui_tree", "find")) {
        val result = call()
        val data = result.objOrNull("structuredContent")
        if (data?.get("code") != "sensitive_title" || data["error"] != "sensitive_title (node_content)")
            return result
        request = initial.contentTarget?.takeIf { it.eligible(agent.policy) } ?: return result
    }
    val target = request ?: return call()
    if (!target.eligible(agent.policy)) return call()
    var prompted = false
    requireSafe(reviews.allow(target, agent.policy) {
        prompted = true
        val start = SystemClock.elapsedRealtime()
        windowTrace.get()?.invoke(target.traceEvent("requested"))
        try {
            val choice = ask(target)
            requireSafe(reviewStillCurrent(target), "window_mismatch", "review_target_changed")
            windowTrace.get()?.invoke(target.traceEvent(choice.name.lowercase(), SystemClock.elapsedRealtime() - start))
            choice
        } catch (e: Rejected) {
            windowTrace.get()?.invoke(target.traceEvent("cancelled", SystemClock.elapsedRealtime() - start)
                .put("detail", e.detail ?: e.code))
            throw e
        }
    }, "window_access_denied")
    if (prompted) {
        val end = SystemClock.elapsedRealtime() + 600
        while (SystemClock.elapsedRealtime() < end && windows.any {
                it.type == Window.TYPE_ACCESSIBILITY_OVERLAY && !isSelfOverlayWindow(it) &&
                    Rect().also(it::getBoundsInScreen).frame().area >= target.bounds.area
            }) Thread.sleep(16)
    }
    requireSafe(agent.bridge === this && agent.unlocked(), "window_mismatch")
    requireSafe(reviewStillCurrent(target), "window_mismatch", "review_target_changed")
    toolPermit.set(target)
    try {
        return call()
    } finally {
        toolPermit.remove()
    }
}

internal fun Bridge.reviewStillCurrent(target: ReviewTarget): Boolean {
    if (agent.bridge !== this || !target.eligible(agent.policy)) return false
    var blocker: ReviewTarget? = null
    return try {
        val current = readSurface("info", null, { blocker = it }, allowRefresh = false)
        target.contentOnly && current.contentTarget == target
    } catch (e: Rejected) {
        e.code == "window_overlap" && blocker == target
    } catch (_: RuntimeException) {
        false
    }
}

internal fun Bridge.surface(previous: Surface? = null, op: String, permit: ReviewTarget? = toolPermit.get(),
                    probe: ((ReviewTarget) -> Unit)? = null): Surface = try {
    val result = readSurface(op, permit, probe)
    proofs.select(result.key)
    if (previous != null) requireSafe(previous.key == result.key, "display_changed", "surface_changed")
    result
} catch (e: Rejected) {
    proofs.clearProof()
    throw e
}

internal fun Bridge.readSurface(op: String, permit: ReviewTarget?, probe: ((ReviewTarget) -> Unit)?,
                        previousGeometry: WindowGeometry? = null, allowRefresh: Boolean = true): Surface {
    val epoch = proofs.generation
    val policy = agent.policy
    requireSafe(agent.unlocked(), "screen_locked")
    val list = windows
    val snapshots = list.map { w ->
        WindowInfoData(
            id = w.id,
            type = w.type,
            layer = w.layer,
            active = w.isActive,
            focused = w.isFocused,
            displayId = w.displayId,
            pip = w.isInPictureInPictureMode,
            frame = Rect().also(w::getBoundsInScreen).frame(),
            selfOverlay = isSelfOverlayWindow(w)
        )
    }
    val (selected, missingDetail) = selectFocusedWindow(snapshots, policy)
    val window = selected?.let { sel -> list.firstOrNull { it.id == sel.id } }
        ?: throw Rejected("no_focused_app_window", missingDetail)
    requireSafe(window.displayId == Display.DEFAULT_DISPLAY, "window_mismatch", "non_default_display")
    val activeRoot = rootInActiveWindow ?: throw Rejected("not_ready", "no_active_root")
    val root = if (previousGeometry == null) activeRoot else {
        requireSafe(window.id == activeRoot.windowId && activeRoot.packageName?.toString() == previousGeometry.screen.pkg,
            "window_mismatch", "window_changed_during_refresh")
        val fresh = window.root ?: activeRoot
        requireSafe(fresh.refresh(), "not_ready", "node_recycled")
        fresh
    }
    val pkg = root.packageName?.toString() ?: throw Rejected("not_ready", "no_root_package")
    val screen = geometry(pkg)
    val frame = selected.frame.rect()
    requireSafe(window.id == root.windowId, "window_mismatch", "root_window_mismatch")
    requireSafe(!window.isInPictureInPictureMode, "window_mismatch", "pip_mode")
    if (window.type == Window.TYPE_SYSTEM && policy == SecurityPolicy.BALANCED && !isSystemUiPackage(pkg)) {
        throw Rejected("no_focused_app_window", "active_type=system")
    }
    requireSafe(acceptsWindow(pkg, op, agent.dashboardFocused, policy),
        "protected_package", "package=${safeDiagnosticPackage(pkg)}")
    val sample = WindowGeometry(screen, selected.id, selected.type, selected.frame, root.rect().frame())
    val bounds = sample.bounds(previousGeometry)?.rect()
    if (bounds == null) {
        val retry = allowRefresh && Looper.myLooper() != Looper.getMainLooper()
        windowTrace.get()?.invoke(sample.traceEvent(if (retry) "refreshing" else "unavailable")
            .put("reason", "empty_root_bounds"))
        if (!retry) throw Rejected("window_mismatch", "empty_root_bounds")
        Thread.sleep(80L)
        return try {
            readSurface(op, permit, probe, sample, allowRefresh = false)
        } catch (e: Rejected) {
            if (e.detail != "empty_root_bounds") {
                windowTrace.get()?.invoke(sample.traceEvent("refresh_rejected").put("reason", e.detail ?: e.code))
            }
            throw e
        }
    }
    if (previousGeometry != null) windowTrace.get()?.invoke(sample.traceEvent("recovered"))
    if (policy != SecurityPolicy.FULL_ACCESS) {
        requireSafe(!explicitSensitiveDialog(window.title?.toString().orEmpty()), "sensitive_title", "window_title")
        requireSafe(!explicitSensitiveDialog(foreground?.takeIf { it.first == pkg }?.second.orEmpty()), "sensitive_title", "activity")
    }
    var overlap = evaluateOverlaps(selected, snapshots, bounds.frame(), screen, policy)
    val blocker = overlap.blocker
    if ((probe != null || permit != null) && blocker != null && policy == SecurityPolicy.BALANCED &&
        blocker.displayId == selected.displayId && !blocker.pip &&
        (blocker.type == WIN_APPLICATION || blocker.type == WIN_SYSTEM)) {
        val other = list.first { it.id == blocker.id }
        val node = runCatching { other.root }.getOrNull()
        val owner = node?.packageName?.toString()
        if (node != null && node.windowId == blocker.id && owner != null &&
            !node.isSensitiveInput(policy, node.supportsTextInput())) {
            val target = ReviewTarget(screen, selected.id, overlap.bounds, blocker.id, blocker.type,
                blocker.frame, owner, other.title?.toString().orEmpty(), node.className?.toString().orEmpty(),
                geometry = sample)
            if (target.eligible(policy)) {
                // A single consent must never clear a second overlapping window.
                val rest = evaluateOverlaps(selected, snapshots.filterNot { it.id == blocker.id },
                    bounds.frame(), screen, policy)
                if (rest.rejectedDetail == null && epoch == proofs.generation) {
                    probe?.invoke(target)
                    if (permit == target) overlap = rest
                }
            }
        }
    }
    overlap.rejectedDetail?.let { throw Rejected("window_overlap", it) }
    val clipped = overlap.bounds.rect()
    requireSafe(clipped.intersect(0, 0, screen.width, screen.height), "window_mismatch", "offscreen")
    val contentTarget = if (policy == SecurityPolicy.BALANCED && window.type == WIN_APPLICATION &&
        blocker == null && (probe != null || permit?.contentOnly == true)) {
        ReviewTarget(screen, selected.id, clipped.frame(), selected.id, window.type, clipped.frame(),
            pkg, window.title?.toString().orEmpty(), foreground?.takeIf { it.first == pkg }?.second.orEmpty(),
            contentOnly = true, geometry = sample)
    } else null
    // A missing blocker must not turn an approved tool into a call on a new screen.
    if (permit != null) {
        requireSafe(if (permit.contentOnly) contentTarget == permit else blocker != null && sample == permit.geometry,
            "window_mismatch", "review_target_changed")
    }
    return Surface(root, screen, clipped, overlap.ime?.rect(), frame, epoch, contentTarget)
}


internal fun <T> Bridge.withSurface(
    op: String,
    deadline: Long,
    live: () -> Unit,
    target: TargetScreen? = null,
    gestureRect: Rect? = null,
    onHudDebug: ((HudPassThroughDebug) -> Unit)? = null,
    block: (Surface, () -> Unit) -> T
): T {
    live()
    val execute = {
        runWithSurfaceRetry(op, deadline, { SystemClock.elapsedRealtime() },
            { toolPermit.get() != null }, {
                proofs.clearProof()
                Thread.sleep(90)
                live()
            }) {
            executeWithSurface(op, target, deadline, live, block)
        }
    }
    val overlay = hud
    return if (gestureRect != null && overlay != null) {
        overlay.withGesturePassThrough(gestureRect, onHudDebug, execute)
    } else execute()
}

internal fun <T> Bridge.executeWithSurface(
    op: String,
    target: TargetScreen?,
    deadline: Long,
    live: () -> Unit,
    block: (Surface, () -> Unit) -> T
): T {
    val policy = agent.policy
    var s = surface(op = op)
    val screen = s.screen
    if (target != null) requireSafe(screen.matches(target), "display_changed", "expected_mismatch")
    val proof = if (policy == SecurityPolicy.FULL_ACCESS) {
        null
    } else {
        val reusable = proofs.verified?.reusable(op, s.key, SystemClock.elapsedRealtime()) == true
        if (!reusable) {
            s = capture(s, deadline, live, false, op = op).second
        }
        proofs.verified ?: throw Rejected("secure_surface", "unverified_capture")
    }
    val dispatchPermit = toolPermit.get()
    fun dispatch() {
        live()
        if (proofs.generation != s.key.generation) {
            surface(s, op, dispatchPermit)
        } else {
            requireSafe(agent.unlocked(), "screen_locked")
        }
        if (proof != null) {
            requireSafe(proof === proofs.verified &&
                SystemClock.elapsedRealtime() - proof.time in 0L..4_000L, "display_changed", "stale_surface")
        }
        if (op == "input" || op == "tap" || op == "swipe") {
            requireSafe(screen.permits(target, s.screen), "display_changed", "expected_mismatch")
        }
        live()
    }
    return block(s, ::dispatch)
}
