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

private fun Dashboard.editSystemPrompt(prompt: String, vision: Boolean, applyPrompt: (String) -> Unit) {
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

internal fun Dashboard.showLlmConfigDialog(initialProfileId: String? = null) {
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
                        AlertDialog.Builder(this@showLlmConfigDialog)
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
