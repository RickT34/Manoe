package io.manoe.agent.access

import android.accessibilityservice.AccessibilityService

import android.graphics.*
import android.os.*
import android.view.Display
import io.manoe.agent.Bridge
import io.manoe.agent.core.device.CaptureMode
import io.manoe.agent.core.device.CapturedFrame
import io.manoe.agent.core.device.DeviceInfoSnapshot
import io.manoe.agent.core.device.policy.Rejected
import io.manoe.agent.core.device.policy.SecurityPolicy
import io.manoe.agent.core.device.policy.requireSafe
import io.manoe.agent.core.device.policy.visibleCaptureRows
import io.manoe.agent.core.device.vision.Box
import io.manoe.agent.core.device.vision.PixelImage
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal fun Bridge.capture(s: Surface, deadline: Long, live: () -> Unit, pixels: Boolean, op: String): Pair<Bitmap?, Surface> {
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

internal fun Bridge.captureOnce(s: Surface, deadline: Long, live: () -> Unit, retry: Boolean, op: String): Bitmap {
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
    val callback = object : AccessibilityService.TakeScreenshotCallback {
        override fun onFailure(errorCode: Int) {
            result.completeExceptionally(
                if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT)
                    Rejected("not_ready", "screenshot_interval")
                else Rejected("secure_surface", "capture_failed_$errorCode")
            )
        }
        override fun onSuccess(shot: AccessibilityService.ScreenshotResult) {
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

internal fun Bridge.surfaceInfo(s: Surface, screenOn: Boolean = true): DeviceInfoSnapshot =
    profile.snapshot(s.screen, agent.policy, screenOn, s.screen.pkg,
        activity = foreground?.takeIf { it.first == s.screen.pkg }?.second.orEmpty(),
        keyboard = s.ime != null,
        imeBounds = s.ime?.box())

internal fun Bridge.captureFrame(deadline: Long, withTree: Boolean, live: () -> Unit): CapturedFrame {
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


internal fun Bridge.diagnostics(deadline: Long, live: () -> Unit, targetOnly: Boolean): DeviceInfoSnapshot {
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
