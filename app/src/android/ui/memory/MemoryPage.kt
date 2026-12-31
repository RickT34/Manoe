package io.manoe.agent.ui.memory

import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.graphics.drawable.Drawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.ScrollView
import android.widget.Toast
import io.manoe.agent.Agent
import io.manoe.agent.core.memory.MemoryError
import io.manoe.agent.core.memory.MemoryNote
import io.manoe.agent.core.memory.MemoryStore
import io.manoe.agent.runtime.MemoryController
import io.manoe.agent.ui.kit.Palette
import io.manoe.agent.ui.kit.UiKit
import java.time.LocalDate

internal class MemoryPage(private val host: Activity, private val kit: UiKit, private val controller: MemoryController) {
    private data class Group(val pkg: String, val name: String, val icon: Drawable?, val notes: List<MemoryNote>)
    private var groups = emptyList<Group>()
    private var version = -1L
    private var snapshotDate: LocalDate? = null
    private var request = 0
    private var expanded: String? = null
    private var initialized = false
    private var limit = 16
    private fun column() = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(host).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun weight() = LayoutParams(0, -2, 1f)
    private val count = kit.text("", 12f, Palette.TEXT_SECONDARY)
    private val list = column()
    private val scroll = ScrollView(host).apply { addView(list) }
    private val search = kit.inputField("搜索应用、包名或记忆内容", 120)
    val root = column().apply {
        setPadding(kit.dp(16), kit.dp(14), kit.dp(16), 0)
        addView(kit.sectionHeader("应用记忆", count))
        val clear = kit.compactChipButton("清除") { search.setText("") }.apply { visibility = View.GONE }
        addView(row().apply {
            addView(search, weight())
            addView(clear, LayoutParams(-2, -2).apply { marginStart = kit.dp(8) })
        }, kit.lpMatchWrap(12))
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun afterTextChanged(s: Editable?) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                clear.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                limit = 16
                scroll.scrollTo(0, 0)
                if (initialized) render()
            }
        })
        list.setPadding(0, 0, 0, kit.dp(24))
        addView(scroll, LayoutParams(-1, 0, 1f))
    }

    fun refresh(force: Boolean) {
        val latest = controller.version
        val today = LocalDate.now()
        if (!force && latest == version && snapshotDate == today) return
        if (snapshotDate != today) {
            snapshotDate = today
            groups = emptyList()
            list.removeAllViews()
            count.text = ""
        }
        version = latest
        val token = ++request
        val pm = host.packageManager
        controller.memoryWork({ store ->
            store.snapshot().groupBy { it.pkg }.map { (pkg, notes) ->
                val info = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull()
                val label = runCatching { info?.loadLabel(pm)?.toString() }.getOrNull()
                Group(pkg, label ?: pkg, runCatching { info?.loadIcon(pm) }.getOrNull(), notes)
            }
        }) { result ->
            if (host.isDestroyed || host.isFinishing || request != token) return@memoryWork
            if (result.isFailure) {
                initialized = false
                list.removeAllViews()
                count.text = "读取失败"
                list.addView(kit.compactChipButton("重新加载") { refresh(true) }, kit.lpMatchWrap(16))
                return@memoryWork
            }
            groups = result.getOrThrow()
            if (!initialized || groups.none { it.pkg == expanded } && expanded != null) expanded = groups.firstOrNull()?.pkg
            initialized = true
            render()
        }
    }

    private fun render() {
        if (snapshotDate != LocalDate.now()) {
            refresh(true)
            return
        }
        val q = search.text.toString().trim()
        val matches = groups.mapNotNull { group ->
            if (group.pkg.contains(q, true) || group.name.contains(q, true)) group
            else group.notes.filter { it.content.contains(q, true) }
                .takeIf { it.isNotEmpty() }?.let { group.copy(notes = it) }
        }
        count.text = "${matches.size} 个应用 · ${matches.sumOf { it.notes.size }} 条"
        list.removeAllViews()
        if (matches.isEmpty()) {
            list.addView(column().apply {
                gravity = Gravity.CENTER
                addView(kit.iconBadge("ic_book", Palette.EMERALD, Palette.EMERALD_BG, 52, 24))
                addView(kit.text(if (q.isEmpty()) "暂无应用记忆" else "没有匹配的记忆", 15f,
                    Palette.TEXT_SECONDARY, bold = true).apply { gravity = Gravity.CENTER }, kit.lpMatchWrap(14))
            }, kit.lpMatchWrap(64))
            return
        }
        for (group in matches.take(limit)) {
            val open = group.pkg == expanded || (q.isNotEmpty() && matches.size == 1 && expanded != null)
            val card = kit.card(padH = 14, padV = 0)
            val header = row().apply {
                minimumHeight = kit.dp(72)
                setPadding(0, kit.dp(10), 0, kit.dp(10))
                if (group.icon != null) {
                    addView(ImageView(host).apply { setImageDrawable(group.icon) }, LayoutParams(kit.dp(38), kit.dp(38)))
                } else addView(kit.iconBadge("ic_book", Palette.EMERALD, Palette.EMERALD_BG))
                addView(column().apply {
                    addView(kit.text(group.name, 15f, Palette.TEXT_PRIMARY, bold = true, maxLines = 1))
                    if (group.name != group.pkg) addView(kit.text(group.pkg, 11.5f, Palette.TEXT_SECONDARY, maxLines = 1))
                }, weight().apply { marginStart = kit.dp(10); marginEnd = kit.dp(6) })
                addView(kit.pill("${group.notes.size} 条", Palette.EMERALD_BG, Palette.EMERALD).root)
                addView(kit.icon("ic_chevron_right", 18, Palette.TEXT_SECONDARY).apply {
                    rotation = if (open) 90f else 0f
                })
                stateDescription = if (open) "已展开" else "已折叠"
                setOnClickListener {
                    expanded = if (open) null else group.pkg
                    render()
                }
            }
            card.addView(header, kit.lpMatchWrap())
            if (open) group.notes.forEach { note ->
                card.addView(kit.divider())
                card.addView(kit.text(note.content, 14.5f, Palette.TEXT_PRIMARY).apply {
                    setTextIsSelectable(true)
                }, kit.lpMatchWrap(14))
                val expires = note.expires
                val actions = row().apply {
                    addView(column().apply {
                        addView(kit.text("${note.updated} 更新", 11.5f, Palette.TEXT_SECONDARY))
                        if (expires != null) addView(kit.text("$expires 到期", 11.5f, Palette.AMBER))
                    }, weight())
                    addView(kit.compactChipButton("编辑", fg = Palette.EMERALD) { edit(group, note) })
                    addView(kit.compactChipButton("删除", fill = Palette.SURFACE, fg = Palette.CRIMSON) {
                        remove(group, note)
                    }, LayoutParams(-2, -2).apply { marginStart = kit.dp(8) })
                    setPadding(0, 0, 0, kit.dp(12))
                }
                card.addView(actions, kit.lpMatchWrap(10))
            }
            list.addView(card, kit.lpMatchWrap(12))
        }
        if (matches.size > limit) list.addView(kit.compactChipButton("更多应用") {
            limit += 16
            render()
        }, kit.lpMatchWrap(12))
    }

    private fun edit(group: Group, note: MemoryNote) {
        val field = kit.inputField("记忆内容", MemoryStore.MAX_CONTENT, singleLine = false).apply {
            minLines = 3
            maxLines = 7
            gravity = Gravity.TOP
            setText(note.content)
        }
        var expires = note.expires.orEmpty()
        val date = kit.text(expires.ifEmpty { "长期有效" }, 14f, Palette.EMERALD, bold = true).apply {
            minimumHeight = kit.dp(48)
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener {
                val d = if (expires.isEmpty()) LocalDate.now() else LocalDate.parse(expires)
                DatePickerDialog(host, { _, y, m, day ->
                    expires = LocalDate.of(y, m + 1, day).toString()
                    text = expires
                }, d.year, d.monthValue - 1, d.dayOfMonth).apply {
                    datePicker.minDate = System.currentTimeMillis()
                    window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }.show()
            }
        }
        val body = column().apply {
            setPadding(kit.dp(20), kit.dp(12), kit.dp(20), 0)
            addView(kit.text(group.name, 13f, Palette.TEXT_SECONDARY, maxLines = 1))
            addView(field, kit.lpMatchWrap(10))
            addView(row().apply {
                addView(kit.text("到期日  ", 13f, Palette.TEXT_SECONDARY))
                addView(date, weight())
                addView(kit.compactChipButton("清除") { expires = ""; date.text = "长期有效" })
            }, kit.lpMatchWrap(8))
        }
        val dialog = AlertDialog.Builder(host).setTitle("编辑记忆").setView(ScrollView(host).apply { addView(body) })
            .setNegativeButton("取消", null).setPositiveButton("保存", null).create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            filterTouchesWhenObscured = true
            setOnClickListener {
                val content = field.text.toString().trim().replace(Regex("[\\r\\n\\t]+"), " ")
                if (content.isEmpty()) field.error = "请输入记忆内容"
                else save(dialog, note, content, expires)
            }
        }
    }

    private fun remove(group: Group, note: MemoryNote) {
        val dialog = AlertDialog.Builder(host).setTitle("删除这条共享记忆？")
            .setMessage("${group.name}\n\n${note.content}\n\n删除后所有 Agent 都将失去这条记忆。")
            .setNegativeButton("取消", null).setPositiveButton("删除", null).create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            filterTouchesWhenObscured = true
            setTextColor(Palette.CRIMSON)
            setOnClickListener { save(dialog, note, null, "") }
        }
    }

    private fun save(dialog: AlertDialog, note: MemoryNote, content: String?, expires: String) {
        val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        button.isEnabled = false
        controller.memoryWork({ it.edit(note, content, expires) }) { result ->
            if (host.isDestroyed || host.isFinishing) return@memoryWork
            button.isEnabled = true
            val error = result.exceptionOrNull()
            val message = when (error) {
                null -> if (content == null) "记忆已删除" else "记忆已更新"
                is MemoryError -> "记忆已变更或过期，请重新查看"
                is IllegalArgumentException -> "请检查内容是否重复或日期是否有效"
                else -> "保存失败，请稍后重试"
            }
            if (error == null || error is MemoryError) dialog.dismiss()
            if (error is MemoryError) refresh(true)
            Toast.makeText(host, message, Toast.LENGTH_SHORT).show()
        }
    }
}
