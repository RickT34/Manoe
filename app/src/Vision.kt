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
               grid: Boolean, jpegQuality: Int?, maxBytes: Int?, tap: Pair<Int, Int>? = null): RenderedFrame {
        val full = region == Box(0, 0, image.width, image.height)
        var output = if (full) image else image.crop(region)
        if (width != output.width || height != output.height) output = resize(output, width, height)
        else if (full && (proposals != null || grid || tap != null)) output = output.copy()
        val labels = proposals?.let { annotate(output, region, it, full) }.orEmpty()
        if (grid) drawGrid(output, region, image.width, image.height, Vision.DEFAULT_SUBTLE_GRID)
        if (tap != null) Vision.drawTap(output, region, tap.first, tap.second)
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
    const val DEFAULT_QUALITY = "low"
    const val DEFAULT_TINY_MAX_BYTES = 9500
    const val DEFAULT_SUBTLE_GRID = true
    val PROFILES: Map<String, QualityProfile> = mapOf(
        "tiny" to QualityProfile(512, 50),
        "low" to QualityProfile(768, 70),
        "standard" to QualityProfile(1280, 80),
        "high" to QualityProfile(1920, 90),
        "original" to QualityProfile(null, null)
    )

    fun gridStep(span: Int, full: Int): Int = when {
        span < full * 0.30 -> 25
        span < full * 0.60 -> 50
        else -> 100
    }

    // Project the native pixel center, including when a small region is enlarged.
    internal fun project(pixel: Int, start: Int, span: Int, size: Int): Int =
        ((pixel - start) * 2 + 1) * size / (2 * span)

    fun drawVisualCenters(image: PixelImage, region: Box, labels: List<AnnotatedLabel>) {
        for (label in labels) {
            if (!label.label.startsWith("V")) continue
            val x = project(label.nativeBox.centerX, region.left, region.width, image.width)
            val y = project(label.nativeBox.centerY, region.top, region.height, image.height)
            for (dy in -3..3) for (dx in -3..3) {
                val d = dx * dx + dy * dy
                if (d <= 10 && x + dx in 0 until image.width && y + dy in 0 until image.height) {
                    image.pixels[(y + dy) * image.width + x + dx] =
                        if (d <= 4) 0xffffd35c.toInt() else 0xff071823.toInt()
                }
            }
        }
    }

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
        // 3x3 FIND_EDGES kernel matching Pillow's ImageFilter.FIND_EDGES, excluding 2px border.
        for (y in 2 until h - 2) {
            val row = y * w
            for (x in 2 until w - 2) {
                val idx = row + x
                val sum = 8 * gray[idx] -
                    gray[idx - w - 1] - gray[idx - w] - gray[idx - w + 1] -
                    gray[idx - 1] - gray[idx + 1] -
                    gray[idx + w - 1] - gray[idx + w] - gray[idx + w + 1]
                // The two-pixel border leaves room to dilate each edge in place.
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

    // Tap feedback only. Stability polling and strict snapshot checks keep their own thresholds.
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
            // Sample every other pixel and require a changed neighbor to reject isolated noise.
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

        // Merge neighboring tiles before thresholding so digits straddling a boundary still count.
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

private class LastTap(
    val x: Int, val y: Int, val screen: TargetScreen, val baseline: SnapshotView?, val timeMs: Long
) {
    fun coordinates(): JObj {
        fun norm(pixel: Int, size: Int) = (pixel * 1000.0 / max(1, size - 1)).roundToInt()
        return jObj(
            "tapped_native" to jArr(x, y),
            "tapped_norm1000" to jArr(norm(x, screen.width), norm(y, screen.height))
        )
    }

    fun feedback(view: SnapshotView): JObj {
        val result = coordinates()
        val before = baseline?.frame ?: return result
        val frame = view.frame
        val patch = Box(max(0, x - 60), max(0, y - 60), min(frame.width, x + 61), min(frame.height, y + 61))
        val global = Vision.changed(before, frame)
        val local = Vision.changed(before.crop(patch), frame.crop(patch), local = true)
        result.put("screen_changed", global)
        result.put("touch_area_changed", local)
        if (!global) {
            val regions = Vision.changedRegions(before, frame, baseline.masks + view.masks)
            if (regions.isNotEmpty()) {
                result.put("regional_change", true)
                val visible = regions.mapNotNull { view.imageBox(it) }.take(4)
                result.put("changed_regions", jArrFromList(visible.map { it.toJsonArray() }))
            } else if (!local) result.put("no_visual_change", true)
        }
        return result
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
    val masks: Set<Box> = emptySet(),
    val controls: List<UiEngine.ControlSignature> = emptyList()
) {
    // Round outwards so cropCoords can recover the entire changed area after JPEG resizing.
    fun imageBox(native: Box): Box? {
        val b = native.intersect(region)
        if (b.area == 0L) return null
        return Box(
            (b.left - region.left) * sizeW / region.width,
            (b.top - region.top) * sizeH / region.height,
            ((b.right - region.left) * sizeW + region.width - 1) / region.width,
            ((b.bottom - region.top) * sizeH + region.height - 1) / region.height
        )
    }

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
        const val TAP_TTL_MS = 8_000L
        const val CAPACITY = 4
        const val MAX_TOTAL_PIXELS = 32_000_000L
        const val STABLE_MAX_MS = 3_000L
    }

    private val rng = SecureRandom()
    private val views = LinkedHashMap<String, SnapshotView>(8, 0.75f, false)
    private var lastTap: LastTap? = null

    fun clear() {
        views.clear()
        lastTap = null
    }

    fun latestView(screen: TargetScreen): SnapshotView? {
        val now = clockMs()
        val state = DisplayState(screen.rotation, screen.pkg)
        // Crops inherit their parent's expiry, even when inserted after a newer capture.
        return views.values.reversed().filter {
            it.state == state && it.expiresMs > now && it.frame.width == screen.width && it.frame.height == screen.height
        }.maxByOrNull { it.expiresMs }
    }

    fun recordTap(point: Pair<Int, Int>, screen: TargetScreen, baseline: SnapshotView?): JObj {
        val tap = LastTap(point.first, point.second, screen, baseline, clockMs())
        lastTap = tap
        return tap.coordinates()
    }

    private fun capture(source: SnapshotSource, withTree: Boolean = false): Pair<PixelImage, DisplayState> {
        val pair = if (withTree) source.captureFrameWithTree() else source.captureFrame()
        val (frame, state) = pair
        val tap = lastTap ?: return pair
        val screen = tap.screen
        if (clockMs() - tap.timeMs !in 0 until TAP_TTL_MS ||
            state != DisplayState(screen.rotation, screen.pkg) ||
            frame.width != screen.width || frame.height != screen.height
        ) lastTap = null
        return pair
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
        regionLabel: String? = null,
        regionBox: Box? = null,
        snapshotId: String? = null,
        waitMs: Int? = null,
        includeUi: Boolean? = null,
        grid: Boolean = false,
        waitStable: Boolean = false
    ): FramePayload {
        if (quality != null && quality !in Vision.PROFILES) throw IllegalArgumentException("unknown quality $quality")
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
                var pair = capture(source)
                var curFrame = pair.first
                var curState = pair.second
                stable = false
                for (probe in 0 until 3) {
                    val remaining = deadline - clockMs()
                    if (remaining <= 150L) break
                    sleeper(min(280L, remaining - 100L))
                    if (clockMs() >= deadline) break
                    pair = capture(source, withTree = false)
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
                val pair = capture(source, withTree = true)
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
        val candidates = ui?.controls.orEmpty().filter {
            it.box.centerX in box.left until box.right && it.box.centerY in box.top until box.bottom
        }
        val details = if (ui != null && (includeUi ?: (!grid && annotateView != false))) {
            UiEngine.summary(state.pkg, ui.activity, ui.keyboard, ui.root, box, candidates)
        } else null
        // Numbered controls are the leading targets. Keep the same IDs in labels and validation.
        val count = details?.arrOrNull("targets")?.items?.count { (it as JObj).has("target_id") }
            ?: UiEngine.TARGET_LIMIT
        val controls = candidates.take(count)
        val fullBox = Box(0, 0, frame.width, frame.height)
        val visual = Vision.visualSurface(fullBox, ui)
        val drawLabels = annotateView == true
        val effectiveQuality = quality ?: if (visual) "standard" else Vision.DEFAULT_QUALITY
        val profile = Vision.PROFILES.getValue(effectiveQuality)
        val tap = if (snapshotId == null) lastTap else null
        val showTap = drawLabels || grid || (!visual && box == fullBox)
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
            if (effectiveQuality == "tiny") Vision.DEFAULT_TINY_MAX_BYTES else null,
            tap = if (showTap) tap?.let { it.x to it.y } else null)
        val labels = output.labels
        val rawBytes = output.bytes
        val mime = if (profile.jpegQuality == null) "image/png" else "image/jpeg"
        if (expiresMs <= clockMs()) {
            throw VisionError("snapshot_expired", "snapshot expired")
        }
        val sid = newId()
        val view = SnapshotView(frame, state, expiresMs, box, output.width, output.height, labels, ui, masks, controls)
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
        if (tap != null) {
            for ((key, value) in tap.feedback(view).entries) meta.put(key, value)
            lastTap = null
        }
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
        strict: Boolean = false,
        kind: Char? = null
    ) {
        val current = if (strict) {
            val (image, state) = if (kind == 'T') source.captureFrameWithTree() else source.captureFrame()
            if (state != view.state || image.width != view.frame.width || image.height != view.frame.height ||
                Vision.changed(view.frame, image, local = false)) {
                throw VisionError("screen_changed", "screen changed")
            }
            image
        } else null
        fun checkDisplay() {
            val (w, h) = source.windowSize()
            if (w != view.frame.width || h != view.frame.height || source.displayState() != view.state ||
                view.expiresMs <= clockMs()) {
                throw VisionError("expired_snapshot_or_display_changed", "expired snapshot or display changed")
            }
        }
        if (kind == 'T') {
            val now = runCatching {
                UiEngine.controls(source.dumpHierarchy().root, view.frame.width, view.frame.height)
                    .firstOrNull { it.box == target }
            }.getOrElse {
                throw VisionError("cannot_verify_control", "cannot verify control")
            }
            checkDisplay()
            if (now == null || now.signatures != view.controls.singleOrNull { it.box == target }?.signatures) {
                throw VisionError("control_changed", "control changed")
            }
        }
        if (current != null) {
            if (target != null && Vision.changed(view.frame.crop(target), current.crop(target), local = true)) {
                throw VisionError("target_changed", "target changed")
            }
            for ((x, y) in points) {
                val patch = Box(max(0, x - 28), max(0, y - 28), min(current.width, x + 29), min(current.height, y + 29))
                if (Vision.changed(view.frame.crop(patch), current.crop(patch), local = true)) {
                    throw VisionError("touch_area_changed", "touch area changed")
                }
            }
        }
        if (kind != 'T' || strict) checkDisplay()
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
        if (strictSnapshot && resolved.size == 2) {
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
