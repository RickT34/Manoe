package io.droidbox.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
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

private class Surface(val root: Node, val screen: TargetScreen, val bounds: Rect, val ime: Rect?, generation: Long) {
    val key = WindowKey(screen, root.windowId, generation, bounds.flattenToString(), ime?.flattenToString())
}
private fun Node.rect() = Rect().also(::getBoundsInScreen)
private fun Node.privateField(): Boolean {
    val type = inputType and (EditorInfo.TYPE_MASK_CLASS or EditorInfo.TYPE_MASK_VARIATION)
    return isPassword || type in setOf(0x81, 0x91, 0xe1, 0x12) ||
        (Build.VERSION.SDK_INT >= 34 && isAccessibilityDataSensitive) ||
        sensitive(viewIdResourceName.orEmpty()) || sensitive(className?.toString().orEmpty()) ||
        sensitive(hintText?.toString().orEmpty())
}

class Bridge : AccessibilityService() {
    private val agent get() = application as Agent
    @Volatile private var foreground: Pair<String, String>? = null
    @Volatile private var generation = 0L
    private var verified: ForegroundCheck? = null
    private var lastCapture = 0L

    internal fun newSession() {
        generation++
        foreground = null
    }

    override fun onServiceConnected() {
        agent.bridge = this
        agent.changed?.invoke()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        generation++
        if (!agent.running) {
            foreground = null
        } else if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString() ?: return
            val activity = event.className?.toString() ?: ""
            foreground = pkg to activity.take(512)
        }
    }

    override fun onInterrupt() = agent.stop("无障碍服务中断，会话已停止。")

    private fun detach() {
        if (agent.bridge === this) {
            agent.bridge = null
            onInterrupt()
            agent.changed?.invoke()
        }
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

    private fun surface(previous: Surface? = null, op: String = ""): Surface {
        val epoch = generation
        requireSafe(agent.unlocked())
        val list = windows
        val window = list.singleOrNull { it.isActive && it.isFocused && it.type == Window.TYPE_APPLICATION }
            ?: throw Rejected("protected_screen")
        requireSafe(window.displayId == Display.DEFAULT_DISPLAY)
        val root = rootInActiveWindow ?: throw Rejected("not_ready")
        val pkg = root.packageName?.toString() ?: throw Rejected("not_ready")
        val screen = geometry(pkg)
        val bounds = Rect().also(window::getBoundsInScreen)
        requireSafe(window.id == root.windowId && acceptsWindow(pkg, op, agent.dashboardFocused) &&
            !window.isInPictureInPictureMode)
        requireSafe(bounds.intersect(root.rect()))
        requireSafe(!sensitive(window.title?.toString().orEmpty()) &&
            !sensitive(foreground?.takeIf { it.first == pkg }?.second.orEmpty()))
        var ime: Rect? = null
        for (other in list) {
            if (other.id == window.id) continue
            val rect = Rect().also(other::getBoundsInScreen)
            if (other.type == Window.TYPE_INPUT_METHOD) {
                requireSafe(ime == null && !rect.isEmpty)
                ime = rect
                continue
            }
            // Only narrow system bars outside the interactive area may coexist.
            if (other.type == Window.TYPE_SYSTEM && !rect.isEmpty) {
                when {
                    rect.top == 0 && rect.height() < screen.height / 10 ->
                        bounds.top = maxOf(bounds.top, rect.bottom)
                    rect.bottom == screen.height && rect.height() < screen.height / 10 ->
                        bounds.bottom = minOf(bounds.bottom, rect.top)
                    rect.left == 0 && rect.width() < screen.width / 10 ->
                        bounds.left = maxOf(bounds.left, rect.right)
                    rect.right == screen.width && rect.width() < screen.width / 10 ->
                        bounds.right = minOf(bounds.right, rect.left)
                    else -> requireSafe(!Rect.intersects(rect, bounds))
                }
                continue
            }
            requireSafe(!Rect.intersects(rect, bounds) && other.layer < window.layer)
        }
        requireSafe(bounds.intersect(0, 0, screen.width, screen.height) && generation == epoch)
        val result = Surface(root, screen, bounds, ime, epoch)
        if (previous != null) requireSafe(previous.key == result.key)
        return result
    }

    private fun inspect(s: Surface, xml: Boolean): String {
        val out = StringWriter()
        val writer = if (xml) Xml.newSerializer().apply {
            setOutput(out)
            startTag(null, "hierarchy").attribute(null, "rotation", s.screen.rotation.toString())
        } else null
        var count = 0
        fun walk(n: Node, index: Int, depth: Int) {
            requireSafe(++count <= 2500 && depth <= 60 && n.windowId == s.root.windowId &&
                !n.privateField() && (n.packageName == null || n.packageName.toString() == s.screen.pkg))
            val text = n.text?.toString().orEmpty()
            val desc = n.contentDescription?.toString().orEmpty()
            requireSafe(text.length <= 65536 && desc.length <= 65536)
            requireSafe(!sensitive(text) && !sensitive(desc))
            if (writer != null) {
                val r = n.rect()
                writer.startTag(null, "node")
                fun attr(name: String, value: Any?) {
                    writer.attribute(null, name, value?.toString().orEmpty().take(4096)
                        .filter { it >= ' ' || it in "\t\n\r" })
                }
                attr("index", index)
                attr("text", text)
                attr("resource-id", n.viewIdResourceName)
                attr("class", n.className)
                attr("package", s.screen.pkg)
                attr("content-desc", desc)
                attr("checkable", n.isCheckable)
                attr("checked", n.isChecked)
                attr("clickable", n.isClickable)
                attr("enabled", n.isEnabled)
                attr("focusable", n.isFocusable)
                attr("focused", n.isFocused)
                attr("scrollable", n.isScrollable)
                attr("long-clickable", n.isLongClickable)
                attr("password", false)
                attr("selected", n.isSelected)
                attr("visible-to-user", n.isVisibleToUser)
                attr("bounds", "[${r.left},${r.top}][${r.right},${r.bottom}]")
                if (out.buffer.length > 1_900_000) throw Rejected("unsupported")
            }
            for (i in 0 until n.childCount) {
                walk(n.getChild(i) ?: throw Rejected("not_ready"), i, depth+1)
            }
            writer?.endTag(null, "node")
        }
        walk(s.root, 0, 0)
        writer?.endTag(null, "hierarchy")?.flush()
        return out.toString()
    }

    private fun capture(s: Surface, deadline: Long, live: () -> Unit, pixels: Boolean): Bitmap? {
        verified = null
        val display = Build.VERSION.SDK_INT < 34
        for (attempt in 0..1) {
            val hardware = try {
                captureOnce(s, deadline, live, pixels || display, attempt > 0)
            } catch (e: Rejected) {
                if (e.code == "not_ready" && attempt == 0) continue
                throw e
            }
            val bmp = try {
                hardware?.copy(Bitmap.Config.ARGB_8888, pixels)
            } finally { hardware?.recycle() }
            var keep = false
            try {
                if (display || pixels) requireSafe(bmp != null)
                if (display) {
                    val r = s.bounds
                    requireSafe(visibleInterior(r.left, r.top, r.right, r.bottom) { x, y ->
                        if (s.ime?.contains(x, y) == true) null else bmp!!.getPixel(x, y)
                    })
                }
                live()
                surface(s)
                verified = ForegroundCheck(s.key, lastCapture)
                keep = pixels
                return if (pixels) bmp else null
            } finally { if (!keep) bmp?.recycle() }
        }
        throw Rejected("not_ready")
    }

    private fun captureOnce(s: Surface, deadline: Long, live: () -> Unit, pixels: Boolean,
                            retry: Boolean): Bitmap? {
        val delay = captureWait(lastCapture, SystemClock.elapsedRealtime(), deadline, retry)
            ?: throw Rejected("timeout")
        if (delay > 0) Thread.sleep(delay)
        live()
        surface(s)
        val result = CompletableFuture<Bitmap?>()
        val callback = object : TakeScreenshotCallback {
            override fun onFailure(errorCode: Int) {
                result.completeExceptionally(Rejected(
                    if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) "not_ready" else "protected_screen"))
            }
            override fun onSuccess(shot: ScreenshotResult) {
                val buffer = shot.hardwareBuffer
                try {
                    if (!pixels || result.isDone) {
                        result.complete(null)
                        return
                    }
                    if (!s.screen.fits(buffer.width, buffer.height)) {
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
        if (Build.VERSION.SDK_INT >= 34) {
            takeScreenshotOfWindow(s.root.windowId, mainExecutor, callback)
        } else {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, callback)
        }
        try {
            return result.get(minOf(2000L, deadline-SystemClock.elapsedRealtime()), TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.ExecutionException) {
            throw (e.cause as? Rejected ?: Rejected("protected_screen"))
        } catch (_: java.util.concurrent.TimeoutException) {
            throw Rejected("timeout")
        } finally {
            result.cancel(false)
        }
    }

    private fun screenshot(s: Surface, deadline: Long, live: () -> Unit): JSONObject {
        val bmp = capture(s, deadline, live, true) ?: throw Rejected("not_ready")
        try {
            live()
            val current = surface(s)
            requireSafe(current.screen.fits(bmp.width, bmp.height))
            inspect(current, false)
            // Never include system bars, keyboard suggestions or another window.
            val area = s.bounds
            val canvas = Canvas(bmp)
            val black = Paint().apply { color = Color.BLACK }
            canvas.save()
            canvas.clipOutRect(area)
            canvas.drawColor(Color.BLACK)
            canvas.restore()
            s.ime?.let { canvas.drawRect(it, black) }
            val out = ByteArrayOutputStream()
            if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, out) || out.size() > 8 shl 20)
                throw Rejected("unsupported")
            surface(s)
            return json("png" to Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
        } finally { bmp.recycle() }
    }

    private fun catalog(): Map<String, Intent> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val launchable = linkedMapOf<String, Intent>()
        for (item in packageManager.queryIntentActivities(intent, 0)) {
            val activity = item.activityInfo
            val pkg = activity.packageName
            if (!activity.exported || !activity.enabled || protectedPackage(pkg) || !packagePattern.matches(pkg)) continue
            launchable[pkg] = Intent.makeMainActivity(android.content.ComponentName(pkg, activity.name))
            if (launchable.size >= 2048) break
        }
        return launchable
    }

    private fun diagnostics(deadline: Long, live: () -> Unit): JSONObject {
        val display = geometry(packageName)
        val result = json("model" to Build.MODEL.take(80), "sdk" to Build.VERSION.SDK_INT,
            "width" to display.width, "height" to display.height, "rotation" to display.rotation,
            "screenOn" to agent.unlocked(), "package" to "", "activity" to "")
        try {
            val s = surface(op = "info")
            if (s.screen.pkg == packageName) {
                surface(s, "info")
                return result.put("canOpen", true)
            }
            inspect(s, false)
            if (verified?.reusable("info", s.key, SystemClock.elapsedRealtime()) != true) {
                capture(s, deadline, live, false)
                inspect(surface(s), false)
            }
            val activity = foreground?.takeIf { it.first == s.screen.pkg }?.second.orEmpty()
            surface(s)
            requireSafe(display.copy(pkg = s.screen.pkg) == s.screen)
            result.put("package", s.screen.pkg).put("activity", activity)
        } catch (_: Rejected) {
            verified = null
        }
        return result
    }

    internal fun execute(op: String, args: JSONObject, deadline: Long, live: () -> Unit): JSONObject {
        live()
        if (op == "info") {
            args.exact()
            return diagnostics(deadline, live)
        }
        if (op == "apps") {
            args.exact()
            val rows = JSONArray()
            for ((pkg, intent) in catalog()) {
                val info = packageManager.getActivityInfo(intent.component!!, 0)
                rows.put(json("package" to pkg, "name" to info.loadLabel(packageManager).toString().take(256)))
            }
            return json("apps" to rows)
        }
        val target = if (op in setOf("tap", "swipe", "input")) args.screen() else null
        val s = surface(op = op)
        val screen = s.screen
        if (target != null) requireSafe(screen.matches(target))
        if (op == "open") {
            args.exact("package")
            val intent = catalog()[args.string("package")] ?: throw Rejected("unsupported")
            if (screen.pkg != packageName) {
                inspect(s, false)
                capture(s, deadline, live, false)
                inspect(surface(s), false)
            }
            val proof = verified
            verified = null
            live()
            val now = surface(s, "open")
            requireSafe(screen.pkg == packageName || proof?.fresh(now.key, SystemClock.elapsedRealtime()) == true)
            live()
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
            return json("ok" to true)
        }
        inspect(s, false)
        if (op == "screenshot") {
            args.exact()
            return screenshot(s, deadline, live)
        }
        capture(s, deadline, live, false)
        val proof = verified ?: throw Rejected("protected_screen")
        if (op != "tree") verified = null
        fun checked(): Surface {
            live()
            val current = surface(s)
            inspect(current, false)
            return current
        }
        fun dispatch() {
            live()
            val now = surface(s)
            requireSafe(proof.fresh(now.key, SystemClock.elapsedRealtime()))
            if (op == "input" || op == "tap" || op == "swipe") requireSafe(screen.permits(target, now.screen))
            live()
        }
        when (op) {
            "tree" -> {
                args.exact()
                val xml = inspect(surface(s), true)
                dispatch()
                return json("xml" to xml)
            }
            "tap", "swipe" -> {
                val tap = op == "tap"
                if (tap) args.exact("expected", "x", "y", "duration_ms")
                else args.exact("expected", "x1", "y1", "x2", "y2", "duration_ms")
                val hold = args.num("duration_ms")
                require(hold in 1..10000)
                val x = args.num(if (tap) "x" else "x1")
                val y = args.num(if (tap) "y" else "y1")
                val tx = if (tap) x else args.num("x2")
                val ty = if (tap) y else args.num("y2")
                fun inside(a: Int, b: Int) = screen.contains(a,b) && s.bounds.contains(a,b) &&
                    s.ime?.contains(a,b) != true
                requireSafe(inside(x,y) && inside(tx,ty))
                val pathBox = Rect(minOf(x,tx), minOf(y,ty), maxOf(x,tx)+1, maxOf(y,ty)+1)
                requireSafe(s.ime?.let { Rect.intersects(pathBox, it) } != true)
                val path = Path().apply {
                    moveTo(x.toFloat(), y.toFloat())
                    if (!tap) lineTo(tx.toFloat(), ty.toFloat())
                }
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0, hold.toLong())).build()
                checked()
                val pending = PendingGesture()
                val limit = gestureBudget(deadline, SystemClock.elapsedRealtime(), hold)
                val expires = SystemClock.elapsedRealtime() + limit
                mainExecutor.execute {
                    try {
                        dispatch()
                        val budget = gestureBudget(minOf(deadline, expires), SystemClock.elapsedRealtime(), hold)
                        agent.beginGesture(pending, budget)
                        val callback = object : GestureResultCallback() {
                            override fun onCompleted(g: GestureDescription) = agent.endGesture(pending, true)
                            override fun onCancelled(g: GestureDescription) = agent.endGesture(pending, false)
                        }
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
                args.exact("text", "clear", "expected")
                val node = checked().root.findFocus(Node.FOCUS_INPUT) ?: throw Rejected("no_focus")
                requireSafe(node.isEditable && node.isEnabled && node.isVisibleToUser && !node.privateField())
                val old = node.text?.toString().orEmpty()
                val start = node.textSelectionStart
                val end = node.textSelectionEnd
                val value = replacement(if (node.isShowingHintText) "" else old, start, end,
                    args.string("text"), args.opt("clear") as? Boolean ?: throw IllegalArgumentException())
                    ?: throw Rejected("no_focus")
                val bundle = Bundle().apply { putCharSequence(Node.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
                requireSafe(surface(s).root.findFocus(Node.FOCUS_INPUT) == node &&
                    node.refresh() && node.isFocused && node.isEnabled && node.isVisibleToUser &&
                    !node.privateField() && node.isEditable &&
                    node.text?.toString().orEmpty() == old && node.textSelectionStart == start &&
                    node.textSelectionEnd == end && node.windowId == s.root.windowId && node.packageName == screen.pkg)
                dispatch()
                if (!node.performAction(Node.ACTION_SET_TEXT, bundle)) throw Rejected("no_focus")
            }
            "key" -> {
                args.exact("key")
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
