package io.manoe.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.res.Configuration
import android.graphics.*
import android.os.*
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo as Node
import android.view.accessibility.AccessibilityWindowInfo as Window
import android.view.inputmethod.EditorInfo
import io.manoe.agent.access.reviewTools
import io.manoe.agent.core.device.CaptureMode
import io.manoe.agent.core.device.CapturedFrame
import io.manoe.agent.core.device.DeviceInfoSnapshot
import io.manoe.agent.core.device.TouchStroke
import io.manoe.agent.core.device.policy.Frame
import io.manoe.agent.core.device.policy.MAX_GESTURE_MS
import io.manoe.agent.core.device.policy.MAX_SWIPE_HOLD_MS
import io.manoe.agent.core.device.policy.PendingGesture
import io.manoe.agent.core.device.policy.Rejected
import io.manoe.agent.core.device.policy.ReviewChoice
import io.manoe.agent.core.device.policy.ReviewTarget
import io.manoe.agent.core.device.policy.SecurityPolicy
import io.manoe.agent.core.device.policy.TargetScreen
import io.manoe.agent.core.device.policy.WIN_APPLICATION
import io.manoe.agent.core.device.policy.WIN_SYSTEM
import io.manoe.agent.core.device.policy.WindowGeometry
import io.manoe.agent.core.device.policy.WindowInfoData
import io.manoe.agent.core.device.policy.WindowKey
import io.manoe.agent.core.device.policy.WindowProofs
import io.manoe.agent.core.device.policy.WindowReviews
import io.manoe.agent.core.device.policy.acceptsNodePackage
import io.manoe.agent.core.device.policy.acceptsNodeWindow
import io.manoe.agent.core.device.policy.acceptsWindow
import io.manoe.agent.core.device.policy.activeWindowUnchanged
import io.manoe.agent.core.device.policy.evaluateOverlaps
import io.manoe.agent.core.device.policy.explicitSensitiveDialog
import io.manoe.agent.core.device.policy.gestureBudget
import io.manoe.agent.core.device.policy.invalidatesWindow
import io.manoe.agent.core.device.policy.isEscapeKey
import io.manoe.agent.core.device.policy.isSensitiveInputNode
import io.manoe.agent.core.device.policy.isSystemUiPackage
import io.manoe.agent.core.device.policy.packagePattern
import io.manoe.agent.core.device.policy.permits
import io.manoe.agent.core.device.policy.protectedPackage
import io.manoe.agent.core.device.policy.replacement
import io.manoe.agent.core.device.policy.requireSafe
import io.manoe.agent.core.device.policy.runWithSurfaceRetry
import io.manoe.agent.core.device.policy.safeDiagnosticPackage
import io.manoe.agent.core.device.policy.selectFocusedWindow
import io.manoe.agent.core.device.policy.sensitive
import io.manoe.agent.core.device.policy.shouldMaskNodeBounds
import io.manoe.agent.core.device.policy.visibleCaptureRows
import io.manoe.agent.core.device.vision.Box
import io.manoe.agent.core.device.vision.ParsedHierarchy
import io.manoe.agent.core.device.vision.PixelImage
import io.manoe.agent.core.device.vision.UiNode
import io.manoe.agent.core.diagnostics.GestureDebugEvent
import io.manoe.agent.core.diagnostics.HudPassThroughDebug
import io.manoe.agent.core.diagnostics.traceEvent
import io.manoe.agent.core.json.JObj
import io.manoe.agent.hud.OverlayHud
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

private fun Rect.frame() = Frame(left, top, right, bottom)
private fun Frame.rect() = Rect(left, top, right, bottom)
private fun Rect.box() = Box(left, top, right, bottom)
private class Surface(val root: Node, val screen: TargetScreen, val bounds: Rect, val ime: Rect?,
                      window: Rect, generation: Long, val contentTarget: ReviewTarget?) {
    val key = WindowKey(screen, root.windowId, generation, bounds.frame(), ime?.frame(), window.frame())
}
private class Inspection(val tree: ParsedHierarchy, val masks: List<Rect>)
private fun Node.rect() = Rect().also(::getBoundsInScreen)
private fun Node.hasPasswordInputType(): Boolean {
    val type = inputType and (EditorInfo.TYPE_MASK_CLASS or EditorInfo.TYPE_MASK_VARIATION)
    return type == 0x81 || type == 0x91 || type == 0xe1 || type == 0x12
}
private fun Node.supportsTextInput(): Boolean =
    isEditable || actionList.any { it.id == Node.ACTION_SET_TEXT }
private fun Node.isSensitiveInput(policy: SecurityPolicy, supportsInput: Boolean): Boolean = isSensitiveInputNode(
    isPassword = isPassword,
    passwordInputType = hasPasswordInputType(),
    accessibilityDataSensitive = Build.VERSION.SDK_INT >= 34 && isAccessibilityDataSensitive,
    supportsTextInput = supportsInput,
    hasChildren = childCount > 0,
    resourceId = viewIdResourceName.orEmpty(),
    className = className?.toString().orEmpty(),
    hintText = hintText?.toString().orEmpty(),
    policy = policy
)

class Bridge : AccessibilityService() {
    private val agent get() = application as Agent
    private val profile get() = agent.device.profile
    @Volatile private var foreground: Pair<String, String>? = null
    private val proofs = WindowProofs()
    @Volatile internal var hud: OverlayHud? = null
        private set
    @Volatile internal var onGestureDebug: ((GestureDebugEvent) -> Unit)? = null
    private var lastCapture = 0L
    private val toolPermit = ThreadLocal<ReviewTarget>()
    private val windowTrace = ThreadLocal<(JObj) -> Unit>()
    private data class CatalogEntry(val pkg: String, val label: String, val intent: Intent)
    @Volatile private var cachedCatalog: Triple<SecurityPolicy, Long, List<CatalogEntry>>? = null

    internal fun invalidateWindow() = proofs.invalidate()

    internal fun newSession() {
        invalidateWindow()
        foreground = null
        cachedCatalog = null
    }

    override fun onServiceConnected() {
        hud?.detach()
        hud = OverlayHud(
            service = this,
            onStopRequested = { agent.stopFromOverlay() },
            onPauseRequested = { agent.pauseHarness() },
            onOpenResultRequested = { taskId -> agent.openTaskResult(taskId) }
        ).apply {
            setEnabled(agent.overlayEnabled)
        }
        agent.bridge = this
        agent.changed?.invoke()
        agent.onSystemTrigger("accessibility")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString()
        val focusOrWindowChanged = when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_VIEW_FOCUSED, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED -> true
            else -> false
        }
        if (!invalidatesWindow(focusOrWindowChanged, pkg, event.windowId, proofs.active)) return
        // A simultaneous foreign overlay must still invalidate an active HUD transition.
        if (isSelfHudMutationEvent(event, pkg)) return
        invalidateWindow()
        if (!agent.running && !agent.harnessRunning) {
            foreground = null
        } else if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val eventPkg = pkg ?: return
            val activity = event.className?.toString() ?: ""
            foreground = eventPkg to activity.take(512)
        }
    }

    private fun isSelfHudMutationEvent(event: AccessibilityEvent, pkg: String?): Boolean {
        val ownPkg = pkg == packageName && !agent.dashboardFocused
        val hudWindowEvent = event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
            pkg == null && hud?.isSuppressingWindowEvents() == true
        if (!ownPkg && !hudWindowEvent) return false
        val list = windows
        if (event.windowId >= 0 && list.any { it.id == event.windowId && isSelfOverlayWindow(it) }) {
            return true
        }
        if (!hudWindowEvent) return false
        val cur = proofs.active ?: return true
        val root = rootInActiveWindow ?: return false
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
        return activeWindowUnchanged(
            cur, root.windowId, root.packageName?.toString(), root.rect().frame(), snapshots, agent.policy
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        invalidateWindow()
        hud?.onConfigurationChanged()
    }

    override fun onInterrupt() = agent.onBridgeLost("无障碍服务中断，会话已暂停。")

    private fun detach() {
        hud?.detach()
        hud = null
        if (agent.bridge === this) {
            agent.bridge = null
            agent.onBridgeLost("无障碍服务已断开，会话已暂停。")
            agent.changed?.invoke()
        }
    }

    private fun isSelfOverlayWindow(w: Window): Boolean {
        if (w.type != Window.TYPE_ACCESSIBILITY_OVERLAY) return false
        val title = w.title?.toString()
        if (title != null && title in OverlayHud.TITLES) return true
        val rootPkg = runCatching { w.root?.packageName?.toString() }.getOrNull()
        return rootPkg == packageName
    }

    override fun onUnbind(intent: Intent?): Boolean {
        detach()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        detach()
        super.onDestroy()
    }

    private fun geometry(pkg: String) = agent.device.geometry(this, pkg)

    // Probe outside ToolRuntime's execution lock and deadlines.
    internal fun withWindowReview(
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

    private fun reviewAndCall(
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

    internal fun reviewStillCurrent(target: ReviewTarget): Boolean {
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

    private fun surface(previous: Surface? = null, op: String, permit: ReviewTarget? = toolPermit.get(),
                        probe: ((ReviewTarget) -> Unit)? = null): Surface = try {
        val result = readSurface(op, permit, probe)
        proofs.select(result.key)
        if (previous != null) requireSafe(previous.key == result.key, "display_changed", "surface_changed")
        result
    } catch (e: Rejected) {
        proofs.clearProof()
        throw e
    }

    private fun readSurface(op: String, permit: ReviewTarget?, probe: ((ReviewTarget) -> Unit)?,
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

    private fun sanitizeAttr(value: CharSequence?): String {
        if (value.isNullOrEmpty()) return ""
        val capped = if (value.length > 4096) value.substring(0, 4096) else value.toString()
        var needsFilter = false
        for (i in capped.indices) {
            val c = capped[i]
            if (c < ' ' && c != '\t' && c != '\n' && c != '\r') {
                needsFilter = true
                break
            }
        }
        return if (needsFilter) capped.filter { it >= ' ' || it in "\t\n\r" } else capped
    }

    private fun inspect(s: Surface): Inspection {
        val policy = agent.policy
        val masks = ArrayList<Rect>()
        var count = 0
        var truncated = false
        val maxNodes = 5000
        val maxDepth = 80
        val inSystemUi = isSystemUiPackage(s.screen.pkg)

        fun walk(n: Node, index: Int, depth: Int, inPassword: Boolean): UiNode? {
            if (count >= maxNodes || depth > maxDepth) {
                truncated = true
                return null
            }
            count++
            if (!acceptsNodeWindow(n.windowId, s.root.windowId)) return null
            val nodePkg = n.packageName?.toString()
            if (!acceptsNodePackage(nodePkg, s.screen.pkg, policy)) {
                if (nodePkg != null && protectedPackage(nodePkg, policy)) {
                    throw Rejected("protected_package", "package=${safeDiagnosticPackage(nodePkg)}")
                }
                return null
            }
            val supportsInput = n.supportsTextInput()
            val explicitPassword = n.isPassword || n.hasPasswordInputType()
            val nodeSensitive = n.isSensitiveInput(policy, supportsInput)
            val isPwd = inPassword || nodeSensitive
            val rawText = sanitizeAttr(n.text)
            val rawDesc = sanitizeAttr(n.contentDescription)
            val rawHint = sanitizeAttr(n.hintText)
            val redactSensitive = when (policy) {
                SecurityPolicy.BALANCED -> {
                    if (isPwd) {
                        true
                    } else if (inSystemUi && (sensitive(rawText) || sensitive(rawDesc) || sensitive(rawHint))) {
                        true
                    } else if (explicitSensitiveDialog(rawText) || explicitSensitiveDialog(rawDesc) ||
                        explicitSensitiveDialog(rawHint)) {
                        requireSafe(s.contentTarget != null && s.contentTarget == toolPermit.get(),
                            "sensitive_title", "node_content")
                        val mask = n.rect()
                        requireSafe(!mask.isEmpty && mask.intersect(s.bounds), "sensitive_title", "node_content")
                        masks.add(mask)
                        return null
                    } else false
                }
                SecurityPolicy.FULL_ACCESS -> isPwd
            }
            val r = n.rect()
            if (isPwd && shouldMaskNodeBounds(r.frame(), s.screen.width, s.screen.height, explicitPassword)) {
                masks.add(r)
            }
            val childInPassword = inPassword || (nodeSensitive && (explicitPassword || supportsInput))
            val childCount = n.childCount
            val children = if (childCount > 0) ArrayList<UiNode>(minOf(childCount, 32)) else null
            for (i in 0 until childCount) {
                if (count >= maxNodes) {
                    truncated = true
                    break
                }
                val child = n.getChild(i) ?: continue
                val builtChild = walk(child, i, depth + 1, childInPassword)
                if (children != null && builtChild != null) children.add(builtChild)
            }
            val text = if (isPwd || redactSensitive) "" else rawText
            val desc = if (isPwd || redactSensitive) "" else rawDesc
            val hint = if (isPwd || redactSensitive) "" else rawHint
            val attrs = LinkedHashMap<String, String>(16)
            attrs["index"] = index.toString()
            if (text.isNotEmpty()) attrs["text"] = text
            if (hint.isNotEmpty()) attrs["hint"] = hint
            n.viewIdResourceName?.takeIf { it.isNotEmpty() }?.let { attrs["resource-id"] = sanitizeAttr(it) }
            n.className?.takeIf { it.isNotEmpty() }?.let { attrs["class"] = sanitizeAttr(it) }
            attrs["package"] = s.screen.pkg
            if (desc.isNotEmpty()) attrs["content-desc"] = desc
            if (n.isCheckable) attrs["checkable"] = "true"
            if (n.isChecked) attrs["checked"] = "true"
            if (n.isClickable) attrs["clickable"] = "true"
            if (!isPwd && supportsInput) attrs["editable"] = "true"
            if (!n.isEnabled) attrs["enabled"] = "false"
            if (n.isFocusable) attrs["focusable"] = "true"
            if (n.isFocused) attrs["focused"] = "true"
            if (n.isScrollable) attrs["scrollable"] = "true"
            if (n.isLongClickable) attrs["long-clickable"] = "true"
            if (isPwd) attrs["password"] = "true"
            if (n.isSelected) attrs["selected"] = "true"
            if (!n.isVisibleToUser) attrs["visible-to-user"] = "false"
            return UiNode("node", attrs, children ?: emptyList(), r.box())
        }

        val rootNode = try {
            walk(s.root, 0, 0, false)
        } catch (e: Rejected) {
            throw e
        } catch (_: RuntimeException) {
            throw Rejected("not_ready", "node_recycled")
        }
        val wrapper = UiNode(
            "hierarchy", mapOf("rotation" to s.screen.rotation.toString()),
            listOfNotNull(rootNode), s.bounds.box()
        )
        val hierarchy = ParsedHierarchy(wrapper, truncated)
        return Inspection(hierarchy, masks)
    }

    private fun capture(s: Surface, deadline: Long, live: () -> Unit, pixels: Boolean, op: String): Pair<Bitmap?, Surface> {
        proofs.clearProof()
        val policy = agent.policy
        for (attempt in 0..2) {
            val hardware = try {
                captureOnce(s, deadline, live, attempt > 0, op)
            } catch (e: Rejected) {
                if (e.code == "not_ready" && e.detail == "screenshot_interval" && attempt < 2) continue
                throw e
            }
            val bmp = try {
                hardware.copy(Bitmap.Config.ARGB_8888, pixels)
                    ?: throw Rejected("secure_surface", "bitmap_copy_failed")
            } finally { hardware.recycle() }
            var keep = false
            try {
                if (policy != SecurityPolicy.FULL_ACCESS) {
                    val width = bmp.width
                    val visible = visibleCaptureRows(profile.captureMode, pixels, s.key, width, bmp.height) { row, y ->
                        bmp.getPixels(row, 0, width, 0, y, width, 1)
                    }
                    requireSafe(visible, "secure_surface", "blank_or_secure_capture")
                }
                live()
                val verifiedSurface = surface(s, op)
                proofs.record(s.key, lastCapture)
                keep = pixels
                return (if (pixels) bmp else null) to verifiedSurface
            } finally { if (!keep) bmp.recycle() }
        }
        throw Rejected("not_ready", "screenshot_interval")
    }

    private fun captureOnce(s: Surface, deadline: Long, live: () -> Unit, retry: Boolean, op: String): Bitmap {
        val delay = profile.captureMode.waitMs(lastCapture, SystemClock.elapsedRealtime(), deadline, retry)
            ?: throw Rejected("timeout")
        if (delay > 0) {
            Thread.sleep(delay)
            live()
            surface(s, op)
        } else {
            live()
        }
        val result = CompletableFuture<Bitmap>()
        val callback = object : TakeScreenshotCallback {
            override fun onFailure(errorCode: Int) {
                result.completeExceptionally(
                    if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT)
                        Rejected("not_ready", "screenshot_interval")
                    else Rejected("secure_surface", "capture_failed_$errorCode")
                )
            }
            override fun onSuccess(shot: ScreenshotResult) {
                val buffer = shot.hardwareBuffer
                try {
                    if (result.isDone) return
                    if (buffer.width.toLong() * buffer.height > 16_777_216) {
                        onFailure(-1)
                        return
                    }
                    val image = Bitmap.wrapHardwareBuffer(buffer, shot.colorSpace) ?: return onFailure(-1)
                    if (!result.complete(image)) image.recycle()
                } finally {
                    buffer.close()
                }
            }
        }
        val take = {
            live()
            lastCapture = SystemClock.elapsedRealtime()
            if (profile.captureMode == CaptureMode.WINDOW) {
                takeScreenshotOfWindow(s.root.windowId, mainExecutor, callback)
            } else {
                takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, callback)
            }
            result.get(minOf(4000L, maxOf(1L, deadline - SystemClock.elapsedRealtime())), TimeUnit.MILLISECONDS)
        }
        try {
            val activeHud = hud
            return if (activeHud != null) activeHud.withHiddenForCapture(take) else take()
        } catch (e: java.util.concurrent.ExecutionException) {
            throw (e.cause as? Rejected ?: Rejected("secure_surface", "capture_exception"))
        } catch (_: java.util.concurrent.TimeoutException) {
            throw Rejected("timeout")
        } finally {
            result.cancel(false)
        }
    }

    private fun surfaceInfo(s: Surface, screenOn: Boolean = true): DeviceInfoSnapshot =
        profile.snapshot(s.screen, agent.policy, screenOn, s.screen.pkg,
            activity = foreground?.takeIf { it.first == s.screen.pkg }?.second.orEmpty(),
            keyboard = s.ime != null,
            imeBounds = s.ime?.box())

    internal fun captureFrame(deadline: Long, withTree: Boolean, live: () -> Unit): CapturedFrame {
        live()
        val s = surface(op = "screenshot")
        val wantTree = withTree && s.screen.pkg != packageName
        val (bmp, current) = capture(s, deadline, live, true, op = "screenshot")
        val bitmap = bmp ?: throw Rejected("not_ready", "empty_capture")
        try {
            live()
            requireSafe(current.screen.fits(bitmap.width, bitmap.height), "display_changed", "image_size_mismatch")
            val inspected = if (wantTree) inspect(current) else null
            val area = current.bounds
            val canvas = Canvas(bitmap)
            val black = Paint().apply { color = Color.BLACK }
            canvas.save()
            canvas.clipOutRect(area)
            canvas.drawColor(Color.BLACK)
            canvas.restore()
            current.ime?.let { canvas.drawRect(it, black) }
            val maskBoxes = LinkedHashSet<Box>()
            if (inspected != null) {
                for (mask in inspected.masks) {
                    canvas.drawRect(mask, black)
                    maskBoxes.add(mask.box())
                }
            }
            bitmap.setHasAlpha(false)
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            return CapturedFrame(
                image = PixelImage(bitmap.width, bitmap.height, pixels),
                info = surfaceInfo(current),
                tree = inspected?.tree,
                masked = wantTree,
                masks = maskBoxes
            )
        } finally { bitmap.recycle() }
    }

    private fun findFocusedEditor(root: Node): Node? {
        val direct = root.findFocus(Node.FOCUS_INPUT) ?: findFocus(Node.FOCUS_INPUT)
        if (direct != null && direct.windowId == root.windowId && direct.supportsTextInput()) {
            return direct
        }
        val candidates = mutableListOf<Node>()
        var seen = 0
        fun walk(n: Node, depth: Int) {
            if (++seen > 1500 || depth > 50 || candidates.size > 2) return
            if (n.isFocused && n.isVisibleToUser && n.isEnabled && n.supportsTextInput()) {
                candidates.add(n)
                return
            }
            for (i in 0 until n.childCount) {
                val child = n.getChild(i) ?: continue
                walk(child, depth + 1)
            }
        }
        try {
            walk(root, 0)
        } catch (_: RuntimeException) {
            return null
        }
        return candidates.singleOrNull()
    }

    private fun catalogEntries(): List<CatalogEntry> {
        val policy = agent.policy
        val now = SystemClock.elapsedRealtime()
        cachedCatalog?.let { (cachedPolicy, ts, list) ->
            if (cachedPolicy == policy && now - ts in 0L..30_000L) return list
        }
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val launchable = linkedMapOf<String, CatalogEntry>()
        for (item in packageManager.queryIntentActivities(intent, 0)) {
            val activity = item.activityInfo
            val pkg = activity.packageName
            if (!activity.exported || !activity.enabled || protectedPackage(pkg, policy) || !packagePattern.matches(pkg)) continue
            if (pkg in launchable) continue
            val label = runCatching { item.loadLabel(packageManager).toString() }.getOrDefault(pkg).take(256)
            val launchIntent = Intent.makeMainActivity(android.content.ComponentName(pkg, activity.name))
            launchable[pkg] = CatalogEntry(pkg, label, launchIntent)
            if (launchable.size >= 2048) break
        }
        val list = launchable.values.toList()
        cachedCatalog = Triple(policy, now, list)
        return list
    }

    private fun catalogIntent(pkg: String): Intent? =
        catalogEntries().firstOrNull { it.pkg == pkg }?.intent

    internal fun diagnostics(deadline: Long, live: () -> Unit, targetOnly: Boolean): DeviceInfoSnapshot {
        live()
        val op = if (targetOnly) "target" else "info"
        val policy = agent.policy
        val display = geometry(packageName)
        val unlocked = agent.unlocked()
        fun protected(reason: String, detail: String?, canOpen: Boolean) =
            profile.snapshot(display, policy, unlocked).copy(
                protectedReason = reason, protectedDetail = detail, canOpen = canOpen
            )
        for (attempt in 0..1) {
            try {
                var s = surface(op = "info")
                if (s.screen.pkg == packageName) {
                    return protected("protected_package", "package=io.manoe.agent", true)
                }
                if (policy != SecurityPolicy.FULL_ACCESS &&
                    proofs.verified?.reusable(op, s.key, SystemClock.elapsedRealtime()) != true) {
                    s = capture(s, deadline, live, false, op = "info").second
                }
                requireSafe(display.copy(pkg = s.screen.pkg) == s.screen, "display_changed", "geometry_changed")
                return surfaceInfo(s, unlocked)
            } catch (e: Rejected) {
                proofs.clearProof()
                if (attempt == 0 && e.code == "not_ready" &&
                    SystemClock.elapsedRealtime() + 250 < deadline) {
                    Thread.sleep(120)
                    live()
                    continue
                }
                return protected(e.code, e.detail,
                    policy == SecurityPolicy.FULL_ACCESS && unlocked && e.code != "screen_locked")
            }
        }
        error("unreachable")
    }

    internal fun listApps(live: () -> Unit): List<Pair<String, String>> {
        live()
        return catalogEntries().map { it.pkg to it.label }
    }

    // Only confirm an already requested app. No screenshot or protected window data.
    internal fun matchesForegroundApp(pkg: String): Boolean {
        if (!agent.unlocked() || protectedPackage(pkg, agent.policy)) return false
        val root = rootInActiveWindow ?: return false
        return root.packageName?.toString() == pkg && windows.any {
            it.id == root.windowId && it.isFocused && it.isActive && it.type == WIN_APPLICATION &&
                it.displayId == Display.DEFAULT_DISPLAY && !it.isInPictureInPictureMode
        }
    }

    internal fun launchApp(pkg: String, live: () -> Unit) {
        live()
        requireSafe(packagePattern.matches(pkg) && !protectedPackage(pkg, agent.policy), "protected_package")
        val intent = catalogIntent(pkg) ?: throw Rejected("unsupported")
        surface(op = "open")
        live()
        invalidateWindow()
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
    }

    internal fun performKey(keyName: String, deadline: Long, live: () -> Unit) {
        live()
        val action = when (keyName) {
            "home" -> GLOBAL_ACTION_HOME
            "back" -> GLOBAL_ACTION_BACK
            "recent" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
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

    private fun <T> withSurface(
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

    private fun <T> executeWithSurface(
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

    internal fun readTree(deadline: Long, live: () -> Unit): Pair<ParsedHierarchy, DeviceInfoSnapshot> =
        withSurface("tree", deadline, live) { current, dispatch ->
            val tree = inspect(current).tree
            dispatch()
            tree to surfaceInfo(current)
        }

    internal fun performTouch(paths: List<TouchStroke>, target: TargetScreen, deadline: Long,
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
                        val completion = object : GestureResultCallback() {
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
                            object : GestureResultCallback() {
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

    internal fun enterText(text: String, target: TargetScreen, deadline: Long, live: () -> Unit) {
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
}
