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
import kotlin.math.roundToInt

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

    override fun annotate(
        image: PixelImage,
        region: Box,
        proposals: List<Proposal>,
        fullFrame: Boolean
    ): List<AnnotatedLabel> {
        val bmp = toBitmap(image)
        try {
            val canvas = Canvas(bmp)
            val fontSize = max(11f, min(26f, max(image.width, image.height) / 75f))
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xff071823.toInt()
                textSize = fontSize
                typeface = Typeface.MONOSPACE
                isFakeBoldText = true
            }
            val boundsRect = Rect()
            val placed = Vision.computeLabels(image.width, image.height, region, proposals, fullFrame) { label ->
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
            copyBack(bmp, image)
            val labels = placed.map { it.first }
            Vision.drawVisualCenters(image, region, labels)
            return labels
        } finally {
            bmp.recycle()
        }
    }

    override fun drawGrid(
        image: PixelImage,
        region: Box,
        fullWidth: Int,
        fullHeight: Int,
        subtle: Boolean
    ) {
        val w = image.width
        val h = image.height
        if (w < 32 || h < 32 || region.width <= 0 || region.height <= 0 || fullWidth <= 0 || fullHeight <= 0) return
        val bmp = toBitmap(image)
        try {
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
            val stepX = Vision.gridStep(region.width, fullWidth)
            val stepY = Vision.gridStep(region.height, fullHeight)
            var labelRight = 0f
            for (n in stepX until 1000 step stepX) {
                val nx = (n * (fullWidth - 1) / 1000.0).roundToInt()
                if (nx in region.left until region.right) {
                    val px = (nx - region.left + 0.5f) * w / region.width
                    canvas.drawLine(px, 0f, px, h.toFloat(), linePaint)
                    val label = n.toString()
                    val tw = fgPaint.measureText(label) + 4f
                    val lx = (px - tw / 2f).coerceIn(0f, max(0f, w - tw))
                    if (lx < labelRight) continue
                    labelRight = lx + tw + 2f
                    canvas.drawRect(lx, 0f, lx + tw, textH.toFloat(), bgPaint)
                    canvas.drawText(label, lx + 2f, -fm.ascent + 1f, fgPaint)
                }
            }
            var labelBottom = textH.toFloat()
            for (n in stepY until 1000 step stepY) {
                val ny = (n * (fullHeight - 1) / 1000.0).roundToInt()
                if (ny in region.top until region.bottom) {
                    val py = (ny - region.top + 0.5f) * h / region.height
                    canvas.drawLine(0f, py, w.toFloat(), py, linePaint)
                    val label = n.toString()
                    val tw = fgPaint.measureText(label) + 4f
                    val ly = (py - textH / 2f).coerceIn(0f, max(0f, h - textH.toFloat()))
                    if (ly < labelBottom) continue
                    labelBottom = ly + textH + 2f
                    canvas.drawRect(0f, ly, tw, ly + textH, bgPaint)
                    canvas.drawText(label, 2f, ly - fm.ascent + 1f, fgPaint)
                }
            }
            copyBack(bmp, image)
        } finally {
            bmp.recycle()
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

    override fun encodeJpegBudget(image: PixelImage, level: Int, maxBytes: Int?): Pair<PixelImage, ByteArray> {
        val baseBmp = toBitmap(image)
        try {
            baseBmp.setHasAlpha(false)
            fun compressBmp(bmp: Bitmap, q: Int): ByteArray {
                val out = ByteArrayOutputStream(16_384)
                check(bmp.compress(Bitmap.CompressFormat.JPEG, q.coerceIn(10, 100), out))
                return out.toByteArray()
            }
            var data = compressBmp(baseBmp, level)
            if (maxBytes == null || data.size <= maxBytes) return image to data
            for (q in listOf(42, 34, 26, 20).filter { it < level }) {
                data = compressBmp(baseBmp, q)
                if (data.size <= maxBytes) return image to data
            }
            var finalW = image.width
            var finalH = image.height
            for (scale in listOf(0.8, 0.65, 0.5)) {
                val tw = max(64, (image.width * scale).toInt())
                val th = max(64, (image.height * scale).toInt())
                val scaled = Bitmap.createScaledBitmap(baseBmp, tw, th, true)
                try {
                    scaled.setHasAlpha(false)
                    for (q in listOf(32, 24, 18)) {
                        data = compressBmp(scaled, q)
                        if (data.size <= maxBytes) {
                            val outPixels = IntArray(tw * th)
                            scaled.getPixels(outPixels, 0, tw, 0, 0, tw, th)
                            return PixelImage(tw, th, outPixels) to data
                        }
                    }
                    finalW = tw
                    finalH = th
                } finally {
                    if (scaled !== baseBmp) scaled.recycle()
                }
            }
            val fallback = if (finalW == image.width && finalH == image.height) image else resize(image, finalW, finalH)
            return fallback to data
        } finally {
            baseBmp.recycle()
        }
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
