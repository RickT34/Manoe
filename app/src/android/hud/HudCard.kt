package io.manoe.agent.hud

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.manoe.agent.access.box
import io.manoe.agent.ui.kit.Palette
import kotlin.math.max

internal fun OverlayHud.buildFloatingCard(): LinearLayout {
    val outer = DraggableCardLayout(service).apply {
        orientation = LinearLayout.VERTICAL
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }
    val box = LinearLayout(service).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dpx(12), dpx(6), dpx(12), dpx(9))
        elevation = dp(10f)
        background = pillDrawable(0xEB0C1A23.toInt(), 15f, 0xCC34D399.toInt(), 1.3f)
    }
    cardBox = box

    // Subtle centered drag handle pill
    val handle = View(service).apply {
        background = pillDrawable(0x805C7C92.toInt(), 2f, Color.TRANSPARENT, 0f)
    }
    box.addView(
        handle,
        LinearLayout.LayoutParams(dpx(30), dpx(3)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dpx(5)
        }
    )

    val header = LinearLayout(service).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    val dot = View(service).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Palette.EMERALD)
        }
    }
    dotView = dot
    header.addView(dot, LinearLayout.LayoutParams(dpx(8), dpx(8)).apply {
        marginEnd = dpx(8)
    })

    val openFinishedResult = View.OnClickListener {
        if (!finishedMode) return@OnClickListener
        onOpenResultRequested(finishedTaskId)
    }
    box.setOnClickListener(openFinishedResult)

    val title = TextView(service).apply {
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Palette.TEXT_PRIMARY)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    titleView = title
    header.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

    val minimize = TextView(service).apply {
        text = "—"
        textSize = 11.5f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Palette.TEXT_SECONDARY)
        gravity = Gravity.CENTER
        setPadding(dpx(7), dpx(3), dpx(7), dpx(3))
        background = pillDrawable(0x66172B38.toInt(), 8f, 0x662B4A5E.toInt(), 1f)
        contentDescription = "最小化为悬浮球"
        setOnClickListener { setMinimized(true) }
    }
    minimizeBtn = minimize
    header.addView(minimize, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        marginStart = dpx(6)
    })

    val collapse = TextView(service).apply {
        text = "▾"
        textSize = 13f
        setTextColor(Palette.TEXT_SECONDARY)
        gravity = Gravity.CENTER
        setPadding(dpx(8), dpx(3), dpx(8), dpx(3))
        background = pillDrawable(0x66172B38.toInt(), 8f, 0x662B4A5E.toInt(), 1f)
        setOnClickListener {
            collapsed = !collapsed
            updateCardViews()
        }
    }
    collapseBtn = collapse
    header.addView(collapse, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        marginStart = dpx(6)
    })

    val pause = TextView(service).apply {
        text = "⏸"
        textSize = 12f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Palette.AMBER)
        gravity = Gravity.CENTER
        setPadding(dpx(8), dpx(4), dpx(8), dpx(4))
        background = pillDrawable(0x66422A08.toInt(), 8f, 0xCCFBBF24.toInt(), 1f)
        visibility = View.GONE
        setOnClickListener {
            if (!aiActive || waitingUser || pausePending) return@setOnClickListener
            pausePending = true
            currentTitle = "正在暂停，请稍候…"
            updateCardViews()
            onPauseRequested()
        }
    }
    pauseBtn = pause
    header.addView(pause, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        marginStart = dpx(6)
    })

    val submitResume: (String) -> Unit = { replyText ->
        val reply = replyText.trim()
        val cb = pendingResume
        finishHandover(reply)
        cb?.invoke(reply)
    }

    val resume = TextView(service).apply {
        text = "▶ 继续"
        textSize = 11.5f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(0xFF04221B.toInt())
        gravity = Gravity.CENTER
        setPadding(dpx(10), dpx(4), dpx(10), dpx(4))
        background = pillDrawable(Palette.EMERALD, 8f, 0xFF6EE7B7.toInt(), 1f)
        visibility = View.GONE
        setOnClickListener {
            submitResume(replyInput?.text?.toString().orEmpty())
        }
    }
    resumeBtn = resume
    header.addView(resume, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        marginStart = dpx(6)
    })

    val stop = TextView(service).apply {
        text = "■ 停止"
        textSize = 11.5f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(0xFFFFE4E6.toInt())
        gravity = Gravity.CENTER
        setPadding(dpx(9), dpx(4), dpx(9), dpx(4))
        background = pillDrawable(0xD9DC2626.toInt(), 8f, 0xFFF87171.toInt(), 1f)
        setOnClickListener {
            if (finishedMode) {
                hideImmediate()
            } else {
                onStopRequested()
            }
        }
    }
    stopBtn = stop
    header.addView(stop, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        marginStart = dpx(6)
    })

    box.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

    // Thought preview container (shows latest paragraph opening sentence; tapping when finished opens full result)
    val tContainer = LinearLayout(service).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dpx(9), dpx(7), dpx(10), dpx(7))
        background = pillDrawable(0xB8071118.toInt(), 10f, 0x661E3545.toInt(), 1f)
    }
    val accentBar = View(service).apply {
        background = pillDrawable(Palette.EMERALD, 2f, Color.TRANSPARENT, 0f)
    }
    thoughtAccentBar = accentBar
    tContainer.addView(accentBar, LinearLayout.LayoutParams(dpx(3), LinearLayout.LayoutParams.MATCH_PARENT).apply {
        marginEnd = dpx(8)
    })
    val tCol = LinearLayout(service).apply {
        orientation = LinearLayout.VERTICAL
    }
    val tText = TextView(service).apply {
        textSize = 12.2f
        setTextColor(0xFFD6E7F2.toInt())
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
        setLineSpacing(dp(2f), 1.0f)
    }
    thoughtTextView = tText
    tCol.addView(tText, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    val hintView = TextView(service).apply {
        text = "点击返回 Manoe 查看完整输出 ▸"
        textSize = 11.2f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Palette.EMERALD)
        visibility = View.GONE
    }
    openHintView = hintView
    tCol.addView(hintView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        topMargin = dpx(4)
    })
    tContainer.addView(tCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    thoughtBox = tContainer

    box.addView(tContainer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        topMargin = dpx(7)
    })

    // Optional inline reply box shown while paused so the user can attach a follow-up note
    val rRow = LinearLayout(service).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
    }
    val rInput = EditText(service).apply {
        hint = "可选：补充回复或下一步指令…"
        textSize = 12.2f
        setTextColor(Palette.TEXT_PRIMARY)
        setHintTextColor(0xFF7D97A8.toInt())
        maxLines = 2
        imeOptions = EditorInfo.IME_ACTION_SEND
        setPadding(dpx(10), dpx(7), dpx(10), dpx(7))
        background = pillDrawable(0xD9071118.toInt(), 9f, 0x99FBBF24.toInt(), 1f)
        setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                submitResume(text?.toString().orEmpty())
                true
            } else false
        }
        setOnTouchListener { v, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                setCardFocusable(true)
                v.post {
                    v.requestFocus()
                    runCatching {
                        val imm = service.getSystemService(InputMethodManager::class.java)
                        imm?.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
                    }
                }
            }
            false
        }
    }
    replyInput = rInput
    rRow.addView(rInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    replyRow = rRow
    box.addView(rRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        topMargin = dpx(7)
    })

    // Quick handover reply chips (one-tap resume when waiting for user)
    val qRow = LinearLayout(service).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
    }
    for ((chipLabel, chipPayload) in listOf("已处理，继续" to "我已手动处理完成，请继续。", "跳过此步" to "请跳过当前步骤，换其他方式继续。")) {
        val chip = TextView(service).apply {
            text = chipLabel
            textSize = 11f
            setTextColor(Palette.EMERALD)
            setPadding(dpx(9), dpx(4), dpx(9), dpx(4))
            background = pillDrawable(0x8810332A.toInt(), 8f, 0x8834D399.toInt(), 1f)
            setOnClickListener { submitResume(chipPayload) }
        }
        qRow.addView(chip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dpx(6)
        })
    }
    quickReplyRow = qRow
    box.addView(qRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        topMargin = dpx(6)
    })

    outer.addView(box, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

    // Minimized floating ball (compact 46dp icon orb; tap to restore full card, drag to reposition)
    val ballSize = ballSizePx()
    val ball = FrameLayout(service).apply {
        elevation = dp(10f)
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xEB0C1A23.toInt())
            setStroke(dpx(2), 0xCC34D399.toInt())
        }
        contentDescription = "展开 Manoe 浮窗"
        visibility = View.GONE
        setOnClickListener { setMinimized(false) }
    }
    val iconResId = service.resources.getIdentifier("mark", "drawable", service.packageName)
    if (iconResId != 0) {
        val icon = ImageView(service).apply {
            setImageResource(iconResId)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        ball.addView(icon, FrameLayout.LayoutParams(dpx(24), dpx(24), Gravity.CENTER))
    } else {
        val fallbackLabel = TextView(service).apply {
            text = "M"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Palette.EMERALD)
            gravity = Gravity.CENTER
        }
        ball.addView(fallbackLabel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    }
    val ballDot = View(service).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Palette.EMERALD)
            setStroke(dpx(1), 0xFF0C1A23.toInt())
        }
    }
    miniBallDot = ballDot
    ball.addView(
        ballDot,
        FrameLayout.LayoutParams(dpx(9), dpx(9), Gravity.TOP or Gravity.END).apply {
            topMargin = dpx(4)
            marginEnd = dpx(4)
        }
    )
    miniBall = ball
    outer.addView(ball, LinearLayout.LayoutParams(ballSize, ballSize))
    return outer
}

internal fun OverlayHud.updateCardViews() {
    if (titleView?.text != currentTitle) titleView?.text = currentTitle
    val hasThought = currentThought.isNotBlank()
    minimizeBtn?.visibility = if (!waitingUser) View.VISIBLE else View.GONE
    collapseBtn?.visibility = if (hasThought && !waitingUser && !finishedMode) View.VISIBLE else View.GONE
    val collapseIcon = if (collapsed) "▸" else "▾"
    if (collapseBtn?.text != collapseIcon) collapseBtn?.text = collapseIcon
    pauseBtn?.visibility = if (aiActive && !waitingUser && !finishedMode) View.VISIBLE else View.GONE
    pauseBtn?.alpha = if (pausePending) 0.45f else 1f
    resumeBtn?.visibility = if (waitingUser) View.VISIBLE else View.GONE
    thoughtBox?.visibility = if (hasThought && (!collapsed || waitingUser || finishedMode)) View.VISIBLE else View.GONE
    openHintView?.visibility = if (finishedMode) View.VISIBLE else View.GONE
    replyRow?.visibility = if (waitingUser) View.VISIBLE else View.GONE
    quickReplyRow?.visibility = if (waitingUser) View.VISIBLE else View.GONE
    thoughtTextView?.let { preview ->
        val lines = if (finishedMode) 5 else 3
        val minLines = if (aiActive && !waitingUser) 3 else 1
        if (preview.minLines != minLines) preview.minLines = minLines
        if (preview.maxLines != lines) preview.maxLines = lines
        if (preview.text != currentThought) preview.text = currentThought
    }
    val borderStroke = when {
        waitingUser || pausePending -> 0xE6FBBF24.toInt()
        finishedMode -> 0xCC10B981.toInt()
        else -> 0xCC34D399.toInt()
    }
    if (lastCardStyle == borderStroke) return
    lastCardStyle = borderStroke
    thoughtBox?.background = if (finishedMode) {
        pillDrawable(0xCC0A1C26.toInt(), 10f, 0x9934D399.toInt(), 1.1f)
    } else {
        pillDrawable(0xB8071118.toInt(), 10f, 0x661E3545.toInt(), 1f)
    }
    cardBox?.background = pillDrawable(0xEB0C1A23.toInt(), 15f, borderStroke, 1.4f)
    miniBall?.background = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(0xEB0C1A23.toInt())
        setStroke(dpx(2), borderStroke)
    }
    thoughtAccentBar?.background = pillDrawable(
        if (waitingUser || pausePending) Palette.AMBER else Palette.EMERALD,
        2f,
        Color.TRANSPARENT,
        0f
    )
    stopBtn?.text = if (finishedMode) "关闭" else "■ 停止"
    stopBtn?.background = if (finishedMode) {
        pillDrawable(0xAA172B38.toInt(), 8f, 0xAA355B73.toInt(), 1f)
    } else {
        pillDrawable(0xD9DC2626.toInt(), 8f, 0xFFF87171.toInt(), 1f)
    }
    val dotColor = when {
        waitingUser || pausePending -> Palette.AMBER
        finishedMode -> Palette.EMERALD_DARK
        else -> Palette.EMERALD
    }
    (dotView?.background as? GradientDrawable)?.setColor(dotColor)
    (miniBallDot?.background as? GradientDrawable)?.setColor(dotColor)
    if (finishedMode) {
        dotView?.alpha = 1f
        miniBallDot?.alpha = 1f
    }
}

internal fun OverlayHud.pillDrawable(fill: Int, radiusDp: Float, stroke: Int, strokeDp: Float): GradientDrawable =
    GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp)
        setColor(fill)
        if (strokeDp > 0f && stroke != Color.TRANSPARENT) {
            setStroke(max(1, dp(strokeDp).toInt()), stroke)
        }
    }

internal fun OverlayHud.compactSummary(summary: String): String {
    val clean = summary.removePrefix("调用 ").trim()
    return if (clean.length > 24) clean.take(23) + "…" else clean
}
