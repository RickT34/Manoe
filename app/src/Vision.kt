package io.manoe.agent

import java.security.SecureRandom
import java.util.Base64
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal class VisionError(val code: String, message: String = code) : Exception(message)

internal class PixelImage(
    val width: Int,
    val height: Int,
    val pixels: IntArray
) {
    init {
        require(width > 0 && height > 0 && pixels.size == width * height)
    }

    fun copy(): PixelImage = PixelImage(width, height, pixels.copyOf())

    fun crop(box: Box): PixelImage {
        val l = box.left.coerceIn(0, width)
        val t = box.top.coerceIn(0, height)
        val r = box.right.coerceIn(l, width)
        val b = box.bottom.coerceIn(t, height)
        val w = r - l
        val h = b - t
        if (w <= 0 || h <= 0) throw VisionError("empty_region", "empty region")
        val out = IntArray(w * h)
        for (row in 0 until h) {
            System.arraycopy(pixels, (t + row) * width + l, out, row * w, w)
        }
        return PixelImage(w, h, out)
    }

    fun fillRect(box: Box, argb: Int) {
        val l = box.left.coerceIn(0, width)
        val t = box.top.coerceIn(0, height)
        val r = box.right.coerceIn(l, width)
        val b = box.bottom.coerceIn(t, height)
        for (y in t until b) {
            val base = y * width
            for (x in l until r) pixels[base + x] = argb
        }
    }

    fun resizeBilinear(targetW: Int, targetH: Int): PixelImage {
        val w = max(1, targetW)
        val h = max(1, targetH)
        if (w == width && h == height) return copy()
        val out = IntArray(w * h)
        val scaleX = width.toDouble() / w
        val scaleY = height.toDouble() / h
        for (y in 0 until h) {
            val sy = (y + 0.5) * scaleY - 0.5
            val y0 = sy.toInt().coerceIn(0, height - 1)
            val y1 = min(y0 + 1, height - 1)
            val wy = (sy - y0).coerceIn(0.0, 1.0)
            val row0 = y0 * width
            val row1 = y1 * width
            val outRow = y * w
            for (x in 0 until w) {
                val sx = (x + 0.5) * scaleX - 0.5
                val x0 = sx.toInt().coerceIn(0, width - 1)
                val x1 = min(x0 + 1, width - 1)
                val wx = (sx - x0).coerceIn(0.0, 1.0)
                val p00 = pixels[row0 + x0]
                val p10 = pixels[row0 + x1]
                val p01 = pixels[row1 + x0]
                val p11 = pixels[row1 + x1]
                val w00 = (1.0 - wx) * (1.0 - wy)
                val w10 = wx * (1.0 - wy)
                val w01 = (1.0 - wx) * wy
                val w11 = wx * wy
                val r = (((p00 ushr 16) and 255) * w00 + ((p10 ushr 16) and 255) * w10 +
                    ((p01 ushr 16) and 255) * w01 + ((p11 ushr 16) and 255) * w11).roundToInt().coerceIn(0, 255)
                val g = (((p00 ushr 8) and 255) * w00 + ((p10 ushr 8) and 255) * w10 +
                    ((p01 ushr 8) and 255) * w01 + ((p11 ushr 8) and 255) * w11).roundToInt().coerceIn(0, 255)
                val b = ((p00 and 255) * w00 + (p10 and 255) * w10 +
                    (p01 and 255) * w01 + (p11 and 255) * w11).roundToInt().coerceIn(0, 255)
                out[outRow + x] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return PixelImage(w, h, out)
    }

    fun thumbnail(maxEdge: Int): PixelImage {
        val longest = max(width, height)
        if (longest <= maxEdge) return copy()
        val scale = maxEdge.toDouble() / longest
        val tw = max(1, (width * scale).roundToInt())
        val th = max(1, (height * scale).roundToInt())
        return resizeBilinear(tw, th)
    }
}

internal data class QualityProfile(val limit: Int?, val jpegQuality: Int?)

internal data class Proposal(val kind: String, val nativeBox: Box, val id: String)
internal data class AnnotatedLabel(val label: String, val nativeBox: Box, val imageBox: Box)

internal fun List<AnnotatedLabel>.scaledLabels(fromW: Int, fromH: Int, toW: Int, toH: Int): List<AnnotatedLabel> {
    if (isEmpty() || (fromW == toW && fromH == toH)) return this
    fun x(value: Int) = (value * toW.toDouble() / fromW).roundToInt()
    fun y(value: Int) = (value * toH.toDouble() / fromH).roundToInt()
    return map { label ->
        val box = label.imageBox
        val left = x(box.left).coerceIn(0, toW - 1)
        val top = y(box.top).coerceIn(0, toH - 1)
        label.copy(imageBox = Box(left, top, x(box.right).coerceIn(left + 1, toW),
            y(box.bottom).coerceIn(top + 1, toH)))
    }
}

internal data class RenderedFrame(val width: Int, val height: Int, val bytes: ByteArray,
                                  val labels: List<AnnotatedLabel>)

internal interface ImageRenderer {
    fun render(image: PixelImage, region: Box, width: Int, height: Int, proposals: List<Proposal>?,
               grid: Boolean, jpegQuality: Int?, maxBytes: Int?): RenderedFrame {
        val full = region == Box(0, 0, image.width, image.height)
        var output = if (full) image else image.crop(region)
        if (width != output.width || height != output.height) output = resize(output, width, height)
        else if (full && (proposals != null || grid)) output = output.copy()
        val labels = proposals?.let { annotate(output, region, it, full) }.orEmpty()
        if (grid) drawGrid(output, region, image.width, image.height, Vision.DEFAULT_SUBTLE_GRID)
        val (encoded, data) = if (jpegQuality == null) output to encodePng(output)
            else encodeJpegBudget(output, jpegQuality, maxBytes)
        return RenderedFrame(encoded.width, encoded.height, data,
            labels.scaledLabels(width, height, encoded.width, encoded.height))
    }

    fun resize(image: PixelImage, targetW: Int, targetH: Int): PixelImage =
        image.resizeBilinear(targetW, targetH)

    fun annotate(
        image: PixelImage,
        region: Box,
        proposals: List<Proposal>,
        fullFrame: Boolean
    ): List<AnnotatedLabel>

    fun drawGrid(
        image: PixelImage,
        region: Box,
        fullWidth: Int,
        fullHeight: Int,
        subtle: Boolean
    )

    fun encodeJpeg(image: PixelImage, quality: Int): ByteArray
    fun encodePng(image: PixelImage): ByteArray
    fun encodeJpegBudget(image: PixelImage, level: Int, maxBytes: Int?): Pair<PixelImage, ByteArray> =
        Vision.encodeJpegBudget(this, image, level, maxBytes)
}

internal object Vision {
    const val LIMIT = 24
    const val DEFAULT_QUALITY = "tiny"
    const val DEFAULT_TINY_MAX_BYTES = 9500
    const val DEFAULT_SUBTLE_GRID = true
    val PROFILES: Map<String, QualityProfile> = mapOf(
        "tiny" to QualityProfile(512, 50),
        "low" to QualityProfile(768, 70),
        "standard" to QualityProfile(1280, 80),
        "high" to QualityProfile(1920, 90),
        "original" to QualityProfile(null, null)
    )

    fun contours(image: PixelImage, renderer: ImageRenderer? = null): List<Box> {
        val longest = max(image.width, image.height)
        val reduced = if (longest <= 480) {
            image
        } else {
            val scale = 480.0 / longest
            val tw = max(1, (image.width * scale).roundToInt())
            val th = max(1, (image.height * scale).roundToInt())
            renderer?.resize(image, tw, th) ?: image.resizeBilinear(tw, th)
        }
        val w = reduced.width
        val h = reduced.height
        if (min(w, h) < 10) return emptyList()
        val gray = IntArray(w * h) { i ->
            val p = reduced.pixels[i]
            val r = (p ushr 16) and 255
            val g = (p ushr 8) and 255
            val b = p and 255
            (299 * r + 587 * g + 114 * b) / 1000
        }
        val edges = ByteArray(w * h)
        // 3x3 FIND_EDGES kernel matching Pillow's ImageFilter.FIND_EDGES, excluding 2px border.
        for (y in 2 until h - 2) {
            val row = y * w
            for (x in 2 until w - 2) {
                val idx = row + x
                val sum = 8 * gray[idx] -
                    gray[idx - w - 1] - gray[idx - w] - gray[idx - w + 1] -
                    gray[idx - 1] - gray[idx + 1] -
                    gray[idx + w - 1] - gray[idx + w] - gray[idx + w + 1]
                if (sum > 70) edges[idx] = 1
            }
        }
        // 3x3 MaxFilter dilation.
        val dilated = ByteArray(w * h)
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val idx = row + x
                if (edges[idx].toInt() != 0 ||
                    edges[idx - 1].toInt() != 0 || edges[idx + 1].toInt() != 0 ||
                    edges[idx - w].toInt() != 0 || edges[idx + w].toInt() != 0 ||
                    edges[idx - w - 1].toInt() != 0 || edges[idx - w + 1].toInt() != 0 ||
                    edges[idx + w - 1].toInt() != 0 || edges[idx + w + 1].toInt() != 0
                ) {
                    dilated[idx] = 1
                }
            }
        }
        val results = ArrayList<Box>()
        val stack = IntArray(w * h)
        val minSide = max(7.0, min(w, h) * 0.025)
        val maxArea = w * h * 0.3
        for (i in dilated.indices) {
            if (dilated[i].toInt() == 0) continue
            dilated[i] = 0
            var topIdx = 0
            stack[topIdx++] = i
            var left = i % w
            var right = left
            val top = i / w
            var bottom = top
            while (topIdx > 0) {
                val p = stack[--topIdx]
                val x = p % w
                val y = p / w
                if (x < left) left = x
                if (x > right) right = x
                if (y > bottom) bottom = y
                if (x > 0 && dilated[p - 1].toInt() != 0) {
                    dilated[p - 1] = 0; stack[topIdx++] = p - 1
                }
                if (x + 1 < w && dilated[p + 1].toInt() != 0) {
                    dilated[p + 1] = 0; stack[topIdx++] = p + 1
                }
                if (y > 0 && dilated[p - w].toInt() != 0) {
                    dilated[p - w] = 0; stack[topIdx++] = p - w
                }
                if (y + 1 < h && dilated[p + w].toInt() != 0) {
                    dilated[p + w] = 0; stack[topIdx++] = p + w
                }
            }
            val bw = right - left + 1
            val bh = bottom - top + 1
            val ratio = bw.toDouble() / bh.toDouble()
            if (min(bw, bh) < minSide || ratio < 0.25 || ratio > 9.0) continue
            if (bw.toDouble() * bh.toDouble() > maxArea) continue
            results.add(
                Box(
                    left * image.width / w,
                    top * image.height / h,
                    (right + 1) * image.width / w,
                    (bottom + 1) * image.height / h
                )
            )
        }
        return results
    }

    fun propose(image: PixelImage, region: Box, controls: List<UiEngine.ControlSignature>,
                renderer: ImageRenderer? = null): List<Proposal> {
        val picks = ArrayList<Proposal>()
        var visualIndex = 0
        fun add(box: Box, controlId: String? = null) {
            val clipped = region.intersect(box)
            if (clipped.area < max(64L, (box.area * 80L) / 100L)) return
            if (min(clipped.width, clipped.height) < 8) return
            for (other in picks) {
                val overlap = other.nativeBox.intersect(clipped).area
                val smallest = min(clipped.area, other.nativeBox.area)
                if (overlap * 100L > smallest * 65L) return
            }
            if (controlId != null) picks.add(Proposal("T", clipped, controlId))
            else picks.add(Proposal("V", clipped, "V" + (++visualIndex).toString().padStart(2, '0')))
        }
        for (control in controls.sortedBy { it.box.area }) {
            add(control.box, control.id)
            if (picks.size == LIMIT) return picks
        }
        val cropped = if (region == Box(0, 0, image.width, image.height)) image else image.crop(region)
        for (c in contours(cropped, renderer).sortedByDescending { it.area }) {
            add(Box(region.left + c.left, region.top + c.top, region.left + c.right, region.top + c.bottom))
            if (picks.size == LIMIT) break
        }
        return picks.sortedWith(compareBy<Proposal> { it.nativeBox.centerY }.thenBy { it.nativeBox.centerX })
    }

    fun changed(a: PixelImage, b: PixelImage, local: Boolean = false, region: Box? = null): Boolean {
        if (a.width != b.width || a.height != b.height) return true
        if (!local) {
            val area = region ?: Box(0, 0, a.width, a.height)
            require(area.left >= 0 && area.top >= 0 && area.right <= a.width && area.bottom <= a.height &&
                area.width > 0 && area.height > 0) { "region outside screen" }
            val longest = max(area.width, area.height)
            val step = max(1, longest / 160)
            var diffCount = 0
            var total = 0
            var y = area.top
            while (y < area.bottom) {
                val row = y * a.width
                var x = area.left
                while (x < area.right) {
                    val pa = a.pixels[row + x]
                    val pb = b.pixels[row + x]
                    val dr = abs(((pa ushr 16) and 255) - ((pb ushr 16) and 255))
                    val dg = abs(((pa ushr 8) and 255) - ((pb ushr 8) and 255))
                    val db = abs((pa and 255) - (pb and 255))
                    if (max(dr, max(dg, db)) >= 24) diffCount++
                    total++
                    x += step
                }
                y += step
            }
            return diffCount > total * 0.018
        }
        var diffCount = 0
        val total = a.pixels.size
        for (i in 0 until total) {
            val pa = a.pixels[i]
            val pb = b.pixels[i]
            val dr = abs(((pa ushr 16) and 255) - ((pb ushr 16) and 255))
            val dg = abs(((pa ushr 8) and 255) - ((pb ushr 8) and 255))
            val db = abs((pa and 255) - (pb and 255))
            if (max(dr, max(dg, db)) >= 24) diffCount++
        }
        return diffCount > total * 0.035
    }

    fun computeLabels(
        imageW: Int,
        imageH: Int,
        region: Box,
        proposals: List<Proposal>,
        fullFrame: Boolean,
        measureLabel: (String) -> Pair<Int, Int>
    ): List<Pair<AnnotatedLabel, Box>> {
        val safeTop = if (fullFrame) (imageH * 0.04).roundToInt() else 0
        val used = ArrayList<Box>()
        val result = ArrayList<Pair<AnnotatedLabel, Box>>()
        val x = region.left
        val y = region.top
        val rw = region.width
        val rh = region.height
        if (rw <= 0 || rh <= 0) return emptyList()
        for (p in proposals) {
            val label = p.id
            val n = p.nativeBox
            val l = (n.left - x) * imageW / rw
            val t = (n.top - y) * imageH / rh
            val r = ((n.right - x) * imageW - 1) / rw
            val b = ((n.bottom - y) * imageH - 1) / rh
            if (r < l || b < t) continue
            val (twRaw, thRaw) = measureLabel(label)
            val tw = twRaw + 6
            val th = thRaw + 5
            val candidates = listOf(
                l to t,
                (r - tw) to t,
                l to (b - th),
                l to (t - th),
                (r - tw) to (b - th)
            )
            var chosen: Box? = null
            for ((cx, cy) in candidates) {
                val ax = max(0, min(cx, imageW - tw))
                val ay = max(0, min(max(cy, safeTop), imageH - th))
                val tag = Box(ax, ay, ax + tw, ay + th)
                if (used.none { tag.intersect(it).area > 0 }) {
                    chosen = tag
                    break
                }
            }
            if (chosen != null) {
                used.add(chosen)
                result.add(AnnotatedLabel(label, n, Box(l, t, r, b)) to chosen)
            }
        }
        return result
    }

    fun encodeJpegBudget(
        renderer: ImageRenderer,
        image: PixelImage,
        level: Int,
        maxBytes: Int?
    ): Pair<PixelImage, ByteArray> {
        var data = renderer.encodeJpeg(image, level)
        if (maxBytes == null || data.size <= maxBytes) return image to data
        for (q in listOf(42, 34, 26, 20).filter { it < level }) {
            data = renderer.encodeJpeg(image, q)
            if (data.size <= maxBytes) return image to data
        }
        var current = image
        for (scale in listOf(0.8, 0.65, 0.5)) {
            val resized = renderer.resize(
                image,
                max(64, (image.width * scale).roundToInt()),
                max(64, (image.height * scale).roundToInt())
            )
            for (q in listOf(32, 24, 18)) {
                data = renderer.encodeJpeg(resized, q)
                if (data.size <= maxBytes) return resized to data
            }
            current = resized
        }
        return current to data
    }
}

internal data class DisplayState(val rotation: Int, val pkg: String)

internal data class FramePayload(
    val meta: JObj,
    val mime: String,
    val dataBase64: String
)

internal data class SnapshotUi(
    val root: UiNode,
    val activity: String,
    val keyboard: Boolean?,
    val controls: List<UiEngine.ControlSignature>
)

internal class SnapshotView(
    val frame: PixelImage,
    val state: DisplayState,
    val expiresMs: Long,
    val region: Box,
    val sizeW: Int,
    val sizeH: Int,
    val labels: List<AnnotatedLabel>,
    val ui: SnapshotUi?,
    val masks: Set<Box> = emptySet()
) {
    val controls = ui?.controls.orEmpty().filter {
        it.box.centerX in region.left until region.right && it.box.centerY in region.top until region.bottom
    }.take(UiEngine.TARGET_LIMIT)

    fun point(px: Int, py: Int): Pair<Int, Int> {
        if (px !in 0 until sizeW || py !in 0 until sizeH) {
            throw VisionError("pixel_outside_image", "pixel outside image")
        }
        val nx = region.left + (2 * px + 1) * region.width / (2 * sizeW)
        val ny = region.top + (2 * py + 1) * region.height / (2 * sizeH)
        return nx to ny
    }

    fun cropLabel(label: String): Box {
        controls.firstOrNull { it.id == label }?.let { return region.intersect(it.box) }
        if (label.length == 3 && label.startsWith("R0") && label.last() in '1'..'9') {
            val index = label.last() - '1'
            val x = index % 3
            val y = index / 3
            val tile = Box(region.left + region.width * x / 3, region.top + region.height * y / 3,
                region.left + region.width * (x + 1) / 3, region.top + region.height * (y + 1) / 3)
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
            region.left + x * region.width / sizeW,
            region.top + y * region.height / sizeH,
            region.left + ((right * region.width + sizeW - 1) / sizeW),
            region.top + ((bottom * region.height + sizeH - 1) / sizeH)
        )
    }
}

internal interface SnapshotSource {
    fun displayState(): DisplayState
    fun windowSize(): Pair<Int, Int>
    fun captureFrame(): Pair<PixelImage, DisplayState>
    fun captureFrameWithTree(): Pair<PixelImage, DisplayState> = captureFrame()
    fun dumpHierarchy(): ParsedHierarchy
    fun currentActivity(): String
    fun keyboardVisible(): Boolean? = null
}

internal class SnapshotStore(
    private val renderer: ImageRenderer,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) }
) {
    companion object {
        const val TTL_MS = 120_000L
        const val CAPACITY = 4
        const val MAX_TOTAL_PIXELS = 32_000_000L
        const val STABLE_MAX_MS = 3_000L
    }

    private val rng = SecureRandom()
    private val views = LinkedHashMap<String, SnapshotView>(8, 0.75f, false)

    fun clear() {
        views.clear()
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
        quality: String = Vision.DEFAULT_QUALITY,
        annotateView: Boolean? = null,
        regionLabel: String? = null,
        regionBox: Box? = null,
        snapshotId: String? = null,
        waitMs: Int? = null,
        includeUi: Boolean? = null,
        grid: Boolean = false,
        waitStable: Boolean = false
    ): FramePayload {
        val profile = Vision.PROFILES[quality] ?: throw IllegalArgumentException("unknown quality $quality")
        var stable: Boolean? = null
        var waitedMs: Int? = null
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
            if (waitStable) {
                val budgetMs = min(STABLE_MAX_MS, (waitMs ?: 1500).toLong())
                val start = clockMs()
                val deadline = start + budgetMs
                val initial = min(budgetMs, 250L)
                if (initial > 0) sleeper(initial)
                var pair = source.captureFrame()
                var curFrame = pair.first
                var curState = pair.second
                stable = false
                for (probe in 0 until 3) {
                    val remaining = deadline - clockMs()
                    if (remaining <= 150L) break
                    sleeper(min(280L, remaining - 100L))
                    if (clockMs() >= deadline) break
                    pair = source.captureFrame()
                    val same = pair.second == curState && !Vision.changed(curFrame, pair.first, region = regionBox)
                    curFrame = pair.first
                    curState = pair.second
                    if (same) {
                        stable = true
                        break
                    }
                }
                waitedMs = (clockMs() - start).toInt()
                frame = curFrame
                state = curState
            } else {
                if (waitMs != null && waitMs > 0) sleeper(waitMs.toLong())
                val pair = source.captureFrameWithTree()
                frame = pair.first
                state = pair.second
            }
            expiresMs = clockMs() + TTL_MS
            val tree = try {
                source.dumpHierarchy()
            } catch (e: Exception) {
                // A permitted screenshot can still have a protected or unavailable tree.
                if (includeUi == true) throw e
                null
            }
            val masks = LinkedHashSet<Box>()
            val ui = tree?.let {
                if (source.displayState() != state) throw VisionError("foreground_changed_during_inspection")
                for (n in it.root.iter()) {
                    if (n.attr("password") != "true") continue
                    if (n.bounds.area <= 0) throw VisionError("cannot_mask_password")
                    masks.add(n.bounds)
                }
                SnapshotUi(it.root, source.currentActivity(), source.keyboardVisible(),
                    UiEngine.controls(it.root, frame.width, frame.height))
            }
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
        if (includeUi == true && ui == null) throw VisionError("snapshot_ui_unavailable")
        val controls = if (box == parent.region) parent.controls else ui?.controls.orEmpty().filter {
            it.box.centerX in box.left until box.right && it.box.centerY in box.top until box.bottom
        }.take(UiEngine.TARGET_LIMIT)
        val drawLabels = annotateView ?: (!grid && controls.isEmpty())
        val details = if (ui != null && (includeUi ?: (!grid && annotateView != false))) {
            UiEngine.summary(state.pkg, ui.activity, ui.keyboard, ui.root, box, controls)
        } else null
        val fullBox = Box(0, 0, frame.width, frame.height)
        val safe = if (masks.isEmpty()) frame else frame.copy().also { copy ->
            for (m in masks) copy.fillRect(m, 0xff000000.toInt())
        }
        val zoom = (regionLabel != null || regionBox != null) && box != fullBox
        val scale = profile.limit?.let {
            min(if (zoom) 4.0 else 1.0, it.toDouble() / max(box.width, box.height))
        } ?: 1.0
        val proposals = if (drawLabels) Vision.propose(safe, box, controls, renderer) else null
        val output = renderer.render(safe, box, max(1, (box.width * scale).roundToInt()),
            max(1, (box.height * scale).roundToInt()), proposals, grid, profile.jpegQuality,
            if (quality == "tiny") Vision.DEFAULT_TINY_MAX_BYTES else null)
        val labels = output.labels
        val rawBytes = output.bytes
        val mime = if (profile.jpegQuality == null) "image/png" else "image/jpeg"
        if (expiresMs <= clockMs()) {
            throw VisionError("snapshot_expired", "snapshot expired")
        }
        val sid = newId()
        views[sid] = SnapshotView(frame, state, expiresMs, box, output.width, output.height, labels, ui, masks)
        while (views.size > CAPACITY || views.values.map { it.frame }.distinct().sumOf { it.width.toLong() * it.height } > MAX_TOTAL_PIXELS) {
            val eldest = views.keys.firstOrNull() ?: break
            views.remove(eldest)
        }
        val meta = jObj(
            "snapshot_id" to sid,
            "size" to jArr(output.width, output.height),
            "source" to box.toJsonArray()
        )
        if (details != null) meta.put("ui", details)
        if (labels.isNotEmpty()) {
            val labelObj = JObj()
            for (l in labels) labelObj.put(l.label, l.imageBox.toJsonArray())
            meta.put("labels", labelObj)
        }
        if (grid) {
            meta.put("coord_grid", "norm1000")
            meta.put("native_size", jArr(frame.width, frame.height))
        }
        if (stable != null) {
            meta.put("stable", stable)
            meta.put("waited_ms", waitedMs)
        }
        val b64 = Base64.getEncoder().encodeToString(rawBytes)
        return FramePayload(meta, mime, b64)
    }

    fun validate(
        source: SnapshotSource,
        view: SnapshotView,
        points: List<Pair<Int, Int>>,
        target: Box? = null,
        strict: Boolean = true,
        kind: Char? = null
    ) {
        val (current, state) = if (kind == 'T') source.captureFrameWithTree() else source.captureFrame()
        if (state != view.state || current.width != view.frame.width || current.height != view.frame.height ||
            (strict && Vision.changed(view.frame, current, local = false))
        ) {
            throw VisionError("screen_changed", "screen changed")
        }
        if (kind == 'T') {
            val now = runCatching {
                UiEngine.controls(source.dumpHierarchy().root, current.width, current.height)
                    .associateBy { it.box }
            }.getOrElse {
                throw VisionError("cannot_verify_control", "cannot verify control")
            }
            val matches = view.controls.filter { it.box == target }
            if (matches.size != 1 || now[matches[0].box]?.signatures != matches[0].signatures) {
                throw VisionError("control_changed", "control changed")
            }
        }
        val checkPixels = strict || kind == 'V'
        if (checkPixels && target != null &&
            Vision.changed(view.frame.crop(target), current.crop(target), local = true)
        ) {
            throw VisionError("target_changed", "target changed")
        }
        if (checkPixels) {
            for ((x, y) in points) {
                val patch = Box(max(0, x - 28), max(0, y - 28), min(current.width, x + 29), min(current.height, y + 29))
                if (Vision.changed(view.frame.crop(patch), current.crop(patch), local = true)) {
                    throw VisionError("touch_area_changed", "touch area changed")
                }
            }
        }
        val (w, h) = source.windowSize()
        if (w != current.width || h != current.height || source.displayState() != view.state || view.expiresMs <= clockMs()) {
            throw VisionError("expired_snapshot_or_display_changed", "expired snapshot or display changed")
        }
    }

    fun resolve(
        source: SnapshotSource,
        points: List<Pair<Int, Int>>,
        snapshotId: String? = null,
        targetId: String? = null,
        strictSnapshot: Boolean = false
    ): List<Pair<Int, Int>> {
        if (snapshotId == null) {
            if (targetId != null || strictSnapshot) {
                throw VisionError("invalid_snapshot_target", "target or strict mode requires snapshot")
            }
            val (w, h) = source.windowSize()
            return points.map { (x, y) ->
                if (x !in 0 until w || y !in 0 until h) throw VisionError("pixel_outside_image", "pixel outside image")
                x to y
            }
        }
        val view = get(snapshotId)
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
        val checks = ArrayList(resolved)
        if (resolved.size == 2) {
            val (x, y) = resolved[0]
            val (tx, ty) = resolved[1]
            for (i in 1..3) {
                checks.add((x + (tx - x) * i / 4) to (y + (ty - y) * i / 4))
            }
        }
        validate(
            source, view, checks, box,
            strict = strictSnapshot,
            kind = targetId?.firstOrNull()
        )
        return resolved
    }
}
