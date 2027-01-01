package io.manoe.agent.core.device.vision

import io.manoe.agent.core.device.CapturedFrame
import io.manoe.agent.core.device.policy.Rejected
import io.manoe.agent.core.device.policy.TargetScreen
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.jArr
import io.manoe.agent.core.json.jArrFromList
import io.manoe.agent.core.json.jObj
import java.security.SecureRandom
import java.util.Base64
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal data class DisplayState(val rotation: Int, val pkg: String)

private class LastTap(
    val x: Int, val y: Int, val screen: TargetScreen, baseline: SnapshotView?, val timeMs: Long
) {
    private val before = baseline?.frame
    private val masks = baseline?.masks.orEmpty()
    fun coordinates(): JObj = jObj("tapped_native" to jArr(x, y))

    fun feedback(frame: PixelImage, currentMasks: Set<Box>): Pair<JObj, List<Box>> {
        val result = coordinates()
        if (before == null) return result to emptyList()
        val patch = Box(max(0, x - 60), max(0, y - 60), min(frame.width, x + 61), min(frame.height, y + 61))
        val global = Vision.changed(before, frame)
        val local = Vision.changed(before.crop(patch), frame.crop(patch), local = true)
        result.put("screen_changed", global)
        result.put("touch_area_changed", local)
        if (global || local) return result to emptyList()
        val regions = Vision.changedRegions(before, frame, masks + currentMasks)
        if (regions.isEmpty()) result.put("no_visual_change", true)
        return result to regions
    }
}

internal data class FramePayload(
    val meta: JObj,
    val mime: String,
    val dataBase64: String
)

internal data class SnapshotUi(
    val root: UiNode,
    val activity: String,
    val keyboard: Boolean?,
    val controls: List<UiEngine.ControlSignature>,
    val truncated: Boolean = false
)

internal class SnapshotView(
    val frame: PixelImage,
    val state: DisplayState,
    val expiresMs: Long,
    val region: Box,
    // Always the dimensions of the last full screenshot, including on zoomed views.
    val sizeW: Int,
    val sizeH: Int,
    val labels: List<AnnotatedLabel>,
    val ui: SnapshotUi?,
    val masks: Set<Box> = emptySet(),
    val controls: List<UiEngine.ControlSignature> = emptyList(),
    val visualIds: VisualIds = VisualIds()
) {
    // Round outwards so cropCoords can recover the entire changed area after JPEG resizing.
    fun imageBox(native: Box): Box? {
        val b = native.intersect(Box(0, 0, frame.width, frame.height))
        if (b.area == 0L) return null
        return Box(
            b.left * sizeW / frame.width,
            b.top * sizeH / frame.height,
            (b.right * sizeW + frame.width - 1) / frame.width,
            (b.bottom * sizeH + frame.height - 1) / frame.height
        )
    }

    fun point(px: Int, py: Int): Pair<Int, Int> {
        if (px !in 0 until sizeW || py !in 0 until sizeH) {
            throw VisionError("pixel_outside_image", "pixel outside image")
        }
        val nx = (2 * px + 1) * frame.width / (2 * sizeW)
        val ny = (2 * py + 1) * frame.height / (2 * sizeH)
        return nx to ny
    }

    fun cropLabel(label: String): Box {
        controls.firstOrNull { it.id == label }?.let { return region.intersect(it.box) }
        if (label.length == 3 && label.startsWith("R0") && label.last() in '1'..'9') {
            val index = label.last() - '1'
            val x = index % 3
            val y = index / 3
            val tile = Box(frame.width * x / 3, frame.height * y / 3,
                frame.width * (x + 1) / 3, frame.height * (y + 1) / 3)
            if (tile.area <= 0) throw VisionError("empty_region")
            return tile
        }
        val found = labels.firstOrNull { it.label == label }
            ?: throw VisionError("unknown_region", "unknown region")
        return found.nativeBox
    }

    fun cropCoords(x: Int, y: Int, right: Int, bottom: Int): Box {
        if (x !in 0 until sizeW || y !in 0 until sizeH ||
            (right - 1) !in 0 until sizeW || (bottom - 1) !in 0 until sizeH
        ) {
            throw VisionError("pixel_outside_image", "pixel outside image")
        }
        if (x >= right || y >= bottom) throw VisionError("empty_region", "empty region")
        return Box(
            x * frame.width / sizeW,
            y * frame.height / sizeH,
            (right * frame.width + sizeW - 1) / sizeW,
            (bottom * frame.height + sizeH - 1) / sizeH
        )
    }
}

internal interface SnapshotSource {
    fun displayState(): DisplayState
    fun windowSize(): Pair<Int, Int>
    fun captureFrame(withTree: Boolean = false): CapturedFrame
    fun dumpHierarchy(): ParsedHierarchy
    fun currentActivity(): String
    fun keyboardVisible(): Boolean? = null
}

internal class SnapshotStore(
    private val renderer: ImageRenderer,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    companion object {
        const val TTL_MS = 120_000L
        const val TAP_TTL_MS = 8_000L
        const val CAPACITY = 4
        const val MAX_TOTAL_PIXELS = 12_000_000L
    }

    private val rng = SecureRandom()
    private val views = LinkedHashMap<String, SnapshotView>(4, 0.75f, false)
    private var lastTap: LastTap? = null

    // Only the original batch may keep resolving its coordinates after a mutation.
    // A different session's action or a policy reset drops the reference.
    private var batchView: Pair<String, SnapshotView>? = null

    fun clear(keepId: String? = null) {
        batchView = keepId?.let { id ->
            views[id]?.let { id to it } ?: batchView?.takeIf { it.first == id }
        }
        views.clear()
        lastTap = null
    }

    fun releaseBatch(id: String) {
        if (batchView?.first == id) batchView = null
    }

    private fun batchFrame(id: String?): SnapshotView? {
        if (id == null) return null
        val view = batchView?.takeIf { it.first == id }?.second ?: views[id]
        return view?.takeIf { it.expiresMs > clockMs() }
    }

    fun latestView(screen: TargetScreen, batchId: String? = null): SnapshotView? {
        val now = clockMs()
        val state = DisplayState(screen.rotation, screen.pkg)
        fun matches(v: SnapshotView) =
            v.state == state && v.expiresMs > now && v.frame.width == screen.width && v.frame.height == screen.height
        return batchFrame(batchId)?.takeIf(::matches) ?:
            views.values.reversed().filter(::matches).maxByOrNull { it.expiresMs }
    }

    fun recordTap(point: Pair<Int, Int>, screen: TargetScreen, baseline: SnapshotView?): JObj {
        val tap = LastTap(point.first, point.second, screen, baseline, clockMs())
        lastTap = tap
        return tap.coordinates()
    }

    private fun capture(source: SnapshotSource, withTree: Boolean = false): CapturedFrame {
        val captured = source.captureFrame(withTree)
        val tap = lastTap ?: return captured
        val screen = tap.screen
        val state = DisplayState(captured.info.rotation, captured.info.effectivePkg)
        if (clockMs() - tap.timeMs !in 0 until TAP_TTL_MS ||
            state != DisplayState(screen.rotation, screen.pkg) ||
            captured.image.width != screen.width || captured.image.height != screen.height
        ) lastTap = null
        return captured
    }

    fun get(sid: String): SnapshotView {
        val v = views[sid]
        if (v == null || v.expiresMs <= clockMs()) {
            views.remove(sid)
            throw VisionError("unknown_or_expired_snapshot", "unknown or expired snapshot")
        }
        return v
    }

    private fun newId(): String {
        val bytes = ByteArray(12)
        rng.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun screenshot(
        source: SnapshotSource,
        annotateView: Boolean? = null,
        showRuler: Boolean? = null,
        regionLabel: String? = null,
        regionBox: Box? = null,
        snapshotId: String? = null,
    ): FramePayload = checkNotNull(observe(source, annotateView, showRuler, regionLabel, regionBox, snapshotId, null))

    fun observe(
        source: SnapshotSource,
        annotateView: Boolean?,
        showRuler: Boolean?,
        regionLabel: String?,
        regionBox: Box?,
        snapshotId: String?,
        wait: ObservationWait?
    ): FramePayload? {
        var captureNs = 0L
        val parent: SnapshotView
        val frame: PixelImage
        val state: DisplayState
        val expiresMs: Long

        if (snapshotId != null) {
            parent = get(snapshotId)
            frame = parent.frame
            state = parent.state
            expiresMs = parent.expiresMs
        } else {
            val start = System.nanoTime()
            val captured = capture(source, withTree = true)
            captureNs = System.nanoTime() - start
            frame = captured.image
            state = DisplayState(captured.info.rotation, captured.info.effectivePkg)
            expiresMs = clockMs() + TTL_MS
            val tree = captured.tree ?: try {
                source.dumpHierarchy()
            } catch (e: Rejected) {
                if (e.code != "not_ready" && !(e.code == "protected_package" && state.pkg == "io.manoe.agent")) throw e
                null
            }
            val masks = LinkedHashSet<Box>(captured.masks)
            val ui = tree?.let { parsed ->
                if (source.displayState() != state) throw VisionError("foreground_changed_during_inspection")
                parsed.root.forEachNode { n ->
                    if (n.attr("password") == "true" && n.bounds.area > 0) masks.add(n.bounds)
                }
                SnapshotUi(parsed.root, source.currentActivity(), source.keyboardVisible(),
                    UiEngine.controls(parsed.root, frame.width, frame.height), parsed.truncated)
            }
            // Mask in-place on freshly captured unmasked frames (avoids a full 10MB frame copy).
            if (!captured.masked && masks.isNotEmpty()) {
                for (m in masks) frame.fillRect(m, 0xff000000.toInt())
            }
            if (wait != null && !wait.accept(state, ui?.controls.orEmpty(), frame, needsVisualCheck(frame, ui))) return null
            parent = SnapshotView(
                frame, state, expiresMs,
                Box(0, 0, frame.width, frame.height),
                frame.width, frame.height, emptyList(), ui, masks
            )
        }

        val box = when {
            regionLabel != null -> parent.cropLabel(regionLabel)
            regionBox != null -> parent.cropCoords(regionBox.left, regionBox.top, regionBox.right, regionBox.bottom)
            else -> parent.region
        }
        val masks = parent.masks
        val ui = parent.ui
        val candidates = ui?.controls.orEmpty().filter {
            it.box.centerX in box.left until box.right && it.box.centerY in box.top until box.bottom
        }
        val details = if (ui != null) {
            UiEngine.summary(state.pkg, ui.activity, ui.keyboard, ui.root, box, candidates, ui.truncated)
        } else null
        val count = details?.arrOrNull("targets")?.items?.count { (it as JObj).has("target_id") }
            ?: UiEngine.TARGET_LIMIT
        val controls = candidates.take(count)
        val fullBox = Box(0, 0, frame.width, frame.height)
        val visual = Vision.visualSurface(fullBox, ui)
        val drawLabels = annotateView ?: (controls.size <= Vision.AUTO_LABEL_MAX_CONTROLS)
        val tap = if (snapshotId == null) lastTap else null
        val feedback = tap?.feedback(frame, masks)
        val missed = feedback?.first?.get("no_visual_change") == true
        val showTap = annotateView == true || (missed && box == fullBox)
        val zoom = (regionLabel != null || regionBox != null) && box != fullBox
        val scale = min(if (zoom) 4.0 else 1.0, Vision.STANDARD_LONG_EDGE.toDouble() / max(box.width, box.height))
        val width = max(1, (box.width * scale).roundToInt())
        val height = max(1, (box.height * scale).roundToInt())
        val proposals = if (drawLabels) parent.visualIds.assign(Vision.propose(frame, box, controls, renderer)) else null
        val inheritSize = snapshotId != null || zoom
        val imageRegion = if (inheritSize) regionBox ?: checkNotNull(parent.imageBox(box)) else Box(0, 0, width, height)
        val output = renderer.render(frame, box, width, height, proposals, Vision.STANDARD_JPEG_QUALITY,
            tap = if (showTap) tap?.let { it.x to it.y } else null,
            ruler = imageRegion.takeUnless { showRuler == false })
        val labels = output.labels
        val rawBytes = output.bytes
        val mime = "image/jpeg"
        if (expiresMs <= clockMs()) {
            throw VisionError("snapshot_expired", "snapshot expired")
        }
        val sid = newId()
        val view = SnapshotView(frame, state, expiresMs, box,
            if (inheritSize) parent.sizeW else output.width, if (inheritSize) parent.sizeH else output.height,
            labels, ui, masks, controls, parent.visualIds)
        views[sid] = view
        while (views.size > CAPACITY || views.values.map { it.frame }.distinct().sumOf { it.width.toLong() * it.height } > MAX_TOTAL_PIXELS) {
            val eldest = views.keys.firstOrNull() ?: break
            views.remove(eldest)
        }
        val meta = jObj(
            "snapshot_id" to sid,
            "size" to jArr(output.width, output.height),
            "source" to box.toJsonArray()
        )
        meta.put("capture_ms", captureNs / 1_000_000L)
        if (ui == null && state.pkg.isNotBlank()) meta.put("package", state.pkg)
        if (inheritSize) {
            meta.put("screen_size", jArr(view.sizeW, view.sizeH))
            meta.put("screen_source", fullBox.toJsonArray())
            meta.put("region", imageRegion.toJsonArray())
        }
        meta.put("frame_signature", Vision.signature(frame))
        if (feedback != null) {
            for ((key, value) in feedback.first.entries) meta.put(key, value)
            val visible = feedback.second.mapNotNull { view.imageBox(it) }.take(4)
            if (visible.isNotEmpty()) {
                meta.put("regional_change", true)
                meta.put("changed_regions", jArrFromList(visible.map { it.toJsonArray() }))
            }
            if (missed && showTap) meta.put("tap_marked", true)
            lastTap = null
        }
        if (visual && ui != null && ui.controls.isEmpty() && !ui.truncated && ui.keyboard != true &&
            details != null && details["dialog"] != true && details.arrOrNull("targets")?.items.orEmpty().all {
                val item = it as JObj
                val type = item.strOrNull("class_name").orEmpty()
                (type.endsWith("SurfaceView") || type.endsWith("TextureView") || type.endsWith("WebView")) &&
                    !item.has("text") && !item.has("target_id")
            }) meta.put("visual_only", true)
        if (details != null) meta.put("ui", details)
        if (labels.isNotEmpty()) {
            val labelObj = JObj()
            for (l in labels) {
                val bounds = if (inheritSize) view.imageBox(l.nativeBox) ?: continue else l.imageBox
                labelObj.put(l.label, bounds.toJsonArray())
            }
            meta.put("labels", labelObj)
        }
        val b64 = Base64.getEncoder().encodeToString(rawBytes)
        return FramePayload(meta, mime, b64)
    }

    private fun needsVisualCheck(frame: PixelImage, ui: SnapshotUi?): Boolean =
        ui == null || ui.controls.isEmpty() || (ui.controls.size <= 2 &&
            Vision.hasLargeSurface(Box(0, 0, frame.width, frame.height), ui))

    fun resolve(
        source: SnapshotSource,
        points: List<Pair<Int, Int>>,
        snapshotId: String? = null,
        targetId: String? = null,
        verifyTap: Boolean = false
    ): List<Pair<Int, Int>> {
        if (snapshotId == null) {
            if (targetId != null) {
                throw VisionError("invalid_snapshot_target", "target requires snapshot")
            }
            val (w, h) = source.windowSize()
            return points.map { (x, y) ->
                if (x !in 0 until w || y !in 0 until h) throw VisionError("pixel_outside_image", "pixel outside image")
                x to y
            }
        }
        val view = batchView?.takeIf { it.first == snapshotId }?.second ?: get(snapshotId)
        var box: Box? = null
        val resolved: List<Pair<Int, Int>>
        if (targetId != null) {
            val hit = view.controls.firstOrNull { it.id == targetId }?.box
                ?: view.labels.firstOrNull { it.label == targetId && it.label.startsWith("V") }?.nativeBox
            if (hit == null || points.isNotEmpty()) {
                throw VisionError("unknown_or_ambiguous_target", "unknown or ambiguous target")
            }
            box = hit
            resolved = listOf(box.centerX to box.centerY)
        } else {
            resolved = points.map { (x, y) -> view.point(x, y) }
        }
        fun checkDisplay() {
            val (w, h) = source.windowSize()
            if (w != view.frame.width || h != view.frame.height || source.displayState() != view.state ||
                view.expiresMs <= clockMs()) {
                throw VisionError("expired_snapshot_or_display_changed", "expired snapshot or display changed")
            }
        }
        if (targetId?.firstOrNull() == 'T') {
            val now = runCatching {
                UiEngine.controls(source.dumpHierarchy().root, view.frame.width, view.frame.height)
                    .firstOrNull { it.box == box }
            }.getOrElse {
                throw VisionError("cannot_verify_control", "cannot verify control")
            }
            checkDisplay()
            if (now == null || now.signatures != view.controls.singleOrNull { it.box == box }?.signatures) {
                throw VisionError("control_changed", "control changed")
            }
        } else {
            checkDisplay()
            if (verifyTap && (box != null || needsVisualCheck(view.frame, view.ui))) {
                val (x, y) = resolved.single()
                val live = source.captureFrame(withTree = true)
                checkDisplay()
                if (TargetStability.moved(view.frame, live.image, x, y, box)) {
                    throw VisionError("visual_target_changed")
                }
            }
        }
        return resolved
    }
}
