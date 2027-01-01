package io.manoe.agent.core.device.vision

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

internal data class Proposal(val kind: String, val nativeBox: Box, val id: String)
internal data class AnnotatedLabel(val label: String, val nativeBox: Box, val imageBox: Box)

internal data class RenderedFrame(val width: Int, val height: Int, val bytes: ByteArray,
                                  val labels: List<AnnotatedLabel>)

internal interface ImageRenderer {
    fun render(
        image: PixelImage,
        region: Box,
        width: Int,
        height: Int,
        proposals: List<Proposal>?,
        jpegQuality: Int,
        tap: Pair<Int, Int>? = null,
        ruler: Box? = null
    ): RenderedFrame

    fun resize(image: PixelImage, targetW: Int, targetH: Int): PixelImage =
        image.resizeBilinear(targetW, targetH)
}

internal object Vision {
    const val LIMIT = 24
    const val STANDARD_LONG_EDGE = 1280
    const val STANDARD_JPEG_QUALITY = 80
    const val AUTO_LABEL_MAX_CONTROLS = 2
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

    fun contours(image: PixelImage, renderer: ImageRenderer? = null): List<Box> =
        detect(image, renderer, buttonsFirst = false)

    private fun detect(image: PixelImage, renderer: ImageRenderer?, buttonsFirst: Boolean): List<Box> {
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
        val stack = gray // Flood fill starts after the last grayscale read.
        val edges = components(image, reduced, dilated, stack, filled = false)
        if (!buttonsFirst) return edges

        // Dilation can join neighbouring buttons. Recover their separate interiors
        // before the larger contour can suppress them during overlap removal.
        dilated.fill(1)
        val buttons = components(image, reduced, dilated, stack, filled = true)
        // Tiny edge-only patches often correspond to individual words or glyphs.
        val minSide = min(image.width, image.height) * 0.055
        return buttons.sortedByDescending { it.area } +
            edges.filter { min(it.width, it.height) >= minSide }.sortedByDescending { it.area }
    }

    private fun components(
        image: PixelImage, reduced: PixelImage, mask: ByteArray, stack: IntArray, filled: Boolean
    ): List<Box> {
        val w = reduced.width
        val h = reduced.height
        val pixels = reduced.pixels
        val results = ArrayList<Box>()
        val minSide = max(7.0, min(w, h) * (if (filled) 0.045 else 0.025))
        val maxArea = w * h * (if (filled) 0.075 else 0.3)
        var topIdx = 0
        fun visit(p: Int, next: Int) {
            if (mask[next].toInt() == 0 || (filled && different(pixels[p], pixels[next]))) return
            mask[next] = 0
            stack[topIdx++] = next
        }
        for (i in mask.indices) {
            if (mask[i].toInt() == 0) continue
            mask[i] = 0
            stack[topIdx++] = i
            var count = 0
            var left = i % w
            var right = left
            val top = i / w
            var bottom = top
            while (topIdx > 0) {
                val p = stack[--topIdx]
                count++
                val x = p % w
                val y = p / w
                if (x < left) left = x
                if (x > right) right = x
                if (y > bottom) bottom = y
                if (x > 0) visit(p, p - 1)
                if (x + 1 < w) visit(p, p + 1)
                if (y > 0) visit(p, p - w)
                if (y + 1 < h) visit(p, p + w)
            }
            val bw = right - left + 1
            val bh = bottom - top + 1
            val ratio = bw.toDouble() / bh.toDouble()
            if (min(bw, bh) < minSide || ratio < 0.25 || ratio > 9.0) continue
            if (bw.toDouble() * bh.toDouble() > maxArea) continue
            if (filled) {
                if (ratio < 1.35 || count < bw * bh * 0.60 ||
                    left == 0 || top < 2 || right == w - 1 || bottom >= h - 2) continue
                // Reject background patches surrounded by thin strokes or text.
                // Compare both rims to their surroundings, outside the glyphs.
                var contrast = 0
                for (x in left..right) {
                    if (hasRim(pixels, top * w + x, -w) && hasRim(pixels, bottom * w + x, w)) contrast++
                }
                if (contrast * 2 < bw) continue
            }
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

    // Look past antialiasing, but accept a strong single-pixel gap between buttons.
    private fun hasRim(pixels: IntArray, index: Int, step: Int): Boolean {
        val inside = pixels[index - step]
        return different(inside, pixels[index + step * 2], 48) || different(inside, pixels[index + step], 96)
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
        return ui != null && sparseControls(screen, ui.controls) && hasLargeSurface(screen, ui)
    }

    fun hasLargeSurface(screen: Box, ui: SnapshotUi): Boolean {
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
        for (c in detect(cropped, renderer, buttonsFirst = true)) {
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

    private fun different(a: Int, b: Int, threshold: Int = 24): Boolean = a != b && (
        abs((a and 255) - (b and 255)) >= threshold ||
        abs(((a ushr 8) and 255) - ((b ushr 8) and 255)) >= threshold ||
        abs(((a ushr 16) and 255) - ((b ushr 16) and 255)) >= threshold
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

}
