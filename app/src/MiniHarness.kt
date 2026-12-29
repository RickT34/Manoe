package io.manoe.agent

import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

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
    val maxSteps: Int = 0
) {
    val isConfigured: Boolean get() = baseUrl.trim().isNotEmpty() && model.trim().isNotEmpty()

    fun chatEndpoint(): String {
        val clean = baseUrl.trim().trimEnd('/')
        return if (clean.endsWith("/chat/completions")) clean else "$clean/chat/completions"
    }

    fun toJson(): JObj = jObj(
        "base_url" to baseUrl,
        "api_key" to apiKey,
        "model" to model,
        "vision" to vision,
        "max_steps" to maxSteps.coerceAtLeast(0)
    )

    companion object {
        fun fromJson(obj: JObj): LlmConfig = LlmConfig(
            baseUrl = obj.strOrNull("base_url").orEmpty(),
            apiKey = obj.strOrNull("api_key").orEmpty(),
            model = obj.strOrNull("model").orEmpty(),
            vision = obj.boolOrNull("vision") ?: true,
            maxSteps = (obj.intOrNull("max_steps") ?: 0).coerceAtLeast(0)
        )
    }
}

internal data class HarnessStepEntry(
    val step: Int,
    val kind: String,
    val summary: String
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
    private val onThought: (step: Int, snippet: String) -> Unit = { _, _ -> }
) {
    private val cancelled = AtomicBoolean(false)
    @Volatile private var activeConn: HttpURLConnection? = null

    fun cancel() {
        cancelled.set(true)
        runCatching { activeConn?.disconnect() }
    }

    fun run(goal: String): HarnessRunResult {
        val trimmedGoal = goal.trim()
        if (trimmedGoal.isEmpty()) return HarnessRunResult(false, "请输入任务内容。", 0)
        if (!config.isConfigured) return HarnessRunResult(false, "请先配置模型 API 地址与模型名称。", 0)

        val tools = loadOpenAiTools()
        val messages = ArrayList<JObj>()
        messages.add(jObj("role" to "system", "content" to buildSystemPrompt()))
        messages.add(jObj("role" to "user", "content" to trimmedGoal))

        val maxSteps = config.maxSteps.coerceAtLeast(0)
        var step = 0
        try {
            while (maxSteps == 0 || step < maxSteps) {
                if (cancelled.get()) {
                    return HarnessRunResult(false, "已手动停止任务。", step, cancelled = true)
                }
                step++
                val stepLabel = if (maxSteps == 0) "第 $step 步" else "第 $step/$maxSteps 步"
                onProgress(HarnessStepEntry(step, "think", "$stepLabel：请求模型决策…"))
                trimOldImages(messages, keepLatest = 2)
                val reqBody = jObj(
                    "model" to config.model.trim(),
                    "messages" to jArrFromList(messages),
                    "tools" to tools,
                    "tool_choice" to "auto"
                )
                val resp = postChat(reqBody, step)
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
                    onProgress(HarnessStepEntry(step, "done", doneText))
                    return HarnessRunResult(true, doneText, step)
                }

                if (assistantText.isNotEmpty()) {
                    onProgress(HarnessStepEntry(step, "note", assistantText.take(200)))
                }

                val pendingImages = ArrayList<Pair<String, String>>()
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
                    onProgress(HarnessStepEntry(step, "tool", "调用 $fnName(${summarizeArgs(argsObj)})"))
                    val (toolText, imagePair) = invokeMcpTool(fnName, argsObj)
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
            }
            val limitMsg = "已达到最大步数上限（$maxSteps 步），任务暂停。"
            onProgress(HarnessStepEntry(step, "done", limitMsg))
            return HarnessRunResult(false, limitMsg, step)
        } catch (e: Exception) {
            if (cancelled.get()) {
                return HarnessRunResult(false, "已手动停止任务。", step, cancelled = true)
            }
            val msg = "执行失败：${e.message ?: e.javaClass.simpleName}"
            onProgress(HarnessStepEntry(step, "error", msg))
            return HarnessRunResult(false, msg, step)
        }
    }

    private fun buildSystemPrompt(): String = buildString {
        append("You are an autonomous Android agent running directly on the user's phone via Manoe MCP tools. ")
        append("Complete the user's request carefully and concisely.\n")
        append("Guidelines:\n")
        append("- Call device_info or app(action='list') first if needed, and use app(action='open', ...) or key(key='home') to leave the Manoe screen.\n")
        append("- Prefer ui_tree(compact=true) and find(selector=...) + click(selector=...) for reliable UI actions.\n")
        append("- You can combine multi-step taps/swipes/sleeps with batch.\n")
        if (config.vision) {
            append("- Vision is enabled: use screenshot(quality='low', annotate=true) or observe='screenshot' when visual inspection is needed.\n")
        } else {
            append("- Vision is disabled: avoid screenshot unless strictly needed; rely on ui_tree(compact=true) and find.\n")
        }
        append("- Before calling a tool, briefly state your intention in one short sentence in the user's language.\n")
        append("- Never guess or fabricate results; if blocked by security policy or missing permission, explain clearly and stop.\n")
        append("- When finished, reply directly to the user in their language without further tool calls.")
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
        return out
    }

    private fun invokeMcpTool(name: String, arguments: JObj): Pair<String, Pair<String, String>?> {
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
            return JsonCodec.stringify(rpcErr) to null
        }
        val res = resp.objOrNull("result") ?: return "{}" to null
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
        return capped to imagePair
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

    private fun trimOldImages(messages: MutableList<JObj>, keepLatest: Int) {
        val imageMsgIndices = ArrayList<Int>()
        for (i in messages.indices) {
            val m = messages[i]
            if (m.strOrNull("role") == "user" && m["content"] is JArr) {
                imageMsgIndices.add(i)
            }
        }
        val dropCount = imageMsgIndices.size - keepLatest
        if (dropCount <= 0) return
        for (idx in imageMsgIndices.take(dropCount)) {
            messages[idx] = jObj("role" to "user", "content" to "[Previous screenshot omitted to save context]")
        }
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

    private fun postChat(body: JObj, step: Int, allowStream: Boolean = true): JObj {
        val reqPayload = body.copy()
        if (allowStream) reqPayload.put("stream", true)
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
                if (allowStream && status == 400 && detail.lowercase().contains("stream")) {
                    if (activeConn === conn) activeConn = null
                    runCatching { conn.disconnect() }
                    return postChat(body, step, allowStream = false)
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
        return jObj("choices" to jArr(jObj("message" to msg)))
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
