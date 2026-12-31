package io.manoe.agent.core.llm

import io.manoe.agent.core.json.JArr
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.jArr
import io.manoe.agent.core.json.jArrFromList
import io.manoe.agent.core.json.jObj

/** Local history remains complete so it can be replayed after expiry or compaction. */
internal class ResponsesSession(private var continuationEnabled: Boolean) {
    private var previousId: String? = null
    private var nextIndex = 0

    fun reset() {
        previousId = null
        nextIndex = 0
    }

    // Some proxies issue IDs even when they cannot retrieve the responses later.
    fun useLocalHistory() {
        continuationEnabled = false
        reset()
    }

    fun accepted(response: JObj, messageCount: Int) {
        if (!continuationEnabled) return
        previousId = response.strOrNull("id")?.takeIf { it.isNotBlank() }
        nextIndex = if (previousId == null) 0 else messageCount
    }

    fun request(model: String, history: List<JObj>, tools: JArr? = null): JObj {
        val body = jObj("model" to model, "store" to (tools != null && continuationEnabled))
        // Instructions are not inherited through previous_response_id.
        if (history.firstOrNull()?.get("role") == "system") body.put("instructions", history.first()["content"])
        previousId?.let { body.put("previous_response_id", it) }
        val input = JArr()
        for (i in nextIndex until history.size) {
            val message = history[i]
            val content = message["content"]
            when (val role = message.str("role")) {
                "system" -> if (i != 0) input.add(message)
                "tool" -> input.add(jObj("type" to "function_call_output",
                    "call_id" to message.str("tool_call_id"), "output" to content))
                "assistant" -> {
                    if (content is String && content.isNotEmpty()) input.add(jObj("role" to role, "content" to content))
                    for (call in message.arrOrNull("tool_calls")?.items.orEmpty().filterIsInstance<JObj>()) {
                        val fn = call.objOrNull("function")!!
                        input.add(jObj("type" to "function_call", "call_id" to call.str("id"),
                            "name" to fn.str("name"), "arguments" to fn.str("arguments")))
                    }
                }
                "user" -> {
                    val parts = if (content !is JArr) content else jArrFromList(content.items.map {
                        val part = it as JObj
                        when (part.str("type")) {
                            "image_url" -> jObj("type" to "input_image", "image_url" to part.objOrNull("image_url")!!.str("url"))
                            "text" -> jObj("type" to "input_text", "text" to part.str("text"))
                            else -> error("Unsupported observation type")
                        }
                    })
                    input.add(jObj("role" to role, "content" to parts))
                }
            }
        }
        body.put("input", input)
        if (tools != null) {
            body.put("tools", jArrFromList(tools.items.map {
                (it as JObj).objOrNull("function")!!.copy().put("type", "function").put("strict", false)
            }))
            body.put("tool_choice", "auto")
        }
        return body
    }
}

internal class PreviousResponseMissing : Exception()

internal object ResponsesApi {
    fun failure(error: JObj): Exception {
        val code = error.strOrNull("code").orEmpty()
        val message = error.strOrNull("message") ?: code
        val lower = message.lowercase()
        if (code == "previous_response_not_found" ||
            (lower.contains("previous_response_id") || lower.contains("previous response")) &&
            listOf("not found", "does not exist", "expired").any { it in lower }) return PreviousResponseMissing()
        if (code == "context_length_exceeded" || "maximum context" in lower) {
            return ContextLengthException(message, ModelContextResolver.extractLimitFromError(message))
        }
        return IllegalStateException(message.ifBlank { "Responses API error" })
    }

    fun incomplete(response: JObj): IllegalStateException {
        val reason = response.objOrNull("incomplete_details")?.strOrNull("reason")
            ?: response.objOrNull("error")?.strOrNull("message")
        return IllegalStateException(listOfNotNull("Responses API: incomplete", reason).joinToString(" - "))
    }

    // Adapt only complete responses. Partial tool calls must never reach the device.
    fun decode(response: JObj): JObj {
        if (response["status"] == "incomplete") throw incomplete(response)
        response.objOrNull("error")?.let { throw failure(it) }
        val status = response.strOrNull("status")
        check(status == null || status == "completed") { "Responses API: $status" }
        val text = StringBuilder()
        val reasoning = StringBuilder()
        val calls = JArr()
        val output = response.arrOrNull("output") ?: error("Responses API 缺少 output，请检查预设中的接口协议。")
        for (item in output.items.filterIsInstance<JObj>()) {
            when (item["type"]) {
                "message" -> for (part in item.arrOrNull("content")?.items.orEmpty().filterIsInstance<JObj>()) {
                    text.append(part.strOrNull("text") ?: part.strOrNull("refusal").orEmpty())
                }
                "reasoning" -> for (part in item.arrOrNull("summary")?.items.orEmpty().filterIsInstance<JObj>()) {
                    val piece = part.strOrNull("text").orEmpty()
                    if (piece.isNotEmpty()) {
                        if (reasoning.isNotEmpty()) reasoning.append('\n')
                        reasoning.append(piece)
                    }
                }
                "function_call" -> {
                    check(item["status"] == null || item["status"] == "completed") { "Incomplete tool call" }
                    calls.add(jObj("type" to "function", "id" to item.str("call_id"),
                        "function" to jObj("name" to item.str("name"), "arguments" to item.str("arguments"))))
                }
            }
        }
        val message = jObj("role" to "assistant", "content" to text.toString())
        if (reasoning.isNotEmpty()) message.put("reasoning_content", reasoning.toString())
        if (calls.size > 0) message.put("tool_calls", calls)
        return jObj("id" to response["id"], "usage" to response["usage"],
            "choices" to jArr(jObj("message" to message)))
    }
}
