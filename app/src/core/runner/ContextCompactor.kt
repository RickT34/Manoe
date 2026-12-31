package io.manoe.agent.core.runner

import io.manoe.agent.core.diagnostics.DebugTraceExporter
import io.manoe.agent.core.json.JArr
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.JsonCodec
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.llm.ModelContextResolver

internal object ContextCompactor {
    const val DEFAULT_TRIGGER_RATIO = 0.75
    const val IMAGE_TOKEN_ESTIMATE = 1_200
    const val KEEP_LATEST_IMAGES = 2
    const val KEEP_LATEST_TOOLS = 10
    const val TOOL_COMPACT_MIN_CHARS = 1200
    private const val KEEP_EXCHANGES = 6
    private const val OMITTED_SCREENSHOT = "[Earlier screenshot omitted]"

    fun estimateTextTokens(chars: Int): Int = (chars * 2 + 4) / 5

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
        chars += m.strOrNull("reasoning_content")?.length ?: 0
        m.arrOrNull("tool_calls")?.let { chars += JsonCodec.stringify(it).length }
        // Conservative ~2.5 chars/token for mixed Chinese + English + JSON
        return estimateTextTokens(chars) + images * IMAGE_TOKEN_ESTIMATE + 8
    }

    fun estimateTokens(messages: List<JObj>, fromIndex: Int = 0): Int {
        var total = 0
        for (i in fromIndex.coerceAtLeast(0) until messages.size) {
            total += estimateMessageTokens(messages[i])
        }
        return total
    }

    fun countInlineImages(messages: List<JObj>): Int = messages.sumOf { m ->
        (m["content"] as? JArr)?.items.orEmpty().count { (it as? JObj)?.get("type") == "image_url" }
    }

    fun triggerTokensForWindow(contextWindow: Int, ratio: Double = DEFAULT_TRIGGER_RATIO): Int =
        (contextWindow * ratio).toInt().coerceAtLeast(3_000)

    fun effectiveTokens(
        messages: List<JObj>,
        observedPromptTokens: Int = 0,
        observedAtMessageCount: Int = 0,
        estimatedToolTokens: Int = 0
    ): Int {
        // The provider's last input count already includes the tools and the entire sent prefix.
        if (observedPromptTokens > 0 && observedAtMessageCount in 1..messages.size) {
            return observedPromptTokens + estimateTokens(messages, fromIndex = observedAtMessageCount)
        }
        return estimatedToolTokens + estimateTokens(messages)
    }

    private fun String.ends(limit: Int): String =
        if (length <= limit) this else take(limit / 2) + "\n…\n" + takeLast(limit / 2)

    private fun foldTool(name: String, raw: String): String {
        val header = JObj()
        for (line in raw.lineSequence().take(2)) {
            if (!line.startsWith("{")) continue
            val obj = runCatching { JsonCodec.parseObject(line) }.getOrNull() ?: continue
            for (key in listOf("package", "currentPackageName", "activity", "ok", "code", "error")) {
                obj[key]?.let { header.put(key, it.toString().take(80)) }
            }
        }
        return "[Folded $name $header]\n" + raw.ends(480)
    }

    private fun fold(messages: MutableList<JObj>): Boolean {
        val names = mutableMapOf<String, String>()
        var imagesToDrop = countInlineImages(messages) - KEEP_LATEST_IMAGES
        var toolsToFold = messages.count { it["role"] == "tool" } - KEEP_LATEST_TOOLS
        var changed = false
        for ((index, msg) in messages.withIndex()) {
            val content = msg["content"]
            if (imagesToDrop > 0 && content is JArr) {
                val parts = JArr()
                for (part in content.items) {
                    if (imagesToDrop > 0 && (part as? JObj)?.get("type") == "image_url") {
                        parts.add(jObj("type" to "text", "text" to OMITTED_SCREENSHOT))
                        imagesToDrop--
                        changed = true
                    } else parts.add(part)
                }
                messages[index] = msg.copy().put("content", parts)
            }
            if (toolsToFold <= 0) continue
            for (call in msg.arrOrNull("tool_calls")?.items.orEmpty().filterIsInstance<JObj>()) {
                val id = call.strOrNull("id") ?: continue
                names[id] = call.objOrNull("function")?.strOrNull("name") ?: "tool"
            }
            if (msg["role"] != "tool") continue
            toolsToFold--
            if (content is String && content.length > TOOL_COMPACT_MIN_CHARS && !content.contains("\"user_reply\"")) {
                val name = names[msg["tool_call_id"]] ?: "tool"
                messages[index] = msg.copy().put("content", foldTool(name, content))
                changed = true
            }
        }
        return changed
    }

    fun shouldCompact(
        messages: List<JObj>,
        contextWindow: Int = ModelContextResolver.DEFAULT_FALLBACK_WINDOW,
        observedPromptTokens: Int = 0,
        observedAtMessageCount: Int = 0,
        estimatedToolTokens: Int = 0
    ): Boolean {
        val window = contextWindow.coerceIn(ModelContextResolver.MIN_WINDOW, ModelContextResolver.MAX_WINDOW)
        val usedTokens = effectiveTokens(messages, observedPromptTokens, observedAtMessageCount, estimatedToolTokens)
        return usedTokens >= triggerTokensForWindow(window)
    }

    private fun safeText(raw: String): String = raw.lineSequence()
        .filterNot { it.contains("user_reply") || it.contains("data:image/") }
        .map { DebugTraceExporter.sanitizeText(it) }
        .joinToString("\n")

    private fun transcript(history: List<JObj>, budget: Int): String {
        val rows = mutableListOf<String>()
        for (message in history) {
            for (call in message.arrOrNull("tool_calls")?.items.orEmpty().filterIsInstance<JObj>()) {
                val fn = call.objOrNull("function") ?: continue
                val name = fn.strOrNull("name") ?: continue
                val args = fn["arguments"].toString()
                // Avoid forwarding typed text.
                val detail = if (name == "act" && args.contains("\"type\""))
                    "[input omitted]" else safeText(args).ends(800)
                rows.add("action $name $detail")
            }
            val content = message["content"] as? String ?: continue
            val text = safeText(content)
            if (text.isNotBlank()) rows.add("${message["role"]}: $text")
        }
        val share = (budget / maxOf(1, rows.size)).coerceIn(160, 4096)
        return rows.joinToString("\n") { it.ends(share) }.ends(budget)
    }

    fun compactIfNeeded(
        messages: MutableList<JObj>,
        contextWindow: Int = ModelContextResolver.DEFAULT_FALLBACK_WINDOW,
        observedPromptTokens: Int = 0,
        observedAtMessageCount: Int = 0,
        force: Boolean = false,
        estimatedToolTokens: Int = 0,
        turn: TurnContext? = null,
        summarize: ((String) -> String?)? = null
    ): Boolean {
        if (!force && !shouldCompact(messages, contextWindow, observedPromptTokens, observedAtMessageCount, estimatedToolTokens)) {
            return false
        }
        val original = messages.toList()
        val folded = fold(messages)
        val window = contextWindow.coerceIn(ModelContextResolver.MIN_WINDOW, ModelContextResolver.MAX_WINDOW)
        val used = estimatedToolTokens + estimateTokens(messages)
        if (turn == null || (!force && used <= window * 0.60)) return folded

        // Each exchange starts with the assistant and includes every tool result and inline image.
        val exchanges = (turn.start + 1 until messages.size).filter { messages[it]["tool_calls"] is JArr }
        val prior = original.subList(1, turn.start)
        val canMergePrior = prior.isNotEmpty() && !turn.hasSummary
        val keep = if (force) 1 else KEEP_EXCHANGES
        val lastRemovable = (exchanges.size - keep).coerceAtLeast(0)
        if (!canMergePrior && lastRemovable == 0) return folded
        var removed = 0
        var remaining = used - estimateTokens(prior)
        val target = (window * 0.55).toInt()
        while (removed < lastRemovable && (remaining > target || (!canMergePrior && removed == 0))) {
            remaining -= estimateTokens(messages.subList(exchanges[removed], exchanges[removed + 1]))
            removed++
        }
        val cut = if (removed == 0) turn.start + 1 else exchanges[removed]
        val instructions = turn.instructions(cut)
        val budget = (window - 2560).coerceIn(1200, 60_000)
        val previous = transcript(prior, budget / 3)
        val task = safeText(turn.instructions(messages.size)).ends(budget / 4)
        val steps = original.subList(turn.start + 1, cut).filterNot { it["role"] == "user" }
        val evidence = transcript(steps, budget - previous.length - task.length)
        val material = "Current request and follow-ups:\n$task\nPrior history:\n$previous\nEarlier steps:\n$evidence"
        val summary = summarize?.invoke(material) ?: listOf(previous.ends(1000), evidence.ends(1500))
            .filter { it.isNotBlank() }.joinToString("\n")

        val prefix = listOf(
            original.first(),
            jObj("role" to "user", "content" to "Summary of earlier progress:"),
            jObj("role" to "assistant", "content" to "[Earlier progress summary]\n$summary"),
            jObj("role" to "user", "content" to instructions)
        )
        messages.subList(0, cut).clear()
        messages.addAll(0, prefix)
        turn.rebase(cut, prefix.lastIndex)
        return true
    }
}
