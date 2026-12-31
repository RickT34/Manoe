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

internal fun Dashboard.buildTaskPage() {
    val col = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(kit.dp(16), kit.dp(14), kit.dp(16), kit.dp(24))
    }

    // Actionable inline permission alert (hidden when ready)
    taskPermBanner = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = kit.ripple(Palette.AMBER_BG, 12, Palette.AMBER, 1)
        setPadding(kit.dp(14), kit.dp(11), kit.dp(14), kit.dp(11))
        visibility = View.GONE
        addView(kit.icon("ic_alert_triangle", 18, Palette.AMBER))
        addView(
            kit.text("无障碍服务未连接，点击前往开启", 13f, Palette.AMBER, bold = true, maxLines = 1),
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = kit.dp(10) }
        )
        addView(kit.icon("ic_chevron_right", 16, Palette.AMBER))
        setOnClickListener {
            activeTab = Dashboard.Tab.SETTINGS
            refreshUi(force = true)
        }
    }
    col.addView(taskPermBanner, kit.lpMatchWrap(0).apply { bottomMargin = kit.dp(12) })

    // Active AI Execution Glow Card (shown while harnessRunning)
    taskRunningCard = kit.card(Palette.AI_BLUE_BG, Palette.AI_BLUE, 16, 15, 14).apply {
        visibility = View.GONE
    }
    val runHead = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(kit.icon("ic_sparkles", 18, Palette.AI_BLUE))
        addView(
            kit.text("正在后台自主执行任务", 15f, Palette.TEXT_PRIMARY, bold = true),
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = kit.dp(8) }
        )
    }
    taskRunningStep = kit.text("准备中…", 13.5f, Palette.AI_BLUE, bold = true, maxLines = 2)
    val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
        isIndeterminate = true
        indeterminateTintList = android.content.res.ColorStateList.valueOf(Palette.AI_BLUE)
        layoutParams = LinearLayout.LayoutParams(-1, kit.dp(6)).apply { topMargin = kit.dp(10) }
    }
    val runBtnRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val viewLiveBtn = kit.button("查看实时轨迹", Palette.SURFACE, Palette.AI_BLUE, "ic_terminal", Palette.AI_BLUE, 44, true) {
        val activeId = agent.activeTaskId ?: agent.taskHistory.listAll().firstOrNull()?.id
        if (activeId != null) openTaskDetail(activeId)
    }
    val stopBtn = kit.button("停止", Palette.CRIMSON_SOLID, Palette.WHITE, "ic_stop", 0, 44, true) {
        agent.stopHarness()
    }
    runBtnRow.addView(viewLiveBtn, LinearLayout.LayoutParams(0, -2, 1.3f).apply { marginEnd = kit.dp(8) })
    runBtnRow.addView(stopBtn, LinearLayout.LayoutParams(0, -2, 0.9f))
    taskRunningCard.addView(runHead)
    taskRunningCard.addView(taskRunningStep, kit.lpMatchWrap(6))
    taskRunningCard.addView(progress)
    taskRunningCard.addView(runBtnRow, kit.lpMatchWrap(12))
    col.addView(taskRunningCard, kit.lpMatchWrap(0).apply { bottomMargin = kit.dp(12) })

    // Main Task Composer Card
    val composer = kit.card(Palette.SURFACE, Palette.BORDER, 16, 16, 14)
    composer.addView(kit.text("今天想让手机做什么？", 19f, Palette.TEXT_PRIMARY, bold = true))
    composer.addView(
        kit.text("描述你的目标，Manoe 会自动切到后台看屏、决策并一步步完成。", 12.5f, Palette.TEXT_SECONDARY),
        kit.lpMatchWrap(4)
    )

    taskInput = kit.inputField("例如：帮我点个外卖，想吃鸡腿饭，含配送费不超过 30 元。下单前让我确认。", 1000, singleLine = false).apply {
        minLines = 3
        maxLines = 5
        gravity = Gravity.TOP or Gravity.START
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                taskCounter.text = "${s?.length ?: 0}/1000"
            }
            override fun afterTextChanged(s: Editable?) {}
        })
    }
    composer.addView(taskInput, kit.lpMatchWrap(12))

    taskCounter = kit.text("0/1000", 11.5f, Palette.TEXT_MUTED, mono = true).apply {
        gravity = Gravity.END
    }
    composer.addView(taskCounter, kit.lpMatchWrap(4))

    taskModelSlot = FrameLayout(this)
    composer.addView(taskModelSlot, kit.lpMatchWrap(10))

    taskPrimarySlot = FrameLayout(this)
    composer.addView(taskPrimarySlot, kit.lpMatchWrap(12))

    taskCaption = kit.text("", 11.5f, Palette.TEXT_MUTED).apply { gravity = Gravity.CENTER }
    composer.addView(taskCaption, kit.lpMatchWrap(8))
    col.addView(composer, kit.lpMatchWrap(0))

    // Task History Card (Persistent search box + sorted recent tasks + expand more)
    val historyCard = kit.card(Palette.SURFACE, Palette.BORDER, 16, 15, 14)
    taskHistoryCountSlot = FrameLayout(this)
    historyCard.addView(kit.sectionHeader("任务记录", taskHistoryCountSlot))

    val searchRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    taskSearchInput = kit.inputField("搜索任务目标、输出结果或模型…", 120, singleLine = true).apply {
        setPadding(kit.dp(12), kit.dp(10), kit.dp(12), kit.dp(10))
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString().orEmpty()
                if (q != taskSearchQuery) {
                    taskSearchQuery = q
                    checkedTasks.clear()
                    taskVisibleLimit = Dashboard.TASK_PAGE_SIZE
                    taskSearchClearBtn.visibility = if (q.isNotEmpty()) View.VISIBLE else View.GONE
                    taskSearchInput.removeCallbacks(refreshSearch)
                    if (q.isEmpty()) renderTaskHistoryList() else taskSearchInput.postDelayed(refreshSearch, 180)
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })
    }
    taskSearchClearBtn = kit.compactChipButton("清除", null, Palette.SURFACE_ALT, Palette.TEXT_SECONDARY, Palette.BORDER) {
        taskSearchInput.setText("")
    }.apply { visibility = View.GONE }
    searchRow.addView(taskSearchInput, LinearLayout.LayoutParams(0, -2, 1f))
    searchRow.addView(taskSearchClearBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = kit.dp(8) })
    historyCard.addView(searchRow, kit.lpMatchWrap(10))

    taskHistoryListBox = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
    }
    historyCard.addView(taskHistoryListBox, kit.lpMatchWrap(8))
    col.addView(historyCard, kit.lpMatchWrap(12))

    taskPage = wrapScroll(col)
}


internal fun Dashboard.updateTaskPage(
    perms: PermissionStatus,
    cfg: ServerConfig,
    llm: LlmConfig,
    aiRunning: Boolean
) {
    taskPermBanner.visibility = if (!perms.accessibility) View.VISIBLE else View.GONE
    taskRunningCard.visibility = if (aiRunning) View.VISIBLE else View.GONE
    if (aiRunning) {
        taskRunningStep.text = agent.harnessStatus.ifBlank { "正在请求模型决策…" }
    }

    // Model config row (with multi-profile count badge)
    taskModelSlot.removeAllViews()
    val profiles = agent.llmProfiles
    val activeProfile = profiles.activeProfile
    val modelRow = if (llm.isConfigured) {
        val stepText = if (llm.maxSteps == 0) "不限步数" else "上限 ${llm.maxSteps} 步"
        val visionText = if (llm.vision) "多模态视觉开" else "仅控件树"
        val ctxText = if (llm.contextWindow > 0) "上下文 ${ModelContextResolver.formatTokens(llm.contextWindow)}" else "自动上下文"
        val titleText = if (activeProfile.name != llm.model && activeProfile.name.isNotBlank()) {
            "${activeProfile.name} · ${llm.model}"
        } else {
            llm.model
        }
        val badge = if (profiles.profiles.size > 1) "${profiles.profiles.size} 个预设" else "已配置"
        kit.actionRow(
            iconName = "ic_cpu",
            iconTint = Palette.EMERALD,
            iconBg = Palette.EMERALD_BG,
            title = titleText,
            subtitle = "$visionText · $stepText · $ctxText",
            badgeText = badge,
            badgeBg = Palette.EMERALD_BG,
            badgeFg = Palette.EMERALD,
            showChevron = true,
            enabled = !aiRunning
        ) { showLlmConfigDialog() }
    } else {
        kit.actionRow(
            iconName = "ic_cpu",
            iconTint = Palette.AMBER,
            iconBg = Palette.AMBER_BG,
            title = "配置模型 API（支持多预设）",
            subtitle = "接入 OpenAI / DeepSeek / 通义千问 / Ollama，支持一键测活拉模型",
            badgeText = "未配置",
            badgeBg = Palette.AMBER_BG,
            badgeFg = Palette.AMBER,
            showChevron = true,
            enabled = !aiRunning
        ) { showLlmConfigDialog() }
    }
    taskModelSlot.addView(modelRow, FrameLayout.LayoutParams(-1, -2))

    // Primary CTA button
    taskPrimarySlot.removeAllViews()
    val canRun = perms.accessibility && llm.isConfigured && !aiRunning
    val runBtn = when {
        aiRunning && agent.harnessWaitingUser -> kit.button("继续 AI 任务（可附加回复）", Palette.EMERALD, Palette.EMERALD_INK, "ic_play", 0, 50, true) {
            showResumeReplyDialog()
        }
        aiRunning -> kit.button("暂停 AI 任务", Palette.AMBER_BG, Palette.AMBER, "ic_sparkles", Palette.AMBER, 50, true) {
            agent.pauseHarness()
        }
        !llm.isConfigured -> kit.button("先配置模型 API", Palette.EMERALD, Palette.EMERALD_INK, "ic_cpu", 0, 50, true) {
            showLlmConfigDialog()
        }
        !perms.accessibility -> kit.button("先开启无障碍权限", Palette.AMBER, Palette.EMERALD_INK, "ic_accessibility", 0, 50, true) {
            openSettings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        else -> kit.button("执行 AI 任务", Palette.EMERALD, Palette.EMERALD_INK, "ic_play", 0, 50, canRun) {
            val goal = taskInput.text.toString().trim()
            if (goal.isEmpty()) {
                Toast.makeText(this, "请先输入要执行的任务", Toast.LENGTH_SHORT).show()
            } else {
                agent.runHarnessTask(goal)
                moveTaskToBack(true)
            }
        }
    }
    taskPrimarySlot.addView(runBtn, FrameLayout.LayoutParams(-1, -2))

    val scopeText = if (agent.running) {
        if (cfg.bindAll) "MCP 运行中 0.0.0.0:${cfg.port}" else "MCP 仅本机 127.0.0.1:${cfg.port}"
    } else {
        "仅本地执行（不开放 MCP 端口）"
    }
    taskCaption.text = "执行时自动切到后台 · $scopeText · 通知栏可暂停/停止"

    renderTaskHistoryList()
}

internal fun Dashboard.renderTaskHistoryList() {
    val totalAll = agent.taskHistory.listAll().size
    val page = agent.taskHistory.page(taskSearchQuery, taskVisibleLimit)
    taskHistoryCountSlot.removeAllViews()
    val countLabel = if (taskSearchQuery.isBlank()) {
        "共 $totalAll 条"
    } else {
        "匹配 ${page.totalMatching} / $totalAll"
    }
    val selectable = page.items.filter { it.status != "running" }.map { it.id }.toSet()
    checkedTasks.retainAll(selectable)
    taskHistoryCountSlot.addView(kit.pill(countLabel, Palette.SURFACE_ALT, Palette.TEXT_SECONDARY).root)

    taskHistoryListBox.removeAllViews()
    if (page.items.isEmpty()) {
        val emptyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dp(4), kit.dp(12), kit.dp(4), kit.dp(6))
            addView(kit.iconBadge("ic_sparkles", Palette.TEXT_MUTED, Palette.SURFACE_ALT, 38, 18))
            val c = LinearLayout(this@renderTaskHistoryList).apply {
                orientation = LinearLayout.VERTICAL
                if (taskSearchQuery.isBlank()) {
                    addView(kit.text("暂无任务记录", 13.5f, Palette.TEXT_SECONDARY, bold = true))
                    addView(kit.text("执行过的任务会按最近时间排列，点开可查看输出、展开每步轨迹并继续追问。", 12f, Palette.TEXT_MUTED))
                } else {
                    addView(kit.text("未找到匹配「$taskSearchQuery」的任务", 13.5f, Palette.TEXT_SECONDARY, bold = true))
                    addView(kit.text("试试搜索任务关键词、结果片段或模型名称。", 12f, Palette.TEXT_MUTED))
                }
            }
            addView(c, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = kit.dp(12) })
        }
        taskHistoryListBox.addView(emptyRow)
        return
    }

    val controls = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    val boxes = mutableMapOf<String, CheckBox>()
    fun updateSelection() {
        controls.removeAllViews()
        val all = checkedTasks.size == selectable.size
        controls.addView(kit.compactChipButton(if (all) "取消全选" else "全选本页", fg = Palette.EMERALD) {
            boxes.values.forEach { it.isChecked = !all }
        })
        val count = checkedTasks.size
        controls.addView(kit.text(if (count > 0) "已选 $count" else "", 12f, Palette.TEXT_SECONDARY, maxLines = 1)
            .apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(0, -2, 1f))
        if (count > 0) {
            controls.addView(kit.compactChipButton("删除", fill = Palette.CRIMSON_BG, fg = Palette.CRIMSON,
                strokeColor = Palette.CRIMSON_BG) {
                val ids = checkedTasks.toSet()
                confirm("删除 ${ids.size} 条任务记录？", "所选任务的输出、执行轨迹和调试文件将永久删除。", "确认删除") {
                    checkedTasks.clear()
                    val deleted = agent.deleteTaskRecords(ids)
                    renderTaskHistoryList()
                    Toast.makeText(this, "已删除 $deleted 条任务记录", Toast.LENGTH_SHORT).show()
                }
            })
        }
    }
    if (selectable.isNotEmpty()) {
        updateSelection()
        taskHistoryListBox.addView(controls, kit.lpMatchWrap())
    }

    for ((idx, rec) in page.items.withIndex()) {
        val (statusIcon, statusTint, statusBg) = taskStatusVisual(rec.status)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, kit.dp(11), kit.dp(12), kit.dp(11))
            isClickable = true
            isFocusable = true
            setOnClickListener { openTaskDetail(rec.id) }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(kit.iconBadge(statusIcon, statusTint, statusBg, 30, 16))
        topRow.addView(
            kit.text(rec.goal, 14f, Palette.TEXT_PRIMARY, bold = true, maxLines = 2),
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = kit.dp(10); marginEnd = kit.dp(6) }
        )
        topRow.addView(kit.icon("ic_chevron_right", 16, Palette.TEXT_MUTED))
        row.addView(topRow, LinearLayout.LayoutParams(-1, -2))

        val preview = when {
            rec.status == "running" -> agent.harnessStatus.ifBlank { "正在执行中…" }
            rec.finalText.isNotBlank() -> rec.finalText.replace('\n', ' ')
            else -> "暂无最终输出"
        }
        row.addView(
            kit.text(preview, 12.2f, if (rec.status == "running") Palette.AI_BLUE else Palette.TEXT_SECONDARY, maxLines = 2),
            kit.lpMatchWrap(6)
        )

        val metaParts = ArrayList<String>()
        metaParts.add(formatTaskTime(rec.sortTimeMs))
        metaParts.add("${rec.stepsUsed} 步")
        if (rec.turns.size > 1) metaParts.add("${rec.turns.size} 轮")
        if (rec.durationMs > 0L) metaParts.add(formatDuration(rec.durationMs))
        if (rec.model.isNotBlank()) metaParts.add(rec.model)
        row.addView(
            kit.text(metaParts.joinToString(" · "), 11.2f, Palette.TEXT_MUTED, mono = true, maxLines = 1),
            kit.lpMatchWrap(5)
        )

        val item = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        fun highlight(checked: Boolean) {
            item.background = if (checked) kit.shape(Palette.EMERALD_BG, 12, Palette.EMERALD_DARK, 1)
                else kit.shape(Palette.SURFACE_ALT, 12, Palette.BORDER, 1)
        }
        val box = CheckBox(this).apply {
            isEnabled = rec.id in selectable
            isChecked = rec.id in checkedTasks
            contentDescription = "选择任务 ${rec.goal.take(60)}"
            buttonTintList = android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Palette.EMERALD, if (isEnabled) Palette.TEXT_SECONDARY else Palette.BORDER_BRIGHT))
            filterTouchesWhenObscured = true
            setOnCheckedChangeListener { _, checked ->
                if (checked) checkedTasks.add(rec.id) else checkedTasks.remove(rec.id)
                highlight(checked)
                updateSelection()
            }
        }
        if (box.isEnabled) boxes[rec.id] = box
        highlight(box.isChecked)
        item.addView(box, LinearLayout.LayoutParams(kit.dp(42), kit.dp(48)).apply { marginStart = kit.dp(6) })
        item.addView(row, LinearLayout.LayoutParams(0, -2, 1f))
        taskHistoryListBox.addView(item, kit.lpMatchWrap(if (idx == 0 && selectable.isEmpty()) 2 else 8))
    }

    if (page.hasMore) {
        val moreBtn = kit.button(
            "展开更多（还有 ${page.remaining} 条）",
            Palette.SURFACE_ALT,
            Palette.EMERALD,
            "ic_plus",
            Palette.BORDER_BRIGHT,
            42,
            true
        ) {
            taskVisibleLimit += Dashboard.TASK_PAGE_STEP
            renderTaskHistoryList()
        }
        taskHistoryListBox.addView(moreBtn, kit.lpMatchWrap(10))
    } else if (taskVisibleLimit > Dashboard.TASK_PAGE_SIZE && page.totalMatching > Dashboard.TASK_PAGE_SIZE) {
        val collapseBtn = kit.button(
            "收起部分记录",
            Palette.SURFACE_ALT,
            Palette.TEXT_SECONDARY,
            null,
            Palette.BORDER,
            40,
            true
        ) {
            taskVisibleLimit = Dashboard.TASK_PAGE_SIZE
            renderTaskHistoryList()
        }
        taskHistoryListBox.addView(collapseBtn, kit.lpMatchWrap(10))
    }
}


private fun Dashboard.taskStatusVisual(status: String): Triple<String, Int, Int> = when (status) {
    "completed" -> Triple("ic_check_circle", Palette.EMERALD, Palette.EMERALD_BG)
    "running" -> Triple("ic_sparkles", Palette.AI_BLUE, Palette.AI_BLUE_BG)
    "stopped" -> Triple("ic_alert_triangle", Palette.AMBER, Palette.AMBER_BG)
    else -> Triple("ic_error_circle", Palette.CRIMSON, Palette.CRIMSON_BG)
}

private fun Dashboard.formatTaskTime(tsMs: Long): String {
    if (tsMs <= 0L) return ""
    val nowDay = dayFmt.format(Date())
    val recDay = dayFmt.format(Date(tsMs))
    return if (nowDay == recDay) "今天 ${timeFmt.format(Date(tsMs)).take(5)}" else dateTimeFmt.format(Date(tsMs))
}

internal fun Dashboard.formatDuration(ms: Long): String = when {
    ms < 1_000L -> "${ms}ms"
    ms < 60_000L -> String.format(Locale.US, "%.1fs", ms / 1000.0)
    else -> "${ms / 60_000}m${(ms % 60_000) / 1000}s"
}
