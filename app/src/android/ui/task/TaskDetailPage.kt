package io.manoe.agent

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import java.io.File
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Date
import java.util.Locale

internal fun Dashboard.buildTaskDetailView() {
    taskDetailRoot = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Palette.BG)
        visibility = View.GONE
        isClickable = true
        isFocusable = true
    }

    // Top Bar
    taskDetailHeader = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Palette.BG)
        setPadding(kit.dp(14), kit.dp(12), kit.dp(14), kit.dp(10))
    }
    val backBtn = kit.compactChipButton("← 返回", null, Palette.SURFACE_ALT, Palette.TEXT_PRIMARY, Palette.BORDER) {
        closeTaskDetail()
    }
    val titleTv = kit.text("任务轨迹", 17f, Palette.TEXT_PRIMARY, bold = true, maxLines = 1)
    taskDetailStatusSlot = FrameLayout(this)
    taskDetailHeader.addView(backBtn)
    taskDetailHeader.addView(titleTv, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = kit.dp(12) })
    taskDetailHeader.addView(taskDetailStatusSlot, LinearLayout.LayoutParams(-2, -2))
    taskDetailRoot.addView(taskDetailHeader, LinearLayout.LayoutParams(-1, -2))
    taskDetailRoot.addView(kit.divider())

    // Scrollable Trace Body
    taskDetailColumn = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(kit.dp(16), kit.dp(14), kit.dp(16), kit.dp(24))
    }
    taskDetailScroll = wrapScroll(taskDetailColumn)
    taskDetailRoot.addView(taskDetailScroll, LinearLayout.LayoutParams(-1, 0, 1f))

    // Bottom Continue-Instruction / Running Controls Bar
    taskDetailRoot.addView(kit.divider())
    taskDetailBottomBar = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Palette.NAV_BG)
        setPadding(kit.dp(14), kit.dp(10), kit.dp(14), kit.dp(12))
    }

    taskDetailFollowUpRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    taskDetailFollowUpInput = kit.inputField("继续发送指令，在当前任务上接着执行…", 1000, singleLine = false).apply {
        minLines = 1
        maxLines = 3
        setPadding(kit.dp(12), kit.dp(10), kit.dp(12), kit.dp(10))
    }
    taskDetailFollowUpBtnSlot = FrameLayout(this)
    taskDetailFollowUpRow.addView(
        taskDetailFollowUpInput,
        LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = kit.dp(10) }
    )
    taskDetailFollowUpRow.addView(taskDetailFollowUpBtnSlot, LinearLayout.LayoutParams(-2, -2))
    taskDetailBottomBar.addView(taskDetailFollowUpRow, LinearLayout.LayoutParams(-1, -2))

    taskDetailRunningRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
    }
    taskDetailRunningText = kit.text("AI 任务执行中…", 13f, Palette.AI_BLUE, bold = true, maxLines = 1)
    pauseDetailBtn = kit.compactChipButton("暂停", null, Palette.AMBER_BG, Palette.AMBER, Palette.AMBER) {
        if (agent.harnessWaitingUser) showResumeReplyDialog() else agent.pauseHarness()
    }
    val stopDetailBtn = kit.compactChipButton("停止", "ic_stop", Palette.CRIMSON_SOLID, Palette.WHITE, 0) {
        agent.stopHarness()
    }
    taskDetailRunningRow.addView(taskDetailRunningText, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = kit.dp(8) })
    taskDetailRunningRow.addView(pauseDetailBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = kit.dp(6) })
    taskDetailRunningRow.addView(stopDetailBtn, LinearLayout.LayoutParams(-2, -2))
    taskDetailBottomBar.addView(taskDetailRunningRow, LinearLayout.LayoutParams(-1, -2))

    taskDetailRoot.addView(taskDetailBottomBar, LinearLayout.LayoutParams(-1, -2))
}


private fun Dashboard.syncDetailExpandToggleLabel() {
    val btn = detailToggleAllBtn ?: return
    val expandable = detailStepHolders.filter { it.hasDetail }
    if (expandable.isEmpty()) {
        btn.visibility = View.GONE
        return
    }
    btn.visibility = View.VISIBLE
    val allExpanded = expandable.all { it.index in expandedStepIndices }
    btn.text = if (allExpanded) "全部收起" else "全部展开"
}

private fun Dashboard.applyStepExpandedState(holder: Dashboard.StepRowHolder) {
    if (!holder.hasDetail) return
    val expanded = holder.index in expandedStepIndices
    holder.headRow.background = kit.ripple(
        Palette.SURFACE_ALT, 9, if (expanded) Palette.BORDER_BRIGHT else Palette.BORDER, 1
    )
    holder.summaryView.maxLines = if (expanded) Int.MAX_VALUE else 2
    holder.chevronView?.text = if (expanded) "收起 ▴" else "详情 ▾"
    holder.detailBox?.let { box ->
        if (expanded || box.isInitialized()) box.value.visibility = if (expanded) View.VISIBLE else View.GONE
    }
}

private fun Dashboard.buildStepRowView(idx: Int, stepItem: TaskStepDetail, isLast: Boolean): View {
    val hasDetail = stepItem.detail.isNotBlank()
    val isExpanded = hasDetail && idx in expandedStepIndices

    if (stepItem.kind == "user") {
        val userBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = kit.shape(Palette.EMERALD_BG, 10, Palette.EMERALD_DARK, 1)
            setPadding(kit.dp(12), kit.dp(9), kit.dp(12), kit.dp(9))
        }
        val uHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(kit.icon("ic_play", 14, Palette.EMERALD))
            addView(
                kit.text("用户追加指令", 12f, Palette.EMERALD, bold = true),
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = kit.dp(6) }
            )
            if (stepItem.timestampMs > 0L) {
                addView(kit.text(timeFmt.format(Date(stepItem.timestampMs)), 11f, Palette.TEXT_MUTED, mono = true))
            }
        }
        userBanner.addView(uHeader)
        userBanner.addView(
            kit.text(stepItem.detail.ifBlank { stepItem.summary }, 13.5f, Palette.TEXT_PRIMARY, bold = true)
                .apply { setTextIsSelectable(true) },
            kit.lpMatchWrap(5)
        )
        return userBanner
    }

    val stepContainer = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.TOP
        setPadding(0, kit.dp(10), 0, kit.dp(2))
    }
    val (icName, icTint) = when {
        stepItem.kind == "done" -> "ic_check_circle" to Palette.EMERALD
        stepItem.kind == "error" || !stepItem.ok -> "ic_error_circle" to Palette.CRIMSON
        stepItem.kind == "wait" -> "ic_alert_triangle" to Palette.AMBER
        stepItem.kind == "tool" -> "ic_terminal" to Palette.AI_BLUE
        else -> "ic_sparkles" to Palette.TEXT_SECONDARY
    }
    val marker = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        addView(kit.icon(icName, 16, icTint))
        if (!isLast) {
            addView(View(this@buildStepRowView).apply {
                setBackgroundColor(Palette.BORDER_BRIGHT)
                layoutParams = LinearLayout.LayoutParams(kit.dp(1), kit.dp(20)).apply { topMargin = kit.dp(4) }
            })
        }
    }

    val contentCol = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
    }
    val titleCol = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
    }
    val stepMeta = buildString {
        if (stepItem.step > 0) append("第 ${stepItem.step} 步")
        if (stepItem.toolName.isNotBlank()) {
            if (isNotEmpty()) append(" · ")
            append(stepItem.toolName)
        }
        if (stepItem.durationMs > 0L) {
            if (isNotEmpty()) append(" · ")
            append("${stepItem.durationMs}ms")
        }
        if (stepItem.timestampMs > 0L) {
            if (isNotEmpty()) append(" · ")
            append(timeFmt.format(Date(stepItem.timestampMs)))
        }
    }
    if (stepMeta.isNotEmpty()) {
        titleCol.addView(kit.text(stepMeta, 11f, Palette.TEXT_MUTED, mono = true, maxLines = 1))
    }
    val summaryColor = when {
        stepItem.kind == "done" -> Palette.EMERALD
        stepItem.kind == "error" || !stepItem.ok -> Palette.CRIMSON
        stepItem.kind == "tool" -> Palette.TEXT_PRIMARY
        else -> Palette.TEXT_SECONDARY
    }
    val summaryView = kit.text(
        stepItem.summary,
        13f,
        summaryColor,
        bold = stepItem.kind == "done" || stepItem.kind == "error" || stepItem.kind == "tool",
        maxLines = if (isExpanded) 0 else 2
    )
    titleCol.addView(summaryView, kit.lpMatchWrap(2))

    val chevronView = if (hasDetail) {
        kit.text(if (isExpanded) "收起 ▴" else "详情 ▾", 11.5f, Palette.EMERALD, bold = true)
    } else null

    // Avoid constructing selectable text and buttons for every collapsed step on cold start.
    val detailBox = if (hasDetail) lazy(LazyThreadSafetyMode.NONE) {
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = kit.shape(Palette.TERMINAL_BG, 10, Palette.BORDER, 1)
            setPadding(kit.dp(11), kit.dp(9), kit.dp(11), kit.dp(9))
            val detailTop = LinearLayout(this@buildStepRowView).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    kit.text("步骤详情", 11f, Palette.TEXT_MUTED, bold = true),
                    LinearLayout.LayoutParams(0, -2, 1f)
                )
                addView(kit.compactChipButton("复制", null, Palette.SURFACE_ALT, Palette.TEXT_SECONDARY, Palette.BORDER) {
                    copyText("第 ${stepItem.step} 步详情", stepItem.detail)
                })
            }
            addView(detailTop)
            addView(
                kit.text(stepItem.detail, 11.8f, Palette.TERMINAL_INK, mono = true).apply {
                    setTextIsSelectable(true)
                },
                kit.lpMatchWrap(6)
            )
        }.also { contentCol.addView(it, kit.lpMatchWrap(6)) }
    } else null

    val headRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        if (hasDetail) {
            background = kit.ripple(Palette.SURFACE_ALT, 9, if (isExpanded) Palette.BORDER_BRIGHT else Palette.BORDER, 1)
            setPadding(kit.dp(10), kit.dp(8), kit.dp(10), kit.dp(8))
            isClickable = true
            isFocusable = true
        } else {
            setPadding(kit.dp(2), kit.dp(2), kit.dp(2), kit.dp(2))
        }
        addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))
        if (chevronView != null) {
            addView(chevronView, LinearLayout.LayoutParams(-2, -2).apply { marginStart = kit.dp(8) })
        }
    }
    val holder = Dashboard.StepRowHolder(idx, hasDetail, headRow, summaryView, chevronView, detailBox)
    detailStepHolders.add(holder)
    if (hasDetail) {
        headRow.setOnClickListener {
            if (idx in expandedStepIndices) expandedStepIndices.remove(idx)
            else expandedStepIndices.add(idx)
            applyStepExpandedState(holder)
            syncDetailExpandToggleLabel()
        }
    }
    contentCol.addView(headRow, LinearLayout.LayoutParams(-1, -2))
    if (isExpanded) detailBox?.value

    stepContainer.addView(marker, LinearLayout.LayoutParams(kit.dp(20), -2).apply { topMargin = kit.dp(4) })
    stepContainer.addView(contentCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = kit.dp(8) })
    return stepContainer
}

// -------------------------------------------------------------------------
// Full-screen Task Trace Detail Page
// -------------------------------------------------------------------------
internal fun Dashboard.renderTaskDetail(perms: PermissionStatus, llm: LlmConfig, aiRunning: Boolean) {
    val taskId = selectedTaskId ?: return
    val rec = agent.taskHistory.get(taskId) ?: run {
        closeTaskDetail()
        return
    }
    val isThisRunning = aiRunning && agent.activeTaskId == rec.id

    // Header Status Pill
    taskDetailStatusSlot.removeAllViews()
    val (statusLabel, statusBg, statusFg) = when (rec.status) {
        "running" -> Triple("执行中 · 第 ${rec.stepsUsed} 步", Palette.AI_BLUE_BG, Palette.AI_BLUE)
        "completed" -> Triple("已完成 · ${rec.stepsUsed} 步", Palette.EMERALD_BG, Palette.EMERALD)
        "stopped" -> Triple("已停止 · ${rec.stepsUsed} 步", Palette.AMBER_BG, Palette.AMBER)
        else -> Triple("执行失败 · ${rec.stepsUsed} 步", Palette.CRIMSON_BG, Palette.CRIMSON)
    }
    taskDetailStatusSlot.addView(kit.pill(statusLabel, statusBg, statusFg, statusFg).root)

    val canContinue = !aiRunning && perms.accessibility && llm.isConfigured
    // Incremental fast path while the same task is live-streaming new steps (avoids rebuilding all views)
    val canIncremental = renderedDetailTaskId == rec.id &&
        renderedDetailStatus == rec.status &&
        renderedDetailFinalText == rec.finalText &&
        renderedDetailLiveRunning == isThisRunning &&
        renderedDetailCanContinue == canContinue &&
        renderedDetailStepsCount in 0..rec.steps.size &&
        detailStepsHost != null
    if (canIncremental) {
        val host = detailStepsHost!!
        if (rec.steps.size > renderedDetailStepsCount) {
            detailEmptyHint?.visibility = View.GONE
            for (idx in renderedDetailStepsCount until rec.steps.size) {
                val stepItem = rec.steps[idx]
                val row = buildStepRowView(idx, stepItem, isLast = idx == rec.steps.lastIndex)
                host.addView(row, if (stepItem.kind == "user") kit.lpMatchWrap(10) else LinearLayout.LayoutParams(-1, -2))
            }
            renderedDetailStepsCount = rec.steps.size
            detailTraceCountView?.text = "执行轨迹（${rec.steps.size} 条记录）"
            syncDetailExpandToggleLabel()
        }
        if (isThisRunning) {
            taskDetailRunningText.text = agent.harnessStatus.ifBlank { "AI 正在执行中…" }
        }
        return
    }

    val savedScrollY = taskDetailScroll.scrollY
    taskDetailColumn.removeAllViews()
    detailStepHolders.clear()
    renderedDetailTaskId = rec.id
    renderedDetailStatus = rec.status
    renderedDetailFinalText = rec.finalText
    renderedDetailLiveRunning = isThisRunning
    renderedDetailCanContinue = canContinue
    renderedDetailStepsCount = rec.steps.size

    // Card 1: Original Goal + Metadata + Quick Actions (Reuse / Copy Markdown / Delete)
    val goalCard = kit.card(Palette.SURFACE, Palette.BORDER, 16, 14, 14)
    val goalActions = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(kit.compactChipButton("复用", null, Palette.SURFACE_ALT, Palette.EMERALD, Palette.BORDER_BRIGHT) {
            taskInput.setText(rec.goal.take(1000))
            taskInput.setSelection(taskInput.text.length)
            closeTaskDetail()
            Toast.makeText(this@renderTaskDetail, "已填入任务输入框", Toast.LENGTH_SHORT).show()
        })
        addView(
            kit.compactChipButton("复制轨迹", null, Palette.SURFACE_ALT, Palette.TEXT_SECONDARY, Palette.BORDER) {
                copyText("完整任务轨迹", rec.toMarkdown())
            },
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = kit.dp(6) }
        )
        if (!isThisRunning) {
            addView(
                kit.compactChipButton("删除", null, Palette.CRIMSON_BG, Palette.CRIMSON, Palette.CRIMSON) {
                    confirm("删除此任务记录？", "将永久移除该任务的最终输出与执行轨迹。", "确认删除") {
                        agent.deleteTaskRecords(setOf(rec.id))
                        closeTaskDetail()
                    }
                },
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = kit.dp(6) }
            )
        }
    }
    goalCard.addView(kit.sectionHeader("任务目标", goalActions))
    goalCard.addView(
        kit.text(rec.goal, 15f, Palette.TEXT_PRIMARY, bold = true).apply { setTextIsSelectable(true) },
        kit.lpMatchWrap(8)
    )
    val metaItems = ArrayList<String>()
    metaItems.add("最近执行：${fullDateTimeFmt.format(Date(rec.sortTimeMs))}")
    if (rec.durationMs > 0L) metaItems.add("耗时 ${formatDuration(rec.durationMs)}")
    if (rec.turns.size > 1) metaItems.add("共 ${rec.turns.size} 轮对话")
    if (rec.model.isNotBlank()) metaItems.add("模型：${rec.model}")
    if (rec.totalTokens > 0) {
        metaItems.add("Token ${ModelContextResolver.formatTokens(rec.promptTokens)}↑/${ModelContextResolver.formatTokens(rec.completionTokens)}↓")
    }
    goalCard.addView(
        kit.text(metaItems.joinToString(" · "), 11.8f, Palette.TEXT_MUTED, mono = true),
        kit.lpMatchWrap(6)
    )
    taskDetailColumn.addView(goalCard, kit.lpMatchWrap(0))

    // Card 2: Final Output (Directly visible & selectable)
    val outStroke = when (rec.status) {
        "completed" -> Palette.EMERALD_DARK
        "running" -> Palette.AI_BLUE
        "stopped" -> Palette.AMBER
        else -> Palette.CRIMSON
    }
    val outCard = kit.card(Palette.SURFACE, outStroke, 16, 15, 14)
    val finalDisplay = when {
        isThisRunning -> agent.harnessStatus.ifBlank { "AI 正在后台执行，完成后这里会展示最终输出结果…" }
        rec.finalText.isNotBlank() -> rec.finalText
        else -> "本次任务暂无最终输出文本。"
    }
    val copyOutBtn = if (rec.finalText.isNotBlank()) {
        kit.compactChipButton("复制输出", null, Palette.EMERALD_BG, Palette.EMERALD, Palette.EMERALD_DARK) {
            copyText("任务输出结果", rec.finalText)
        }
    } else null
    outCard.addView(kit.sectionHeader("最终输出", copyOutBtn))
    outCard.addView(
        kit.text(
            finalDisplay,
            14.2f,
            if (isThisRunning) Palette.AI_BLUE else Palette.TEXT_PRIMARY
        ).apply {
            setTextIsSelectable(true)
            setLineSpacing(0f, 1.32f)
        },
        kit.lpMatchWrap(10)
    )
    taskDetailColumn.addView(outCard, kit.lpMatchWrap(12))

    // Card 3: Expandable Per-Step Execution Trace
    val traceCard = kit.card(Palette.SURFACE, Palette.BORDER, 16, 15, 14)
    val traceTitleTv = kit.text("执行轨迹（${rec.steps.size} 条记录）", 15.5f, Palette.TEXT_PRIMARY, bold = true)
    detailTraceCountView = traceTitleTv
    val toggleAllChip = kit.compactChipButton("全部展开", null, Palette.SURFACE_ALT, Palette.TEXT_SECONDARY, Palette.BORDER_BRIGHT) {
        val expandable = detailStepHolders.filter { it.hasDetail }
        val allExp = expandable.isNotEmpty() && expandable.all { it.index in expandedStepIndices }
        if (allExp) expandedStepIndices.clear() else expandable.forEach { expandedStepIndices.add(it.index) }
        for (h in expandable) applyStepExpandedState(h)
        syncDetailExpandToggleLabel()
    }
    detailToggleAllBtn = toggleAllChip.getChildAt(0) as? TextView
    val traceActions = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(
            kit.compactChipButton("导出调试", null, Palette.AI_BLUE_BG, Palette.AI_BLUE, Palette.AI_BLUE) {
                exportDebugTrace(rec.id)
            }
        )
        addView(toggleAllChip, LinearLayout.LayoutParams(-2, -2).apply { marginStart = kit.dp(6) })
    }
    val traceHeader = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(traceTitleTv, LinearLayout.LayoutParams(0, -2, 1f))
        addView(traceActions)
    }
    traceCard.addView(traceHeader)

    val emptyHint = kit.text(
        if (isThisRunning) "正在等待第一步执行记录…" else "无详细步骤记录。",
        12.5f, Palette.TEXT_MUTED
    ).apply { visibility = if (rec.steps.isEmpty()) View.VISIBLE else View.GONE }
    detailEmptyHint = emptyHint
    traceCard.addView(emptyHint, kit.lpMatchWrap(10))

    val stepsHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    detailStepsHost = stepsHost
    rec.steps.forEachIndexed { idx, stepItem ->
        val row = buildStepRowView(idx, stepItem, isLast = idx == rec.steps.lastIndex)
        stepsHost.addView(row, if (stepItem.kind == "user") kit.lpMatchWrap(10) else LinearLayout.LayoutParams(-1, -2))
    }
    traceCard.addView(stepsHost, LinearLayout.LayoutParams(-1, -2))
    syncDetailExpandToggleLabel()
    taskDetailColumn.addView(traceCard, kit.lpMatchWrap(12))

    // Bottom Bar: Live controls if THIS task is running, otherwise Continue-Instruction input bar
    if (isThisRunning) {
        taskDetailFollowUpRow.visibility = View.GONE
        taskDetailRunningRow.visibility = View.VISIBLE
        taskDetailRunningText.text = agent.harnessStatus.ifBlank { "AI 正在执行中…" }
    } else {
        taskDetailRunningRow.visibility = View.GONE
        taskDetailFollowUpRow.visibility = View.VISIBLE
        taskDetailFollowUpBtnSlot.removeAllViews()
        val sendBtn = kit.button(
            if (aiRunning) "运行中" else "继续执行",
            if (canContinue) Palette.EMERALD else Palette.SURFACE_ALT,
            if (canContinue) Palette.EMERALD_INK else Palette.TEXT_MUTED,
            "ic_play",
            if (canContinue) 0 else Palette.BORDER,
            44,
            !aiRunning
        ) {
            val followUp = taskDetailFollowUpInput.text.toString().trim()
            when {
                !llm.isConfigured -> showLlmConfigDialog()
                !perms.accessibility -> openSettings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                followUp.isEmpty() -> Toast.makeText(this, "请输入要继续执行的指令", Toast.LENGTH_SHORT).show()
                else -> {
                    if (agent.continueHarnessTask(rec.id, followUp)) {
                        taskDetailFollowUpInput.setText("")
                        moveTaskToBack(true)
                    }
                }
            }
        }
        taskDetailFollowUpBtnSlot.addView(sendBtn, FrameLayout.LayoutParams(-2, -2))
    }
    if (savedScrollY > 0) {
        taskDetailScroll.post { taskDetailScroll.scrollTo(0, savedScrollY) }
    }
}
