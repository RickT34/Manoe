package io.manoe.agent

import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal object ModelContextResolver {
    const val DEFAULT_FALLBACK_WINDOW = 128_000
    const val MIN_WINDOW = 4_096
    const val MAX_WINDOW = 10_000_000

    private val cache = ConcurrentHashMap<String, Int>()
    private val SHORTHAND_RE = Regex("^(\\d+(?:\\.\\d+)?)\\s*([kKmM])?$")
    private val ERROR_LIMIT_PATTERNS = listOf(
        Regex("maximum context length is\\s+(\\d{4,8})", RegexOption.IGNORE_CASE),
        Regex("context[_\\s-]*length[^\\d]{0,20}(\\d{4,8})", RegexOption.IGNORE_CASE),
        Regex("max(?:imum)?[_\\s-]*(?:input[_\\s-]*)?tokens[^\\d]{0,20}(\\d{4,8})", RegexOption.IGNORE_CASE),
        Regex("limit of\\s+(\\d{4,8})\\s*tokens", RegexOption.IGNORE_CASE)
    )

    fun parseWindowInput(raw: String): Int {
        val clean = raw.trim().replace(",", "").replace("_", "")
        if (clean.isEmpty() || clean == "0") return 0
        val m = SHORTHAND_RE.matchEntire(clean) ?: return 0
        val base = m.groupValues[1].toDoubleOrNull() ?: return 0
        val unit = m.groupValues[2].lowercase()
        val value = when (unit) {
            "m" -> (base * 1_000_000.0).toLong()
            "k" -> (base * 1_000.0).toLong()
            else -> base.toLong()
        }
        return if (value <= 0L) 0 else value.coerceIn(MIN_WINDOW.toLong(), MAX_WINDOW.toLong()).toInt()
    }

    fun formatTokens(tokens: Int): String = when {
        tokens <= 0 -> "自动上下文"
        tokens >= 1_000_000 && tokens % 1_000_000 == 0 -> "${tokens / 1_000_000}M"
        tokens >= 1_000_000 -> String.format("%.1fM", tokens / 1_000_000.0)
        tokens >= 1_000 -> "${tokens / 1_000}K"
        else -> "$tokens"
    }

    fun guessByModelName(model: String): Int? {
        val m = model.trim().lowercase()
        if (m.isEmpty()) return null
        return when {
            m.contains("gemini-3") || m.contains("gemini-2") || m.contains("gemini-1.5") ||
                m.contains("gpt-4.1") || m.contains("gpt-5") ||
                m.contains("qwen-long") || m.contains("qwen3") ||
                m.contains("llama-4") || m.contains("maverick") || m.contains("scout") -> 1_000_000
            m.contains("claude-4") || m.contains("claude-3") ||
                m.contains("claude-sonnet") || m.contains("claude-opus") || m.contains("claude-haiku") ||
                m.contains("grok-4") ||
                m.startsWith("o1") || m.contains("/o1") ||
                m.startsWith("o3") || m.contains("/o3") ||
                m.startsWith("o4") || m.contains("/o4") -> 200_000
            m.contains("deepseek") || m.contains("gpt-4o") || m.contains("gpt-4-turbo") ||
                m.contains("qwen") || m.contains("glm-4") || m.contains("kimi") ||
                m.contains("moonshot") || m.contains("doubao") || m.contains("grok") ||
                m.contains("mistral") || m.contains("llama-3") -> 128_000
            else -> null
        }
    }

    fun extractLimitFromError(detail: String): Int? {
        for (re in ERROR_LIMIT_PATTERNS) {
            val hit = re.find(detail)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (hit != null && hit in MIN_WINDOW..MAX_WINDOW) return hit
        }
        return null
    }

    fun extractWindowFromModelObj(obj: JObj): Int? {
        val directKeys = listOf(
            "context_length", "max_model_len", "max_context_length",
            "context_window", "input_token_limit", "max_input_tokens", "n_ctx"
        )
        for (k in directKeys) {
            val v = obj.intOrNull(k)
            if (v != null && v in MIN_WINDOW..MAX_WINDOW) return v
        }
        obj.objOrNull("top_provider")?.let { tp ->
            val v = tp.intOrNull("context_length")
            if (v != null && v in MIN_WINDOW..MAX_WINDOW) return v
        }
        obj.objOrNull("limits")?.let { lim ->
            val v = lim.intOrNull("context_length") ?: lim.intOrNull("input_tokens")
            if (v != null && v in MIN_WINDOW..MAX_WINDOW) return v
        }
        return null
    }

    fun resolve(config: LlmConfig, probeApi: Boolean = true): Pair<Int, String> {
        if (config.contextWindow > 0) {
            return config.contextWindow.coerceIn(MIN_WINDOW, MAX_WINDOW) to "user"
        }
        val model = config.model.trim()
        val cacheKey = "${config.modelsEndpoint()}|$model"
        cache[cacheKey]?.let { return it to "api" }

        if (probeApi && config.baseUrl.isNotBlank() && model.isNotEmpty()) {
            val probed = probeModelsEndpoint(config)
            if (probed != null) {
                cache[cacheKey] = probed
                return probed to "api"
            }
        }
        val guessed = guessByModelName(model)
        if (guessed != null) return guessed to "model"
        return DEFAULT_FALLBACK_WINDOW to "default"
    }

    internal fun clearCache() = cache.clear()

    private fun probeModelsEndpoint(config: LlmConfig): Int? {
        val endpoint = config.modelsEndpoint() ?: return null
        val targetModel = config.model.trim()
        return runCatching {
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2_500
                readTimeout = 3_000
                setRequestProperty("Accept", "application/json")
                val key = config.apiKey.trim()
                if (key.isNotEmpty()) setRequestProperty("Authorization", "Bearer $key")
            }
            try {
                if (conn.responseCode !in 200..299) return@runCatching null
                val raw = conn.inputStream.use { s ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = s.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        if (out.size() > 2_000_000) break
                    }
                    out.toString("UTF-8")
                }
                val root = JsonCodec.parseObject(raw)
                // Case 1: /models/{id} single object
                extractWindowFromModelObj(root)?.let { return@runCatching it }
                // Case 2: OpenAI / OpenRouter / vLLM {"data": [...]}
                val data = root.arrOrNull("data") ?: root.arrOrNull("models") ?: return@runCatching null
                var suffixMatch: Int? = null
                for (i in 0 until data.size) {
                    val item = data[i] as? JObj ?: continue
                    val id = item.strOrNull("id") ?: item.strOrNull("name") ?: continue
                    val win = extractWindowFromModelObj(item) ?: continue
                    if (id.equals(targetModel, ignoreCase = true)) return@runCatching win
                    if (suffixMatch == null && (id.endsWith("/$targetModel", ignoreCase = true) ||
                            targetModel.endsWith("/$id", ignoreCase = true))
                    ) {
                        suffixMatch = win
                    }
                }
                suffixMatch
            } finally {
                runCatching { conn.disconnect() }
            }
        }.getOrNull()
    }
}

internal object ContextCompactor {
    const val DEFAULT_TRIGGER_RATIO = 0.75
    const val IMAGE_TOKEN_ESTIMATE = 1_200
    const val KEEP_LATEST_IMAGES = 2
    const val KEEP_LATEST_TOOLS = 6
    const val TOOL_COMPACT_MIN_CHARS = 400

    fun estimateMessageTokens(m: JObj): Int {
        var chars = 0
        var images = 0
        when (val c = m["content"]) {
            is String -> chars += c.length
            is JArr -> {
                for (i in 0 until c.size) {
                    val part = c[i] as? JObj ?: continue
                    when (part.strOrNull("type")) {
                        "text" -> chars += part.strOrNull("text")?.length ?: 0
                        "image_url" -> images++
                    }
                }
            }
        }
        m.arrOrNull("tool_calls")?.let { chars += JsonCodec.stringify(it).length }
        // Conservative ~2.5 chars/token for mixed Chinese + English + JSON
        return ((chars * 2 + 4) / 5) + images * IMAGE_TOKEN_ESTIMATE + 8
    }

    fun estimateTokens(messages: List<JObj>, fromIndex: Int = 0): Int {
        var total = 0
        for (i in fromIndex.coerceAtLeast(0) until messages.size) {
            total += estimateMessageTokens(messages[i])
        }
        return total
    }

    fun countInlineImages(messages: List<JObj>): Int {
        var count = 0
        for (m in messages) {
            if (m.strOrNull("role") == "user" && m["content"] is JArr) count++
        }
        return count
    }

    fun maxImagesForWindow(contextWindow: Int): Int =
        (contextWindow / 16_000).coerceIn(6, 40)

    fun maxMessagesForWindow(contextWindow: Int): Int =
        (contextWindow / 2_500).coerceIn(40, 240)

    fun triggerTokensForWindow(contextWindow: Int, ratio: Double = DEFAULT_TRIGGER_RATIO): Int =
        (contextWindow * ratio).toInt().coerceAtLeast(3_000)

    fun effectiveTokens(
        messages: List<JObj>,
        observedPromptTokens: Int = 0,
        observedAtMessageCount: Int = 0
    ): Int {
        if (observedPromptTokens > 0 && observedAtMessageCount in 1..messages.size) {
            return observedPromptTokens + estimateTokens(messages, fromIndex = observedAtMessageCount)
        }
        return estimateTokens(messages)
    }

    fun shouldCompact(
        messages: List<JObj>,
        contextWindow: Int = ModelContextResolver.DEFAULT_FALLBACK_WINDOW,
        observedPromptTokens: Int = 0,
        observedAtMessageCount: Int = 0
    ): Boolean {
        val window = contextWindow.coerceIn(ModelContextResolver.MIN_WINDOW, ModelContextResolver.MAX_WINDOW)
        if (messages.size >= maxMessagesForWindow(window)) return true
        if (countInlineImages(messages) > maxImagesForWindow(window)) return true
        val usedTokens = effectiveTokens(messages, observedPromptTokens, observedAtMessageCount)
        return usedTokens >= triggerTokensForWindow(window)
    }

    /**
     * Threshold-triggered, prefix-cache-friendly compaction scaled to the model's real/configured context window:
     * Never mutates messages below threshold; when triggered (or forced after a context-limit 400),
     * compacts old screenshots and bulky tool outputs in one clean sweep while preserving
     * valid assistant(tool_calls) -> tool message pairing.
     */
    fun compactIfNeeded(
        messages: MutableList<JObj>,
        contextWindow: Int = ModelContextResolver.DEFAULT_FALLBACK_WINDOW,
        observedPromptTokens: Int = 0,
        observedAtMessageCount: Int = 0,
        force: Boolean = false
    ): Boolean {
        if (!force && !shouldCompact(messages, contextWindow, observedPromptTokens, observedAtMessageCount)) {
            return false
        }
        var changed = false

        // 1. Replace older inline image messages, keeping the latest KEEP_LATEST_IMAGES intact
        val imageIndices = ArrayList<Int>()
        for (i in messages.indices) {
            if (messages[i].strOrNull("role") == "user" && messages[i]["content"] is JArr) {
                imageIndices.add(i)
            }
        }
        val dropImages = imageIndices.size - KEEP_LATEST_IMAGES
        if (dropImages > 0) {
            for (idx in imageIndices.take(dropImages)) {
                messages[idx] = jObj("role" to "user", "content" to "[Earlier screenshot compacted to preserve context]")
                changed = true
            }
        }

        // 2. Compact older bulky tool outputs (> TOOL_COMPACT_MIN_CHARS), keeping latest KEEP_LATEST_TOOLS verbatim
        val toolIndices = ArrayList<Int>()
        for (i in messages.indices) {
            if (messages[i].strOrNull("role") == "tool") toolIndices.add(i)
        }
        val compactToolCount = toolIndices.size - KEEP_LATEST_TOOLS
        if (compactToolCount > 0) {
            for (idx in toolIndices.take(compactToolCount)) {
                val msg = messages[idx]
                val content = msg.strOrNull("content").orEmpty()
                if (content.length > TOOL_COMPACT_MIN_CHARS) {
                    val copy = msg.copy()
                    val preview = content.take(120).replace('\n', ' ').trim()
                    copy.put("content", "[Compacted tool output (${content.length} chars): $preview…]")
                    messages[idx] = copy
                    changed = true
                }
            }
        }

        // 3. If still above ~45% of context window (or oversized message count), drop oldest complete turn group(s)
        val window = contextWindow.coerceIn(ModelContextResolver.MIN_WINDOW, ModelContextResolver.MAX_WINDOW)
        val targetTokens = (window * if (force) 0.35 else 0.45).toInt().coerceAtLeast(2_000)
        val targetMaxMessages = if (force) minOf(24, maxMessagesForWindow(window) / 2) else (maxMessagesForWindow(window) * 3) / 4
        if ((messages.size > targetMaxMessages || estimateTokens(messages) > targetTokens) && messages.size > 6) {
            var cut = 2
            val minKeepTail = 10
            val maxCut = messages.size - minKeepTail
            var dropped = 0
            while (cut < maxCut && (messages.size - dropped > targetMaxMessages || estimateTokens(messages, cut) > targetTokens)) {
                val role = messages[cut].strOrNull("role")
                var next = cut + 1
                if (role == "assistant" && messages[cut].arrOrNull("tool_calls") != null) {
                    while (next < maxCut && messages[next].strOrNull("role") == "tool") next++
                    if (next < maxCut && messages[next].strOrNull("role") == "user" &&
                        messages[next].strOrNull("content")?.contains("screenshot") == true
                    ) {
                        next++
                    }
                }
                dropped += (next - cut)
                cut = next
            }
            if (cut > 2) {
                val summary = jObj(
                    "role" to "user",
                    "content" to "[Context compacted: $dropped earlier messages omitted to stay within ${ModelContextResolver.formatTokens(window)} context budget. Continue from the latest screen state below.]"
                )
                val head = ArrayList(messages.subList(0, 2))
                val tail = ArrayList(messages.subList(cut, messages.size))
                messages.clear()
                messages.addAll(head)
                messages.add(summary)
                messages.addAll(tail)
                changed = true
            }
        }
        return changed
    }
}

internal class RetryableLlmException(val statusCode: Int, message: String) : IOException(message)
internal class ContextLengthException(message: String, val reportedLimit: Int? = null) : IllegalStateException(message)

internal object ThoughtSummarizer {
    private val BLANK_SPLIT = Regex("\\n\\s*\\n+")
    private val HEADING_OR_BOLD_START = Regex("(?m)^(?=#{1,6}\\s+|\\*\\*[^*\\n]{2,64}\\*\\*\\s*$)")
    private val LIST_PREFIX = Regex("^(?:[-*•·]+\\s+|\\d+[.)、]\\s+)")
    private val MD_NOISE = Regex("[#*`>]+")
    private val MULTI_SPACE = Regex("\\s+")

    fun extractOpeningSnippet(raw: String, maxChars: Int = 82): String {
        val normalized = raw.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (normalized.isEmpty()) return ""
        val paragraphs = ArrayList<String>()
        for (block in normalized.split(BLANK_SPLIT)) {
            val trimmedBlock = block.trim()
            if (trimmedBlock.isEmpty()) continue
            val parts = trimmedBlock.split(HEADING_OR_BOLD_START)
            for (part in parts) {
                val clean = cleanLine(part)
                if (clean.isNotEmpty()) paragraphs.add(clean)
            }
        }
        val target = paragraphs.lastOrNull() ?: return ""
        if (target.length <= maxChars) return target

        // Prefer ending cleanly at the first sentence boundary if long enough
        for (i in 20 until minOf(target.length, maxChars)) {
            val ch = target[i]
            if (ch == '。' || ch == '！' || ch == '？') {
                return target.substring(0, i + 1)
            }
            if ((ch == '.' || ch == '!' || ch == '?') && (i + 1 == target.length || target[i + 1] == ' ')) {
                return target.substring(0, i + 1)
            }
        }
        return target.take(maxChars - 1).trimEnd() + "…"
    }

    private fun cleanLine(text: String): String {
        val lines = text.lines()
            .map { it.trim().replace(LIST_PREFIX, "").replace(MD_NOISE, "").trim() }
            .filter { it.isNotEmpty() }
        if (lines.isEmpty()) return ""
        return lines.joinToString(" ").replace(MULTI_SPACE, " ").trim()
    }
}

internal data class LlmConfig(
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
    val vision: Boolean = true,
    val maxSteps: Int = 0,
    val contextWindow: Int = 0
) {
    val isConfigured: Boolean get() = baseUrl.trim().isNotEmpty() && model.trim().isNotEmpty()

    fun chatEndpoint(): String {
        val clean = baseUrl.trim().trimEnd('/')
        return if (clean.endsWith("/chat/completions")) clean else "$clean/chat/completions"
    }

    fun modelsEndpoint(): String? {
        val clean = baseUrl.trim().trimEnd('/')
        if (clean.isEmpty()) return null
        val root = if (clean.endsWith("/chat/completions")) {
            clean.removeSuffix("/chat/completions")
        } else {
            clean
        }
        return "$root/models"
    }

    fun toJson(): JObj = jObj(
        "base_url" to baseUrl,
        "api_key" to apiKey,
        "model" to model,
        "vision" to vision,
        "max_steps" to maxSteps.coerceAtLeast(0),
        "context_window" to contextWindow.coerceAtLeast(0)
    )

    companion object {
        fun fromJson(obj: JObj): LlmConfig = LlmConfig(
            baseUrl = obj.strOrNull("base_url").orEmpty(),
            apiKey = obj.strOrNull("api_key").orEmpty(),
            model = obj.strOrNull("model").orEmpty(),
            vision = obj.boolOrNull("vision") ?: true,
            maxSteps = (obj.intOrNull("max_steps") ?: 0).coerceAtLeast(0),
            contextWindow = (obj.intOrNull("context_window") ?: 0).coerceAtLeast(0)
        )
    }
}

internal data class HarnessStepEntry(
    val step: Int,
    val kind: String,
    val summary: String,
    val detail: String = "",
    val toolName: String = "",
    val ok: Boolean = true,
    val durationMs: Long = 0L,
    val timestampMs: Long = System.currentTimeMillis()
)

internal data class HarnessRunResult(
    val ok: Boolean,
    val finalText: String,
    val stepsUsed: Int,
    val cancelled: Boolean = false
)

internal class MiniHarness(
    private val engine: McpEngine,
    private val config: LlmConfig,
    private val onProgress: (HarnessStepEntry) -> Unit = {},
    private val onThought: (step: Int, snippet: String) -> Unit = { _, _ -> },
    private val onPauseState: ((step: Int, message: String, fromAskUser: Boolean, resume: (String) -> Unit) -> Unit)? = null,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) }
) {
    private val cancelled = AtomicBoolean(false)
    private val pauseRequested = AtomicBoolean(false)
    @Volatile private var activeConn: HttpURLConnection? = null
    @Volatile private var pauseLatch: CountDownLatch? = null
    @Volatile private var lastResumeReply: String = ""

    fun cancel() {
        cancelled.set(true)
        pauseRequested.set(false)
        pauseLatch?.countDown()
        runCatching { activeConn?.disconnect() }
    }

    fun requestPause() {
        if (!cancelled.get()) {
            pauseRequested.set(true)
        }
    }

    fun resume(userReply: String = "") {
        lastResumeReply = userReply.trim()
        pauseRequested.set(false)
        pauseLatch?.countDown()
    }

    fun run(goal: String, priorTurns: List<TaskTurn> = emptyList()): HarnessRunResult {
        val trimmedGoal = goal.trim()
        if (trimmedGoal.isEmpty()) return HarnessRunResult(false, "请输入任务内容。", 0)
        if (!config.isConfigured) return HarnessRunResult(false, "请先配置模型 API 地址与模型名称。", 0)

        val tools = loadOpenAiTools()
        val messages = ArrayList<JObj>()
        messages.add(jObj("role" to "system", "content" to buildSystemPrompt()))
        val completedTurns = priorTurns.filter { it.userPrompt.isNotBlank() && (it.assistantOutput.isNotBlank() || it.stepDigest.isNotBlank()) }
        for (turn in completedTurns.takeLast(12)) {
            messages.add(jObj("role" to "user", "content" to turn.userPrompt))
            val replyBody = buildString {
                if (turn.stepDigest.isNotBlank()) {
                    append("[Actions taken: ").append(turn.stepDigest).append("]\n")
                }
                append(turn.assistantOutput.ifBlank { "(Stopped before final summary)" })
            }
            messages.add(jObj("role" to "assistant", "content" to replyBody))
        }
        val preflight = buildPreflightContext()
        val initialUserMsg = if (preflight.isNotEmpty()) "$trimmedGoal\n\n$preflight" else trimmedGoal
        messages.add(jObj("role" to "user", "content" to initialUserMsg))

        val maxSteps = config.maxSteps.coerceAtLeast(0)
        var effectiveContextWindow = ModelContextResolver.resolve(config).first
        var observedPromptTokens = 0
        var observedAtMsgCount = 0
        var step = 0
        var lastToolSig = ""
        var sameToolStreak = 0
        var errorStreak = 0

        try {
            while (maxSteps == 0 || step < maxSteps) {
                if (cancelled.get()) {
                    return HarnessRunResult(false, "已手动停止任务。", step, cancelled = true)
                }
                if (pauseRequested.get()) {
                    val (resumed, reply) = awaitPause(step, "已暂停，可手动操作或输入补充指令后点击「继续」。", fromAskUser = false)
                    if (!resumed || cancelled.get()) {
                        return HarnessRunResult(false, "已手动停止任务。", step, cancelled = true)
                    }
                    if (reply.isNotEmpty()) {
                        onProgress(HarnessStepEntry(step, "note", "补充指令：$reply"))
                        messages.add(jObj("role" to "user", "content" to "User paused and sent a follow-up instruction: $reply"))
                    } else {
                        onProgress(HarnessStepEntry(step, "note", "已恢复执行"))
                    }
                }
                step++
                val stepLabel = if (maxSteps == 0) "第 $step 步" else "第 $step/$maxSteps 步"
                if (ContextCompactor.compactIfNeeded(
                        messages = messages,
                        contextWindow = effectiveContextWindow,
                        observedPromptTokens = observedPromptTokens,
                        observedAtMessageCount = observedAtMsgCount
                    )
                ) {
                    observedPromptTokens = 0
                    observedAtMsgCount = 0
                    onProgress(
                        HarnessStepEntry(
                            step,
                            "note",
                            "上下文达到 ${ModelContextResolver.formatTokens(effectiveContextWindow)} 窗口阈值，已自动压缩历史"
                        )
                    )
                }
                onProgress(HarnessStepEntry(step, "think", "$stepLabel：请求模型决策…"))

                val msgCountSent = messages.size
                val (resp, updatedWindow) = postChatWithRetry(messages, tools, step, effectiveContextWindow)
                if (updatedWindow != effectiveContextWindow) {
                    effectiveContextWindow = updatedWindow
                    observedPromptTokens = 0
                    observedAtMsgCount = 0
                }
                val promptTokens = resp.objOrNull("usage")?.let { u ->
                    u.intOrNull("prompt_tokens") ?: u.intOrNull("input_tokens")
                } ?: 0
                if (promptTokens > 0) {
                    observedPromptTokens = promptTokens
                    observedAtMsgCount = minOf(msgCountSent, messages.size)
                }
                if (cancelled.get()) {
                    return HarnessRunResult(false, "已手动停止任务。", step, cancelled = true)
                }
                val choices = resp.arrOrNull("choices")
                if (choices == null || choices.size == 0) {
                    val errMsg = resp.objOrNull("error")?.strOrNull("message") ?: "模型返回空结果"
                    return HarnessRunResult(false, "模型接口错误：$errMsg", step)
                }
                val msg = (choices[0] as? JObj)?.objOrNull("message")
                    ?: return HarnessRunResult(false, "模型响应缺少 message 字段。", step)

                val assistantText = extractMessageText(msg)
                val reasoningText = msg.strOrNull("reasoning_content")
                    ?: msg.strOrNull("reasoning")
                    ?: ""
                val toolCalls = msg.arrOrNull("tool_calls")

                val thoughtSource = reasoningText.ifBlank { assistantText }
                if (thoughtSource.isNotBlank()) {
                    val snippet = ThoughtSummarizer.extractOpeningSnippet(thoughtSource)
                    if (snippet.isNotEmpty()) onThought(step, snippet)
                }

                val assistantRecord = jObj("role" to "assistant")
                assistantRecord.put("content", assistantText.ifEmpty { null })
                if (toolCalls != null && toolCalls.size > 0) {
                    assistantRecord.put("tool_calls", toolCalls)
                }
                messages.add(assistantRecord)

                if (toolCalls == null || toolCalls.size == 0) {
                    val doneText = assistantText.ifEmpty { "任务已完成。" }
                    val doneSnippet = ThoughtSummarizer.extractOpeningSnippet(doneText, 96).ifEmpty { doneText.take(96) }
                    onProgress(HarnessStepEntry(step, "done", doneSnippet, detail = doneText, ok = true))
                    return HarnessRunResult(true, doneText, step)
                }

                val fullNoteDetail = buildString {
                    if (reasoningText.isNotBlank()) {
                        append("[思考]\n").append(reasoningText.trim())
                    }
                    if (assistantText.isNotBlank()) {
                        if (isNotEmpty()) append("\n\n")
                        append(assistantText.trim())
                    }
                }
                if (fullNoteDetail.isNotEmpty()) {
                    val noteSummary = ThoughtSummarizer.extractOpeningSnippet(
                        assistantText.ifBlank { reasoningText },
                        110
                    ).ifEmpty { fullNoteDetail.take(110) }
                    onProgress(HarnessStepEntry(step, "note", noteSummary, detail = fullNoteDetail.take(3000)))
                }

                val pendingImages = ArrayList<Pair<String, String>>()
                var stepLoopNudge: String? = null

                for (i in 0 until toolCalls.size) {
                    if (cancelled.get()) {
                        return HarnessRunResult(false, "已手动停止任务。", step, cancelled = true)
                    }
                    val tc = toolCalls[i] as? JObj ?: continue
                    val callId = tc.strOrNull("id") ?: "call_${step}_$i"
                    val fn = tc.objOrNull("function") ?: continue
                    val fnName = fn.strOrNull("name") ?: continue
                    val rawArgs = fn["arguments"]
                    val argsObj = when (rawArgs) {
                        is JObj -> rawArgs
                        is String -> if (rawArgs.isBlank()) JObj() else {
                            runCatching { JsonCodec.parseObject(rawArgs) }.getOrElse { JObj() }
                        }
                        else -> JObj()
                    }

                    // Virtual harness-only tool: pause & hand over to human for login/password/CAPTCHA/confirmation
                    if (fnName == "ask_user") {
                        val promptText = argsObj.strOrNull("message")?.trim()
                            ?.takeIf { it.isNotEmpty() }
                            ?: "请完成当前界面上的手动操作，完成后点击「继续」。"
                        onProgress(HarnessStepEntry(step, "wait", "等待你操作：$promptText"))
                        val (resumed, reply) = awaitPause(step, promptText, fromAskUser = true)
                        if (!resumed || cancelled.get()) {
                            return HarnessRunResult(false, "已手动停止任务。", step, cancelled = true)
                        }
                        onProgress(
                            HarnessStepEntry(
                                step,
                                "note",
                                if (reply.isNotEmpty()) "你已恢复并附言：$reply" else "你已完成操作，AI 继续执行…"
                            )
                        )
                        sameToolStreak = 0
                        errorStreak = 0
                        lastToolSig = ""
                        val toolResp = jObj(
                            "ok" to true,
                            "resumed" to true,
                            "note" to "User completed the manual step. Inspect the latest screen before acting."
                        )
                        if (reply.isNotEmpty()) toolResp.put("user_reply", reply)
                        messages.add(
                            jObj(
                                "role" to "tool",
                                "tool_call_id" to callId,
                                "content" to JsonCodec.stringify(toolResp)
                            )
                        )
                        continue
                    }

                    // If user tapped Pause before this tool executes, halt BEFORE touching the screen!
                    if (pauseRequested.get()) {
                        onProgress(HarnessStepEntry(step, "wait", "已暂停（即将调用 $fnName）"))
                        val (resumed, reply) = awaitPause(
                            step,
                            "已暂停（尚未执行 $fnName），可输入补充指令后继续。",
                            fromAskUser = false
                        )
                        if (!resumed || cancelled.get()) {
                            return HarnessRunResult(false, "已手动停止任务。", step, cancelled = true)
                        }
                        sameToolStreak = 0
                        errorStreak = 0
                        lastToolSig = ""
                        if (reply.isNotEmpty()) {
                            onProgress(HarnessStepEntry(step, "note", "已按补充指令重新规划：$reply"))
                            // Skip remaining planned tool calls cleanly with valid tool results so LLM re-plans
                            for (j in i until toolCalls.size) {
                                val rem = toolCalls[j] as? JObj ?: continue
                                val remId = rem.strOrNull("id") ?: "call_${step}_$j"
                                val skippedResp = jObj(
                                    "ok" to false,
                                    "skipped" to "paused_by_user",
                                    "user_reply" to reply,
                                    "note" to "User paused before this action and provided a new instruction. Re-plan accordingly."
                                )
                                messages.add(
                                    jObj(
                                        "role" to "tool",
                                        "tool_call_id" to remId,
                                        "content" to JsonCodec.stringify(skippedResp)
                                    )
                                )
                            }
                            break
                        } else {
                            onProgress(HarnessStepEntry(step, "note", "已恢复执行 $fnName"))
                        }
                    }

                    val sig = "$fnName:${JsonCodec.stringify(argsObj)}"
                    if (sig == lastToolSig) {
                        sameToolStreak++
                    } else {
                        lastToolSig = sig
                        sameToolStreak = 1
                    }

                    val argsSummary = summarizeArgs(argsObj)
                    val t0 = System.currentTimeMillis()
                    val (toolText, imagePair, isToolError) = invokeMcpTool(fnName, argsObj)
                    val toolMs = (System.currentTimeMillis() - t0).coerceAtLeast(0L)
                    if (isToolError) errorStreak++ else errorStreak = 0

                    val toolDetail = buildString {
                        append("工具：").append(fnName).append('\n')
                        append("参数：").append(JsonCodec.stringify(argsObj).take(800)).append('\n')
                        append("状态：").append(if (isToolError) "失败" else "成功")
                        append(" · ").append(toolMs).append("ms\n")
                        append("返回：\n").append(toolText.take(2000))
                        if (imagePair != null) append("\n[已附带屏幕截图]")
                    }
                    onProgress(
                        HarnessStepEntry(
                            step = step,
                            kind = "tool",
                            summary = "调用 $fnName($argsSummary)",
                            detail = toolDetail,
                            toolName = fnName,
                            ok = !isToolError,
                            durationMs = toolMs
                        )
                    )

                    messages.add(
                        jObj(
                            "role" to "tool",
                            "tool_call_id" to callId,
                            "content" to toolText
                        )
                    )
                    if (config.vision && imagePair != null) {
                        pendingImages.add(imagePair)
                    }

                    if (sameToolStreak >= 3) {
                        stepLoopNudge = "Notice: you called the exact same tool ($fnName) 3 times in a row. " +
                            "Change strategy: inspect with screenshot(annotate=true) or ui_tree(compact=true), try a different selector/coordinates, press key('back'), or call ask_user if manual help is needed."
                        sameToolStreak = 0
                    } else if (errorStreak >= 3) {
                        stepLoopNudge = "Notice: the last 3 tool calls returned errors. " +
                            "Re-check device_info/screenshot to verify the current screen state, or call ask_user if blocked by login/captcha/security policy."
                        errorStreak = 0
                    }
                }
                if (pendingImages.isNotEmpty()) {
                    val parts = JArr()
                    parts.add(jObj("type" to "text", "text" to "Latest screen observation from the tool call above:"))
                    for ((mime, b64) in pendingImages) {
                        parts.add(
                            jObj(
                                "type" to "image_url",
                                "image_url" to jObj("url" to "data:$mime;base64,$b64")
                            )
                        )
                    }
                    messages.add(jObj("role" to "user", "content" to parts))
                }
                if (stepLoopNudge != null) {
                    onProgress(HarnessStepEntry(step, "note", "检测到重复/连续失败，已提示模型切换策略"))
                    messages.add(jObj("role" to "user", "content" to stepLoopNudge))
                }
            }
            val limitMsg = "已达到最大步数上限（$maxSteps 步），任务暂停。"
            onProgress(HarnessStepEntry(step, "done", limitMsg))
            return HarnessRunResult(false, limitMsg, step)
        } catch (e: Exception) {
            if (cancelled.get()) {
                return HarnessRunResult(false, "已手动停止任务。", step, cancelled = true)
            }
            val msg = "执行失败：${e.message ?: e.javaClass.simpleName}"
            onProgress(HarnessStepEntry(step, "error", msg, detail = msg, ok = false))
            return HarnessRunResult(false, msg, step)
        }
    }

    private fun awaitPause(step: Int, message: String, fromAskUser: Boolean): Pair<Boolean, String> {
        val cb = onPauseState ?: run {
            pauseRequested.set(false)
            return true to ""
        }
        val latch = CountDownLatch(1)
        lastResumeReply = ""
        pauseLatch = latch
        try {
            cb(step, message, fromAskUser) { reply ->
                lastResumeReply = reply.trim()
                pauseRequested.set(false)
                latch.countDown()
            }
            while (!cancelled.get()) {
                if (latch.await(250L, TimeUnit.MILLISECONDS)) {
                    return (!cancelled.get()) to lastResumeReply
                }
            }
            return false to ""
        } finally {
            pauseRequested.set(false)
            if (pauseLatch === latch) pauseLatch = null
        }
    }

    private fun buildPreflightContext(): String {
        return runCatching {
            val rpc = """{"jsonrpc":"2.0","id":0,"method":"tools/call","params":{"name":"device_info","arguments":{}}}"""
            val (respStr, _) = engine.handleJsonRpc(rpc)
            val resp = JsonCodec.parseObject(respStr ?: return "")
            val sc = resp.objOrNull("result")?.objOrNull("structuredContent") ?: return ""
            val w = sc.intOrNull("width") ?: return ""
            val h = sc.intOrNull("height") ?: return ""
            val policy = sc.strOrNull("securityPolicy") ?: "strict"
            val pkg = sc.strOrNull("currentPackageName").orEmpty()
            val protected = sc.boolOrNull("foregroundProtected") == true
            val reason = sc.strOrNull("protectedReason").orEmpty()
            val detail = sc.strOrNull("protectedDetail").orEmpty()
            val fgText = when {
                pkg.isNotEmpty() -> "foreground=$pkg"
                detail.contains("io.manoe.agent") -> "foreground=protected(Manoe screen; call app(action='open') or key(key='home') first)"
                protected -> "foreground=protected($reason)"
                else -> "foreground=unknown"
            }
            "[Device state: ${w}x${h}, policy=$policy, $fgText]"
        }.getOrDefault("")
    }

    private fun postChatWithRetry(
        messages: MutableList<JObj>,
        tools: JArr,
        step: Int,
        initialWindow: Int
    ): Pair<JObj, Int> {
        val backoffs = longArrayOf(1000L, 2500L)
        var attempt = 0
        var compactedOnOverflow = false
        var window = initialWindow
        while (true) {
            if (cancelled.get()) throw IllegalStateException("cancelled")
            val reqBody = jObj(
                "model" to config.model.trim(),
                "messages" to jArrFromList(messages),
                "tools" to tools,
                "tool_choice" to "auto"
            )
            try {
                return postChat(reqBody, step) to window
            } catch (e: ContextLengthException) {
                e.reportedLimit?.let { reported ->
                    if (reported < window) window = reported
                }
                if (!compactedOnOverflow && ContextCompactor.compactIfNeeded(messages, contextWindow = window, force = true)) {
                    compactedOnOverflow = true
                    onProgress(
                        HarnessStepEntry(
                            step,
                            "note",
                            "上下文超限（窗口 ${ModelContextResolver.formatTokens(window)}），已强制压缩历史并重试本步…"
                        )
                    )
                    continue
                }
                throw e
            } catch (e: RetryableLlmException) {
                if (cancelled.get() || attempt >= backoffs.size) throw e
                val waitMs = backoffs[attempt++]
                onProgress(HarnessStepEntry(step, "note", "模型接口波动（${e.statusCode}），${waitMs / 1000.0}s 后自动重试…"))
                sleepCancellable(waitMs)
            } catch (e: IOException) {
                if (cancelled.get() || attempt >= backoffs.size) throw e
                val waitMs = backoffs[attempt++]
                onProgress(HarnessStepEntry(step, "note", "网络波动，${waitMs / 1000.0}s 后自动重试…"))
                sleepCancellable(waitMs)
            }
        }
    }

    private fun sleepCancellable(ms: Long) {
        if (ms <= 0L) return
        if (ms <= 100L) {
            sleeper(ms)
            return
        }
        var left = ms
        while (left > 0L && !cancelled.get()) {
            val chunk = minOf(left, 200L)
            sleeper(chunk)
            left -= chunk
        }
    }

    private fun buildSystemPrompt(): String = buildString {
        append("You are an autonomous Android agent running directly on the user's phone via Manoe MCP tools. ")
        append("Complete the user's request carefully and concisely.\n")
        append("Guidelines:\n")
        append("- Check the [Device state] header on turn 1; if on the Manoe screen, call app(action='open', ...) or key(key='home') right away instead of redundant device_info.\n")
        append("- Prefer ui_tree(compact=true) and find(selector=...) + click(selector=...) for single UI actions.\n")
        append("- Proactively use batch(steps=[...], observe=...) to combine 2..20 deterministic actions in one turn whenever coordinates or keys are already known — e.g. tapping multiple buttons on the same screen using their center [x, y] from ui_tree (calculator keys, dialpad, checkboxes), consecutive swipes/scrolls, repeated key presses, or tap->sleep->tap combos. Do not batch across unpredictable screen changes where you need to inspect the next screen first.\n")
        if (config.vision) {
            append("- Vision is enabled: use screenshot(quality='low', annotate=true) or observe='screenshot' when visual inspection is needed.\n")
        } else {
            append("- Vision is disabled: avoid screenshot unless strictly needed; rely on ui_tree(compact=true) and find.\n")
        }
        append("- Whenever blocked by a permission popup (e.g. location/camera/storage permissioncontroller), security policy (protected_package, sensitive_title, sensitive_field, screen_locked), password/login/2FA/SMS code, CAPTCHA, biometric/payment confirmation, or when human judgment is needed, call ask_user(message=...) immediately to pause and let the user handle it — do NOT give up and end the task.\n")
        append("- Only stop and explain without calling ask_user if core accessibility service itself is unavailable (accessibility_not_ready) or the task is genuinely impossible.\n")
        append("- Before calling a tool, briefly state your intention in one short sentence in the user's language.\n")
        append("- Never guess or fabricate results; when finished, reply directly to the user in their language without further tool calls.")
    }

    private fun loadOpenAiTools(): JArr {
        val req = """{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}"""
        val (respStr, _) = engine.handleJsonRpc(req)
        val resp = JsonCodec.parseObject(respStr ?: throw IllegalStateException("empty tools/list"))
        val mcpTools = resp.objOrNull("result")?.arrOrNull("tools") ?: JArr()
        val out = JArr()
        for (i in 0 until mcpTools.size) {
            val t = mcpTools[i] as? JObj ?: continue
            val name = t.strOrNull("name") ?: continue
            val desc = t.strOrNull("description").orEmpty()
            val schema = t.objOrNull("inputSchema") ?: jObj("type" to "object", "properties" to JObj())
            out.add(
                jObj(
                    "type" to "function",
                    "function" to jObj(
                        "name" to name,
                        "description" to desc,
                        "parameters" to schema
                    )
                )
            )
        }
        if (onPauseState != null) {
            out.add(
                jObj(
                    "type" to "function",
                    "function" to jObj(
                        "name" to "ask_user",
                        "description" to "Pause automation and ask the user to perform a manual step — including granting an Android permission popup, handling a security-policy-protected/locked screen, entering a password/SMS code/CAPTCHA, confirming payment/biometrics, or making a choice. Resumes when the user taps Continue.",
                        "parameters" to jObj(
                            "type" to "object",
                            "additionalProperties" to false,
                            "required" to jArr("message"),
                            "properties" to jObj(
                                "message" to jObj(
                                    "type" to "string",
                                    "description" to "Clear, concise instruction for the user in their language explaining what to tap or do before clicking Continue."
                                )
                            )
                        )
                    )
                )
            )
        }
        return out
    }

    private data class ToolInvocation(val text: String, val image: Pair<String, String>?, val isError: Boolean)

    private fun invokeMcpTool(name: String, arguments: JObj): ToolInvocation {
        val rpc = jObj(
            "jsonrpc" to "2.0",
            "id" to 1,
            "method" to "tools/call",
            "params" to jObj("name" to name, "arguments" to arguments)
        )
        val (respStr, _) = engine.handleJsonRpc(JsonCodec.stringify(rpc))
        val resp = JsonCodec.parseObject(respStr ?: """{}""")
        val rpcErr = resp.objOrNull("error")
        if (rpcErr != null) {
            return ToolInvocation(JsonCodec.stringify(rpcErr), null, true)
        }
        val res = resp.objOrNull("result") ?: return ToolInvocation("{}", null, false)
        val isError = res.boolOrNull("isError") == true
        val content = res.arrOrNull("content")
        var imagePair: Pair<String, String>? = null
        val textParts = ArrayList<String>()
        if (content != null) {
            for (i in 0 until content.size) {
                val block = content[i] as? JObj ?: continue
                when (block.strOrNull("type")) {
                    "text" -> block.strOrNull("text")?.let { textParts.add(it) }
                    "image" -> {
                        val mime = block.strOrNull("mimeType") ?: "image/jpeg"
                        val data = block.strOrNull("data")
                        if (!data.isNullOrEmpty()) imagePair = mime to data
                    }
                }
            }
        }
        val structured = res["structuredContent"]
        val text = when {
            textParts.isNotEmpty() -> textParts.joinToString("\n")
            structured != null -> JsonCodec.stringify(structured)
            else -> "{}"
        }
        val capped = if (text.length > 16_000) text.take(16_000) + "...(truncated)" else text
        return ToolInvocation(capped, imagePair, isError)
    }

    private fun extractMessageText(msg: JObj): String = when (val c = msg["content"]) {
        is String -> c.trim()
        is JArr -> {
            val sb = StringBuilder()
            for (i in 0 until c.size) {
                val part = c[i] as? JObj ?: continue
                if (part.strOrNull("type") == "text") {
                    part.strOrNull("text")?.let { sb.append(it) }
                }
            }
            sb.toString().trim()
        }
        else -> ""
    }

    private fun summarizeArgs(args: JObj): String {
        val s = JsonCodec.stringify(args)
        return if (s.length <= 60) s else s.take(57) + "..."
    }

    private data class ToolCallAcc(
        var id: String = "",
        var name: String = "",
        val arguments: StringBuilder = StringBuilder()
    )

    private fun postChat(
        body: JObj,
        step: Int,
        allowStream: Boolean = true,
        includeStreamUsage: Boolean = true
    ): JObj {
        val reqPayload = body.copy()
        if (allowStream) {
            reqPayload.put("stream", true)
            if (includeStreamUsage) {
                reqPayload.put("stream_options", jObj("include_usage" to true))
            }
        }
        val url = URL(config.chatEndpoint())
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 20_000
            readTimeout = 90_000
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", if (allowStream) "text/event-stream, application/json" else "application/json")
            val key = config.apiKey.trim()
            if (key.isNotEmpty()) {
                setRequestProperty("Authorization", "Bearer $key")
            }
        }
        activeConn = conn
        try {
            val bytes = JsonCodec.stringify(reqPayload).toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(bytes) }
            val status = conn.responseCode
            val contentType = conn.contentType?.lowercase().orEmpty()
            if (status in 200..299 && contentType.contains("text/event-stream")) {
                return readSseResponse(conn.inputStream, step)
            }
            val stream = if (status in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val raw = readAll(stream)
            if (status !in 200..299) {
                val detail = runCatching {
                    JsonCodec.parseObject(raw).objOrNull("error")?.strOrNull("message")
                }.getOrNull() ?: raw.take(240)
                val lower = detail.lowercase()
                if (allowStream && includeStreamUsage && status == 400 &&
                    (lower.contains("stream_options") || lower.contains("include_usage"))
                ) {
                    if (activeConn === conn) activeConn = null
                    runCatching { conn.disconnect() }
                    return postChat(body, step, allowStream = true, includeStreamUsage = false)
                }
                if (allowStream && status == 400 && lower.contains("stream")) {
                    if (activeConn === conn) activeConn = null
                    runCatching { conn.disconnect() }
                    return postChat(body, step, allowStream = false, includeStreamUsage = false)
                }
                if (status == 400 && (lower.contains("context_length") || lower.contains("maximum context") || lower.contains("too many tokens"))) {
                    throw ContextLengthException("HTTP 400: $detail", ModelContextResolver.extractLimitFromError(detail))
                }
                if (status == 429 || status in 500..599) {
                    throw RetryableLlmException(status, "HTTP $status: $detail")
                }
                throw IllegalStateException("HTTP $status: $detail")
            }
            val trimmed = raw.trimStart()
            if (trimmed.startsWith("data:")) {
                return parseSseText(trimmed, step)
            }
            return JsonCodec.parseObject(raw)
        } finally {
            if (activeConn === conn) activeConn = null
            runCatching { conn.disconnect() }
        }
    }

    private fun readSseResponse(stream: InputStream, step: Int): JObj {
        val reasoningBuf = StringBuilder()
        val contentBuf = StringBuilder()
        val toolAccs = LinkedHashMap<Int, ToolCallAcc>()
        var lastUsage: JObj? = null
        var lastSnippet = ""
        var lastEmitMs = 0L

        fun maybeEmitThought(force: Boolean = false) {
            val src = if (reasoningBuf.isNotEmpty()) reasoningBuf.toString() else contentBuf.toString()
            if (src.isBlank()) return
            val now = System.currentTimeMillis()
            if (!force && now - lastEmitMs < 140L) return
            val snippet = ThoughtSummarizer.extractOpeningSnippet(src)
            if (snippet.isNotEmpty() && snippet != lastSnippet) {
                lastSnippet = snippet
                lastEmitMs = now
                onThought(step, snippet)
            }
        }

        BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
            while (!cancelled.get()) {
                val line = reader.readLine() ?: break
                val trimmed = line.trim()
                if (!trimmed.startsWith("data:")) continue
                val payload = trimmed.removePrefix("data:").trim()
                if (payload.isEmpty()) continue
                if (payload == "[DONE]") break
                val chunk = runCatching { JsonCodec.parseObject(payload) }.getOrNull() ?: continue
                chunk.objOrNull("usage")?.let { lastUsage = it }
                val choices = chunk.arrOrNull("choices") ?: continue
                val first = (if (choices.size > 0) choices[0] as? JObj else null) ?: continue
                val delta = first.objOrNull("delta") ?: first.objOrNull("message") ?: continue

                val rDelta = delta.strOrNull("reasoning_content") ?: delta.strOrNull("reasoning")
                if (!rDelta.isNullOrEmpty()) {
                    reasoningBuf.append(rDelta)
                    maybeEmitThought()
                }
                val cDelta = delta.strOrNull("content")
                if (!cDelta.isNullOrEmpty()) {
                    contentBuf.append(cDelta)
                    maybeEmitThought()
                }
                val tcArr = delta.arrOrNull("tool_calls")
                if (tcArr != null) {
                    for (i in 0 until tcArr.size) {
                        val item = tcArr[i] as? JObj ?: continue
                        val idx = item.intOrNull("index") ?: i
                        val acc = toolAccs.getOrPut(idx) { ToolCallAcc() }
                        item.strOrNull("id")?.takeIf { it.isNotEmpty() }?.let { acc.id = it }
                        val fn = item.objOrNull("function")
                        if (fn != null) {
                            fn.strOrNull("name")?.takeIf { it.isNotEmpty() }?.let { acc.name += it }
                            fn.strOrNull("arguments")?.let { acc.arguments.append(it) }
                        }
                    }
                }
            }
        }
        maybeEmitThought(force = true)

        val msg = jObj("role" to "assistant")
        msg.put("content", contentBuf.toString().trim().ifEmpty { null })
        if (reasoningBuf.isNotEmpty()) {
            msg.put("reasoning_content", reasoningBuf.toString().trim())
        }
        if (toolAccs.isNotEmpty()) {
            val arr = JArr()
            for ((idx, acc) in toolAccs.entries.sortedBy { it.key }) {
                arr.add(
                    jObj(
                        "id" to acc.id.ifEmpty { "call_${step}_$idx" },
                        "type" to "function",
                        "function" to jObj(
                            "name" to acc.name,
                            "arguments" to acc.arguments.toString()
                        )
                    )
                )
            }
            msg.put("tool_calls", arr)
        }
        val out = jObj("choices" to jArr(jObj("message" to msg)))
        lastUsage?.let { out.put("usage", it) }
        return out
    }

    private fun parseSseText(text: String, step: Int): JObj =
        readSseResponse(text.byteInputStream(Charsets.UTF_8), step)

    private fun readAll(stream: InputStream?): String {
        if (stream == null) return ""
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        stream.use { s ->
            while (true) {
                val n = s.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > 4_000_000) throw IllegalStateException("LLM response too large")
            }
        }
        return out.toString("UTF-8")
    }
}
