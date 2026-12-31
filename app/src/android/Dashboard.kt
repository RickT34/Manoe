package io.manoe.agent

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.manoe.agent.core.MANOE_VERSION
import io.manoe.agent.core.device.policy.SecurityPolicy
import io.manoe.agent.core.presentation.PermissionStatus
import io.manoe.agent.ui.connect.renderConnectPage
import io.manoe.agent.ui.kit.Palette
import io.manoe.agent.ui.kit.UiKit
import io.manoe.agent.ui.memory.MemoryPage
import io.manoe.agent.ui.onboarding.renderOnboardingPage
import io.manoe.agent.ui.settings.renderSettingsPage
import io.manoe.agent.ui.task.buildTaskDetailView
import io.manoe.agent.ui.task.buildTaskPage
import io.manoe.agent.ui.task.renderTaskDetail
import io.manoe.agent.ui.task.renderTaskHistoryList
import io.manoe.agent.ui.task.updateTaskPage
import java.io.File
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Locale

class Dashboard : Activity() {
    companion object {
        const val EXTRA_OPEN_TASK_ID = "open_task_id"
        internal const val TASK_PAGE_SIZE = 5
        internal const val TASK_PAGE_STEP = 10
        private const val REQ_EXPORT_DEBUG_TRACE = 1042
    }

    internal val agent get() = application as Agent
    internal lateinit var kit: UiKit

    internal enum class Tab(val label: String, val iconName: String) {
        TASK("任务", "ic_sparkles"),
        MEMORY("记忆", "ic_book"),
        CONNECT("连接", "ic_link"),
        SETTINGS("设置", "ic_settings")
    }

    internal var activeTab = Tab.TASK
    internal var showingOnboarding = false
    internal var showLanEndpoint = true
    internal var showRestrictedDiagram = false
    internal var showToolsList = false
    internal var showAllLogs = false
    internal var askedNotice = false
    private var lastRenderStamp: List<Any?>? = null
    internal var taskSearchQuery = ""
    internal val refreshSearch = Runnable { renderTaskHistoryList() }
    internal var taskVisibleLimit = TASK_PAGE_SIZE
    internal val checkedTasks = linkedSetOf<String>()
    private lateinit var memoryPage: MemoryPage
    internal var selectedTaskId: String? = null
    internal val expandedStepIndices = LinkedHashSet<Int>()
    internal var renderedDetailTaskId: String? = null
    internal var renderedDetailStatus: String? = null
    internal var renderedDetailStepsCount: Int = -1
    internal var renderedDetailFinalText: String? = null
    internal var renderedDetailLiveRunning: Boolean = false
    internal var renderedDetailCanContinue: Boolean = false
    internal var detailTraceCountView: TextView? = null
    internal var detailToggleAllBtn: TextView? = null
    internal var detailEmptyHint: TextView? = null
    internal var detailStepsHost: LinearLayout? = null
    internal val detailStepHolders = ArrayList<StepRowHolder>()
    private var pendingExportTaskId: String? = null
    private var pendingExportName: String? = null

    internal data class StepRowHolder(
        val index: Int,
        val hasDetail: Boolean,
        val headRow: LinearLayout,
        val summaryView: TextView,
        val chevronView: TextView?,
        val detailBox: Lazy<LinearLayout>?
    )

    internal val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    internal val dateTimeFmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    internal val fullDateTimeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
    internal val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
    private val update = { refreshUi() }

    // Persistent top-level chrome
    private lateinit var appFrame: FrameLayout
    private lateinit var rootLayout: LinearLayout
    private lateinit var headerBar: LinearLayout
    private lateinit var headerPill: UiKit.PillHolder
    private lateinit var pageStack: FrameLayout
    private var imeVisible = false
    private lateinit var navDivider: View
    internal lateinit var pauseDetailBtn: LinearLayout
    private lateinit var pauseGlobalBtn: LinearLayout
    private lateinit var runningBar: LinearLayout
    private lateinit var runningBarDot: View
    private lateinit var runningBarText: TextView
    private var runningBarPulse: ObjectAnimator? = null
    private lateinit var bottomNav: LinearLayout
    private val navItems = LinkedHashMap<Tab, NavHolder>()

    // Persistent 4 pages
    internal lateinit var taskPage: ScrollView
    private lateinit var connectPage: ScrollView
    private lateinit var settingsPage: ScrollView
    private lateinit var onboardingPage: ScrollView

    // Task page persistent widgets (preserving EditText focus & scroll)
    internal lateinit var taskPermBanner: LinearLayout
    internal lateinit var taskInput: EditText
    internal lateinit var taskCounter: TextView
    internal lateinit var taskModelSlot: FrameLayout
    internal lateinit var taskPrimarySlot: FrameLayout
    internal lateinit var taskCaption: TextView
    internal lateinit var taskRunningCard: LinearLayout
    internal lateinit var taskRunningStep: TextView
    internal lateinit var taskHistoryCountSlot: FrameLayout
    internal lateinit var taskSearchInput: EditText
    internal lateinit var taskSearchClearBtn: View
    internal lateinit var taskHistoryListBox: LinearLayout

    // Full-screen Task Trace Detail overlay (persistent EditText for follow-up commands)
    internal lateinit var taskDetailRoot: LinearLayout
    internal lateinit var taskDetailHeader: LinearLayout
    internal lateinit var taskDetailStatusSlot: FrameLayout
    internal lateinit var taskDetailScroll: ScrollView
    internal lateinit var taskDetailColumn: LinearLayout
    internal lateinit var taskDetailBottomBar: LinearLayout
    internal lateinit var taskDetailFollowUpRow: LinearLayout
    internal lateinit var taskDetailFollowUpInput: EditText
    internal lateinit var taskDetailFollowUpBtnSlot: FrameLayout
    internal lateinit var taskDetailRunningRow: LinearLayout
    internal lateinit var taskDetailRunningText: TextView

    // Connect / Settings / Onboarding dynamic inner containers
    internal lateinit var connectColumn: LinearLayout
    internal lateinit var settingsColumn: LinearLayout
    internal lateinit var onboardingColumn: LinearLayout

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

    internal fun openTaskDetail(taskId: String) {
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

    internal fun closeTaskDetail() {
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

    internal fun exportDebugTrace(taskId: String) {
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
            addView(kit.text("Agent 手机操控 · v${MANOE_VERSION}", 11.5f, Palette.TEXT_SECONDARY, maxLines = 1))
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

    internal fun wrapScroll(child: View): ScrollView = ScrollView(this).apply {
        isFillViewport = true
        setBackgroundColor(Palette.BG)
        addView(child)
    }

    private fun syncWindowSecureFlag() {
        if (agent.policy == SecurityPolicy.FULL_ACCESS && activeTab != Tab.MEMORY) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    internal fun refreshUi(force: Boolean = false) {
        selectPendingTask()
        syncWindowSecureFlag()
        val perms = permissionStatus()
        val policy = agent.policy
        val cfg = agent.config
        val llm = agent.llmConfig
        val active = agent.running
        val aiRunning = agent.harnessRunning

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

        val connectVisible = !showingDetail && !showingOnboarding && activeTab == Tab.CONNECT
        val keys = if (connectVisible) agent.keyManager.list() else emptyList()
        val calls = if (connectVisible) agent.recentCalls() else emptyList()
        val pageState = when {
            showingDetail -> listOf(selectedTaskId, agent.taskHistoryVersion, agent.harnessStatus)
            showingOnboarding -> listOf(showRestrictedDiagram)
            activeTab == Tab.CONNECT -> listOf(keys.map { it.id to it.lastUsed }, calls.firstOrNull(), calls.size,
                showLanEndpoint, showAllLogs)
            activeTab == Tab.MEMORY -> listOf(agent.memoryController.version, LocalDate.now())
            activeTab == Tab.TASK -> listOf(agent.harnessStatus, agent.lastHarnessResult, agent.taskHistoryVersion,
                taskSearchQuery, taskVisibleLimit)
            else -> listOf(agent.overlayEnabled, showToolsList)
        }
        val stamp = listOf(showingOnboarding, showingDetail, activeTab, perms, policy, cfg,
            agent.llmProfilesVersion, active, aiRunning, agent.harnessWaitingUser, pageState)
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
    // Helpers
    // -------------------------------------------------------------------------
    internal fun copyText(label: String, text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "已复制：$label", Toast.LENGTH_SHORT).show()
    }

    internal fun confirm(title: String, details: String, accept: String, action: () -> Unit) {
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

    private fun permissionStatus(): PermissionStatus {
        val pm = getSystemService(PowerManager::class.java)
        return PermissionStatus(
            accessibility = agent.bridge != null,
            notifications = agent.notifications(),
            batteryUnrestricted = runCatching { pm.isIgnoringBatteryOptimizations(packageName) }.getOrDefault(false)
        )
    }

    internal fun showResumeReplyDialog() {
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

}
