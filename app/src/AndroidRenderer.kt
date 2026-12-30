package io.manoe.agent

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min

internal class AndroidRenderer : ImageRenderer {
    override fun resize(image: PixelImage, targetW: Int, targetH: Int): PixelImage {
        val w = max(1, targetW)
        val h = max(1, targetH)
        if (w == image.width && h == image.height) return image.copy()
        val src = Bitmap.createBitmap(image.pixels, image.width, image.height, Bitmap.Config.ARGB_8888)
        val scaled = Bitmap.createScaledBitmap(src, w, h, true)
        try {
            val out = IntArray(w * h)
            scaled.getPixels(out, 0, w, 0, 0, w, h)
            return PixelImage(w, h, out)
        } finally {
            if (scaled !== src) scaled.recycle()
            src.recycle()
        }
    }

    private fun paintLabels(bmp: Bitmap, region: Box, proposals: List<Proposal>,
                            fullFrame: Boolean): List<AnnotatedLabel> {
        val canvas = Canvas(bmp)
        val fontSize = max(11f, min(26f, max(bmp.width, bmp.height) / 75f))
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xff071823.toInt()
            textSize = fontSize
            typeface = Typeface.MONOSPACE
            isFakeBoldText = true
        }
        val boundsRect = Rect()
        val placed = Vision.computeLabels(bmp.width, bmp.height, region, proposals, fullFrame) { label ->
            textPaint.getTextBounds(label, 0, label.length, boundsRect)
            max(10, boundsRect.width()) to max(10, boundsRect.height())
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        fun colorFor(kind: Char): Int = when (kind) {
            'T' -> 0xff00e5bd.toInt()
            'V' -> 0xffffd35c.toInt()
            else -> 0xff80bfff.toInt()
        }
        for ((item, _) in placed) {
            strokePaint.color = colorFor(item.label[0])
            val b = item.imageBox
            canvas.drawRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), strokePaint)
        }
        val fm = textPaint.fontMetrics
        for ((item, tag) in placed) {
            fillPaint.color = colorFor(item.label[0])
            canvas.drawRect(tag.left.toFloat(), tag.top.toFloat(), tag.right.toFloat(), tag.bottom.toFloat(), fillPaint)
            val baseline = tag.top + (tag.height - fm.ascent - fm.descent) / 2f
            canvas.drawText(item.label, tag.left + 3f, baseline, textPaint)
        }
        for ((item, _) in placed) {
            if (!item.label.startsWith("V")) continue
            val cx = Vision.project(item.nativeBox.centerX, region.left, region.width, bmp.width).toFloat()
            val cy = Vision.project(item.nativeBox.centerY, region.top, region.height, bmp.height).toFloat()
            fillPaint.color = 0xff071823.toInt()
            canvas.drawCircle(cx, cy, 3.2f, fillPaint)
            fillPaint.color = 0xffffd35c.toInt()
            canvas.drawCircle(cx, cy, 2.0f, fillPaint)
        }
        return placed.map { it.first }
    }

    private fun paintTap(bmp: Bitmap, region: Box, x: Int, y: Int) {
        if (x !in region.left until region.right || y !in region.top until region.bottom) return
        val cx = Vision.project(x, region.left, region.width, bmp.width).toFloat()
        val cy = Vision.project(y, region.top, region.height, bmp.height).toFloat()
        val radius = (max(bmp.width, bmp.height) / 64).coerceIn(9, 24).toFloat()
        val arm = radius + 5f
        val canvas = Canvas(bmp)
        val casing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xff170b1d.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 5.2f
            strokeCap = Paint.Cap.ROUND
        }
        val accent = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xffff2d95.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 2.8f
            strokeCap = Paint.Cap.ROUND
        }
        canvas.drawCircle(cx, cy, radius, casing)
        canvas.drawLine(cx - arm, cy, cx + arm, cy, casing)
        canvas.drawLine(cx, cy - arm, cx, cy + arm, casing)
        canvas.drawCircle(cx, cy, radius, accent)
        canvas.drawLine(cx - arm + 1f, cy, cx + arm - 1f, cy, accent)
        canvas.drawLine(cx, cy - arm + 1f, cx, cy + arm - 1f, accent)
    }

    private fun paintRuler(bmp: Bitmap, area: Box) {
        if (bmp.width < 80 || bmp.height < 56) return
        val canvas = Canvas(bmp)
        val font = (max(bmp.width, bmp.height) / 64f).coerceIn(12f, 21f)
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = font
            typeface = Typeface.MONOSPACE
            textAlign = Paint.Align.CENTER
        }
        val line = Paint().apply { strokeWidth = 1f }
        fun label(value: Int, x: Float, y: Float) {
            val number = value.toString()
            text.style = Paint.Style.STROKE
            text.strokeWidth = 3f
            text.color = 0xe0101822.toInt()
            canvas.drawText(number, x, y, text)
            text.style = Paint.Style.FILL
            text.color = 0xffffffff.toInt()
            canvas.drawText(number, x, y, text)
        }
        val margin = text.measureText(max(area.right, area.bottom).toString()) / 2 + 4
        fun ticks(start: Int, span: Int, pixels: Int, padding: Float, draw: (Int, Float) -> Unit) {
            val spacing = max(2 * margin + 6, 3 * font)
            val step = sequenceOf(1, 2, 5, 10, 20, 50, 100, 200, 500, 1000, 2000, 5000)
                .firstOrNull { it * pixels.toFloat() / span >= spacing } ?: return
            val first = (start + step - 1) / step * step
            for (value in first until start + span step step) {
                val pos = (value - start + 0.5f) * pixels / span
                if (pos in padding..(pixels - padding)) draw(value, pos)
            }
        }
        val w = bmp.width.toFloat()
        val h = bmp.height.toFloat()
        line.color = 0x6590a4ae
        ticks(area.left, area.width, bmp.width, 2 * margin + 2) { value, x ->
            canvas.drawLine(x, font + 5, x, h - font - 5, line)
            label(value, x, font + 1)
            label(value, x, h - 4)
        }
        val dualY = w >= 4 * margin + 12
        ticks(area.top, area.height, bmp.height, font + 6) { value, y ->
            if (dualY) {
                canvas.drawLine(2 * margin, y, w - 2 * margin, y, line)
                label(value, margin, y + font / 3)
                label(value, w - margin, y + font / 3)
            } else if (w > 2 * margin + 6) {
                canvas.drawLine(2 * margin, y, w - 4, y, line)
                label(value, margin, y + font / 3)
            }
        }
    }

    override fun render(
        image: PixelImage,
        region: Box,
        width: Int,
        height: Int,
        proposals: List<Proposal>?,
        jpegQuality: Int?,
        maxBytes: Int?,
        tap: Pair<Int, Int>?,
        ruler: Box?
    ): RenderedFrame {
        val full = region == Box(0, 0, image.width, image.height)
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            if (width == region.width && height == region.height) {
                bmp.setPixels(image.pixels, region.top * image.width + region.left, image.width, 0, 0, width, height)
            } else {
                val src = Bitmap.createBitmap(image.pixels, region.top * image.width + region.left,
                    image.width, region.width, region.height, Bitmap.Config.ARGB_8888)
                try {
                    Canvas(bmp).drawBitmap(src, null, Rect(0, 0, width, height), Paint(Paint.FILTER_BITMAP_FLAG))
                } finally { src.recycle() }
            }
            bmp.setHasAlpha(false)
            if (ruler != null) paintRuler(bmp, ruler)
            val labels = proposals?.let { paintLabels(bmp, region, it, full) }.orEmpty()
            if (tap != null) paintTap(bmp, region, tap.first, tap.second)
            val out = ByteArrayOutputStream(16_384)
            fun encode(source: Bitmap, quality: Int): RenderedFrame {
                out.reset()
                val format = if (jpegQuality == null) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                check(source.compress(format, quality, out))
                return RenderedFrame(source.width, source.height, out.toByteArray(),
                    labels.scaledLabels(width, height, source.width, source.height))
            }
            var result = encode(bmp, jpegQuality ?: 100)
            if (jpegQuality == null || maxBytes == null || result.bytes.size <= maxBytes) return result
            for (q in Vision.BUDGET_QUALITIES) {
                if (q >= jpegQuality) continue
                result = encode(bmp, q)
                if (result.bytes.size <= maxBytes) return result
            }
            for (scale in Vision.BUDGET_SCALES) {
                val scaled = Bitmap.createScaledBitmap(bmp, max(64, (width * scale).toInt()),
                    max(64, (height * scale).toInt()), true)
                try {
                    for (q in Vision.BUDGET_SCALED_QUALITIES) {
                        result = encode(scaled, q)
                        if (result.bytes.size <= maxBytes) return result
                    }
                } finally { if (scaled !== bmp) scaled.recycle() }
            }
            return result
        } finally { bmp.recycle() }
    }
}
