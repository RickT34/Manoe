package io.droidbox.agent

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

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
    private val onProgress: (HarnessStepEntry) -> Unit = {}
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
                val resp = postChat(reqBody)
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
                val toolCalls = msg.arrOrNull("tool_calls")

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
        append("You are an autonomous Android agent running directly on the user's phone via DroidBox MCP tools. ")
        append("Complete the user's request carefully and concisely.\n")
        append("Guidelines:\n")
        append("- Call device_info or app(action='list') first if needed, and use app(action='open', ...) or key(key='home') to leave the DroidBox screen.\n")
        append("- Prefer ui_tree(compact=true) and find(selector=...) + click(selector=...) for reliable UI actions.\n")
        append("- You can combine multi-step taps/swipes/sleeps with batch.\n")
        if (config.vision) {
            append("- Vision is enabled: use screenshot(quality='low', annotate=true) or observe='screenshot' when visual inspection is needed.\n")
        } else {
            append("- Vision is disabled: avoid screenshot unless strictly needed; rely on ui_tree(compact=true) and find.\n")
        }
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

    private fun postChat(body: JObj): JObj {
        val url = URL(config.chatEndpoint())
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 20_000
            readTimeout = 90_000
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            val key = config.apiKey.trim()
            if (key.isNotEmpty()) {
                setRequestProperty("Authorization", "Bearer $key")
            }
        }
        activeConn = conn
        try {
            val bytes = JsonCodec.stringify(body).toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(bytes) }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val raw = readAll(stream)
            if (status !in 200..299) {
                val detail = runCatching {
                    JsonCodec.parseObject(raw).objOrNull("error")?.strOrNull("message")
                }.getOrNull() ?: raw.take(240)
                throw IllegalStateException("HTTP $status: $detail")
            }
            return JsonCodec.parseObject(raw)
        } finally {
            if (activeConn === conn) activeConn = null
            runCatching { conn.disconnect() }
        }
    }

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
