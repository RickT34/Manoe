package io.manoe.agent.hud

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import io.manoe.agent.access.box
import io.manoe.agent.core.device.vision.Box
import io.manoe.agent.ui.kit.Palette
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

private data class TapFx(val x: Float, val y: Float, val label: String, val box: Box?, val startMs: Long, val durationMs: Long = 1350L)
private data class SwipeFx(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val label: String, val startMs: Long, val durationMs: Long = 1400L)
private data class BadgeFx(val label: String, val startMs: Long, val durationMs: Long = 1300L)

// -------------------------------------------------------------------------
// Full-screen 100% pass-through visual canvas (glow border + tap/swipe fx)
// -------------------------------------------------------------------------
internal class HudCanvasView(
    ctx: Context,
    private val hiddenForCapture: () -> Boolean,
    private val statusBarHeight: () -> Int
) : View(ctx) {
    private fun dp(v: Float) = v * resources.displayMetrics.density
    private val taps = ArrayList<TapFx>()
    private val swipes = ArrayList<SwipeFx>()
    private val badges = ArrayList<BadgeFx>()
    private var borderActive = true

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val boxFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val boxStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.2f)
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val tagBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val tagStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.1f)
    }
    private val tagTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.TEXT_PRIMARY
        textSize = dp(12.2f)
        typeface = Typeface.DEFAULT_BOLD
    }
    private val arrowPath = Path()
    private val tmpRect = RectF()
    private val swipeMatrix = Matrix()
    private val swipeGlowShader = LinearGradient(
        0f, 0f, 1f, 0f,
        0x60059669, Palette.EMERALD, Shader.TileMode.CLAMP
    )
    private val swipeCoreShader = LinearGradient(
        0f, 0f, 1f, 0f,
        0x7834D399, 0xFFFFFFFF.toInt(), Shader.TileMode.CLAMP
    )

    fun setBorderActive(active: Boolean) {
        if (borderActive == active) return
        borderActive = active
        postInvalidateOnAnimation()
    }

    fun addTap(x: Float, y: Float, label: String, box: Box?) {
        taps.add(TapFx(x, y, label, box, SystemClock.uptimeMillis()))
        if (taps.size > 6) taps.removeAt(0)
        invalidate()
        postInvalidateOnAnimation()
    }

    fun addSwipe(x1: Float, y1: Float, x2: Float, y2: Float, label: String) {
        swipes.add(SwipeFx(x1, y1, x2, y2, label, SystemClock.uptimeMillis()))
        if (swipes.size > 4) swipes.removeAt(0)
        invalidate()
        postInvalidateOnAnimation()
    }

    fun addToastBadge(label: String) {
        badges.add(BadgeFx(label, SystemClock.uptimeMillis()))
        if (badges.size > 3) badges.removeAt(0)
        invalidate()
        postInvalidateOnAnimation()
    }

    fun clearAll() {
        taps.clear()
        swipes.clear()
        badges.clear()
        borderActive = false
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (hiddenForCapture()) return
        super.onDraw(canvas)
        val now = SystemClock.uptimeMillis()
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // 1. Keep a steady border; only active touch effects need frame callbacks.
        if (borderActive) {
            val baseAlpha = 0.6f
            val outerR = dp(24f)
            // Soft wide outer glow
            borderPaint.color = withAlpha(Palette.EMERALD, (baseAlpha * 38).toInt())
            borderPaint.strokeWidth = dp(14f)
            tmpRect.set(dp(2f), dp(2f), w - dp(2f), h - dp(2f))
            canvas.drawRoundRect(tmpRect, outerR, outerR, borderPaint)
            // Mid glow
            borderPaint.color = withAlpha(Palette.EMERALD, (baseAlpha * 88).toInt())
            borderPaint.strokeWidth = dp(5f)
            tmpRect.set(dp(1.5f), dp(1.5f), w - dp(1.5f), h - dp(1.5f))
            canvas.drawRoundRect(tmpRect, outerR, outerR, borderPaint)
            // Crisp inner hairline
            borderPaint.color = withAlpha(Palette.EMERALD, (baseAlpha * 215).toInt())
            borderPaint.strokeWidth = dp(1.8f)
            tmpRect.set(dp(1f), dp(1f), w - dp(1f), h - dp(1f))
            canvas.drawRoundRect(tmpRect, outerR, outerR, borderPaint)
        }

        // 2. Active tap ripples + target bounding box + micro-tag
        val tapIt = taps.iterator()
        while (tapIt.hasNext()) {
            val fx = tapIt.next()
            val p = (now - fx.startMs).toFloat() / fx.durationMs
            if (p >= 1f) {
                tapIt.remove()
                continue
            }
            val fade = (1f - p * p).coerceIn(0f, 1f)
            val ease = 1f - (1f - p) * (1f - p)

            // Target bounding box highlight (high contrast on both light & dark apps)
            fx.box?.let { b ->
                tmpRect.set(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
                boxFillPaint.color = withAlpha(0xFF059669.toInt(), (fade * 52).toInt())
                canvas.drawRoundRect(tmpRect, dp(10f), dp(10f), boxFillPaint)
                boxStrokePaint.strokeWidth = dp(4.5f)
                boxStrokePaint.color = withAlpha(0xFF062019.toInt(), (fade * 145).toInt())
                canvas.drawRoundRect(tmpRect, dp(10f), dp(10f), boxStrokePaint)
                boxStrokePaint.strokeWidth = dp(2.4f)
                boxStrokePaint.color = withAlpha(Palette.EMERALD, (fade * 245).toInt())
                canvas.drawRoundRect(tmpRect, dp(10f), dp(10f), boxStrokePaint)
            }

            // Expanding outer ripple (with subtle dark contrast halo for light backgrounds)
            val r1 = dp(14f) + dp(46f) * ease
            ringPaint.strokeWidth = dp(5f) * (1f - p * 0.35f)
            ringPaint.color = withAlpha(0xFF062019.toInt(), (fade * 140).toInt())
            canvas.drawCircle(fx.x, fx.y, r1, ringPaint)
            ringPaint.strokeWidth = dp(2.8f) * (1f - p * 0.35f)
            ringPaint.color = withAlpha(Palette.EMERALD, (fade * 245).toInt())
            canvas.drawCircle(fx.x, fx.y, r1, ringPaint)

            // Secondary delayed inner ripple
            val p2 = ((p - 0.14f) / 0.86f).coerceIn(0f, 1f)
            if (p2 > 0f) {
                val ease2 = 1f - (1f - p2) * (1f - p2)
                val r2 = dp(9f) + dp(30f) * ease2
                ringPaint.strokeWidth = dp(2.2f)
                ringPaint.color = withAlpha(0xFF059669.toInt(), ((1f - p2) * 220).toInt())
                canvas.drawCircle(fx.x, fx.y, r2, ringPaint)
            }

            // Precision crosshair + high-contrast center target dot
            dotPaint.color = withAlpha(0xFF062019.toInt(), (fade * 200).toInt())
            canvas.drawCircle(fx.x, fx.y, dp(9.5f), dotPaint)
            dotPaint.color = withAlpha(Palette.EMERALD, (fade * 255).toInt())
            canvas.drawCircle(fx.x, fx.y, dp(6.8f), dotPaint)
            dotPaint.color = withAlpha(0xFFFFFFFF.toInt(), (fade * 255).toInt())
            canvas.drawCircle(fx.x, fx.y, dp(2.8f), dotPaint)

            if (fx.label.isNotEmpty()) {
                drawMicroTag(canvas, fx.label, fx.x, fx.y - dp(38f), w, h, fade)
            }
        }

        // 3. Active swipe trails + directional arrowhead
        val swipeIt = swipes.iterator()
        while (swipeIt.hasNext()) {
            val fx = swipeIt.next()
            val p = (now - fx.startMs).toFloat() / fx.durationMs
            if (p >= 1f) {
                swipeIt.remove()
                continue
            }
            val progress = min(1f, p / 0.55f)
            val ease = 1f - (1f - progress) * (1f - progress)
            val fade = if (p < 0.55f) 1f else ((1f - p) / 0.45f).coerceIn(0f, 1f)
            val cx = fx.x1 + (fx.x2 - fx.x1) * ease
            val cy = fx.y1 + (fx.y2 - fx.y1) * ease

            // High-contrast dark casing + emerald glow + bright core trail (zero per-frame Shader allocs)
            linePaint.shader = null
            linePaint.alpha = (fade * 140).toInt()
            linePaint.color = withAlpha(0xFF062019.toInt(), (fade * 140).toInt())
            linePaint.strokeWidth = dp(10.5f)
            canvas.drawLine(fx.x1, fx.y1, cx, cy, linePaint)

            val dx = cx - fx.x1
            val dy = cy - fx.y1
            val len = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
            val deg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
            swipeMatrix.reset()
            swipeMatrix.postScale(len, 1f)
            swipeMatrix.postRotate(deg)
            swipeMatrix.postTranslate(fx.x1, fx.y1)

            swipeGlowShader.setLocalMatrix(swipeMatrix)
            linePaint.shader = swipeGlowShader
            linePaint.alpha = (fade * 250).toInt()
            linePaint.strokeWidth = dp(6.2f)
            canvas.drawLine(fx.x1, fx.y1, cx, cy, linePaint)

            swipeCoreShader.setLocalMatrix(swipeMatrix)
            linePaint.shader = swipeCoreShader
            linePaint.alpha = (fade * 245).toInt()
            linePaint.strokeWidth = dp(2.4f)
            canvas.drawLine(fx.x1, fx.y1, cx, cy, linePaint)
            linePaint.shader = null
            linePaint.alpha = 255

            // Origin ring
            ringPaint.strokeWidth = dp(2f)
            ringPaint.color = withAlpha(Palette.EMERALD, (fade * 190).toInt())
            canvas.drawCircle(fx.x1, fx.y1, dp(7f), ringPaint)

            // Arrowhead at leading point
            val angle = atan2((fx.y2 - fx.y1).toDouble(), (fx.x2 - fx.x1).toDouble())
            val headLen = dp(15f)
            val spread = 0.52
            arrowPath.reset()
            arrowPath.moveTo(cx, cy)
            arrowPath.lineTo(
                cx - headLen * cos(angle - spread).toFloat(),
                cy - headLen * sin(angle - spread).toFloat()
            )
            arrowPath.lineTo(
                cx - headLen * cos(angle + spread).toFloat(),
                cy - headLen * sin(angle + spread).toFloat()
            )
            arrowPath.close()
            dotPaint.color = withAlpha(Palette.EMERALD, (fade * 245).toInt())
            canvas.drawPath(arrowPath, dotPaint)

            if (fx.label.isNotEmpty()) {
                drawMicroTag(canvas, fx.label, (fx.x1 + cx) * 0.5f, min(fx.y1, cy) - dp(26f), w, h, fade)
            }
        }

        // 4. Input / action center-bottom micro-badges
        val badgeIt = badges.iterator()
        while (badgeIt.hasNext()) {
            val fx = badgeIt.next()
            val p = (now - fx.startMs).toFloat() / fx.durationMs
            if (p >= 1f) {
                badgeIt.remove()
                continue
            }
            val fade = if (p < 0.7f) 1f else ((1f - p) / 0.3f).coerceIn(0f, 1f)
            drawMicroTag(canvas, fx.label, w * 0.5f, h * 0.80f - dp(10f) * p, w, h, fade)
        }

        val hasActiveFx = taps.isNotEmpty() || swipes.isNotEmpty() || badges.isNotEmpty()
        if (hasActiveFx) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawMicroTag(canvas: Canvas, text: String, anchorX: Float, anchorY: Float, w: Float, h: Float, fade: Float) {
        val padH = dp(10f)
        val padV = dp(5f)
        val tw = tagTextPaint.measureText(text)
        val fm = tagTextPaint.fontMetrics
        val th = fm.descent - fm.ascent
        val boxW = tw + padH * 2
        val boxH = th + padV * 2

        val left = (anchorX - boxW * 0.5f).coerceIn(dp(14f), max(dp(14f), w - boxW - dp(14f)))
        val safeTop = statusBarHeight() + dp(88f)
        val top = if (anchorY - boxH < safeTop) {
            min(h - boxH - dp(24f), anchorY + dp(56f))
        } else {
            (anchorY - boxH).coerceIn(safeTop, max(safeTop, h - boxH - dp(24f)))
        }

        tmpRect.set(left, top, left + boxW, top + boxH)
        tagBgPaint.color = withAlpha(0xFF0A1822.toInt(), (fade * 228).toInt())
        tagStrokePaint.color = withAlpha(Palette.EMERALD, (fade * 195).toInt())
        canvas.drawRoundRect(tmpRect, dp(9f), dp(9f), tagBgPaint)
        canvas.drawRoundRect(tmpRect, dp(9f), dp(9f), tagStrokePaint)

        tagTextPaint.alpha = (fade * 255).toInt()
        canvas.drawText(text, left + padH, top + padV - fm.ascent, tagTextPaint)
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
}
