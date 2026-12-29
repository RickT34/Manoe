package io.manoe.agent

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min

internal class AndroidRenderer : ImageRenderer {
    private fun toBitmap(img: PixelImage): Bitmap {
        val bmp = Bitmap.createBitmap(img.width, img.height, Bitmap.Config.ARGB_8888)
        bmp.setPixels(img.pixels, 0, img.width, 0, 0, img.width, img.height)
        return bmp
    }

    private fun copyBack(bmp: Bitmap, target: PixelImage) {
        bmp.getPixels(target.pixels, 0, target.width, 0, 0, target.width, target.height)
    }

    override fun resize(image: PixelImage, targetW: Int, targetH: Int): PixelImage {
        val w = max(1, targetW)
        val h = max(1, targetH)
        if (w == image.width && h == image.height) return image.copy()
        val src = toBitmap(image)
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

    override fun annotate(image: PixelImage, region: Box, proposals: List<Proposal>,
                          fullFrame: Boolean): List<AnnotatedLabel> {
        val bmp = toBitmap(image)
        return try {
            paintLabels(bmp, region, proposals, fullFrame).also { copyBack(bmp, image) }
        } finally { bmp.recycle() }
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
        return placed.map { it.first }
    }

    override fun drawGrid(
        image: PixelImage,
        region: Box,
        fullWidth: Int,
        fullHeight: Int,
        subtle: Boolean
    ) {
        val bmp = toBitmap(image)
        try {
            paintGrid(bmp, region, fullWidth, fullHeight, subtle)
            copyBack(bmp, image)
        } finally { bmp.recycle() }
    }

    private fun paintGrid(bmp: Bitmap, region: Box, fullWidth: Int, fullHeight: Int, subtle: Boolean) {
        val w = bmp.width
        val h = bmp.height
        if (w < 32 || h < 32 || region.width <= 0 || region.height <= 0 || fullWidth <= 0 || fullHeight <= 0) return
        val canvas = Canvas(bmp)
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (subtle) Color.argb(72, 0, 200, 170) else Color.argb(130, 0, 229, 189)
            strokeWidth = 1f
        }
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (subtle) Color.argb(160, 7, 24, 35) else Color.argb(195, 7, 24, 35)
            style = Paint.Style.FILL
        }
        val fontSize = max(9f, min(18f, max(w, h) / (if (subtle) 95f else 85f)))
        val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (subtle) Color.argb(230, 0, 229, 189) else Color.argb(255, 0, 229, 189)
            textSize = fontSize
            typeface = Typeface.MONOSPACE
        }
        val fm = fgPaint.fontMetrics
        val textH = (fm.descent - fm.ascent).toInt() + 2
        val step = if (subtle) 200 else 100
        for (n in step until 1000 step step) {
            val nx = n * (fullWidth - 1) / 1000.0
            if (nx >= region.left && nx <= region.right) {
                val px = ((nx - region.left) * w / region.width).toFloat()
                canvas.drawLine(px, 0f, px, h.toFloat(), linePaint)
                val label = n.toString()
                val tw = fgPaint.measureText(label) + 4f
                val lx = (px - tw / 2f).coerceIn(0f, max(0f, w - tw))
                canvas.drawRect(lx, 0f, lx + tw, textH.toFloat(), bgPaint)
                canvas.drawText(label, lx + 2f, -fm.ascent + 1f, fgPaint)
            }
            val ny = n * (fullHeight - 1) / 1000.0
            if (ny >= region.top && ny <= region.bottom) {
                val py = ((ny - region.top) * h / region.height).toFloat()
                canvas.drawLine(0f, py, w.toFloat(), py, linePaint)
                val label = n.toString()
                val tw = fgPaint.measureText(label) + 4f
                val ly = (py - textH / 2f).coerceIn(0f, max(0f, h - textH.toFloat()))
                canvas.drawRect(0f, ly, tw, ly + textH, bgPaint)
                canvas.drawText(label, 2f, ly - fm.ascent + 1f, fgPaint)
            }
        }
    }

    override fun encodeJpeg(image: PixelImage, quality: Int): ByteArray {
        val bmp = toBitmap(image)
        try {
            bmp.setHasAlpha(false)
            val out = ByteArrayOutputStream(16_384)
            check(bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(10, 100), out))
            return out.toByteArray()
        } finally {
            bmp.recycle()
        }
    }

    override fun render(image: PixelImage, region: Box, width: Int, height: Int,
                        proposals: List<Proposal>?, grid: Boolean, jpegQuality: Int?, maxBytes: Int?): RenderedFrame {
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
            val labels = proposals?.let { paintLabels(bmp, region, it, full) }.orEmpty()
            if (grid) paintGrid(bmp, region, image.width, image.height, Vision.DEFAULT_SUBTLE_GRID)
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
            for (q in listOf(42, 34, 26, 20)) {
                if (q >= jpegQuality) continue
                result = encode(bmp, q)
                if (result.bytes.size <= maxBytes) return result
            }
            for (scale in listOf(0.8, 0.65, 0.5)) {
                val scaled = Bitmap.createScaledBitmap(bmp, max(64, (width * scale).toInt()),
                    max(64, (height * scale).toInt()), true)
                try {
                    for (q in listOf(32, 24, 18)) {
                        result = encode(scaled, q)
                        if (result.bytes.size <= maxBytes) return result
                    }
                } finally { if (scaled !== bmp) scaled.recycle() }
            }
            return result
        } finally { bmp.recycle() }
    }

    override fun encodePng(image: PixelImage): ByteArray {
        val bmp = toBitmap(image)
        try {
            bmp.setHasAlpha(false)
            val out = ByteArrayOutputStream(65_536)
            check(bmp.compress(Bitmap.CompressFormat.PNG, 100, out))
            return out.toByteArray()
        } finally {
            bmp.recycle()
        }
    }
}
