package io.manoe.agent.core.task

internal data class HarnessStepEntry(
    val step: Int,
    val kind: String,
    val summary: String,
    val detail: String = "",
    val toolName: String = "",
    val ok: Boolean = true,
    val durationMs: Long = 0L,
    val timestampMs: Long = System.currentTimeMillis(),
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cachedTokens: Int = 0
)
