package io.manoe.agent.ui.kit

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputFilter
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.manoe.agent.access.box

/** Precision Dark Workbench design system — pure Android SDK Views, zero external dependencies. */
internal object Palette {
    const val BG = 0xff0B141A.toInt()
    const val SURFACE = 0xff122029.toInt()
    const val SURFACE_ALT = 0xff172A35.toInt()
    const val NAV_BG = 0xff0E1A22.toInt()
    const val BORDER = 0xff213644.toInt()
    const val BORDER_BRIGHT = 0xff2E4A5C.toInt()
    const val TERMINAL_BG = 0xff070E13.toInt()
    const val TERMINAL_INK = 0xffC7F3E2.toInt()

    const val EMERALD = 0xff34D399.toInt()
    const val EMERALD_DARK = 0xff059669.toInt()
    const val EMERALD_BG = 0xff10332A.toInt()
    const val EMERALD_INK = 0xff062019.toInt()

    const val AI_BLUE = 0xff60A5FA.toInt()
    const val AI_BLUE_SOLID = 0xff2563EB.toInt()
    const val AI_BLUE_BG = 0xff122846.toInt()

    const val AMBER = 0xffFBBF24.toInt()
    const val AMBER_BG = 0xff352711.toInt()

    const val CRIMSON = 0xffF87171.toInt()
    const val CRIMSON_SOLID = 0xffDC2626.toInt()
    const val CRIMSON_BG = 0xff3A171C.toInt()

    const val TEXT_PRIMARY = 0xffEDF5F2.toInt()
    const val TEXT_SECONDARY = 0xff93ABB7.toInt()
    const val TEXT_MUTED = 0xff627B88.toInt()
    const val WHITE = 0xffffffff.toInt()
}

internal class UiKit(private val ctx: Context) {
    private val resCache = HashMap<String, Int>()
    private val density = ctx.resources.displayMetrics.density

    fun dp(n: Int): Int = (n * density).toInt()
    fun dpF(n: Float): Float = n * density

    fun drawableId(name: String): Int = resCache.getOrPut(name) {
        ctx.resources.getIdentifier(name, "drawable", ctx.packageName)
    }

    fun shape(
        fill: Int,
        radiusDp: Int = 14,
        strokeColor: Int = 0,
        strokeDp: Int = 0
    ): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dpF(radiusDp.toFloat())
        if (strokeDp > 0 && strokeColor != 0) setStroke(dp(strokeDp), strokeColor)
    }

    fun ripple(
        fill: Int,
        radiusDp: Int = 12,
        strokeColor: Int = 0,
        strokeDp: Int = 0,
        rippleColor: Int = 0x2634D399
    ): Drawable {
        val content = shape(fill, radiusDp, strokeColor, strokeDp)
        val mask = shape(Color.WHITE, radiusDp)
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    fun icon(name: String, sizeDp: Int = 20, tint: Int? = Palette.TEXT_PRIMARY): ImageView =
        ImageView(ctx).apply {
            val id = drawableId(name)
            if (id != 0) setImageResource(id)
            scaleType = ImageView.ScaleType.FIT_CENTER
            if (tint != null) setColorFilter(tint)
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        }

    fun iconBadge(name: String, iconTint: Int, bg: Int, boxDp: Int = 38, iconDp: Int = 20): LinearLayout =
        LinearLayout(ctx).apply {
            gravity = Gravity.CENTER
            background = shape(bg, boxDp / 3)
            layoutParams = LinearLayout.LayoutParams(dp(boxDp), dp(boxDp))
            addView(icon(name, iconDp, iconTint))
        }

    fun card(
        fill: Int = Palette.SURFACE,
        strokeColor: Int = Palette.BORDER,
        padH: Int = 16,
        padV: Int = 15,
        radiusDp: Int = 14
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = shape(fill, radiusDp, strokeColor, 1)
        setPadding(dp(padH), dp(padV), dp(padH), dp(padV))
    }

    fun text(
        value: String,
        sizeSp: Float = 14f,
        color: Int = Palette.TEXT_PRIMARY,
        bold: Boolean = false,
        mono: Boolean = false,
        maxLines: Int = 0
    ): TextView = TextView(ctx).apply {
        text = value
        textSize = sizeSp
        setTextColor(color)
        if (mono) typeface = Typeface.MONOSPACE
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setLineSpacing(0f, 1.22f)
        if (maxLines > 0) {
            this.maxLines = maxLines
            ellipsize = TextUtils.TruncateAt.END
        }
    }

    fun pill(label: String, bg: Int, fg: Int, dotColor: Int? = null): PillHolder {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = shape(bg, 20)
            setPadding(dp(10), dp(5), dp(10), dp(5))
        }
        val dot = if (dotColor != null) {
            View(ctx).apply {
                background = shape(dotColor, 8)
                layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(6) }
            }.also { box.addView(it) }
        } else null
        val tv = text(label, 12f, fg, bold = true, maxLines = 1)
        box.addView(tv)
        return PillHolder(box, dot, tv)
    }

    class PillHolder(
        val root: LinearLayout,
        val dot: View?,
        val label: TextView
    ) {
        private var pulse: ObjectAnimator? = null

        fun update(text: String, bg: Int, fg: Int, dotColor: Int, kit: UiKit, breathe: Boolean) {
            root.background = kit.shape(bg, 20)
            label.text = text
            label.setTextColor(fg)
            dot?.background = kit.shape(dotColor, 8)
            if (breathe && dot != null) {
                if (pulse == null) {
                    pulse = ObjectAnimator.ofFloat(dot, View.ALPHA, 1f, 0.35f, 1f).apply {
                        duration = 1700L
                        repeatCount = ValueAnimator.INFINITE
                    }
                }
                if (pulse?.isStarted != true) pulse?.start()
            } else {
                pulse?.cancel()
                dot?.alpha = 1f
            }
        }

        fun stopAnimation() {
            pulse?.cancel()
            dot?.alpha = 1f
        }
    }

    fun button(
        label: String,
        fill: Int,
        fg: Int,
        iconName: String? = null,
        strokeColor: Int = 0,
        heightDp: Int = 48,
        enabled: Boolean = true,
        onClick: () -> Unit
    ): LinearLayout {
        val activeFill = if (enabled) fill else Palette.SURFACE_ALT
        val activeFg = if (enabled) fg else Palette.TEXT_MUTED
        val activeStroke = if (enabled) strokeColor else Palette.BORDER
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isClickable = enabled
            isFocusable = enabled
            isEnabled = enabled
            filterTouchesWhenObscured = true
            minimumHeight = dp(heightDp)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = if (enabled) {
                ripple(activeFill, 12, activeStroke, if (activeStroke != 0) 1 else 0)
            } else {
                shape(activeFill, 12, activeStroke, 1)
            }
            if (iconName != null) {
                addView(icon(iconName, 18, activeFg).apply {
                    (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
                })
            }
            addView(text(label, 14.5f, activeFg, bold = true, maxLines = 1))
            if (enabled) setOnClickListener { onClick() }
        }
    }

    fun compactChipButton(
        label: String,
        iconName: String? = null,
        fill: Int = Palette.SURFACE_ALT,
        fg: Int = Palette.TEXT_PRIMARY,
        strokeColor: Int = Palette.BORDER_BRIGHT,
        onClick: () -> Unit
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = true
        filterTouchesWhenObscured = true
        setPadding(dp(11), dp(7), dp(11), dp(7))
        background = ripple(fill, 10, strokeColor, if (strokeColor != 0) 1 else 0)
        if (iconName != null) {
            addView(icon(iconName, 15, fg).apply {
                (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(5)
            })
        }
        addView(text(label, 12.5f, fg, bold = true, maxLines = 1))
        setOnClickListener { onClick() }
    }

    fun inputField(hintText: String, maxLen: Int, singleLine: Boolean = true): EditText = EditText(ctx).apply {
        hint = hintText
        textSize = 14.5f
        setTextColor(Palette.TEXT_PRIMARY)
        setHintTextColor(Palette.TEXT_MUTED)
        setSingleLine(singleLine)
        isSaveEnabled = false
        filters = arrayOf(InputFilter.LengthFilter(maxLen))
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = shape(Palette.TERMINAL_BG, 12, Palette.BORDER_BRIGHT, 1)
    }

    fun terminalBox(content: String): TextView = TextView(ctx).apply {
        text = content
        textSize = 12.5f
        setTextColor(Palette.TERMINAL_INK)
        typeface = Typeface.MONOSPACE
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = shape(Palette.TERMINAL_BG, 11, Palette.BORDER, 1)
        setLineSpacing(0f, 1.28f)
        setTextIsSelectable(true)
    }

    fun actionRow(
        iconName: String,
        iconTint: Int,
        iconBg: Int,
        title: String,
        subtitle: String,
        badgeText: String? = null,
        badgeBg: Int = Palette.SURFACE_ALT,
        badgeFg: Int = Palette.TEXT_SECONDARY,
        showChevron: Boolean = true,
        enabled: Boolean = true,
        onClick: (() -> Unit)? = null
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(56)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        val clickable = enabled && onClick != null
        isClickable = clickable
        isFocusable = clickable
        filterTouchesWhenObscured = true
        background = if (clickable) {
            ripple(Palette.SURFACE_ALT, 12, Palette.BORDER, 1)
        } else {
            shape(Palette.SURFACE_ALT, 12, Palette.BORDER, 1)
        }
        addView(iconBadge(iconName, iconTint, iconBg, 36, 18))
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(title, 14f, if (enabled) Palette.TEXT_PRIMARY else Palette.TEXT_SECONDARY, bold = true, maxLines = 1))
            if (subtitle.isNotEmpty()) {
                addView(
                    text(subtitle, 12.5f, Palette.TEXT_SECONDARY, maxLines = 2),
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) }
                )
            }
        }
        addView(col, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
        if (!badgeText.isNullOrEmpty()) {
            addView(
                pill(badgeText, badgeBg, badgeFg).root,
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) }
            )
        }
        if (showChevron) {
            addView(
                icon("ic_chevron_right", 16, Palette.TEXT_MUTED),
                LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginStart = dp(6) }
            )
        }
        if (clickable) setOnClickListener { onClick?.invoke() }
    }

    fun sectionHeader(title: String, trailing: View? = null): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(text(title, 15.5f, Palette.TEXT_PRIMARY, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        if (trailing != null) addView(trailing)
    }

    fun divider(): View = View(ctx).apply {
        setBackgroundColor(Palette.BORDER)
        layoutParams = LinearLayout.LayoutParams(-1, dp(1))
    }

    fun lpMatchWrap(topDp: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(-1, -2).apply { if (topDp > 0) topMargin = dp(topDp) }
}
