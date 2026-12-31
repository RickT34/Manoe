package io.manoe.agent

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.res.Configuration
import android.graphics.*
import android.os.*
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo as Window
import io.manoe.agent.access.frame
import io.manoe.agent.access.rect
import io.manoe.agent.core.device.policy.ReviewTarget
import io.manoe.agent.core.device.policy.SecurityPolicy
import io.manoe.agent.core.device.policy.WindowInfoData
import io.manoe.agent.core.device.policy.WindowProofs
import io.manoe.agent.core.device.policy.activeWindowUnchanged
import io.manoe.agent.core.device.policy.invalidatesWindow
import io.manoe.agent.core.diagnostics.GestureDebugEvent
import io.manoe.agent.core.json.JObj
import io.manoe.agent.hud.OverlayHud

class Bridge : AccessibilityService() {
    internal val agent get() = application as Agent
    internal val profile get() = agent.device.profile
    @Volatile internal var foreground: Pair<String, String>? = null
    internal val proofs = WindowProofs()
    @Volatile internal var hud: OverlayHud? = null
        private set
    @Volatile internal var onGestureDebug: ((GestureDebugEvent) -> Unit)? = null
    internal var lastCapture = 0L
    internal val toolPermit = ThreadLocal<ReviewTarget>()
    internal val windowTrace = ThreadLocal<(JObj) -> Unit>()
    internal data class CatalogEntry(val pkg: String, val label: String, val intent: Intent)
    @Volatile internal var cachedCatalog: Triple<SecurityPolicy, Long, List<CatalogEntry>>? = null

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

    internal fun isSelfOverlayWindow(w: Window): Boolean {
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

    internal fun geometry(pkg: String) = agent.device.geometry(this, pkg)
}
