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
    fun render(
        image: PixelImage,
        region: Box,
        width: Int,
        height: Int,
        proposals: List<Proposal>?,
        jpegQuality: Int?,
        maxBytes: Int?,
        tap: Pair<Int, Int>? = null,
        ruler: Box? = null
    ): RenderedFrame

    fun resize(image: PixelImage, targetW: Int, targetH: Int): PixelImage =
        image.resizeBilinear(targetW, targetH)
}

internal object Vision {
    const val LIMIT = 24
    const val DEFAULT_QUALITY = "low"
    const val DEFAULT_TINY_MAX_BYTES = 9500
    val PROFILES: Map<String, QualityProfile> = mapOf(
        "tiny" to QualityProfile(512, 50),
        "low" to QualityProfile(768, 70),
        "standard" to QualityProfile(1280, 80),
        "high" to QualityProfile(1920, 90),
        "original" to QualityProfile(null, null)
    )
    internal val BUDGET_QUALITIES = intArrayOf(42, 34, 26, 20)
    internal val BUDGET_SCALES = doubleArrayOf(0.8, 0.65, 0.5)
    internal val BUDGET_SCALED_QUALITIES = intArrayOf(32, 24, 18)

    // Project the native pixel center, including when a small region is enlarged.
    internal fun project(pixel: Int, start: Int, span: Int, size: Int): Int =
        ((pixel - start) * 2 + 1) * size / (2 * span)

    fun drawTap(image: PixelImage, region: Box, x: Int, y: Int) {
        if (x !in region.left until region.right || y !in region.top until region.bottom) return
        val cx = project(x, region.left, region.width, image.width)
        val cy = project(y, region.top, region.height, image.height)
        val radius = (max(image.width, image.height) / 64).coerceIn(9, 24)
        val arm = radius + 5
        for (dy in -arm..arm) for (dx in -arm..arm) {
            if (cx + dx !in 0 until image.width || cy + dy !in 0 until image.height) continue
            val ring = abs(Math.hypot(dx.toDouble(), dy.toDouble()) - radius)
            val cross = min(abs(dx), abs(dy))
            val color = when {
                ring <= 1.4 || (cross <= 1 && max(abs(dx), abs(dy)) < arm) -> 0xffff2d95.toInt()
                ring <= 2.6 || cross <= 2 -> 0xff170b1d.toInt()
                else -> continue
            }
            image.pixels[(cy + dy) * image.width + cx + dx] = color
        }
    }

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
        val dilated = ByteArray(w * h)
        // 3x3 FIND_EDGES kernel, excluding 2px border.
        for (y in 2 until h - 2) {
            val row = y * w
            for (x in 2 until w - 2) {
                val idx = row + x
                val sum = 8 * gray[idx] -
                    gray[idx - w - 1] - gray[idx - w] - gray[idx - w + 1] -
                    gray[idx - 1] - gray[idx + 1] -
                    gray[idx + w - 1] - gray[idx + w] - gray[idx + w + 1]
                if (sum > 70) {
                    for (dy in -1..1) {
                        val center = idx + dy * w
                        dilated[center - 1] = 1
                        dilated[center] = 1
                        dilated[center + 1] = 1
                    }
                }
            }
        }
        val results = ArrayList<Box>()
        val stack = gray // Flood fill starts after the last grayscale read.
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

    // Small navigation overlays can be the only accessible controls over a game or WebView.
    private fun sparseControls(region: Box, controls: List<UiEngine.ControlSignature>): Boolean {
        if (controls.isEmpty()) return true
        if (controls.size > 2 || controls.sumOf { it.box.intersect(region).area } > region.area / 10) return false
        return controls.all { control ->
            val item = control.item
            val flags = item.arrOrNull("flags")?.items.orEmpty()
            "editable" !in flags && "checkable" !in flags && !item.strOrNull("class_name").orEmpty().endsWith("EditText") &&
                listOf("text", "description", "hint").all { field ->
                    when (item.strOrNull(field)?.trim()?.lowercase()) {
                        null, "", "back", "navigate up", "close", "返回", "向上导航", "关闭" -> true
                        else -> false
                    }
                }
        }
    }

    // Compare adjacent 3x3-averaged samples on the masked, unannotated frame.
    fun signature(frame: PixelImage): Long {
        val w = frame.width
        val h = frame.height
        val px = frame.pixels
        var bits = 0L
        for (row in 0 until 8) {
            val cy = (2 * row + 1) * h / 16
            var previous = 0
            for (col in 0..8) {
                val cx = (2 * col + 1) * w / 18
                var sum = 0
                var count = 0
                val y0 = max(0, cy - 1)
                val y1 = min(h - 1, cy + 1)
                val x0 = max(0, cx - 1)
                val x1 = min(w - 1, cx + 1)
                for (y in y0..y1) {
                    val base = y * w
                    for (x in x0..x1) {
                        val rgb = px[base + x]
                        sum += ((rgb shr 16) and 255) + ((rgb shr 8) and 255) * 2 + (rgb and 255)
                        count++
                    }
                }
                val brightness = sum / count
                if (col > 0) bits = (bits shl 1) or (if (brightness > previous + 16) 1L else 0L)
                previous = brightness
            }
        }
        return bits
    }

    fun visualSurface(screen: Box, ui: SnapshotUi?): Boolean {
        if (ui == null || !sparseControls(screen, ui.controls)) return false
        return ui.root.iterNodes().any { node ->
            val type = node.attr("class").orEmpty()
            (type.endsWith("SurfaceView") || type.endsWith("TextureView") || type.endsWith("WebView")) &&
                UiEngine.visible(node) && node.bounds.intersect(screen).area * 2 >= screen.area
        }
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
            val columns = (area.width - 1) / step + 1
            val rows = (area.height - 1) / step + 1
            val limit = (columns * rows * 0.018).toInt()
            var diffCount = 0
            var y = area.top
            while (y < area.bottom) {
                val row = y * a.width
                var x = area.left
                while (x < area.right) {
                    if (different(a.pixels[row + x], b.pixels[row + x]) && ++diffCount > limit) return true
                    x += step
                }
                y += step
            }
            return false
        }
        var diffCount = 0
        val limit = (a.pixels.size * 0.035).toInt()
        for (i in a.pixels.indices) {
            if (different(a.pixels[i], b.pixels[i]) && ++diffCount > limit) return true
        }
        return false
    }

    fun changedRegions(a: PixelImage, b: PixelImage, masks: Set<Box> = emptySet()): List<Box> {
        require(a.width == b.width && a.height == b.height)
        val tile = 64
        val columns = (a.width + tile - 1) / tile
        val rows = (a.height + tile - 1) / tile
        val counts = IntArray(columns * rows)
        for (row in 0 until rows) for (col in 0 until columns) {
            val left = col * tile
            val top = row * tile
            val right = min(left + tile, a.width)
            val bottom = min(top + tile, a.height)
            if (masks.any { it.left < right && it.right > left && it.top < bottom && it.bottom > top }) continue
            var count = 0
            for (y in top until bottom step 2) {
                var i = y * a.width + left
                for (x in left until right step 2) {
                    if (different(a.pixels[i], b.pixels[i]) &&
                        ((x + 1 < right && different(a.pixels[i + 1], b.pixels[i + 1])) ||
                         (y + 1 < bottom && different(a.pixels[i + a.width], b.pixels[i + a.width])))) count++
                    i += 2
                }
            }
            if (count >= 4) counts[row * columns + col] = count
        }

        val regions = ArrayList<Pair<Int, Box>>()
        val queue = IntArray(counts.size)
        for (start in counts.indices) {
            if (counts[start] == 0) continue
            var head = 0
            var tail = 0
            var score = 0
            var left = columns
            var right = 0
            var top = rows
            var bottom = 0
            fun enqueue(index: Int) {
                if (counts[index] == 0) return
                score += counts[index]
                counts[index] = 0
                queue[tail++] = index
            }
            enqueue(start)
            while (head < tail) {
                val index = queue[head++]
                val x = index % columns
                val y = index / columns
                left = min(left, x)
                right = max(right, x + 1)
                top = min(top, y)
                bottom = max(bottom, y + 1)
                for (ny in max(0, y - 1)..min(rows - 1, y + 1))
                    for (nx in max(0, x - 1)..min(columns - 1, x + 1)) enqueue(ny * columns + nx)
            }
            if (score >= 16) regions.add(score to Box(left * tile, top * tile,
                min(right * tile, a.width), min(bottom * tile, a.height)))
        }
        return regions.sortedByDescending { it.first }.map { it.second }
    }

    private fun different(a: Int, b: Int): Boolean = a != b && (
        abs((a and 255) - (b and 255)) >= 24 ||
        abs(((a ushr 8) and 255) - ((b ushr 8) and 255)) >= 24 ||
        abs(((a ushr 16) and 255) - ((b ushr 16) and 255)) >= 24
    )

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
            val candidates = mutableListOf(
                l to t,
                (r - tw) to t,
                l to (b - th),
                l to (t - th),
                (r - tw) to (b - th)
            )
            val marker = if (p.kind == "V") {
                val cx = project(n.centerX, x, rw, imageW)
                val cy = project(n.centerY, y, rh, imageH)
                candidates.add(l to (b + 1))
                candidates.add((r + 1) to t)
                Box(cx - 3, cy - 3, cx + 4, cy + 4)
            } else null
            var chosen: Box? = null
            for ((cx, cy) in candidates) {
                val ax = max(0, min(cx, imageW - tw))
                val ay = max(0, min(max(cy, safeTop), imageH - th))
                val tag = Box(ax, ay, ax + tw, ay + th)
                if (used.none { tag.intersect(it).area > 0 }) {
                    if (marker != null && tag.intersect(marker).area > 0) {
                        if (chosen == null) chosen = tag
                        continue
                    }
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
        image: PixelImage,
        level: Int,
        maxBytes: Int?,
        resize: (PixelImage, Int, Int) -> PixelImage,
        encode: (PixelImage, Int) -> ByteArray
    ): Pair<PixelImage, ByteArray> {
        var data = encode(image, level)
        if (maxBytes == null || data.size <= maxBytes) return image to data
        for (q in BUDGET_QUALITIES) {
            if (q >= level) continue
            data = encode(image, q)
            if (data.size <= maxBytes) return image to data
        }
        var current = image
        for (scale in BUDGET_SCALES) {
            val resized = resize(
                image,
                max(64, (image.width * scale).roundToInt()),
                max(64, (image.height * scale).roundToInt())
            )
            for (q in BUDGET_SCALED_QUALITIES) {
                data = encode(resized, q)
                if (data.size <= maxBytes) return resized to data
            }
            current = resized
        }
        return current to data
    }
}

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
    val controls: List<UiEngine.ControlSignature> = emptyList()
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
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) }
) {
    companion object {
        const val TTL_MS = 120_000L
        const val TAP_TTL_MS = 8_000L
        const val CAPACITY = 4
        const val MAX_TOTAL_PIXELS = 12_000_000L
        const val STABLE_MAX_MS = 3_000L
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

    fun batchFrame(id: String?): SnapshotView? {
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
        quality: String? = null,
        annotateView: Boolean? = null,
        showRuler: Boolean? = null,
        regionLabel: String? = null,
        regionBox: Box? = null,
        snapshotId: String? = null,
        waitMs: Int? = null,
        includeUi: Boolean? = null,
        waitStable: Boolean = false,
        harnessProbe: (() -> Unit)? = null
    ): FramePayload {
        if (quality != null && quality !in Vision.PROFILES) throw IllegalArgumentException("unknown quality $quality")
        var stable: Boolean? = null
        var waitedMs: Int? = null
        var captureNs = 0L
        fun captureTimed(withTree: Boolean): CapturedFrame {
            val start = System.nanoTime()
            val captured = capture(source, withTree)
            captureNs += System.nanoTime() - start
            return captured
        }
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
            val captured: CapturedFrame
            if (waitStable) {
                val budgetMs = min(STABLE_MAX_MS, (waitMs ?: 1500).toLong())
                val start = clockMs()
                val deadline = start + budgetMs
                val initial = min(budgetMs, if (harnessProbe != null) 200L else 250L)
                if (initial > 0) sleeper(initial)
                harnessProbe?.invoke()
                var cur = captureTimed(withTree = false)
                var curState = DisplayState(cur.info.rotation, cur.info.effectivePkg)
                stable = false
                for (probe in 0 until (if (harnessProbe != null) 5 else 3)) {
                    val remaining = deadline - clockMs()
                    if (remaining <= 150L) break
                    sleeper(min(if (harnessProbe != null) 200L else 280L, remaining - 100L))
                    harnessProbe?.invoke()
                    if (clockMs() >= deadline) break
                    val next = captureTimed(withTree = false)
                    val nextState = DisplayState(next.info.rotation, next.info.effectivePkg)
                    val same = nextState == curState && !Vision.changed(cur.image, next.image, region = regionBox)
                    cur = next
                    curState = nextState
                    if (same) {
                        stable = true
                        break
                    }
                }
                waitedMs = (clockMs() - start).toInt()
                captured = cur
            } else {
                if (waitMs != null && waitMs > 0) sleeper(waitMs.toLong())
                captured = captureTimed(withTree = true)
            }
            frame = captured.image
            state = DisplayState(captured.info.rotation, captured.info.effectivePkg)
            expiresMs = clockMs() + TTL_MS
            val tree = captured.tree ?: try {
                source.dumpHierarchy()
            } catch (e: Exception) {
                if (includeUi == true) throw e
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
        val candidates = ui?.controls.orEmpty().filter {
            it.box.centerX in box.left until box.right && it.box.centerY in box.top until box.bottom
        }
        val details = if (ui != null && includeUi != false) {
            UiEngine.summary(state.pkg, ui.activity, ui.keyboard, ui.root, box, candidates, ui.truncated)
        } else null
        val count = details?.arrOrNull("targets")?.items?.count { (it as JObj).has("target_id") }
            ?: UiEngine.TARGET_LIMIT
        val controls = candidates.take(count)
        val fullBox = Box(0, 0, frame.width, frame.height)
        val visual = Vision.visualSurface(fullBox, ui)
        val drawLabels = annotateView ?: visual
        val effectiveQuality = quality ?: if (visual) "standard" else Vision.DEFAULT_QUALITY
        val profile = Vision.PROFILES.getValue(effectiveQuality)
        val tap = if (snapshotId == null) lastTap else null
        val feedback = tap?.feedback(frame, masks)
        val missed = feedback?.first?.get("no_visual_change") == true
        val showTap = annotateView == true || (missed && box == fullBox)
        val zoom = (regionLabel != null || regionBox != null) && box != fullBox
        val scale = profile.limit?.let {
            min(if (zoom) 4.0 else 1.0, it.toDouble() / max(box.width, box.height))
        } ?: 1.0
        val proposals = if (drawLabels) Vision.propose(frame, box, controls, renderer) else null
        val ruler = if (showRuler ?: (zoom || visual)) regionBox ?: parent.imageBox(box) else null
        val output = renderer.render(frame, box, max(1, (box.width * scale).roundToInt()),
            max(1, (box.height * scale).roundToInt()), proposals, profile.jpegQuality,
            if (effectiveQuality == "tiny") Vision.DEFAULT_TINY_MAX_BYTES else null,
            tap = if (showTap) tap?.let { it.x to it.y } else null,
            ruler = if (snapshotId != null || zoom || ruler == null) ruler else Box(0, 0,
                max(1, (box.width * scale).roundToInt()), max(1, (box.height * scale).roundToInt())))
        val labels = output.labels
        val rawBytes = output.bytes
        val mime = if (profile.jpegQuality == null) "image/png" else "image/jpeg"
        if (expiresMs <= clockMs()) {
            throw VisionError("snapshot_expired", "snapshot expired")
        }
        val sid = newId()
        val inheritSize = snapshotId != null || zoom
        val view = SnapshotView(frame, state, expiresMs, box,
            if (inheritSize) parent.sizeW else output.width, if (inheritSize) parent.sizeH else output.height,
            labels, ui, masks, controls)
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
        if (inheritSize) {
            meta.put("screen_size", jArr(view.sizeW, view.sizeH))
            meta.put("screen_source", fullBox.toJsonArray())
            meta.put("region", (ruler ?: Box(0, 0, view.sizeW, view.sizeH)).toJsonArray())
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
        if (stable != null) {
            meta.put("stable", stable)
            meta.put("waited_ms", waitedMs)
        }
        val b64 = Base64.getEncoder().encodeToString(rawBytes)
        return FramePayload(meta, mime, b64)
    }

    fun resolve(
        source: SnapshotSource,
        points: List<Pair<Int, Int>>,
        snapshotId: String? = null,
        targetId: String? = null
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
        }
        return resolved
    }
}
