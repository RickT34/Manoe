package io.manoe.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.res.Configuration
import android.graphics.*
import android.hardware.display.DisplayManager
import android.os.*
import android.util.Base64
import android.util.Xml
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo as Node
import android.view.accessibility.AccessibilityWindowInfo as Window
import android.view.inputmethod.EditorInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.StringWriter
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

private fun JSONObject.num(key: String) = opt(key) as? Int ?: throw IllegalArgumentException()
private fun JSONObject.string(key: String) = opt(key) as? String ?: throw IllegalArgumentException()
private fun JSONObject.screen(): TargetScreen {
    val obj = optJSONObject("expected") ?: throw IllegalArgumentException()
    return expected(obj.keys().asSequence().associateWith { obj.get(it) })
}

internal fun json(vararg fields: Pair<String, Any>) = JSONObject().also { value ->
    for ((name, item) in fields) value.put(name, item)
}

internal fun JSONObject.exact(vararg fields: String) {
    require(length() == fields.size && fields.all(::has))
}

private fun Rect.frame() = Frame(left, top, right, bottom)
private fun Frame.rect() = Rect(left, top, right, bottom)
private class Surface(val root: Node, val screen: TargetScreen, val bounds: Rect, val ime: Rect?,
                      window: Rect, generation: Long) {
    val key = WindowKey(screen, root.windowId, generation, bounds.frame(), ime?.frame(), window.frame())
}
private class Inspection(val xml: String, val masks: List<Rect>)
private fun Node.rect() = Rect().also(::getBoundsInScreen)
private fun Node.hasPasswordInputType(): Boolean {
    val type = inputType and (EditorInfo.TYPE_MASK_CLASS or EditorInfo.TYPE_MASK_VARIATION)
    return type == 0x81 || type == 0x91 || type == 0xe1 || type == 0x12
}
private fun Node.supportsTextInput(): Boolean =
    isEditable || actionList.any { it.id == Node.ACTION_SET_TEXT }
private fun Node.isSensitiveInput(policy: SecurityPolicy): Boolean = isSensitiveInputNode(
    isPassword = isPassword,
    passwordInputType = hasPasswordInputType(),
    accessibilityDataSensitive = Build.VERSION.SDK_INT >= 34 && isAccessibilityDataSensitive,
    supportsTextInput = supportsTextInput(),
    hasChildren = childCount > 0,
    resourceId = viewIdResourceName.orEmpty(),
    className = className?.toString().orEmpty(),
    hintText = hintText?.toString().orEmpty(),
    policy = policy
)

class Bridge : AccessibilityService() {
    private val agent get() = application as Agent
    @Volatile private var foreground: Pair<String, String>? = null
    private val proofs = WindowProofs()
    @Volatile internal var hud: OverlayHud? = null
        private set
    private var lastCapture = 0L
    private val toolPermit = ThreadLocal<ReviewTarget>()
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
        if (!invalidatesWindow(event.eventType, pkg, event.windowId, proofs.active)) return
        // A simultaneous foreign overlay must still invalidate an active HUD transition.
        if ((pkg == packageName && !agent.dashboardFocused ||
                pkg == null && hud?.isSuppressingWindowEvents() == true) &&
            windows.any { it.id == event.windowId && isSelfOverlayWindow(it) }) return
        invalidateWindow()
        if (!agent.running && !agent.harnessRunning) {
            foreground = null
        } else if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val eventPkg = pkg ?: return
            val activity = event.className?.toString() ?: ""
            foreground = eventPkg to activity.take(512)
        }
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
        val rootPkg = runCatching { w.root?.packageName?.toString() }.getOrNull()
        if (rootPkg != null) return rootPkg == packageName
        return hud?.isVisible() == true && w.title?.toString() in OverlayHud.TITLES
    }

    override fun onUnbind(intent: Intent?): Boolean {
        detach()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        detach()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun geometry(pkg: String): TargetScreen {
        val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val size = Point().also(display::getRealSize)
        return TargetScreen(pkg, size.x, size.y, display.rotation)
    }

    internal fun metadata(): JSONObject {
        val display = geometry(packageName)
        return json("model" to Build.MODEL.take(80), "sdk" to Build.VERSION.SDK_INT,
            "width" to display.width, "height" to display.height)
    }

    // Probe outside McpEngine's execution lock and deadlines. Never replay a partially
    // dispatched gesture or batch after waiting for consent.
    internal fun withWindowReview(
        name: String, args: JObj, reviews: WindowReviews,
        ask: (ReviewTarget) -> ReviewChoice, call: () -> JObj
    ): JObj {
        if (agent.policy != SecurityPolicy.BALANCED ||
            name !in reviewTools || name == "key" && isEscapeKey(args.strOrNull("key").orEmpty()) ||
            name == "app" && args.strOrNull("action") !in listOf("current", "open")) return call()
        var request: ReviewTarget? = null
        try {
            surface(op = "info") { request = it }
        } catch (e: Rejected) {
            if (e.code != "window_overlap") return call()
        }
        val target = request ?: return call()
        if (!target.eligible(agent.policy)) return call()
        var prompted = false
        requireSafe(reviews.allow(target, agent.policy) {
            prompted = true
            ask(target)
        }, "window_access_denied")
        if (prompted) {
            // WindowManager removal precedes the accessibility window update.
            val end = SystemClock.elapsedRealtime() + 600
            while (SystemClock.elapsedRealtime() < end && windows.any {
                    it.type == Window.TYPE_ACCESSIBILITY_OVERLAY && !isSelfOverlayWindow(it) &&
                        Rect().also(it::getBoundsInScreen).frame().area >= target.bounds.area
                }) Thread.sleep(16)
        }
        requireSafe(agent.bridge === this && agent.unlocked(), "window_mismatch")
        toolPermit.set(target)
        try {
            return call()
        } finally {
            toolPermit.remove()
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

    private fun readSurface(op: String, permit: ReviewTarget?, probe: ((ReviewTarget) -> Unit)?): Surface {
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
        val root = rootInActiveWindow ?: throw Rejected("not_ready", "no_active_root")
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
        val bounds = Rect(frame)
        requireSafe(bounds.intersect(root.rect()), "window_mismatch", "empty_root_bounds")
        if (policy != SecurityPolicy.FULL_ACCESS) {
            requireSafe(!sensitive(window.title?.toString().orEmpty()), "sensitive_title", "window_title")
            requireSafe(!sensitive(foreground?.takeIf { it.first == pkg }?.second.orEmpty()), "sensitive_title", "activity")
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
                !node.isSensitiveInput(policy)) {
                val target = ReviewTarget(screen, selected.id, overlap.bounds, blocker.id, blocker.type,
                    blocker.frame, owner, other.title?.toString().orEmpty(), node.className?.toString().orEmpty())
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
        if (permit != null && blocker == null) throw Rejected("display_changed", "review_target_changed")
        overlap.rejectedDetail?.let { throw Rejected("window_overlap", it) }
        val clipped = overlap.bounds.rect()
        requireSafe(clipped.intersect(0, 0, screen.width, screen.height), "window_mismatch", "offscreen")
        return Surface(root, screen, clipped, overlap.ime?.rect(), frame, epoch)
    }

    private fun inspect(s: Surface, xml: Boolean): Inspection {
        val policy = agent.policy
        val out = if (xml) StringWriter() else null
        val masks = mutableListOf<Rect>()
        val writer = if (xml) Xml.newSerializer().apply {
            setOutput(checkNotNull(out))
            startTag(null, "hierarchy").attribute(null, "rotation", s.screen.rotation.toString())
        } else null
        var count = 0
        val maxNodes = 5000
        val maxDepth = 80
        val inSystemUi = isSystemUiPackage(s.screen.pkg)
        fun walk(n: Node, index: Int, depth: Int, inPassword: Boolean) {
            requireSafe(++count <= maxNodes, "not_ready", "node_limit")
            requireSafe(depth <= maxDepth, "not_ready", "depth_limit")
            if (!acceptsNodeWindow(n.windowId, s.root.windowId)) return
            val nodePkg = n.packageName?.toString()
            if (!acceptsNodePackage(nodePkg, s.screen.pkg, policy)) {
                if (nodePkg != null && protectedPackage(nodePkg, policy)) {
                    throw Rejected("protected_package", "package=${safeDiagnosticPackage(nodePkg)}")
                }
                return
            }
            val explicitPassword = n.isPassword || n.hasPasswordInputType()
            val nodeSensitive = n.isSensitiveInput(policy)
            val isPwd = inPassword || nodeSensitive
            val rawText = n.text?.toString().orEmpty()
            val rawDesc = n.contentDescription?.toString().orEmpty()
            val rawHint = n.hintText?.toString().orEmpty()
            requireSafe(rawText.length <= 65536 && rawDesc.length <= 65536 && rawHint.length <= 65536,
                "unsupported", "text_too_large")
            val redactSensitive = when (policy) {
                SecurityPolicy.BALANCED -> {
                    if (isPwd) {
                        true
                    } else if (inSystemUi && (sensitive(rawText) || sensitive(rawDesc) || sensitive(rawHint))) {
                        true
                    } else {
                        requireSafe(!explicitSensitiveDialog(rawText) && !explicitSensitiveDialog(rawDesc) &&
                            !explicitSensitiveDialog(rawHint), "sensitive_title", "node_content")
                        false
                    }
                }
                SecurityPolicy.FULL_ACCESS -> isPwd
            }
            val r = if (writer != null || isPwd) n.rect() else null
            if (isPwd && r != null && shouldMaskNodeBounds(r.frame(), s.screen.width, s.screen.height, explicitPassword)) {
                masks.add(r)
            }
            val text = if (isPwd || redactSensitive) "" else rawText
            val desc = if (isPwd || redactSensitive) "" else rawDesc
            val hint = if (isPwd || redactSensitive) "" else rawHint
            if (writer != null) {
                checkNotNull(r)
                writer.startTag(null, "node")
                fun attr(name: String, value: Any?) {
                    writer.attribute(null, name, value?.toString().orEmpty().take(4096)
                        .filter { it >= ' ' || it in "\t\n\r" })
                }
                attr("index", index)
                attr("text", text)
                if (hint.isNotEmpty()) attr("hint", hint)
                attr("resource-id", n.viewIdResourceName)
                attr("class", n.className)
                attr("package", s.screen.pkg)
                attr("content-desc", desc)
                attr("checkable", n.isCheckable)
                attr("checked", n.isChecked)
                attr("clickable", n.isClickable)
                if (!isPwd && n.supportsTextInput()) attr("editable", true)
                attr("enabled", n.isEnabled)
                attr("focusable", n.isFocusable)
                attr("focused", n.isFocused)
                attr("scrollable", n.isScrollable)
                attr("long-clickable", n.isLongClickable)
                attr("password", isPwd)
                attr("selected", n.isSelected)
                attr("visible-to-user", n.isVisibleToUser)
                attr("bounds", "[${r.left},${r.top}][${r.right},${r.bottom}]")
                if (checkNotNull(out).buffer.length > 1_900_000) throw Rejected("unsupported")
            }
            val childInPassword = inPassword || (nodeSensitive && (explicitPassword || n.supportsTextInput()))
            for (i in 0 until n.childCount) {
                val child = n.getChild(i) ?: continue
                walk(child, i, depth + 1, childInPassword)
            }
            writer?.endTag(null, "node")
        }
        try {
            walk(s.root, 0, 0, false)
        } catch (e: Rejected) {
            throw e
        } catch (_: RuntimeException) {
            throw Rejected("not_ready", "node_recycled")
        }
        writer?.endTag(null, "hierarchy")?.flush()
        return Inspection(out?.toString().orEmpty(), masks)
    }

    private fun capture(s: Surface, deadline: Long, live: () -> Unit, pixels: Boolean, op: String): Bitmap? {
        proofs.clearProof()
        val policy = agent.policy
        for (attempt in 0..2) {
            val hardware = try {
                captureOnce(s, deadline, live, attempt > 0, op)
            } catch (e: Rejected) {
                if (e.code == "not_ready" && attempt < 2) continue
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
                    val visible = visibleCaptureRows(Build.VERSION.SDK_INT, pixels, s.key, width, bmp.height) { row, y ->
                        bmp.getPixels(row, 0, width, 0, y, width, 1)
                    }
                    requireSafe(visible, "secure_surface", "blank_or_secure_capture")
                }
                live()
                surface(s, op)
                proofs.record(s.key, lastCapture)
                keep = pixels
                return if (pixels) bmp else null
            } finally { if (!keep) bmp.recycle() }
        }
        throw Rejected("not_ready", "screenshot_interval")
    }

    private fun captureOnce(s: Surface, deadline: Long, live: () -> Unit, retry: Boolean, op: String): Bitmap {
        val delay = captureWait(Build.VERSION.SDK_INT, lastCapture, SystemClock.elapsedRealtime(), deadline, retry)
            ?: throw Rejected("timeout")
        if (delay > 0) Thread.sleep(delay)
        live()
        surface(s, op)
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
        lastCapture = SystemClock.elapsedRealtime()
        val take = {
            if (Build.VERSION.SDK_INT >= 34) {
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

    private fun surfaceInfo(s: Surface): JSONObject {
        val activity = foreground?.takeIf { it.first == s.screen.pkg }?.second.orEmpty()
        val obj = json(
            "model" to Build.MODEL.take(80), "sdk" to Build.VERSION.SDK_INT,
            "width" to s.screen.width, "height" to s.screen.height, "rotation" to s.screen.rotation,
            "screenOn" to true, "package" to s.screen.pkg, "activity" to activity,
            "policy" to agent.policy.wire,
            "keyboard" to (s.ime != null)
        )
        s.ime?.let { ime ->
            obj.put("imeBounds", JSONArray().apply {
                put(ime.left); put(ime.top); put(ime.right); put(ime.bottom)
            })
        }
        return obj
    }

    internal fun capturePixelImage(deadline: Long, withTree: Boolean, live: () -> Unit): Triple<PixelImage, JSONObject, String?> {
        live()
        val policy = agent.policy
        val s = surface(op = "screenshot")
        val xml = withTree && s.screen.pkg != packageName
        val pre = if (policy != SecurityPolicy.FULL_ACCESS) inspect(s, false) else null
        val bmp = capture(s, deadline, live, true, op = "screenshot") ?: throw Rejected("not_ready", "empty_capture")
        try {
            live()
            val current = surface(s, op = "screenshot")
            requireSafe(current.screen.fits(bmp.width, bmp.height), "display_changed", "image_size_mismatch")
            // captureOnce can wait for the screenshot interval. Read labels from
            // the post-capture root, masking sensitive regions from both sides.
            val inspected = inspect(current, xml)
            val area = s.bounds
            val canvas = Canvas(bmp)
            val black = Paint().apply { color = Color.BLACK }
            canvas.save()
            canvas.clipOutRect(area)
            canvas.drawColor(Color.BLACK)
            canvas.restore()
            s.ime?.let { canvas.drawRect(it, black) }
            for (mask in pre?.masks.orEmpty()) canvas.drawRect(mask, black)
            for (mask in inspected.masks) canvas.drawRect(mask, black)
            bmp.setHasAlpha(false)
            val pixels = IntArray(bmp.width * bmp.height)
            bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            val finalSurface = surface(s, op = "screenshot")
            return Triple(PixelImage(bmp.width, bmp.height, pixels), surfaceInfo(finalSurface), inspected.xml.takeIf { xml })
        } finally { bmp.recycle() }
    }

    private fun screenshot(s: Surface, deadline: Long, live: () -> Unit, preInspected: Inspection? = null): JSONObject {
        val bmp = capture(s, deadline, live, true, op = "screenshot") ?: throw Rejected("not_ready", "empty_capture")
        try {
            live()
            val current = surface(s, op = "screenshot")
            requireSafe(current.screen.fits(bmp.width, bmp.height), "display_changed", "image_size_mismatch")
            val inspected = preInspected ?: inspect(current, false)
            // Never include system bars, keyboard suggestions, password fields or another window.
            val area = s.bounds
            val canvas = Canvas(bmp)
            val black = Paint().apply { color = Color.BLACK }
            canvas.save()
            canvas.clipOutRect(area)
            canvas.drawColor(Color.BLACK)
            canvas.restore()
            s.ime?.let { canvas.drawRect(it, black) }
            for (mask in inspected.masks) canvas.drawRect(mask, black)
            bmp.setHasAlpha(false)
            val out = ByteArrayOutputStream()
            if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, out) || out.size() > 8 shl 20)
                throw Rejected("unsupported")
            val finalSurface = surface(s, op = "screenshot")
            return json(
                "png" to Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP),
                "info" to surfaceInfo(finalSurface)
            )
        } finally { bmp.recycle() }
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

    private fun diagnostics(op: String, deadline: Long, live: () -> Unit): JSONObject {
        val policy = agent.policy
        val display = geometry(packageName)
        val unlocked = agent.unlocked()
        val result = json("model" to Build.MODEL.take(80), "sdk" to Build.VERSION.SDK_INT,
            "width" to display.width, "height" to display.height, "rotation" to display.rotation,
            "screenOn" to unlocked, "package" to "", "activity" to "", "policy" to policy.wire)
        var lastRejected: Rejected? = null
        for (attempt in 0..1) {
            try {
                val s = surface(op = "info")
                if (s.screen.pkg == packageName) {
                    surface(s, "info")
                    return result.put("canOpen", true)
                        .put("protectedReason", "protected_package")
                        .put("protectedDetail", "package=io.manoe.agent")
                }
                if (policy != SecurityPolicy.FULL_ACCESS) {
                    // A target is internal geometry only. Inspect the live tree once at dispatch.
                    if (op == "info") inspect(s, false)
                    if (proofs.verified?.reusable(op, s.key, SystemClock.elapsedRealtime()) != true) {
                        capture(s, deadline, live, false, op = "info")
                    }
                }
                val activity = foreground?.takeIf { it.first == s.screen.pkg }?.second.orEmpty()
                surface(s, "info")
                requireSafe(display.copy(pkg = s.screen.pkg) == s.screen, "display_changed", "geometry_changed")
                result.put("package", s.screen.pkg)
                    .put("activity", activity)
                    .put("keyboard", s.ime != null)
                s.ime?.let { ime ->
                    result.put("imeBounds", JSONArray().apply {
                        put(ime.left); put(ime.top); put(ime.right); put(ime.bottom)
                    })
                }
                return result
            } catch (e: Rejected) {
                proofs.clearProof()
                lastRejected = e
                if (attempt == 0 && e.code == "not_ready" &&
                    SystemClock.elapsedRealtime() + 250 < deadline) {
                    Thread.sleep(120)
                    live()
                    continue
                }
                break
            }
        }
        lastRejected?.let { e ->
            result.put("protectedReason", e.code)
            e.detail?.let { result.put("protectedDetail", it) }
            if (policy == SecurityPolicy.FULL_ACCESS && unlocked && e.code != "screen_locked") {
                result.put("canOpen", true)
            }
        }
        return result
    }

    internal fun execute(op: String, args: JSONObject, deadline: Long,
                         strokes: List<TouchStroke>? = null, live: () -> Unit): JSONObject {
        live()
        val policy = agent.policy
        if (op == "info" || op == "target") {
            args.exact()
            return diagnostics(op, deadline, live)
        }
        if (op == "apps") {
            args.exact()
            val rows = JSONArray()
            for (entry in catalogEntries()) {
                rows.put(json("package" to entry.pkg, "name" to entry.label))
            }
            return json("apps" to rows)
        }
        if (op == "key") {
            args.exact("key")
            val keyName = args.string("key")
            val escapeAction = when (keyName) {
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
                if (!performGlobalAction(escapeAction)) throw Rejected("unsupported")
                return json("ok" to true)
            }
        }
        if (op == "open") {
            args.exact("package")
            val pkg = args.string("package")
            requireSafe(packagePattern.matches(pkg) && !protectedPackage(pkg, policy), "protected_package")
            val intent = catalogIntent(pkg) ?: throw Rejected("unsupported")
            surface(op = "open")
            live()
            invalidateWindow()
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
            return json("ok" to true)
        }
        val target = if (op in setOf("tap", "swipe", "input")) args.screen() else null
        val gestureRect = if (strokes != null) {
            require(op == "swipe" && strokes.size in 1..GestureDescription.getMaxStrokeCount())
            Rect().apply {
                for (p in strokes) union(minOf(p.x, p.endX), minOf(p.y, p.endY),
                    maxOf(p.x, p.endX) + 1, maxOf(p.y, p.endY) + 1)
            }
        } else when (op) {
            "tap" -> runCatching {
                val x = args.num("x"); val y = args.num("y")
                Rect(x - 1, y - 1, x + 1, y + 1)
            }.getOrNull()
            "swipe" -> throw IllegalArgumentException("missing swipe path")
            else -> null
        }
        val runOnce: () -> JSONObject = {
            if (op == "tap" || op == "swipe") {
                val activeHud = hud
                if (activeHud != null) {
                    activeHud.withGesturePassThrough(gestureRect) {
                        executeWithSurface(op, args, target, policy, deadline, live, strokes)
                    }
                } else {
                    executeWithSurface(op, args, target, policy, deadline, live, strokes)
                }
            } else {
                executeWithSurface(op, args, target, policy, deadline, live)
            }
        }
        for (attempt in 0..1) {
            try {
                return runOnce()
            } catch (e: Rejected) {
                val retryable = (e.code == "not_ready" &&
                    e.detail in setOf("window_changed", "no_active_root", "node_recycled", "no_root_package")) ||
                    (toolPermit.get() != null && op in setOf("tap", "swipe") &&
                        e.code == "display_changed" && e.detail == "surface_changed")
                if (attempt == 0 && retryable && SystemClock.elapsedRealtime() + 300 < deadline) {
                    proofs.clearProof()
                    Thread.sleep(90)
                    live()
                    continue
                }
                throw e
            }
        }
        return runOnce()
    }

    private fun executeWithSurface(
        op: String,
        args: JSONObject,
        target: TargetScreen?,
        policy: SecurityPolicy,
        deadline: Long,
        live: () -> Unit,
        strokes: List<TouchStroke>? = null
    ): JSONObject {
        val s = surface(op = op)
        val screen = s.screen
        if (target != null) requireSafe(screen.matches(target), "display_changed", "expected_mismatch")
        if (op == "screenshot") {
            args.exact()
            val pre = if (policy != SecurityPolicy.FULL_ACCESS) inspect(s, false) else null
            return screenshot(s, deadline, live, pre)
        }
        val proof = if (policy == SecurityPolicy.FULL_ACCESS) {
            null
        } else {
            val reusable = proofs.verified?.reusable(op, s.key, SystemClock.elapsedRealtime()) == true
            if (!reusable) {
                capture(s, deadline, live, false, op = op)
            }
            if (op != "tree") inspect(surface(s, op), false)
            proofs.verified ?: throw Rejected("secure_surface", "unverified_capture")
        }
        fun checked(): Surface {
            live()
            return surface(s, op)
        }
        val dispatchPermit = toolPermit.get()
        fun dispatch() {
            live()
            val now = surface(s, op, dispatchPermit)
            if (proof != null) {
                requireSafe(proof === proofs.verified && proof.window == now.key &&
                    SystemClock.elapsedRealtime() - proof.time in 0L..1500L, "display_changed", "stale_surface")
                if (op != "tree") proof.onDispatch()
            }
            if (op == "input" || op == "tap" || op == "swipe") {
                requireSafe(screen.permits(target, now.screen), "display_changed", "expected_mismatch")
            }
            live()
        }
        when (op) {
            "tree" -> {
                args.exact()
                val current = surface(s, op)
                val xml = inspect(current, true).xml
                dispatch()
                return json("xml" to xml, "info" to surfaceInfo(current))
            }
            "tap", "swipe" -> {
                val paths = strokes ?: run {
                    args.exact("expected", "x", "y", "duration_ms")
                    val x = args.num("x")
                    val y = args.num("y")
                    listOf(TouchStroke(x, y, x, y, args.num("duration_ms")))
                }
                fun inside(a: Int, b: Int) = screen.contains(a, b) && s.bounds.contains(a, b) &&
                    s.ime?.contains(a, b) != true
                val builder = GestureDescription.Builder()
                var release: GestureDescription? = null
                for (stroke in paths) {
                    val (x, y, tx, ty, duration, start) = stroke
                    require(stroke.holdMs == 0 || (paths.size == 1 && stroke.holdMs in 1..MAX_SWIPE_HOLD_MS))
                    require(start in 0 until MAX_GESTURE_MS && duration in 1..(MAX_GESTURE_MS - start))
                    requireSafe(inside(x, y) && inside(tx, ty), "invalid_args", "outside_interactive_bounds")
                    val pathBox = Rect(minOf(x, tx), minOf(y, ty), maxOf(x, tx) + 1, maxOf(y, ty) + 1)
                    requireSafe(s.ime?.let { Rect.intersects(pathBox, it) } != true, "invalid_args", "intersects_ime")
                    val tail = stroke.slowTail()
                    val path = Path().apply {
                        moveTo(x.toFloat(), y.toFloat())
                        if (x != tx || y != ty) lineTo((tail?.x ?: tx).toFloat(), (tail?.y ?: ty).toFloat())
                    }
                    val move = GestureDescription.StrokeDescription(path, start.toLong(), duration.toLong(), tail != null)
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
                val hold = paths.maxOf { it.start + it.duration + it.holdMs }
                checked()
                val pending = PendingGesture()
                val limit = gestureBudget(deadline, SystemClock.elapsedRealtime(), hold)
                val expires = SystemClock.elapsedRealtime() + limit
                mainExecutor.execute {
                    try {
                        try {
                            dispatch()
                        } catch (e: Rejected) {
                            pending.rejectBeforeDispatch(e)
                            return@execute
                        }
                        val budget = gestureBudget(minOf(deadline, expires), SystemClock.elapsedRealtime(), hold)
                        agent.beginGesture(pending, budget)
                        val completion = object : GestureResultCallback() {
                            override fun onCompleted(g: GestureDescription) = agent.endGesture(pending, true)
                            override fun onCancelled(g: GestureDescription) = agent.endGesture(pending, false)
                        }
                        // Keep the same pointer and pending operation until ACTION_UP.
                        val callback = release?.let { finish ->
                            object : GestureResultCallback() {
                                override fun onCompleted(g: GestureDescription) {
                                    val sent = runCatching { dispatchGesture(finish, completion, null) }.getOrDefault(false)
                                    if (!sent) agent.endGesture(pending, false)
                                }
                                override fun onCancelled(g: GestureDescription) = agent.endGesture(pending, false)
                            }
                        } ?: completion
                        if (!dispatchGesture(gesture, callback, null)) agent.endGesture(pending, false)
                    } catch (_: Exception) {
                        agent.endGesture(pending, false)
                        pending.complete(false)
                    }
                }
                pending.await(limit)
                live()
            }
            "input" -> {
                val allowedKeys = setOf("text", "clear", "expected", "editor_action")
                require(args.has("text") && args.has("clear") && args.has("expected") &&
                    args.keys().asSequence().all { it in allowedKeys })
                val editorAction = args.optString("editor_action", "none")
                val node = findFocusedEditor(checked().root) ?: throw Rejected("no_focus", "no_input_focus")
                val isSensitiveField = node.isSensitiveInput(policy)
                requireSafe(!isSensitiveField, "sensitive_field", "password_field")
                requireSafe(node.supportsTextInput() && node.isEnabled && node.isVisibleToUser, "no_focus", "editor_not_ready")
                val showingHint = node.isShowingHintText
                val old = node.text?.toString().orEmpty()
                val effectiveOld = if (showingHint) "" else old
                val start = if (showingHint) 0 else node.textSelectionStart
                val end = if (showingHint) 0 else node.textSelectionEnd
                val clear = args.opt("clear") as? Boolean ?: throw IllegalArgumentException()
                val value = replacement(effectiveOld, start, end, args.string("text"), clear)
                    ?: throw Rejected("no_focus", "unknown_selection_use_clear")
                val bundle = Bundle().apply { putCharSequence(Node.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
                val owner = node.packageName?.toString()
                fun refreshEditor(): Boolean = node.refresh() && node.isFocused && node.isEnabled &&
                    node.isVisibleToUser && node.supportsTextInput() && !node.isSensitiveInput(policy) &&
                    node.windowId == s.root.windowId && owner == screen.pkg && node.packageName?.toString() == owner
                requireSafe(refreshEditor() && node.isShowingHintText == showingHint &&
                    node.text?.toString().orEmpty() == old &&
                    (showingHint || (node.textSelectionStart == start && node.textSelectionEnd == end)),
                    "no_focus", "focus_changed")
                dispatch()
                if (!node.performAction(Node.ACTION_SET_TEXT, bundle)) {
                    throw Rejected("no_focus", "set_text_rejected")
                }
                var editorActionSent = false
                if (editorAction != "none") {
                    val imeEnterId = Node.AccessibilityAction.ACTION_IME_ENTER.id
                    if (runCatching { refreshEditor() && checked().key == s.key }.getOrDefault(false) &&
                        node.actionList.any { it.id == imeEnterId }
                    ) {
                        editorActionSent = runCatching { node.performAction(imeEnterId) }.getOrDefault(false)
                    }
                }
                return json("ok" to true, "editorActionSent" to editorActionSent)
            }
            "key" -> {
                val action = when (args.string("key")) {
                    "home" -> GLOBAL_ACTION_HOME
                    "back" -> GLOBAL_ACTION_BACK
                    "recent" -> GLOBAL_ACTION_RECENTS
                    "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
                    "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
                    else -> throw Rejected("unsupported")
                }
                checked()
                dispatch()
                if (!performGlobalAction(action)) throw Rejected("unsupported")
            }
            else -> throw Rejected("unsupported")
        }
        return json("ok" to true)
    }
}
