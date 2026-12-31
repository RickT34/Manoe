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

class Dashboard : Activity() {
    companion object {
        const val EXTRA_OPEN_TASK_ID = "open_task_id"
        private const val TASK_PAGE_SIZE = 5
        private const val TASK_PAGE_STEP = 10
        private const val REQ_EXPORT_DEBUG_TRACE = 1042
    }

    private val agent get() = application as Agent
    private lateinit var kit: UiKit

    private enum class Tab(val label: String, val iconName: String) {
        TASK("任务", "ic_sparkles"),
        MEMORY("记忆", "ic_book"),
        CONNECT("连接", "ic_link"),
        SETTINGS("设置", "ic_settings")
    }

    private var activeTab = Tab.TASK
    private var showingOnboarding = false
    private var showLanEndpoint = true
    private var showRestrictedDiagram = false
    private var showToolsList = false
    private var showAllLogs = false
    private var askedNotice = false
    private var lastRenderStamp = ""
    private var taskSearchQuery = ""
    private val refreshSearch = Runnable { renderTaskHistoryList() }
    private var taskVisibleLimit = TASK_PAGE_SIZE
    private val checkedTasks = linkedSetOf<String>()
    private lateinit var memoryPage: MemoryPage
    private var selectedTaskId: String? = null
    private val expandedStepIndices = LinkedHashSet<Int>()
    private var renderedDetailTaskId: String? = null
    private var renderedDetailStatus: String? = null
    private var renderedDetailStepsCount: Int = -1
    private var renderedDetailFinalText: String? = null
    private var renderedDetailLiveRunning: Boolean = false
    private var renderedDetailCanContinue: Boolean = false
    private var detailTraceCountView: TextView? = null
    private var detailToggleAllBtn: TextView? = null
    private var detailEmptyHint: TextView? = null
    private var detailStepsHost: LinearLayout? = null
    private val detailStepHolders = ArrayList<StepRowHolder>()
    private var pendingExportTaskId: String? = null
    private var pendingExportName: String? = null

    private data class StepRowHolder(
        val index: Int,
        val hasDetail: Boolean,
        val headRow: LinearLayout,
        val summaryView: TextView,
        val chevronView: TextView?,
        val detailBox: Lazy<LinearLayout>?
    )

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val dateTimeFmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    private val fullDateTimeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
    private val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
    private val update = { refreshUi() }

    // Persistent top-level chrome
    private lateinit var appFrame: FrameLayout
    private lateinit var rootLayout: LinearLayout
    private lateinit var headerBar: LinearLayout
    private lateinit var headerPill: UiKit.PillHolder
    private lateinit var pageStack: FrameLayout
    private var imeVisible = false
    private lateinit var navDivider: View
    private lateinit var pauseDetailBtn: LinearLayout
    private lateinit var pauseGlobalBtn: LinearLayout
    private lateinit var runningBar: LinearLayout
    private lateinit var runningBarDot: View
    private lateinit var runningBarText: TextView
    private var runningBarPulse: ObjectAnimator? = null
    private lateinit var bottomNav: LinearLayout
    private val navItems = LinkedHashMap<Tab, NavHolder>()

    // Persistent 4 pages
    private lateinit var taskPage: ScrollView
    private lateinit var connectPage: ScrollView
    private lateinit var settingsPage: ScrollView
    private lateinit var onboardingPage: ScrollView

    // Task page persistent widgets (preserving EditText focus & scroll)
    private lateinit var taskPermBanner: LinearLayout
    private lateinit var taskInput: EditText
    private lateinit var taskCounter: TextView
    private lateinit var taskModelSlot: FrameLayout
    private lateinit var taskPrimarySlot: FrameLayout
    private lateinit var taskCaption: TextView
    private lateinit var taskRunningCard: LinearLayout
    private lateinit var taskRunningStep: TextView
    private lateinit var taskHistoryCountSlot: FrameLayout
    private lateinit var taskSearchInput: EditText
    private lateinit var taskSearchClearBtn: View
    private lateinit var taskHistoryListBox: LinearLayout

    // Full-screen Task Trace Detail overlay (persistent EditText for follow-up commands)
    private lateinit var taskDetailRoot: LinearLayout
    private lateinit var taskDetailHeader: LinearLayout
    private lateinit var taskDetailStatusSlot: FrameLayout
    private lateinit var taskDetailScroll: ScrollView
    private lateinit var taskDetailColumn: LinearLayout
    private lateinit var taskDetailBottomBar: LinearLayout
    private lateinit var taskDetailFollowUpRow: LinearLayout
    private lateinit var taskDetailFollowUpInput: EditText
    private lateinit var taskDetailFollowUpBtnSlot: FrameLayout
    private lateinit var taskDetailRunningRow: LinearLayout
    private lateinit var taskDetailRunningText: TextView

    // Connect / Settings / Onboarding dynamic inner containers
    private lateinit var connectColumn: LinearLayout
    private lateinit var settingsColumn: LinearLayout
    private lateinit var onboardingColumn: LinearLayout

    private data class NavHolder(
        val root: LinearLayout,
        val pill: LinearLayout,
        val icon: ImageView,
        val label: TextView
    )

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        syncWindowSecureFlag()
        window.setDecorFitsSystemWindows(false)
        kit = UiKit(this)

        showingOnboarding = !agent.onboardingDone && !permissionStatus().coreReady
        buildChrome()
        setContentView(appFrame)
        handleIncomingIntent(intent)
        refreshUi(force = true)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            handleIncomingIntent(intent)
            refreshUi(force = true)
        }
    }

    override fun onResume() {
        super.onResume()
        agent.changed = update
        refreshUi(force = true)
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (selectedTaskId != null) {
            closeTaskDetail()
            return
        }
        if (activeTab == Tab.TASK && checkedTasks.isNotEmpty()) {
            checkedTasks.clear()
            renderTaskHistoryList()
            return
        }
        super.onBackPressed()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
            if (shared.isNotEmpty()) {
                showingOnboarding = false
                selectedTaskId = null
                activeTab = Tab.TASK
                val prefix = if (shared.startsWith("http://") || shared.startsWith("https://")) {
                    "请帮我处理这个链接：$shared"
                } else {
                    shared
                }
                taskInput.setText(prefix.take(1000))
                taskInput.setSelection(taskInput.text.length)
                Toast.makeText(this, "已填入分享内容，可直接点「执行 AI 任务」", Toast.LENGTH_SHORT).show()
                intent.action = null
                return
            }
        }
    }

    private fun selectPendingTask() {
        val target = intent?.getStringExtra(EXTRA_OPEN_TASK_ID)?.takeIf { it.isNotBlank() }
            ?: agent.pendingOpenTaskId ?: return
        // Keep the notification intent intact until the asynchronous restore has settled.
        val state = agent.historyState
        val found = agent.taskHistory.get(target) != null
        if (!found && state == Agent.HistoryState.LOADING) return
        intent?.removeExtra(EXTRA_OPEN_TASK_ID)
        agent.clearPendingResult(target)
        if (found) selectTask(target)
        else if (state == Agent.HistoryState.READY) {
            Toast.makeText(this, "找不到这条任务记录", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openTaskDetail(taskId: String) {
        if (agent.taskHistory.get(taskId) == null) return
        selectTask(taskId)
        refreshUi(force = true)
    }

    private fun selectTask(taskId: String) {
        showingOnboarding = false
        activeTab = Tab.TASK
        if (selectedTaskId != taskId) {
            selectedTaskId = taskId
            expandedStepIndices.clear()
            taskDetailFollowUpInput.setText("")
            taskDetailScroll.scrollTo(0, 0)
        }
    }

    private fun closeTaskDetail() {
        selectedTaskId = null
        expandedStepIndices.clear()
        renderedDetailTaskId = null
        renderedDetailStepsCount = -1
        detailStepHolders.clear()
        refreshUi(force = true)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        agent.dashboardFocused = hasFocus && agent.changed === update
        if (agent.dashboardFocused && agent.message.isNotBlank()) refreshUi()
    }

    override fun onPause() {
        agent.dashboardFocused = false
        agent.changed = null
        headerPill.stopAnimation()
        runningBarPulse?.cancel()
        super.onPause()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        refreshUi(force = true)
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_EXPORT_DEBUG_TRACE) return
        val taskId = pendingExportTaskId
        val fileName = pendingExportName ?: "manoe-debug.zip"
        pendingExportTaskId = null
        pendingExportName = null
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null || taskId == null) return
        Thread {
            val saved = runCatching {
                contentResolver.openOutputStream(uri)?.use { out ->
                    agent.writeDebugBundleZip(taskId, out) ?: error("未找到任务记录")
                } ?: error("无法打开目标文件")
            }
            runOnUiThread {
                val stats = saved.getOrNull()
                if (stats != null) {
                    val kb = maxOf(1L, (stats.bytesWritten + 512L) / 1024L)
                    Toast.makeText(
                        this,
                        "已导出调试包：$fileName（${stats.frameCount} 张截图 · ${stats.gestureCount} 次手势 · ${kb}KB）",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(this, "导出失败：${saved.exceptionOrNull()?.message ?: "写入异常"}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun exportDebugTrace(taskId: String) {
        val fileName = agent.suggestedDebugZipName(taskId)
        if (fileName == null) {
            Toast.makeText(this, "未找到该任务记录", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, fileName)
        }
        pendingExportTaskId = taskId
        pendingExportName = fileName
        val launched = runCatching {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_EXPORT_DEBUG_TRACE)
            true
        }.getOrDefault(false)
        if (!launched) {
            pendingExportTaskId = null
            pendingExportName = null
            Thread {
                val saved = runCatching {
                    val dir = getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: filesDir
                    dir.mkdirs()
                    val outFile = File(dir, fileName)
                    val stats = outFile.outputStream().use { out ->
                        agent.writeDebugBundleZip(taskId, out) ?: error("未找到任务记录")
                    }
                    outFile.absolutePath to stats
                }
                runOnUiThread {
                    val ok = saved.getOrNull()
                    if (ok != null) {
                        val (path, stats) = ok
                        Toast.makeText(
                            this,
                            "已保存调试包（${stats.frameCount} 张截图）：$path",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        Toast.makeText(this, "导出失败：${saved.exceptionOrNull()?.message ?: "写入异常"}", Toast.LENGTH_LONG).show()
                    }
                }
            }.start()
        }
    }

    private fun buildChrome() {
        appFrame = FrameLayout(this).apply {
            setBackgroundColor(Palette.BG)
        }
        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.BG)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }

        // 1. Header Bar
        headerBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dp(18), kit.dp(12), kit.dp(18), kit.dp(10))
            setBackgroundColor(Palette.BG)
        }
        val brandIcon = kit.icon("mark", 28, tint = null)
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(kit.text("Manoe", 19f, Palette.TEXT_PRIMARY, bold = true, maxLines = 1))
            addView(kit.text("Agent 手机操控 · v${McpEngine.VERSION}", 11.5f, Palette.TEXT_SECONDARY, maxLines = 1))
        }
        headerPill = kit.pill("已就绪", Palette.EMERALD_BG, Palette.EMERALD, Palette.EMERALD)
        headerBar.addView(brandIcon)
        headerBar.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = kit.dp(10) })
        headerBar.addView(headerPill.root)
        rootLayout.addView(headerBar, LinearLayout.LayoutParams(-1, -2))
        rootLayout.addView(kit.divider())

        // 2. Persistent page stack
        pageStack = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }
        buildTaskPage()
        memoryPage = MemoryPage(this, kit, agent.memoryController)
        connectColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dp(16), kit.dp(14), kit.dp(16), kit.dp(24))
        }
        connectPage = wrapScroll(connectColumn)
        settingsColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dp(16), kit.dp(14), kit.dp(16), kit.dp(24))
        }
        settingsPage = wrapScroll(settingsColumn)
        onboardingColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dp(18), kit.dp(16), kit.dp(18), kit.dp(28))
        }
        onboardingPage = wrapScroll(onboardingColumn)

        pageStack.addView(taskPage, FrameLayout.LayoutParams(-1, -1))
        pageStack.addView(memoryPage.root, FrameLayout.LayoutParams(-1, -1))
        pageStack.addView(connectPage, FrameLayout.LayoutParams(-1, -1))
        pageStack.addView(settingsPage, FrameLayout.LayoutParams(-1, -1))
        pageStack.addView(onboardingPage, FrameLayout.LayoutParams(-1, -1))
        rootLayout.addView(pageStack)

        // 3. Global Floating Running AI Bar (shown on non-Task tabs while AI is running)
        runningBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Palette.AI_BLUE_BG)
            setPadding(kit.dp(16), kit.dp(10), kit.dp(14), kit.dp(10))
            visibility = View.GONE
            setOnClickListener {
                activeTab = Tab.TASK
                refreshUi(force = true)
            }
        }
        runningBarDot = View(this).apply {
            background = kit.shape(Palette.AI_BLUE, 8)
            layoutParams = LinearLayout.LayoutParams(kit.dp(8), kit.dp(8)).apply { marginEnd = kit.dp(10) }
        }
        runningBarText = kit.text("AI 任务执行中…", 13f, Palette.TEXT_PRIMARY, bold = true, maxLines = 1)
        val stopMini = kit.compactChipButton("停止", "ic_stop", Palette.CRIMSON_SOLID, Palette.WHITE, 0) {
            agent.stopHarness()
        }
        runningBar.addView(runningBarDot)
        runningBar.addView(runningBarText, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = kit.dp(8) })
        pauseGlobalBtn = kit.compactChipButton("暂停", null, Palette.AMBER_BG, Palette.AMBER, Palette.AMBER) {
            if (agent.harnessWaitingUser) showResumeReplyDialog() else agent.pauseHarness()
        }
        runningBar.addView(pauseGlobalBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = kit.dp(6) })
        runningBar.addView(stopMini)
        rootLayout.addView(runningBar, LinearLayout.LayoutParams(-1, -2))

        // 4. Fixed Bottom 3-Tab Navigation Bar
        bottomNav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Palette.NAV_BG)
            setPadding(kit.dp(8), kit.dp(8), kit.dp(8), kit.dp(8))
            gravity = Gravity.CENTER_VERTICAL
        }
        navDivider = kit.divider()
        rootLayout.addView(navDivider)
        for (tab in Tab.entries) {
            val itemRoot = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                minimumHeight = kit.dp(52)
                setOnClickListener {
                    if (activeTab != tab) {
                        checkedTasks.clear()
                        activeTab = tab
                        refreshUi(force = true)
                    }
                }
            }
            val pill = LinearLayout(this).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(kit.dp(56), kit.dp(30))
            }
            val iconView = kit.icon(tab.iconName, 20, Palette.TEXT_MUTED)
            pill.addView(iconView)
            val labelView = kit.text(tab.label, 11.5f, Palette.TEXT_MUTED, bold = true, maxLines = 1)
            itemRoot.addView(pill)
            itemRoot.addView(labelView, LinearLayout.LayoutParams(-2, -2).apply { topMargin = kit.dp(3) })
            bottomNav.addView(itemRoot, LinearLayout.LayoutParams(0, -2, 1f))
            navItems[tab] = NavHolder(itemRoot, pill, iconView, labelView)
        }
        rootLayout.addView(bottomNav, LinearLayout.LayoutParams(-1, -2))

        // 5. Full-screen Task Trace Detail Overlay
        buildTaskDetailView()
        appFrame.addView(rootLayout, FrameLayout.LayoutParams(-1, -1))
        appFrame.addView(taskDetailRoot, FrameLayout.LayoutParams(-1, -1))

        // Handle System Bars & IME cleanly (hide bottom nav when keyboard is open)
        appFrame.setOnApplyWindowInsetsListener { _, insets ->
            val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            imeVisible = insets.isVisible(WindowInsets.Type.ime())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            headerBar.setPadding(
                sys.left + kit.dp(18),
                sys.top + kit.dp(10),
                sys.right + kit.dp(18),
                kit.dp(10)
            )
            taskDetailHeader.setPadding(
                sys.left + kit.dp(14),
                sys.top + kit.dp(10),
                sys.right + kit.dp(14),
                kit.dp(10)
            )
            val bottomPad = if (imeVisible) ime.bottom else sys.bottom
            if (imeVisible) {
                bottomNav.visibility = View.GONE
                navDivider.visibility = View.GONE
                rootLayout.setPadding(0, 0, 0, bottomPad)
                taskDetailBottomBar.setPadding(
                    sys.left + kit.dp(14),
                    kit.dp(10),
                    sys.right + kit.dp(14),
                    ime.bottom + kit.dp(10)
                )
            } else {
                val showNav = !showingOnboarding && selectedTaskId == null
                bottomNav.visibility = if (showNav) View.VISIBLE else View.GONE
                navDivider.visibility = if (showNav) View.VISIBLE else View.GONE
                bottomNav.setPadding(kit.dp(8), kit.dp(8), kit.dp(8), sys.bottom + kit.dp(8))
                rootLayout.setPadding(0, 0, 0, 0)
                taskDetailBottomBar.setPadding(
                    sys.left + kit.dp(14),
                    kit.dp(10),
                    sys.right + kit.dp(14),
                    sys.bottom + kit.dp(10)
                )
            }
            insets
        }
    }

    private fun buildTaskDetailView() {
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

    private fun wrapScroll(child: View): ScrollView = ScrollView(this).apply {
        isFillViewport = true
        setBackgroundColor(Palette.BG)
        addView(child)
    }

    private fun buildTaskPage() {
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
                activeTab = Tab.SETTINGS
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
                        taskVisibleLimit = TASK_PAGE_SIZE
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

    private fun syncWindowSecureFlag() {
        if (agent.policy == SecurityPolicy.FULL_ACCESS && activeTab != Tab.MEMORY) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun refreshUi(force: Boolean = false) {
        selectPendingTask()
        syncWindowSecureFlag()
        val perms = permissionStatus()
        val policy = agent.policy
        val cfg = agent.config
        val llm = agent.llmConfig
        val active = agent.running
        val aiRunning = agent.harnessRunning
        val keys = agent.keyManager.list()
        val calls = agent.recentCalls()
        val steps = agent.recentHarnessSteps()

        val showingDetail = selectedTaskId != null && agent.taskHistory.get(selectedTaskId) != null
        if (selectedTaskId != null && !showingDetail) {
            selectedTaskId = null
        }

        // Toggle Onboarding vs Main Workspace vs Full-screen Task Detail
        taskDetailRoot.visibility = if (showingDetail) View.VISIBLE else View.GONE
        headerBar.visibility = if (showingOnboarding || showingDetail) View.GONE else View.VISIBLE
        onboardingPage.visibility = if (showingOnboarding && !showingDetail) View.VISIBLE else View.GONE
        taskPage.visibility = if (!showingOnboarding && !showingDetail && activeTab == Tab.TASK) View.VISIBLE else View.GONE
        memoryPage.root.visibility = if (!showingOnboarding && !showingDetail && activeTab == Tab.MEMORY) View.VISIBLE else View.GONE
        connectPage.visibility = if (!showingOnboarding && !showingDetail && activeTab == Tab.CONNECT) View.VISIBLE else View.GONE
        settingsPage.visibility = if (!showingOnboarding && !showingDetail && activeTab == Tab.SETTINGS) View.VISIBLE else View.GONE
        bottomNav.visibility = if (imeVisible || showingOnboarding || showingDetail) View.GONE else View.VISIBLE
        navDivider.visibility = bottomNav.visibility
        val action = if (agent.harnessWaitingUser) "继续" else "暂停"
        (pauseGlobalBtn.getChildAt(0) as TextView).text = action
        (pauseDetailBtn.getChildAt(0) as TextView).text = action
        if (hasWindowFocus()) {
            val notice = agent.consumeMessage()
            if (notice.isNotBlank()) Toast.makeText(this, notice.take(160), Toast.LENGTH_LONG).show()
        }

        // Header Status Pill
        when {
            aiRunning && agent.harnessWaitingUser ->
                headerPill.update("等待操作", Palette.AMBER_BG, Palette.AMBER, Palette.AMBER, kit, breathe = false)
            aiRunning -> {
                val st = if (agent.currentHarnessStep > 0) "AI 第 ${agent.currentHarnessStep} 步" else "AI 执行中"
                headerPill.update(st, Palette.AI_BLUE_BG, Palette.AI_BLUE, Palette.AI_BLUE, kit, breathe = true)
            }
            !perms.coreReady -> {
                headerPill.update("待授权", Palette.AMBER_BG, Palette.AMBER, Palette.AMBER, kit, breathe = false)
            }
            active -> {
                headerPill.update("MCP :${agent.boundPort}", Palette.EMERALD_BG, Palette.EMERALD, Palette.EMERALD, kit, breathe = true)
            }
            else -> {
                headerPill.update("已就绪", Palette.EMERALD_BG, Palette.EMERALD, Palette.EMERALD, kit, breathe = false)
            }
        }

        // Global Floating AI Bar (visible when AI is running on Connect / Settings tab)
        val showFloating = !showingOnboarding && !showingDetail && aiRunning && activeTab != Tab.TASK
        runningBar.visibility = if (showFloating) View.VISIBLE else View.GONE
        if (showFloating) {
            runningBarText.text = agent.harnessStatus.ifBlank { "AI 任务执行中…" }
            if (runningBarPulse == null) {
                runningBarPulse = ObjectAnimator.ofFloat(runningBarDot, View.ALPHA, 1f, 0.3f, 1f).apply {
                    duration = 1400L
                    repeatCount = ValueAnimator.INFINITE
                }
            }
            if (runningBarPulse?.isStarted != true) runningBarPulse?.start()
        } else {
            runningBarPulse?.cancel()
            runningBarDot.alpha = 1f
        }

        // Bottom Navigation Highlight
        for ((tab, holder) in navItems) {
            val sel = tab == activeTab
            holder.pill.background = if (sel) kit.shape(Palette.EMERALD_BG, 16) else null
            holder.icon.setColorFilter(if (sel) Palette.EMERALD else Palette.TEXT_MUTED)
            holder.label.setTextColor(if (sel) Palette.EMERALD else Palette.TEXT_MUTED)
        }

        val stamp = listOf(
            showingOnboarding, showingDetail, selectedTaskId,
            activeTab, perms, policy, cfg, agent.llmProfilesVersion, active, aiRunning, agent.harnessWaitingUser, agent.overlayEnabled,
            agent.harnessStatus, agent.lastHarnessResult, agent.taskHistoryVersion, taskSearchQuery, taskVisibleLimit,
            keys.size, keys.firstOrNull()?.lastUsed,
            calls.size, calls.firstOrNull()?.timestampMs, steps.size, steps.firstOrNull()?.summary,
            showLanEndpoint, showRestrictedDiagram, showToolsList, showAllLogs, agent.memoryController.version,
            if (activeTab == Tab.MEMORY) LocalDate.now() else null
        ).joinToString("|")
        if (!force && stamp == lastRenderStamp) return
        lastRenderStamp = stamp

        if (showingDetail) {
            renderTaskDetail(perms, llm, aiRunning)
        } else if (showingOnboarding) {
            renderOnboardingPage(perms)
        } else {
            when (activeTab) {
                Tab.TASK -> updateTaskPage(perms, cfg, llm, aiRunning)
                Tab.MEMORY -> memoryPage.refresh(force)
                Tab.CONNECT -> renderConnectPage(perms, cfg, active, aiRunning, keys, calls)
                Tab.SETTINGS -> renderSettingsPage(perms, policy, cfg, active, aiRunning)
            }
        }
    }

    // -------------------------------------------------------------------------
    // Page 1: Task Homepage (Default)
    // -------------------------------------------------------------------------
    private fun updateTaskPage(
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

    private fun renderTaskHistoryList() {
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
                val c = LinearLayout(this@Dashboard).apply {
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
                taskVisibleLimit += TASK_PAGE_STEP
                renderTaskHistoryList()
            }
            taskHistoryListBox.addView(moreBtn, kit.lpMatchWrap(10))
        } else if (taskVisibleLimit > TASK_PAGE_SIZE && page.totalMatching > TASK_PAGE_SIZE) {
            val collapseBtn = kit.button(
                "收起部分记录",
                Palette.SURFACE_ALT,
                Palette.TEXT_SECONDARY,
                null,
                Palette.BORDER,
                40,
                true
            ) {
                taskVisibleLimit = TASK_PAGE_SIZE
                renderTaskHistoryList()
            }
            taskHistoryListBox.addView(collapseBtn, kit.lpMatchWrap(10))
        }
    }

    private fun syncDetailExpandToggleLabel() {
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

    private fun applyStepExpandedState(holder: StepRowHolder) {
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

    private fun buildStepRowView(idx: Int, stepItem: TaskStepDetail, isLast: Boolean): View {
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
                addView(View(this@Dashboard).apply {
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
                val detailTop = LinearLayout(this@Dashboard).apply {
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
        val holder = StepRowHolder(idx, hasDetail, headRow, summaryView, chevronView, detailBox)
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
    private fun renderTaskDetail(perms: PermissionStatus, llm: LlmConfig, aiRunning: Boolean) {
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
                Toast.makeText(this@Dashboard, "已填入任务输入框", Toast.LENGTH_SHORT).show()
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

    private fun taskStatusVisual(status: String): Triple<String, Int, Int> = when (status) {
        "completed" -> Triple("ic_check_circle", Palette.EMERALD, Palette.EMERALD_BG)
        "running" -> Triple("ic_sparkles", Palette.AI_BLUE, Palette.AI_BLUE_BG)
        "stopped" -> Triple("ic_alert_triangle", Palette.AMBER, Palette.AMBER_BG)
        else -> Triple("ic_error_circle", Palette.CRIMSON, Palette.CRIMSON_BG)
    }

    private fun formatTaskTime(tsMs: Long): String {
        if (tsMs <= 0L) return ""
        val nowDay = dayFmt.format(Date())
        val recDay = dayFmt.format(Date(tsMs))
        return if (nowDay == recDay) "今天 ${timeFmt.format(Date(tsMs)).take(5)}" else dateTimeFmt.format(Date(tsMs))
    }

    private fun formatDuration(ms: Long): String = when {
        ms < 1_000L -> "${ms}ms"
        ms < 60_000L -> String.format(Locale.US, "%.1fs", ms / 1000.0)
        else -> "${ms / 60_000}m${(ms % 60_000) / 1000}s"
    }

    // -------------------------------------------------------------------------
    // Page 2: Connect (MCP Core & Keys)
    // -------------------------------------------------------------------------
    private fun renderConnectPage(
        perms: PermissionStatus,
        cfg: ServerConfig,
        active: Boolean,
        aiRunning: Boolean,
        keys: List<ApiKeyRecord>,
        calls: List<McpCallLog>
    ) {
        connectColumn.removeAllViews()

        // Card 1: MCP Service Control
        val svcCard = kit.card(
            if (active) Palette.SURFACE else Palette.SURFACE,
            if (active) Palette.EMERALD_DARK else Palette.BORDER
        )
        val statusBadge = if (active) {
            kit.pill("运行中 · :${agent.boundPort}", Palette.EMERALD_BG, Palette.EMERALD, Palette.EMERALD).root
        } else {
            kit.pill("已停止", Palette.SURFACE_ALT, Palette.TEXT_SECONDARY, Palette.TEXT_MUTED).root
        }
        svcCard.addView(kit.sectionHeader("MCP 内核服务", statusBadge))
        svcCard.addView(
            kit.text(
                if (cfg.bindAll) "监听 0.0.0.0:${agent.boundPort}（本机回环 + 局域网均可直连）"
                else "仅监听本机回环 127.0.0.1:${agent.boundPort}",
                12.5f, Palette.TEXT_SECONDARY
            ),
            kit.lpMatchWrap(5)
        )
        if (active) {
            val stopLabel = if (aiRunning) "停止 MCP 服务（同时停止 AI 任务）" else "停止 MCP 服务"
            svcCard.addView(
                kit.button(stopLabel, Palette.CRIMSON_SOLID, Palette.WHITE, "ic_stop", 0, 48, true) {
                    if (aiRunning) {
                        confirm("同时停止 AI 任务？", "停止 MCP 服务也会中止当前正在执行的 AI 任务，确认停止？", "确认停止") {
                            agent.stop()
                        }
                    } else {
                        agent.stop()
                    }
                },
                kit.lpMatchWrap(12)
            )
        } else {
            svcCard.addView(
                kit.button("启动 MCP 服务", Palette.EMERALD, Palette.EMERALD_INK, "ic_play", 0, 48, perms.notifications) {
                    agent.start()
                },
                kit.lpMatchWrap(12)
            )
            if (!perms.notifications) {
                svcCard.addView(
                    kit.text("请先在「设置」中开启前台通知权限后再启动服务。", 12.5f, Palette.AMBER, bold = true),
                    kit.lpMatchWrap(8)
                )
            }
        }
        connectColumn.addView(svcCard, kit.lpMatchWrap(0))

        // Card 2: Streamable HTTP Endpoint Terminal (clean, no copy buttons here per user preference)
        val epCard = kit.card()
        epCard.addView(kit.sectionHeader("Streamable HTTP 接入地址"))
        epCard.addView(
            kit.text("无需电脑后端，手机本机 dsh / Termux 或局域网电脑 Agent 均可直连。", 12.5f, Palette.TEXT_SECONDARY),
            kit.lpMatchWrap(4)
        )

        val segBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = kit.shape(Palette.TERMINAL_BG, 10, Palette.BORDER, 1)
            setPadding(kit.dp(3), kit.dp(3), kit.dp(3), kit.dp(3))
        }
        fun segOption(label: String, iconName: String, selected: Boolean, onTap: () -> Unit): LinearLayout =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isClickable = true
                setPadding(kit.dp(8), kit.dp(8), kit.dp(8), kit.dp(8))
                background = if (selected) kit.shape(Palette.EMERALD_BG, 8, Palette.EMERALD_DARK, 1) else null
                addView(kit.icon(iconName, 15, if (selected) Palette.EMERALD else Palette.TEXT_MUTED).apply {
                    (layoutParams as LinearLayout.LayoutParams).marginEnd = kit.dp(6)
                })
                addView(kit.text(label, 12.5f, if (selected) Palette.EMERALD else Palette.TEXT_SECONDARY, bold = true))
                setOnClickListener { onTap() }
            }
        segBar.addView(
            segOption("局域网电脑", "ic_monitor", showLanEndpoint) {
                if (!showLanEndpoint) { showLanEndpoint = true; refreshUi(force = true) }
            },
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        segBar.addView(
            segOption("手机本机 (dsh)", "ic_phone", !showLanEndpoint) {
                if (showLanEndpoint) { showLanEndpoint = false; refreshUi(force = true) }
            },
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        epCard.addView(segBar, kit.lpMatchWrap(10))

        val lanIps = agent.lanAddresses()
        val termText = if (showLanEndpoint) {
            if (!cfg.bindAll) {
                "局域网访问已关闭（仅监听 127.0.0.1）\n前往「设置 → 服务与网络」可开启 0.0.0.0"
            } else if (lanIps.isEmpty()) {
                "未检测到局域网 Wi-Fi IP\n请连接 Wi-Fi 后刷新查看"
            } else {
                buildString {
                    lanIps.forEachIndexed { idx, ip ->
                        if (idx > 0) append('\n')
                        append("http://$ip:${agent.boundPort}/mcp")
                    }
                    append("\nAuthorization: Bearer <API Key>")
                }
            }
        } else {
            "${agent.loopbackUrl()}\nAuthorization: Bearer <API Key>"
        }
        epCard.addView(kit.terminalBox(termText), kit.lpMatchWrap(10))
        connectColumn.addView(epCard, kit.lpMatchWrap(12))

        // Card 3: API Keys Management (tap any key -> 3-button dialog)
        val keyCard = kit.card()
        val addKeyBtn = kit.compactChipButton("新建", "ic_plus", Palette.EMERALD_BG, Palette.EMERALD, Palette.EMERALD_DARK) {
            showCreateKeyDialog()
        }
        keyCard.addView(kit.sectionHeader("接入密钥（${keys.size} 把）", addKeyBtn))
        keyCard.addView(
            kit.text("点击任意密钥可复制 Token、复制 Agent 配置 Prompt 或独立吊销。", 12.5f, Palette.TEXT_SECONDARY),
            kit.lpMatchWrap(4)
        )
        for (k in keys) {
            val used = k.lastUsed > 0L
            val badgeText = if (used) timeFmt.format(Date(k.lastUsed)) else "未使用"
            keyCard.addView(
                kit.actionRow(
                    iconName = "ic_key",
                    iconTint = if (used) Palette.EMERALD else Palette.TEXT_SECONDARY,
                    iconBg = if (used) Palette.EMERALD_BG else Palette.TERMINAL_BG,
                    title = k.name,
                    subtitle = k.prefix,
                    badgeText = badgeText,
                    badgeBg = if (used) Palette.EMERALD_BG else Palette.TERMINAL_BG,
                    badgeFg = if (used) Palette.EMERALD else Palette.TEXT_MUTED,
                    showChevron = true
                ) { showKeyActionsDialog(k) },
                kit.lpMatchWrap(8)
            )
        }
        connectColumn.addView(keyCard, kit.lpMatchWrap(12))

        // Card 4: Recent MCP Calls
        val logCard = kit.card()
        val toggleLogBtn = if (calls.size > 4) {
            kit.compactChipButton(if (showAllLogs) "收起" else "展开 (${calls.size})") {
                showAllLogs = !showAllLogs
                refreshUi(force = true)
            }
        } else null
        logCard.addView(kit.sectionHeader("最近 MCP 调用", toggleLogBtn))
        if (calls.isEmpty()) {
            logCard.addView(
                kit.text("等待外部 Agent 发来第一次调用…", 12.5f, Palette.TEXT_MUTED),
                kit.lpMatchWrap(8)
            )
        } else {
            val visible = if (showAllLogs) calls.take(12) else calls.take(4)
            for (c in visible) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(kit.dp(10), kit.dp(8), kit.dp(10), kit.dp(8))
                    background = kit.shape(Palette.TERMINAL_BG, 9, Palette.BORDER, 1)
                    addView(kit.icon(if (c.ok) "ic_check_circle" else "ic_error_circle", 16, if (c.ok) Palette.EMERALD else Palette.CRIMSON))
                    addView(
                        kit.text(c.tool, 13f, Palette.TEXT_PRIMARY, bold = true, mono = true, maxLines = 1),
                        LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = kit.dp(8) }
                    )
                    addView(kit.text("${c.keyName} · ${c.durationMs}ms", 11.5f, Palette.TEXT_MUTED, mono = true))
                }
                logCard.addView(row, kit.lpMatchWrap(7))
            }
        }
        connectColumn.addView(logCard, kit.lpMatchWrap(12))
    }

    // -------------------------------------------------------------------------
    // Page 3: Settings (Permissions, Security Policy, Network, Tools, Guide)
    // -------------------------------------------------------------------------
    private fun renderSettingsPage(
        perms: PermissionStatus,
        policy: SecurityPolicy,
        cfg: ServerConfig,
        active: Boolean,
        aiRunning: Boolean
    ) {
        settingsColumn.removeAllViews()
        val locked = active || aiRunning

        // Card 1: Permissions
        val permCard = kit.card()
        val readyCount = (if (perms.accessibility) 1 else 0) + (if (perms.notifications) 1 else 0)
        permCard.addView(
            kit.sectionHeader(
                "权限与运行",
                kit.pill(
                    "$readyCount/2 必需",
                    if (perms.coreReady) Palette.EMERALD_BG else Palette.AMBER_BG,
                    if (perms.coreReady) Palette.EMERALD else Palette.AMBER
                ).root
            )
        )
        permCard.addView(
            kit.actionRow(
                iconName = "ic_accessibility",
                iconTint = if (perms.accessibility) Palette.EMERALD else Palette.CRIMSON,
                iconBg = if (perms.accessibility) Palette.EMERALD_BG else Palette.CRIMSON_BG,
                title = "无障碍服务（必需）",
                subtitle = "读取屏幕控件树并执行点击、滑动与输入",
                badgeText = if (perms.accessibility) "已连接" else "去开启",
                badgeBg = if (perms.accessibility) Palette.EMERALD_BG else Palette.CRIMSON_BG,
                badgeFg = if (perms.accessibility) Palette.EMERALD else Palette.CRIMSON
            ) { openSettings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
            kit.lpMatchWrap(10)
        )
        permCard.addView(
            kit.actionRow(
                iconName = "ic_bell",
                iconTint = if (perms.notifications) Palette.EMERALD else Palette.CRIMSON,
                iconBg = if (perms.notifications) Palette.EMERALD_BG else Palette.CRIMSON_BG,
                title = "前台通知（必需）",
                subtitle = "执行任务时可随时从通知栏一键叫停",
                badgeText = if (perms.notifications) "已开启" else "去开启",
                badgeBg = if (perms.notifications) Palette.EMERALD_BG else Palette.CRIMSON_BG,
                badgeFg = if (perms.notifications) Palette.EMERALD else Palette.CRIMSON
            ) { notificationSettings() },
            kit.lpMatchWrap(8)
        )
        permCard.addView(
            kit.actionRow(
                iconName = "ic_battery",
                iconTint = if (perms.batteryUnrestricted) Palette.EMERALD else Palette.AMBER,
                iconBg = if (perms.batteryUnrestricted) Palette.EMERALD_BG else Palette.AMBER_BG,
                title = "电池优化（推荐）",
                subtitle = "关闭省电限制，防止后台冻结本地 MCP 服务",
                badgeText = if (perms.batteryUnrestricted) "无限制" else "建议调整",
                badgeBg = if (perms.batteryUnrestricted) Palette.EMERALD_BG else Palette.AMBER_BG,
                badgeFg = if (perms.batteryUnrestricted) Palette.EMERALD else Palette.AMBER
            ) { openSettings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), appDetailsIntent()) },
            kit.lpMatchWrap(8)
        )
        permCard.addView(autoStartRow(), kit.lpMatchWrap(8))
        permCard.addView(
            kit.button("打开应用详情（允许受限设置）", Palette.SURFACE_ALT, Palette.EMERALD, "ic_settings", Palette.BORDER_BRIGHT, 42, true) {
                openSettings(appDetailsIntent())
            },
            kit.lpMatchWrap(10)
        )
        settingsColumn.addView(permCard, kit.lpMatchWrap(0))

        // Card 2: Security Policy
        val polCard = kit.card()
        val polTrailing = if (locked) {
            kit.pill("运行中锁定", Palette.AMBER_BG, Palette.AMBER).root
        } else {
            kit.pill("仅本机可改", Palette.SURFACE_ALT, Palette.TEXT_SECONDARY).root
        }
        polCard.addView(kit.sectionHeader("安全策略", polTrailing))
        if (locked) {
            polCard.addView(
                kit.text("MCP 服务或 AI 任务运行中已锁定策略，停止后可切换。", 12.5f, Palette.AMBER),
                kit.lpMatchWrap(6)
            )
        }
        for (p in SecurityPolicy.entries) {
            val selected = p == policy
            val isFull = p == SecurityPolicy.FULL_ACCESS
            val tint = when {
                selected && isFull -> Palette.CRIMSON
                selected -> Palette.EMERALD
                else -> Palette.TEXT_MUTED
            }
            val bg = when {
                selected && isFull -> Palette.CRIMSON_BG
                selected -> Palette.EMERALD_BG
                else -> Palette.SURFACE_ALT
            }
            val stroke = when {
                selected && isFull -> Palette.CRIMSON
                selected -> Palette.EMERALD_DARK
                else -> Palette.BORDER
            }
            val tag = when (p) {
                SecurityPolicy.BALANCED -> "默认"
                SecurityPolicy.FULL_ACCESS -> "高风险"
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = kit.dp(50)
                setPadding(kit.dp(12), kit.dp(10), kit.dp(12), kit.dp(10))
                isClickable = !locked
                isFocusable = !locked
                background = if (!locked) kit.ripple(bg, 12, stroke, 1) else kit.shape(bg, 12, stroke, 1)
                addView(kit.icon(if (isFull) "ic_shield_alert" else "ic_shield_check", 19, tint))
                addView(
                    kit.text(policyLabel(p), 14f, if (selected) Palette.TEXT_PRIMARY else Palette.TEXT_SECONDARY, bold = selected),
                    LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = kit.dp(10) }
                )
                addView(
                    kit.pill(
                        tag,
                        if (isFull) Palette.CRIMSON_BG else Palette.TERMINAL_BG,
                        if (isFull) Palette.CRIMSON else if (selected) Palette.EMERALD else Palette.TEXT_MUTED
                    ).root
                )
                if (!locked) setOnClickListener { selectPolicy(p) }
            }
            polCard.addView(row, kit.lpMatchWrap(8))
        }

        // Live Selected Policy Detail Panel
        val (detailTitle, detailBody) = policyDetailBox(policy)
        val isFull = policy == SecurityPolicy.FULL_ACCESS
        val detailPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = kit.shape(
                if (isFull) Palette.CRIMSON_BG else Palette.TERMINAL_BG,
                11,
                if (isFull) Palette.CRIMSON else Palette.EMERALD_DARK,
                1
            )
            setPadding(kit.dp(13), kit.dp(11), kit.dp(13), kit.dp(11))
            addView(kit.text(detailTitle, 13f, if (isFull) Palette.CRIMSON else Palette.EMERALD, bold = true))
            addView(kit.text(detailBody, 12.5f, Palette.TEXT_PRIMARY), kit.lpMatchWrap(5))
        }
        polCard.addView(detailPanel, kit.lpMatchWrap(10))
        settingsColumn.addView(polCard, kit.lpMatchWrap(12))

        // Card 3: Service & Network
        val netCard = kit.card()
        netCard.addView(
            kit.sectionHeader(
                "服务与网络",
                if (active) kit.pill("运行中锁定", Palette.AMBER_BG, Palette.AMBER).root else null
            )
        )
        netCard.addView(
            kit.actionRow(
                iconName = "ic_sparkles",
                iconTint = if (agent.overlayEnabled) Palette.EMERALD else Palette.TEXT_MUTED,
                iconBg = if (agent.overlayEnabled) Palette.EMERALD_BG else Palette.TERMINAL_BG,
                title = "屏幕操作可视化",
                subtitle = "实时显示边缘微光、点击涟漪、滑动轨迹与 AI 思考浮窗",
                badgeText = if (agent.overlayEnabled) "已开启" else "已关闭",
                badgeBg = if (agent.overlayEnabled) Palette.EMERALD_BG else Palette.TERMINAL_BG,
                badgeFg = if (agent.overlayEnabled) Palette.EMERALD else Palette.TEXT_MUTED,
                showChevron = false,
                enabled = true
            ) { agent.setOverlayEnabled(!agent.overlayEnabled) },
            kit.lpMatchWrap(10)
        )
        netCard.addView(
            kit.actionRow(
                iconName = "ic_terminal",
                iconTint = Palette.EMERALD,
                iconBg = Palette.TERMINAL_BG,
                title = "监听端口",
                subtitle = "默认 18080，停止服务后可修改",
                badgeText = cfg.port.toString(),
                badgeBg = Palette.TERMINAL_BG,
                badgeFg = Palette.EMERALD,
                showChevron = !active,
                enabled = !active
            ) { showPortDialog() },
            kit.lpMatchWrap(8)
        )
        netCard.addView(
            kit.actionRow(
                iconName = "ic_wifi",
                iconTint = if (cfg.bindAll) Palette.EMERALD else Palette.TEXT_SECONDARY,
                iconBg = if (cfg.bindAll) Palette.EMERALD_BG else Palette.TERMINAL_BG,
                title = "监听范围",
                subtitle = if (cfg.bindAll) "0.0.0.0（本机 + 局域网）" else "127.0.0.1（仅本机回环）",
                badgeText = if (cfg.bindAll) "本机+局域网" else "仅本机",
                badgeBg = if (cfg.bindAll) Palette.EMERALD_BG else Palette.TERMINAL_BG,
                badgeFg = if (cfg.bindAll) Palette.EMERALD else Palette.TEXT_SECONDARY,
                showChevron = false,
                enabled = !active
            ) { agent.updateConfig(cfg.copy(bindAll = !cfg.bindAll)) },
            kit.lpMatchWrap(8)
        )
        netCard.addView(
            kit.actionRow(
                iconName = "ic_lock",
                iconTint = if (cfg.keepOnLock) Palette.EMERALD else Palette.TEXT_MUTED,
                iconBg = Palette.TERMINAL_BG,
                title = "息屏保持运行",
                subtitle = "锁屏期间操作仍会被安全策略拦截",
                badgeText = if (cfg.keepOnLock) "已开启" else "已关闭",
                badgeBg = if (cfg.keepOnLock) Palette.EMERALD_BG else Palette.TERMINAL_BG,
                badgeFg = if (cfg.keepOnLock) Palette.EMERALD else Palette.TEXT_MUTED,
                showChevron = false,
                enabled = !active
            ) { agent.updateConfig(cfg.copy(keepOnLock = !cfg.keepOnLock)) },
            kit.lpMatchWrap(8)
        )
        netCard.addView(
            kit.actionRow(
                iconName = "ic_play",
                iconTint = if (cfg.autoStart) Palette.EMERALD else Palette.TEXT_MUTED,
                iconBg = Palette.TERMINAL_BG,
                title = "开机 / 恢复自启动",
                subtitle = "重启手机或无障碍恢复后自动恢复 MCP 服务",
                badgeText = if (cfg.autoStart) "已开启" else "已关闭",
                badgeBg = if (cfg.autoStart) Palette.EMERALD_BG else Palette.TERMINAL_BG,
                badgeFg = if (cfg.autoStart) Palette.EMERALD else Palette.TEXT_MUTED,
                showChevron = false,
                enabled = !active
            ) { agent.updateConfig(cfg.copy(autoStart = !cfg.autoStart)) },
            kit.lpMatchWrap(8)
        )
        settingsColumn.addView(netCard, kit.lpMatchWrap(12))

        // Card 4: Tools & Guide
        val extraCard = kit.card()
        val tools = evaluateTools(perms, policy, agent.device.profile.capabilities)
        val readyGroups = tools.count { it.available }
        extraCard.addView(
            kit.actionRow(
                iconName = "ic_terminal",
                iconTint = Palette.AI_BLUE,
                iconBg = Palette.AI_BLUE_BG,
                title = "Agent 与 MCP 工具",
                subtitle = if (showToolsList) "点击收起工具能力明细" else "点击查看各工具当前权限就绪状态",
                badgeText = "$readyGroups/${tools.size} 组",
                badgeBg = if (readyGroups == tools.size) Palette.EMERALD_BG else Palette.AMBER_BG,
                badgeFg = if (readyGroups == tools.size) Palette.EMERALD else Palette.AMBER,
                showChevron = true
            ) {
                showToolsList = !showToolsList
                refreshUi(force = true)
            }
        )
        if (showToolsList) {
            for (t in tools) {
                val r = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(kit.dp(10), kit.dp(7), kit.dp(10), kit.dp(7))
                    background = kit.shape(Palette.TERMINAL_BG, 9)
                    addView(kit.icon(if (t.available) "ic_check_circle" else "ic_alert_triangle", 15, if (t.available) Palette.EMERALD else Palette.AMBER))
                    val c = LinearLayout(this@Dashboard).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(kit.text(t.name, 13f, Palette.TEXT_PRIMARY, bold = true, mono = true))
                        addView(kit.text(t.summary, 11.5f, Palette.TEXT_SECONDARY))
                    }
                    addView(c, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = kit.dp(8) })
                }
                extraCard.addView(r, kit.lpMatchWrap(6))
            }
        }
        extraCard.addView(
            kit.actionRow(
                iconName = "ic_book",
                iconTint = Palette.EMERALD,
                iconBg = Palette.EMERALD_BG,
                title = "新手使用引导",
                subtitle = "重新查看权限配置向导与受限设置图解",
                showChevron = true
            ) {
                showingOnboarding = true
                refreshUi(force = true)
            },
            kit.lpMatchWrap(8)
        )
        extraCard.addView(
            kit.text(
                "安全底线：不开放 Shell、文件读写、APK 安装/卸载、强停应用与剪贴板读取；Manoe 自身界面始终受保护。",
                11.5f, Palette.TEXT_MUTED
            ),
            kit.lpMatchWrap(10)
        )
        settingsColumn.addView(extraCard, kit.lpMatchWrap(12))
    }

    // -------------------------------------------------------------------------
    // Page 4: First-Run Guided Onboarding Wizard
    // -------------------------------------------------------------------------
    private fun renderOnboardingPage(perms: PermissionStatus) {
        onboardingColumn.removeAllViews()

        val doneSteps = (if (perms.accessibility) 1 else 0) + (if (perms.notifications) 1 else 0)

        // Top row: brand + skip
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(kit.icon("mark", 28, tint = null))
            addView(
                kit.text("Manoe", 19f, Palette.TEXT_PRIMARY, bold = true),
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = kit.dp(10) }
            )
            addView(kit.compactChipButton("跳过引导") {
                agent.setOnboardingDone(true)
                showingOnboarding = false
                refreshUi(force = true)
            })
        }
        onboardingColumn.addView(top, kit.lpMatchWrap(6))

        // Progress bar
        val progRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val barTrack = FrameLayout(this).apply {
            background = kit.shape(Palette.SURFACE_ALT, 6)
            layoutParams = LinearLayout.LayoutParams(0, kit.dp(8), 1f)
        }
        val barFill = View(this).apply {
            background = kit.shape(Palette.EMERALD, 6)
            layoutParams = FrameLayout.LayoutParams(0, -1)
        }
        barTrack.addView(barFill)
        barTrack.post {
            val targetW = (barTrack.width * doneSteps / 2f).toInt()
            barFill.layoutParams = FrameLayout.LayoutParams(maxOf(kit.dp(12), targetW), -1)
        }
        progRow.addView(barTrack)
        progRow.addView(
            kit.text("$doneSteps/2", 13f, Palette.EMERALD, bold = true, mono = true),
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = kit.dp(10) }
        )
        onboardingColumn.addView(
            kit.text(
                if (perms.coreReady) "手机已准备好" else "先完成 2 项简单授权",
                23f, Palette.TEXT_PRIMARY, bold = true
            ),
            kit.lpMatchWrap(18)
        )
        onboardingColumn.addView(progRow, kit.lpMatchWrap(10))

        if (!perms.accessibility) {
            // Step 1: Accessibility
            val card = kit.card(Palette.SURFACE, Palette.BORDER_BRIGHT, 18, 18, 16)
            card.addView(kit.iconBadge("ic_accessibility", Palette.EMERALD, Palette.EMERALD_BG, 48, 26))
            card.addView(kit.text("第 1 步 · 让 Manoe 看懂并操作屏幕", 17f, Palette.TEXT_PRIMARY, bold = true), kit.lpMatchWrap(12))
            card.addView(
                kit.text("AI 需要通过无障碍服务读取界面控件并执行点击。密码框与敏感页面始终自动脱敏遮黑。", 13.5f, Palette.TEXT_SECONDARY),
                kit.lpMatchWrap(6)
            )
            card.addView(
                kit.terminalBox("① 打开系统无障碍设置\n② 找到「已下载的应用」\n③ 选择 Manoe 并打开开关"),
                kit.lpMatchWrap(12)
            )
            card.addView(
                kit.button("去开启无障碍服务", Palette.EMERALD, Palette.EMERALD_INK, "ic_accessibility", 0, 50, true) {
                    openSettings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                },
                kit.lpMatchWrap(14)
            )
            card.addView(
                kit.button(
                    if (showRestrictedDiagram) "收起受限设置图解" else "提示「受限设置」？点这里看 3 步图解",
                    Palette.SURFACE_ALT, Palette.AMBER, "ic_alert_triangle", Palette.BORDER_BRIGHT, 44, true
                ) {
                    showRestrictedDiagram = !showRestrictedDiagram
                    refreshUi(force = true)
                },
                kit.lpMatchWrap(10)
            )
            if (showRestrictedDiagram) {
                val diag = kit.card(Palette.TERMINAL_BG, Palette.AMBER, 14, 12, 12)
                diag.addView(kit.text(agent.device.profile.restrictedSettingsTitle, 13f, Palette.AMBER, bold = true))
                diag.addView(
                    kit.text(
                        "① 点击下方「打开应用详情」进入 Manoe 应用信息页\n" +
                            "② 点击页面右上角「⋮」更多菜单 → 选择「允许受限设置」\n" +
                            "③ 返回「无障碍设置」即可正常开启 Manoe",
                        12.5f, Palette.TEXT_PRIMARY
                    ),
                    kit.lpMatchWrap(6)
                )
                diag.addView(
                    kit.button("打开应用详情", Palette.AMBER_BG, Palette.AMBER, "ic_settings", Palette.AMBER, 42, true) {
                        openSettings(appDetailsIntent())
                    },
                    kit.lpMatchWrap(10)
                )
                card.addView(diag, kit.lpMatchWrap(10))
            }
            card.addView(
                kit.text("开启后切回 Manoe，将自动检测并进入下一步。", 12f, Palette.TEXT_MUTED).apply { gravity = Gravity.CENTER },
                kit.lpMatchWrap(10)
            )
            onboardingColumn.addView(card, kit.lpMatchWrap(16))
        } else if (!perms.notifications) {
            // Step 2: Notifications
            val card = kit.card(Palette.SURFACE, Palette.BORDER_BRIGHT, 18, 18, 16)
            card.addView(kit.iconBadge("ic_bell", Palette.EMERALD, Palette.EMERALD_BG, 48, 26))
            card.addView(kit.text("第 2 步 · 随时从通知栏一键叫停", 17f, Palette.TEXT_PRIMARY, bold = true), kit.lpMatchWrap(12))
            card.addView(
                kit.text("无障碍服务已连接 ✓\n开启通知后，任务或 MCP 运行期间状态栏会常驻紧急「立即停止」按钮，同时防止后台服务被系统冻结。", 13.5f, Palette.TEXT_SECONDARY),
                kit.lpMatchWrap(6)
            )
            card.addView(
                kit.button("开启前台通知权限", Palette.EMERALD, Palette.EMERALD_INK, "ic_bell", 0, 50, true) {
                    notificationSettings()
                },
                kit.lpMatchWrap(16)
            )
            onboardingColumn.addView(card, kit.lpMatchWrap(16))
        } else {
            // Ready! Dual-mode launch choices
            val okCard = kit.card(Palette.EMERALD_BG, Palette.EMERALD_DARK, 16, 14, 14)
            val okRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(kit.icon("ic_check_circle", 24, Palette.EMERALD))
                addView(
                    kit.text("无障碍与前台通知均已就绪，选一种方式开始使用：", 14f, Palette.TEXT_PRIMARY, bold = true),
                    LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = kit.dp(10) }
                )
            }
            okCard.addView(okRow)
            onboardingColumn.addView(okCard, kit.lpMatchWrap(14))
            onboardingColumn.addView(autoStartRow(), kit.lpMatchWrap(12))

            val policyHint = if (agent.policy == SecurityPolicy.BALANCED)
                "平衡模式 · 默认保护锁屏、密码框和敏感授权页。可在设置中更改。"
            else "完全控制已启用，系统页面可被操作。可在设置中恢复平衡模式。"
            onboardingColumn.addView(kit.text(policyHint, 13f,
                if (agent.policy == SecurityPolicy.BALANCED) Palette.TEXT_SECONDARY else Palette.AMBER),
                kit.lpMatchWrap(12))

            // Option A: Autonomous AI Tasks
            val aiCard = kit.card(Palette.SURFACE, Palette.EMERALD_DARK, 16, 16, 14)
            aiCard.addView(kit.iconBadge("ic_sparkles", Palette.EMERALD, Palette.EMERALD_BG, 40, 20))
            aiCard.addView(kit.text("方式 A · 让手机自主完成任务（推荐）", 16f, Palette.TEXT_PRIMARY, bold = true), kit.lpMatchWrap(10))
            aiCard.addView(
                kit.text("填入任意 OpenAI 兼容模型 API，无需电脑或其他客户端，直接在手机输入需求即可自主执行。", 13f, Palette.TEXT_SECONDARY),
                kit.lpMatchWrap(4)
            )
            aiCard.addView(
                kit.button("配置模型并进入任务页", Palette.EMERALD, Palette.EMERALD_INK, "ic_sparkles", 0, 48, true) {
                    agent.setOnboardingDone(true)
                    showingOnboarding = false
                    activeTab = Tab.TASK
                    refreshUi(force = true)
                    if (!agent.llmConfig.isConfigured) showLlmConfigDialog()
                },
                kit.lpMatchWrap(12)
            )
            onboardingColumn.addView(aiCard, kit.lpMatchWrap(12))

            // Option B: External Agent via MCP
            val mcpCard = kit.card(Palette.SURFACE, Palette.BORDER_BRIGHT, 16, 16, 14)
            mcpCard.addView(kit.iconBadge("ic_link", Palette.AI_BLUE, Palette.AI_BLUE_BG, 40, 20))
            mcpCard.addView(kit.text("方式 B · 连接已有的 AI Agent（MCP）", 16f, Palette.TEXT_PRIMARY, bold = true), kit.lpMatchWrap(10))
            mcpCard.addView(
                kit.text("启动本机 MCP 内核，一键复制配置 Prompt 接入手机本机 dsh / Termux 或局域网电脑端 Agent。", 13f, Palette.TEXT_SECONDARY),
                kit.lpMatchWrap(4)
            )
            mcpCard.addView(
                kit.button("前往 MCP 连接页", Palette.AI_BLUE_BG, Palette.AI_BLUE, "ic_link", Palette.AI_BLUE, 48, true) {
                    agent.setOnboardingDone(true)
                    showingOnboarding = false
                    activeTab = Tab.CONNECT
                    refreshUi(force = true)
                },
                kit.lpMatchWrap(12)
            )
            onboardingColumn.addView(mcpCard, kit.lpMatchWrap(12))

            // Optional battery tip
            if (!perms.batteryUnrestricted) {
                onboardingColumn.addView(
                    kit.actionRow(
                        iconName = "ic_battery",
                        iconTint = Palette.AMBER,
                        iconBg = Palette.AMBER_BG,
                        title = "推荐：关闭电池优化（可稍后设置）",
                        subtitle = "避免息屏后系统冻结本地 MCP 服务",
                        badgeText = "可选",
                        badgeBg = Palette.AMBER_BG,
                        badgeFg = Palette.AMBER
                    ) { openSettings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), appDetailsIntent()) },
                    kit.lpMatchWrap(12)
                )
            }
        }
    }

    // -------------------------------------------------------------------------
    // Dialogs (Dark Workbench Styled, FLAG_SECURE)
    // -------------------------------------------------------------------------
    private fun showKeyActionsDialog(key: ApiKeyRecord) {
        lateinit var dialog: AlertDialog
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dp(20), kit.dp(14), kit.dp(20), kit.dp(8))
            addView(
                kit.button("复制 Token", Palette.EMERALD, Palette.EMERALD_INK, "ic_key", 0, 48, true) {
                    copyText("${key.name} Token", key.token)
                    dialog.dismiss()
                },
                kit.lpMatchWrap(0)
            )
            addView(
                kit.button("复制 Agent 配置 Prompt", Palette.EMERALD_BG, Palette.EMERALD, "ic_sparkles", Palette.EMERALD_DARK, 48, true) {
                    copyText("${key.name} Agent 配置 Prompt", agent.buildAgentConfigPrompt(key))
                    dialog.dismiss()
                },
                kit.lpMatchWrap(10)
            )
            addView(
                kit.button("吊销密钥", Palette.CRIMSON_BG, Palette.CRIMSON, "ic_stop", Palette.CRIMSON, 48, true) {
                    dialog.dismiss()
                    confirm("吊销密钥「${key.name}」？", "使用该密钥的客户端将立即失去访问权限。", "确认吊销") {
                        agent.revokeApiKey(key.id)
                    }
                },
                kit.lpMatchWrap(10)
            )
        }
        dialog = AlertDialog.Builder(this)
            .setTitle("${key.name} · ${key.prefix}")
            .setView(box)
            .setNegativeButton("关闭", null)
            .create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
    }

    private fun showCreateKeyDialog() {
        val input = kit.inputField("客户端名称（如 dsh / claude / cursor）", 48)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dp(20), kit.dp(10), kit.dp(20), kit.dp(4))
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("新建 MCP API 密钥")
            .setMessage("为每个接入的客户端分配独立密钥，便于审计和单独吊销。")
            .setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton("创建") { _, _ ->
                val created = agent.createApiKey(input.text.toString())
                showKeyActionsDialog(created)
            }
            .create().apply {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                show()
            }
    }

    private fun showPortDialog() {
        val cfg = agent.config
        val input = kit.inputField("端口号 (1024-65535)", 5).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(cfg.port.toString())
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dp(20), kit.dp(10), kit.dp(20), kit.dp(4))
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("修改监听端口")
            .setMessage("默认 18080，重启 MCP 服务后生效。")
            .setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                val p = input.text.toString().trim().toIntOrNull()
                if (p == null || p !in 1024..65535) {
                    Toast.makeText(this, "请输入 1024..65535 的端口", Toast.LENGTH_SHORT).show()
                } else {
                    agent.updateConfig(cfg.copy(port = p))
                }
            }
            .create().apply {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                show()
            }
    }

    private fun editSystemPrompt(prompt: String, vision: Boolean, applyPrompt: (String) -> Unit) {
        val builtin = LlmConfig(vision = vision).defaultSystemPrompt()
        val editor = kit.inputField("留空使用内置提示词", 32_768, singleLine = false).apply {
            gravity = Gravity.TOP or Gravity.START
            minLines = 6
            maxLines = 16
            isVerticalScrollBarEnabled = true
            imeOptions = imeOptions or android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            setText(prompt.ifBlank { builtin })
            setSelection(0)
        }
        val content = LinearLayout(this).apply {
            setPadding(kit.dp(20), kit.dp(12), kit.dp(20), 0)
            addView(editor, kit.lpMatchWrap(0))
        }
        AlertDialog.Builder(this)
            .setTitle("系统提示词")
            .setView(content)
            .setNeutralButton("恢复默认", null)
            .setNegativeButton("取消", null)
            .setPositiveButton("应用") { _, _ ->
                val text = editor.text.toString()
                applyPrompt(if (text.isBlank() || text == builtin) "" else text)
            }
            .create().apply {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                show()
                getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                    editor.setText(builtin)
                    editor.setSelection(0)
                }
            }
    }

    private fun showLlmConfigDialog(initialProfileId: String? = null) {
        var editingStore = agent.llmProfiles
        var editingId = initialProfileId?.takeIf { id -> editingStore.profiles.any { it.id == id } }
            ?: editingStore.activeId
        var creatingNew = false
        var provider = LlmProvider.CUSTOM
        var systemPrompt = ""
        var probeGeneration = 0

        val nameField = kit.inputField("预设名称（如 主力视觉 / DeepSeek / 本地 Ollama）", 48)
        val urlField = kit.inputField("Base URL（如 https://api.openai.com/v1）", 512).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val keyField = kit.inputField("API Key（本地 Ollama 可留空）", 512).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val modelField = kit.inputField("模型名称（如 gpt-4.1 / qwen-vl-max）", 128)
        val stepsField = kit.inputField("最大步数（0 或留空为无限制）", 4).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val contextField = kit.inputField("上下文窗口（留空自动探测，如 128K / 1M）", 16)
        val visionCheck = CheckBox(this).apply {
            text = "启用多模态视觉（发送屏幕截图给模型）"
            setTextColor(Palette.TEXT_PRIMARY)
        }
        val probeStatus = kit.text("", 12f, Palette.TEXT_SECONDARY).apply { visibility = View.GONE }
        val providerSlot = FrameLayout(this)
        var protocol = provider.defaultProtocol
        val protocolSlot = FrameLayout(this)
        fun renderProtocol() {
            protocolSlot.removeAllViews()
            val note = if (protocol == LlmProtocol.RESPONSES && provider.useContinuation)
                "服务商可能保存对话和截图以续接上下文" else "每轮发送本地上下文"
            protocolSlot.addView(kit.actionRow("ic_cpu", Palette.AI_BLUE, Palette.AI_BLUE_BG,
                "协议 · ${protocol.label}", note) {
                val choices = LlmProtocol.entries
                AlertDialog.Builder(this).setTitle("选择接口协议")
                    .setSingleChoiceItems(choices.map { it.label }.toTypedArray(), protocol.ordinal) { picker, which ->
                        picker.dismiss()
                        protocol = choices[which]
                        renderProtocol()
                    }
                    .setNegativeButton("取消", null)
                    .create().apply { window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE); show() }
            })
        }
        val promptSlot = FrameLayout(this)
        val presetsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val presetsScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(presetsRow)
        }

        fun invalidateProbe() {
            probeGeneration++
            probeStatus.visibility = View.GONE
        }

        fun renderProvider() {
            val custom = provider == LlmProvider.CUSTOM
            urlField.visibility = if (custom) View.VISIBLE else View.GONE
            providerSlot.removeAllViews()
            providerSlot.addView(kit.actionRow(
                "ic_cpu", Palette.EMERALD, Palette.EMERALD_BG,
                "提供商 · ${provider.label}", if (custom) "" else urlField.text.toString()
            ) {
                val choices = LlmProvider.entries
                AlertDialog.Builder(this)
                    .setTitle("选择模型提供商")
                    .setSingleChoiceItems(choices.map { it.label }.toTypedArray(), provider.ordinal) { picker, which ->
                        picker.dismiss()
                        val selected = choices[which]
                        if (selected == provider) return@setSingleChoiceItems
                        fun switchProvider() {
                            provider = selected
                            protocol = selected.defaultProtocol
                            renderProtocol()
                            invalidateProbe()
                            keyField.text.clear()
                            modelField.text.clear()
                            contextField.text.clear()
                            urlField.setText(selected.baseUrl)
                            renderProvider()
                        }
                        if (keyField.text.isEmpty() && modelField.text.isEmpty() && contextField.text.isEmpty()) {
                            switchProvider()
                        } else {
                            AlertDialog.Builder(this)
                                .setTitle("切换到 ${selected.label}？")
                                .setMessage("将重置当前表单的地址、协议、密钥、模型名称和上下文窗口。保存后生效。")
                                .setNegativeButton("取消", null)
                                .setPositiveButton("切换") { _, _ -> switchProvider() }
                                .create().apply { window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE); show() }
                        }
                    }
                    .setNegativeButton("取消", null)
                    .create().apply {
                        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                        show()
                    }
            })
        }

        fun renderPrompt() {
            promptSlot.removeAllViews()
            val state = if (systemPrompt.isBlank()) "内置默认" else "自定义 · ${systemPrompt.length} 字符"
            promptSlot.addView(kit.actionRow(
                "ic_sparkles", Palette.AI_BLUE, Palette.AI_BLUE_BG, "系统提示词", state
            ) {
                editSystemPrompt(systemPrompt, visionCheck.isChecked) {
                    systemPrompt = it
                    renderPrompt()
                }
            })
        }

        // A null id identifies the in-progress new preset. Drafts live only in this dialog.
        data class Draft(val name: String, val config: LlmConfig, val steps: String, val context: String)
        val drafts = mutableMapOf<String?, Draft>()
        fun rememberDraft() {
            val cfg = LlmConfig(
                baseUrl = urlField.text.toString(), apiKey = keyField.text.toString(),
                model = modelField.text.toString(), vision = visionCheck.isChecked,
                provider = provider, systemPrompt = systemPrompt, protocol = protocol
            )
            drafts[if (creatingNew) null else editingId] = Draft(
                nameField.text.toString(), cfg, stepsField.text.toString(), contextField.text.toString()
            )
        }

        fun loadIntoFields(profile: LlmProfile?) {
            val draft = drafts[profile?.id]
            val cfg = draft?.config ?: profile?.config ?: LlmConfig()
            provider = cfg.provider
            protocol = cfg.protocol
            renderProtocol()
            systemPrompt = cfg.systemPrompt
            nameField.setText(draft?.name ?: profile?.name.orEmpty())
            urlField.setText(cfg.baseUrl)
            keyField.setText(cfg.apiKey)
            modelField.setText(cfg.model)
            stepsField.setText(draft?.steps ?: if (cfg.maxSteps > 0) cfg.maxSteps.toString() else "")
            contextField.setText(draft?.context ?: if (cfg.contextWindow > 0) ModelContextResolver.formatTokens(cfg.contextWindow) else "")
            visionCheck.isChecked = cfg.vision
            invalidateProbe()
            renderProvider()
            renderPrompt()
        }

        lateinit var dialog: AlertDialog

        fun renderPresetChips() {
            presetsRow.removeAllViews()
            for (p in editingStore.profiles) {
                val sel = !creatingNew && p.id == editingId
                val chip = kit.compactChipButton(
                    if (sel) "✓ ${p.name}" else p.name,
                    null,
                    if (sel) Palette.EMERALD_BG else Palette.SURFACE_ALT,
                    if (sel) Palette.EMERALD else Palette.TEXT_SECONDARY,
                    if (sel) Palette.EMERALD else Palette.BORDER
                ) {
                    if (sel) return@compactChipButton
                    rememberDraft()
                    creatingNew = false
                    editingId = p.id
                    loadIntoFields(p)
                    renderPresetChips()
                }
                presetsRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = kit.dp(6) })
            }
            val addChip = kit.compactChipButton(
                "+ 新建预设",
                null,
                if (creatingNew) Palette.AI_BLUE_BG else Palette.SURFACE_ALT,
                if (creatingNew) Palette.AI_BLUE else Palette.EMERALD,
                if (creatingNew) Palette.AI_BLUE else Palette.BORDER_BRIGHT
            ) {
                if (creatingNew) return@compactChipButton
                rememberDraft()
                creatingNew = true
                loadIntoFields(null)
                renderPresetChips()
            }
            presetsRow.addView(addChip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = kit.dp(6) })
            if (!creatingNew && editingStore.profiles.size > 1) {
                val delChip = kit.compactChipButton("删除当前", null, Palette.CRIMSON_BG, Palette.CRIMSON, Palette.CRIMSON) {
                    val id = editingId
                    AlertDialog.Builder(this)
                        .setTitle("删除模型预设？")
                        .setMessage("将立即删除此预设及其密钥和系统提示词，无法撤销。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("删除") { _, _ ->
                            if (agent.deleteLlmProfile(id)) {
                                drafts.remove(id)
                                editingStore = agent.llmProfiles
                                editingId = editingStore.activeId
                                loadIntoFields(editingStore.activeProfile)
                                renderPresetChips()
                            } else Toast.makeText(this, "删除失败，请稍后重试", Toast.LENGTH_LONG).show()
                        }
                        .create().apply { window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE); show() }
                }
                presetsRow.addView(delChip, LinearLayout.LayoutParams(-2, -2))
            }
        }

        loadIntoFields(editingStore.profiles.firstOrNull { it.id == editingId } ?: editingStore.activeProfile)
        renderPresetChips()

        val testBtn = kit.button("测试连接并拉取模型列表", Palette.SURFACE_ALT, Palette.EMERALD, "ic_cpu", Palette.BORDER_BRIGHT, 42, true) {
            val testUrl = urlField.text.toString().trim()
            if (!testUrl.startsWith("http://") && !testUrl.startsWith("https://")) {
                probeStatus.visibility = View.VISIBLE
                probeStatus.setTextColor(Palette.CRIMSON)
                probeStatus.text = "请先填写以 http:// 或 https:// 开头的 Base URL"
                return@button
            }
            val probeCfg = LlmConfig(
                baseUrl = testUrl,
                apiKey = keyField.text.toString().trim(),
                model = modelField.text.toString().trim()
            )
            val requestId = ++probeGeneration
            probeStatus.visibility = View.VISIBLE
            probeStatus.setTextColor(Palette.AI_BLUE)
            probeStatus.text = "正在连接 ${probeCfg.modelsEndpoint()} …"
            Thread {
                val res = ModelContextResolver.fetchModels(probeCfg)
                runOnUiThread {
                    if (isFinishing || isDestroyed || !dialog.isShowing || requestId != probeGeneration) return@runOnUiThread
                    if (testUrl != urlField.text.toString().trim() || probeCfg.apiKey != keyField.text.toString().trim()) {
                        invalidateProbe()
                        return@runOnUiThread
                    }
                    res.onSuccess { list ->
                        if (list.isEmpty()) {
                            probeStatus.setTextColor(Palette.EMERALD)
                            probeStatus.text = "✓ 接口连通（未返回模型清单，可手动填写模型名）"
                        } else {
                            probeStatus.setTextColor(Palette.EMERALD)
                            probeStatus.text = "✓ 连接成功，共发现 ${list.size} 个模型，点击可选择"
                            val labels = list.map { m ->
                                val ctx = m.contextWindow?.let { " · ${ModelContextResolver.formatTokens(it)}" }.orEmpty()
                                "${m.id}$ctx"
                            }.toTypedArray()
                            AlertDialog.Builder(this@Dashboard)
                                .setTitle("选择模型（${list.size}）")
                                .setItems(labels) { _, which ->
                                    val chosen = list[which]
                                    modelField.setText(chosen.id)
                                    if (nameField.text.isNullOrBlank() || nameField.text.toString() == "默认模型") {
                                        nameField.setText(chosen.id.substringAfterLast('/').take(28))
                                    }
                                    chosen.contextWindow?.let { w ->
                                        contextField.setText(ModelContextResolver.formatTokens(w))
                                    }
                                }
                                .setNegativeButton("关闭", null)
                                .create().apply {
                                    window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                                    show()
                                }
                        }
                    }.onFailure { err ->
                        probeStatus.setTextColor(Palette.CRIMSON)
                        probeStatus.text = "✗ 测试失败：${err.message?.take(140) ?: "无法连接"}"
                    }
                }
            }.apply { isDaemon = true }.start()
        }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dp(20), kit.dp(10), kit.dp(20), kit.dp(4))
            addView(presetsScroll, kit.lpMatchWrap(2))
            addView(nameField, kit.lpMatchWrap(10))
            addView(providerSlot, kit.lpMatchWrap(8))
            addView(protocolSlot, kit.lpMatchWrap(4))
            addView(urlField, kit.lpMatchWrap(8))
            addView(keyField, kit.lpMatchWrap(8))
            addView(modelField, kit.lpMatchWrap(8))
            addView(testBtn, kit.lpMatchWrap(8))
            addView(probeStatus, kit.lpMatchWrap(6))
            addView(promptSlot, kit.lpMatchWrap(10))
            addView(stepsField, kit.lpMatchWrap(8))
            addView(contextField, kit.lpMatchWrap(8))
            addView(visionCheck, kit.lpMatchWrap(8))
        }
        val scroll = ScrollView(this).apply { addView(box) }
        dialog = AlertDialog.Builder(this)
            .setTitle("模型预设与 API 配置")
            .setView(scroll)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存并启用", null)
            .create().apply {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                show()
            }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val url = urlField.text.toString().trim()
                val model = modelField.text.toString().trim()
                val steps = stepsField.text.toString().trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
                val rawCtx = contextField.text.toString().trim()
                val ctxWindow = ModelContextResolver.parseWindowInput(rawCtx)
                if (rawCtx.isNotEmpty() && rawCtx != "0" && ctxWindow == 0) {
                    Toast.makeText(this, "上下文窗口格式无效，可填如 128K / 1M / 200000 或留空", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                if ((!url.startsWith("http://") && !url.startsWith("https://")) || Uri.parse(url).host.isNullOrBlank()) {
                    Toast.makeText(this, "Base URL 需以 http:// 或 https:// 开头", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                if (model.isBlank()) {
                    modelField.error = "请填写或选择模型"
                    modelField.requestFocus()
                    return@setOnClickListener
                }
                val profileId = if (creatingNew) "p_${System.currentTimeMillis()}" else editingId
                val profileName = nameField.text.toString().trim()
                    .ifEmpty { model.substringAfterLast('/').take(28).ifEmpty { "默认模型" } }
                val cfg = LlmConfig(
                    baseUrl = url,
                    apiKey = keyField.text.toString().trim(),
                    model = model,
                    vision = visionCheck.isChecked,
                    maxSteps = steps,
                    contextWindow = ctxWindow,
                    provider = provider,
                    protocol = protocol,
                    systemPrompt = systemPrompt
                )
                if (agent.saveLlmProfile(LlmProfile(profileId, profileName, cfg), activate = true)) {
                    dialog.dismiss()
                } else {
                    Toast.makeText(this, "模型预设未保存，请稍后重试", Toast.LENGTH_LONG).show()
                }
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------
    private fun copyText(label: String, text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "已复制：$label", Toast.LENGTH_SHORT).show()
    }

    private fun confirm(title: String, details: String, accept: String, action: () -> Unit) {
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(details)
            .setNegativeButton("取消", null)
            .setPositiveButton(accept) { _, _ -> action() }
            .create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
    }

    private fun autoStartRow() = kit.actionRow(
        iconName = "ic_settings", iconTint = Palette.AMBER, iconBg = Palette.AMBER_BG,
        title = "允许后台自启动（推荐）",
        subtitle = "若重新打开后无障碍服务经常断开，请检查此项",
        badgeText = "查看设置", badgeBg = Palette.AMBER_BG, badgeFg = Palette.AMBER
    ) {
        val profile = agent.device.profile
        confirm("允许 Manoe 后台自启动",
            profile.autoStartGuide + "\n\n这有助于系统回收进程后恢复服务，不会自动开启无障碍权限或 MCP 服务。若仍断开，请检查无障碍开关，并将电池优化设为无限制。",
            "前往设置") {
            val component = profile.autoStartSettings?.let { android.content.ComponentName.unflattenFromString(it) }
            if (component != null && runCatching { startActivity(Intent().setComponent(component)) }.isSuccess)
                return@confirm
            openSettings(appDetailsIntent(), Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun openSettings(intent: Intent, fallback: Intent? = null) {
        runCatching { startActivity(intent) }.onFailure {
            if (fallback != null) {
                runCatching { startActivity(fallback) }.onFailure {
                    Toast.makeText(this, "请手动打开系统设置", Toast.LENGTH_LONG).show()
                }
            } else {
                Toast.makeText(this, "请手动打开系统设置", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun appDetailsIntent() = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", packageName, null)
    )

    private fun notificationSettings() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !askedNotice
        ) {
            askedNotice = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        } else {
            openSettings(
                Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                    .putExtra(Settings.EXTRA_CHANNEL_ID, CHANNEL),
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            )
        }
    }

    private fun permissionStatus(): PermissionStatus {
        val pm = getSystemService(PowerManager::class.java)
        return PermissionStatus(
            accessibility = agent.bridge != null,
            notifications = agent.notifications(),
            batteryUnrestricted = runCatching { pm.isIgnoringBatteryOptimizations(packageName) }.getOrDefault(false)
        )
    }

    private fun policyLabel(policy: SecurityPolicy) = when (policy) {
        SecurityPolicy.BALANCED -> "balanced · 平衡模式"
        SecurityPolicy.FULL_ACCESS -> "full-access · 完全控制"
    }

    private fun policyDetailBox(policy: SecurityPolicy): Pair<String, String> = when (policy) {
        SecurityPolicy.BALANCED -> "当前策略详情 · balanced（平衡模式）" to (
            "· 适用场景：日常主力机或常用机的自动化任务（推荐）\n" +
                "· 放行范围：常规应用、桌面与通知栏读取、常规非全屏浮层，以及 home / back 脱困\n" +
                "· 内置 AI 遇到可识别的普通窗口遮挡时，由你选择仅允许一次、允许该会话或拒绝。选择只对本轮任务有效。\n" +
                "· 严格拦截：锁屏、权限/安装器/支付页、明确敏感授权弹窗、密码遮黑与 Manoe 自身界面"
            )
        SecurityPolicy.FULL_ACCESS -> "当前策略详情 · full-access（完全控制）" to (
            "· 适用场景：受控或专用设备，需操作设置页与系统弹窗\n" +
                "· 放行范围：跳过包名黑名单、敏感词与叠加窗拦截，放行全部系统按键，并允许在 Manoe 界面截屏\n" +
                "· 仍保留底线：锁屏校验、密码字段脱敏遮黑，以及禁止点击/读取 Manoe 自身设置与密钥弹窗"
            )
    }

    private fun showResumeReplyDialog() {
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dp(20), kit.dp(12), kit.dp(20), kit.dp(6))
        }
        val prompt = agent.harnessHandoverPrompt.ifBlank { "AI 任务已暂停，可附加补充说明或下一步指令后继续。" }
        body.addView(kit.text(prompt, 13f, Palette.TEXT_SECONDARY))
        val input = kit.inputField("可选：例如「已输入验证码，请点击登录」", 500, singleLine = false)
        body.addView(input, kit.lpMatchWrap(12))
        val dlg = AlertDialog.Builder(this)
            .setTitle("继续 AI 任务")
            .setView(body)
            .setNegativeButton("取消", null)
            .setPositiveButton("继续执行") { _, _ ->
                val reply = input.text.toString().trim()
                agent.resumeHarnessHandover(reply)
                moveTaskToBack(true)
            }
            .create()
        dlg.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dlg.show()
    }

    private fun selectPolicy(next: SecurityPolicy) {
        if (agent.running || agent.harnessRunning || agent.policy == next) return
        if (next == SecurityPolicy.FULL_ACCESS) {
            confirm(
                "开启完全控制（full-access）？",
                "full-access 会跳过包名黑名单、敏感词与叠加窗拦截，允许操作设置页与系统弹窗。\n\n仍保留底线：锁屏校验、密码字段脱敏遮黑与 Manoe 自身保护。\n\n请仅在受控或专用设备上开启。",
                "确认开启 full-access"
            ) { agent.setPolicy(SecurityPolicy.FULL_ACCESS) }
        } else {
            agent.setPolicy(next)
        }
    }
}
