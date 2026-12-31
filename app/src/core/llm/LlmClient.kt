package io.manoe.agent.core.llm

import io.manoe.agent.core.json.JArr
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.JsonCodec
import io.manoe.agent.core.json.jArr
import io.manoe.agent.core.json.jArrFromList
import io.manoe.agent.core.json.jObj
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

internal class RetryableLlmException(val statusCode: Int, message: String) : IOException(message)
internal class ContextLengthException(message: String, val reportedLimit: Int? = null) : IllegalStateException(message)

internal class LlmClient(
    private val config: LlmConfig,
    private val cancelled: AtomicBoolean,
    private val onThought: (Int, String) -> Unit,
    private val sleeper: (Long) -> Unit,
    private val progress: (Int, String) -> Unit
) {
    private var streamEnabled = true
    private var streamUsage = config.protocol == LlmProtocol.CHAT
    @Volatile private var activeConn: HttpURLConnection? = null

    fun resetStreaming() {
        streamEnabled = true
        streamUsage = config.protocol == LlmProtocol.CHAT
    }

    fun cancel() { runCatching { activeConn?.disconnect() } }

    data class ChatResult(val response: JObj, val window: Int, val compactedOnRetry: Boolean)

    fun postChatWithRetry(
        messages: MutableList<JObj>,
        tools: JArr,
        step: Int,
        initialWindow: Int,
        responses: ResponsesSession?,
        compactOnOverflow: (Int) -> Boolean
    ): ChatResult {
        val backoffs = longArrayOf(1000L, 2500L)
        var attempt = 0
        var compactedOnOverflow = false
        var window = initialWindow
        while (true) {
            if (cancelled.get()) throw IllegalStateException("cancelled")
            val reqBody = responses?.request(config.model.trim(), messages, tools) ?: jObj(
                "model" to config.model.trim(),
                "messages" to jArrFromList(messages),
                "tools" to tools,
                "tool_choice" to "auto"
            )
            try {
                return ChatResult(postChat(reqBody, step), window, compactedOnOverflow)
            } catch (e: PreviousResponseMissing) {
                if (responses == null || !reqBody.has("previous_response_id")) throw e
                responses.useLocalHistory()
                progress(step, "服务端无法续接上轮响应，本次任务将使用本地历史。")
            } catch (e: ContextLengthException) {
                e.reportedLimit?.let { reported ->
                    if (reported < window) window = reported
                }
                if (!compactedOnOverflow) {
                    if (!compactOnOverflow(window)) throw e
                    responses?.reset()
                    compactedOnOverflow = true
                    progress(step, "上下文超限（窗口 ${ModelContextResolver.formatTokens(window)}），已强制压缩历史并重试本步…")
                    continue
                }
                throw e
            } catch (e: RetryableLlmException) {
                if (cancelled.get() || attempt >= backoffs.size) throw e
                val waitMs = backoffs[attempt++]
                progress(step, "模型接口波动（${e.statusCode}），${waitMs / 1000.0}s 后自动重试…")
                sleepCancellable(waitMs)
            } catch (e: IOException) {
                if (cancelled.get() || attempt >= backoffs.size) throw e
                val waitMs = backoffs[attempt++]
                progress(step, "网络波动，${waitMs / 1000.0}s 后自动重试…")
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

    private data class ToolCallAcc(
        var id: String = "",
        var name: String = "",
        val arguments: StringBuilder = StringBuilder()
    )

    fun postChat(
        body: JObj,
        step: Int,
        summary: Boolean = false
    ): JObj {
        val allowStream = streamEnabled && !summary
        val reqPayload = if (allowStream) {
            body.copy().also {
                it.put("stream", true)
                if (streamUsage) it.put("stream_options", jObj("include_usage" to true))
            }
        } else body
        val url = URL(config.chatEndpoint())
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = if (summary) 5_000 else 20_000
            readTimeout = if (summary) 30_000 else 90_000
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", if (allowStream) "text/event-stream, application/json" else "application/json")
            val key = config.apiKey.trim()
            if (key.isNotEmpty()) {
                setRequestProperty("Authorization", "Bearer $key")
            }
        }
        activeConn = conn
        var reusable = false
        try {
            if (cancelled.get()) throw IllegalStateException("cancelled")
            BufferedWriter(OutputStreamWriter(conn.outputStream, Charsets.UTF_8), 16_384).use { writer ->
                JsonCodec.writeTo(writer, reqPayload)
            }
            val status = conn.responseCode
            val contentType = conn.contentType?.lowercase().orEmpty()
            if (status in 200..299 && contentType.contains("text/event-stream")) {
                if (summary) throw IOException("Unexpected SSE summary")
                val parsed = readSseResponse(conn.inputStream, step)
                reusable = !cancelled.get()
                return parsed
            }
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val raw = readAll(stream)
            if (status !in 200..299) {
                val detail = runCatching {
                    JsonCodec.parseObject(raw).objOrNull("error")?.strOrNull("message")
                }.getOrNull() ?: raw.take(240)
                val lower = detail.lowercase()
                if (config.protocol == LlmProtocol.RESPONSES && status in setOf(400, 404, 405, 410, 501)) {
                    val error = runCatching { JsonCodec.parseObject(raw).objOrNull("error") }.getOrNull()
                    val failure = ResponsesApi.failure(error ?: jObj("message" to detail))
                    if (failure is PreviousResponseMissing || failure is ContextLengthException) throw failure
                    if (status in setOf(404, 405, 501)) throw IllegalStateException("HTTP $status: 无法访问 Responses API。请检查地址或在模型预设中选择 Chat Completions。")
                }
                if (allowStream && status == 400 && ("stream" in lower || "include_usage" in lower)) {
                    if (streamUsage && ("stream_options" in lower || "include_usage" in lower)) {
                        streamUsage = false
                    } else {
                        streamEnabled = false
                    }
                    conn.disconnect()
                    return postChat(body, step)
                }
                if (status == 400 && (lower.contains("context_length") || lower.contains("maximum context") || lower.contains("too many tokens"))) {
                    throw ContextLengthException("HTTP 400: $detail", ModelContextResolver.extractLimitFromError(detail))
                }
                if (status == 429 || status in 500..599) {
                    throw RetryableLlmException(status, "HTTP $status: $detail")
                }
                throw IllegalStateException("HTTP $status: $detail")
            }
            reusable = !cancelled.get()
            val trimmed = raw.trimStart()
            if (trimmed.startsWith("data:") || trimmed.startsWith("event:")) {
                if (summary) throw IOException("Unexpected SSE summary")
                return parseSseText(trimmed, step)
            }
            val json = JsonCodec.parseObject(raw)
            return if (config.protocol == LlmProtocol.RESPONSES) ResponsesApi.decode(json) else json
        } finally {
            if (activeConn === conn) activeConn = null
            if (!reusable) runCatching { conn.disconnect() }
        }
    }

    internal fun readSseResponse(stream: InputStream, step: Int): JObj {
        val reasoningBuf = ThoughtBuffer()
        val contentBuf = ThoughtBuffer()
        val toolAccs = LinkedHashMap<Int, ToolCallAcc>()
        var lastUsage: JObj? = null
        var lastSnippet = ""
        var lastEmitMs = 0L

        fun maybeEmitThought(force: Boolean = false) {
            val now = System.currentTimeMillis()
            if (!force && now - lastEmitMs < 140L) return
            val buf = if (reasoningBuf.isNotEmpty()) reasoningBuf else contentBuf
            val src = buf.opening()
            if (src.isBlank()) return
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
                if (config.protocol == LlmProtocol.RESPONSES) {
                    when (chunk["type"]) {
                        "response.output_text.delta" -> contentBuf.append(chunk.strOrNull("delta").orEmpty())
                        "response.reasoning_summary_text.delta" -> reasoningBuf.append(chunk.strOrNull("delta").orEmpty())
                        "response.completed" -> {
                            maybeEmitThought(force = true)
                            return ResponsesApi.decode(chunk.objOrNull("response") ?: error("Missing response"))
                        }
                        "response.incomplete" -> throw ResponsesApi.incomplete(chunk.objOrNull("response") ?: chunk)
                        "response.failed" -> throw ResponsesApi.failure(
                            chunk.objOrNull("response")?.objOrNull("error") ?: jObj("message" to chunk.str("type")))
                        "error" -> throw ResponsesApi.failure(chunk.objOrNull("error") ?: chunk)
                        else -> continue
                    }
                    maybeEmitThought()
                    continue
                }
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
        if (config.protocol == LlmProtocol.RESPONSES) {
            throw IOException("Responses stream ended before response.completed")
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
