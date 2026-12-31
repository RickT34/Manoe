package io.manoe.agent.core.runner

import io.manoe.agent.core.diagnostics.DebugTraceExporter

/** Indices belong to the active user turn, after any completed prior turns. */
internal class TurnContext(val goal: String, var start: Int) {
    private val replies = mutableListOf<Pair<Int, String>>()
    private val observedFacts = linkedSetOf<String>()
    var hasSummary = false

    fun followUp(index: Int, text: String) {
        if (text.isNotBlank()) replies.add(index to text)
    }

    fun instructions(before: Int): String = buildString {
        append(goal)
        for ((index, reply) in replies) if (index < before) append("\nUser follow-up: ").append(reply)
    }

    fun rebase(cut: Int, newStart: Int) {
        replies.replaceAll { (index, text) -> (newStart + maxOf(0, index - cut + 1)) to text }
        start = newStart
        hasSummary = true
    }

    fun recordFact(text: String) {
        val clean = DebugTraceExporter.sanitizeText(text).trim()
        if (clean.isEmpty()) return
        observedFacts.remove(clean)
        observedFacts.add(clean)
        if (observedFacts.size > 6) observedFacts.remove(observedFacts.first())
    }

    fun facts(): String = observedFacts.joinToString(" | ").takeLast(900)
}
