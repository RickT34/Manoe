package io.manoe.agent.core.diagnostics

import io.manoe.agent.core.MANOE_VERSION
import io.manoe.agent.core.device.policy.SecurityPolicy
import io.manoe.agent.core.json.JArr
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.mcp.McpCallLog
import io.manoe.agent.core.task.TaskRecord
import io.manoe.agent.core.task.TaskStepDetail
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal data class DebugTraceEnv(
    val appVersion: String = MANOE_VERSION,
    val deviceModel: String = "",
    val manufacturer: String = "",
    val androidSdk: Int = 0,
    val screenWidth: Int = 0,
    val screenHeight: Int = 0,
    val securityPolicy: String = SecurityPolicy.BALANCED.wire,
    val overlayEnabled: Boolean = true,
    val accessibilityReady: Boolean = false,
    val provider: String = "",
    val model: String = "",
    val vision: Boolean = true,
    val maxSteps: Int = 0,
    val configuredContextWindow: Int = 0,
    val customSystemPrompt: Boolean = false,
    val recentMcpCalls: List<McpCallLog> = emptyList()
)

internal object DebugTraceExporter {
    const val SCHEMA_VERSION = 1

    private val BEARER_RE = Regex("(?i)Bearer\\s+[A-Za-z0-9._\\-+/=]{8,}")
    private val MANOE_TOKEN_RE = Regex("mn_[A-Za-z0-9_\\-]{12,}")
    private val OPENAI_KEY_RE = Regex("sk-[A-Za-z0-9_\\-]{12,}")
    private val API_KEY_FIELD_RE = Regex("(?i)(\"(?:api_key|authorization)\"\\s*:\\s*\")[^\"]*(\")")
    private val DATA_IMAGE_RE = Regex("data:image/[a-zA-Z0-9.+\\-]+;base64,[A-Za-z0-9+/=]{16,}")

    private fun formatIsoUtc(ms: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(ms))
    }

    fun sanitizeText(raw: String): String {
        if (raw.isEmpty()) return ""
        var text = raw
        text = BEARER_RE.replace(text, "Bearer [redacted]")
        text = MANOE_TOKEN_RE.replace(text, "mn_[redacted]")
        text = OPENAI_KEY_RE.replace(text, "sk-[redacted]")
        text = API_KEY_FIELD_RE.replace(text, "$1[redacted]$2")
        text = DATA_IMAGE_RE.replace(text, "data:image/[redacted]")
        return text
    }

    private data class ToolStatsAcc(
        var calls: Int = 0,
        var errors: Int = 0,
        var totalMs: Long = 0L,
        var maxMs: Long = 0L
    )

    fun buildTrace(
        record: TaskRecord,
        env: DebugTraceEnv = DebugTraceEnv(),
        exportedAtMs: Long = System.currentTimeMillis(),
        rawEvents: JArr = JArr()
    ): JObj {
        val baseTimeMs = record.startedAtMs.takeIf { it > 0L }
            ?: record.steps.firstOrNull { it.timestampMs > 0L }?.timestampMs
            ?: exportedAtMs

        var llmCalls = 0
        var llmDurationMs = 0L
        var maxLlmMs = 0L
        var toolCalls = 0
        var toolErrors = 0
        var toolDurationMs = 0L
        var maxToolMs = 0L
        var stepPromptTokens = 0
        var stepCompletionTokens = 0
        var stepCachedTokens = 0
        var compactions = 0
        var loopNudges = 0
        var pauses = 0

        val toolMap = LinkedHashMap<String, ToolStatsAcc>()
        val errorRows = JArr()
        val stepRows = JArr()

        val events = rawEvents.items.filterIsInstance<JObj>()
        val useRaw = events.any { it["event"] == "llm_turn" || it["event"] == "tool_call" }
        val timings = linkedMapOf<String, Long>()
        val strategies = linkedMapOf<String, Int>()
        var checkpoints = 0
        val statsSteps = if (!useRaw) record.steps else events.mapNotNull { event ->
            fun number(key: String) = (event[key] as? Number)?.toLong() ?: 0L
            val step = number("step").toInt()
            val timestamp = number("timestamp_ms")
            when (event["event"]) {
                "llm_turn" -> TaskStepDetail(step, "note", "", durationMs = number("llm_ms"),
                    timestampMs = timestamp, promptTokens = number("prompt_tokens").toInt(),
                    completionTokens = number("completion_tokens").toInt(), cachedTokens = number("cached_tokens").toInt())
                "tool_call" -> {
                    event.objOrNull("execution")?.let { execution ->
                        for ((k, v) in execution.entries) {
                            if (v is Number) timings[k] = (timings[k] ?: 0L) + v.toLong()
                        }
                        execution.strOrNull("strategy")?.let { strategies[it] = (strategies[it] ?: 0) + 1 }
                    }
                    val name = event.strOrNull("tool_name").orEmpty()
                    TaskStepDetail(step, "tool", name, event.strOrNull("tool_text").orEmpty().take(400),
                        name, event["ok"] != false, number("duration_ms"), timestamp)
                }
                "error" -> {
                    val msg = event.strOrNull("message").orEmpty()
                    TaskStepDetail(step, "error", msg, msg, ok = false, timestampMs = timestamp)
                }
                else -> {
                    when (event["event"]) {
                        "checkpoint" -> {
                            checkpoints++
                            loopNudges++
                        }
                        "pause" -> pauses++
                        "compaction" -> compactions++
                    }
                    null
                }
            }
        }.let { mapped ->
            if (!useRaw || mapped.any { it.kind == "error" }) mapped
            else mapped + record.steps.filter { it.kind == "error" }
        }
        statsSteps.forEachIndexed { idx, s ->
            val offsetMs = if (s.timestampMs > 0L) (s.timestampMs - baseTimeMs).coerceAtLeast(0L) else 0L
            val cleanSummary = sanitizeText(s.summary)
            val cleanDetail = sanitizeText(s.detail)

            if (s.kind == "tool") {
                toolCalls++
                toolDurationMs += s.durationMs.coerceAtLeast(0L)
                if (s.durationMs > maxToolMs) maxToolMs = s.durationMs
                if (!s.ok) toolErrors++
                val key = s.toolName.ifBlank { "unknown" }
                val acc = toolMap.getOrPut(key) { ToolStatsAcc() }
                acc.calls++
                if (!s.ok) acc.errors++
                acc.totalMs += s.durationMs.coerceAtLeast(0L)
                if (s.durationMs > acc.maxMs) acc.maxMs = s.durationMs
            } else if ((s.kind == "note" || s.kind == "done") &&
                (useRaw || s.durationMs > 0L || s.promptTokens > 0 || s.completionTokens > 0)
            ) {
                llmCalls++
                llmDurationMs += s.durationMs.coerceAtLeast(0L)
                if (s.durationMs > maxLlmMs) maxLlmMs = s.durationMs
                stepPromptTokens += s.promptTokens.coerceAtLeast(0)
                stepCompletionTokens += s.completionTokens.coerceAtLeast(0)
                stepCachedTokens += s.cachedTokens.coerceAtLeast(0)
            }

            if (s.kind == "note") {
                if (s.summary.contains("自动压缩") || s.summary.contains("强制压缩") || s.summary.contains("历史摘要")) {
                    compactions++
                }
                if (s.summary.contains("重复/连续失败")) loopNudges++
            } else if (s.kind == "wait") {
                pauses++
            }

            if (!s.ok || s.kind == "error") {
                errorRows.add(
                    jObj(
                        "index" to idx,
                        "step" to s.step,
                        "t_offset_ms" to offsetMs,
                        "kind" to s.kind,
                        "tool_name" to s.toolName,
                        "summary" to cleanSummary,
                        "detail_preview" to cleanDetail.take(400)
                    )
                )
            }

        }

        record.steps.forEachIndexed { idx, s ->
            val offsetMs = if (s.timestampMs > 0L) (s.timestampMs - baseTimeMs).coerceAtLeast(0L) else 0L
            val cleanSummary = sanitizeText(s.summary)
            val cleanDetail = sanitizeText(s.detail)
            val row = jObj(
                "index" to idx,
                "step" to s.step,
                "kind" to s.kind,
                "t_offset_ms" to offsetMs,
                "timestamp_ms" to s.timestampMs,
                "ok" to s.ok,
                "duration_ms" to s.durationMs,
                "summary" to cleanSummary
            )
            if (s.toolName.isNotEmpty()) row.put("tool_name", s.toolName)
            if (s.promptTokens > 0) row.put("prompt_tokens", s.promptTokens)
            if (s.completionTokens > 0) row.put("completion_tokens", s.completionTokens)
            if (s.cachedTokens > 0) row.put("cached_tokens", s.cachedTokens)
            if (cleanDetail.isNotEmpty()) row.put("detail", cleanDetail)
            stepRows.add(row)
        }

        val totalPrompt = maxOf(record.promptTokens, stepPromptTokens)
        val totalCompletion = maxOf(record.completionTokens, stepCompletionTokens)
        val cacheHitRatio = if (totalPrompt > 0 && stepCachedTokens > 0) {
            kotlin.math.round(stepCachedTokens * 1000.0 / totalPrompt) / 1000.0
        } else 0.0

        val toolsBreakdown = JArr()
        for ((name, acc) in toolMap.entries.sortedByDescending { it.value.totalMs }) {
            toolsBreakdown.add(
                jObj(
                    "tool" to name,
                    "calls" to acc.calls,
                    "errors" to acc.errors,
                    "total_ms" to acc.totalMs,
                    "avg_ms" to if (acc.calls > 0) acc.totalMs / acc.calls else 0L,
                    "max_ms" to acc.maxMs
                )
            )
        }

        val turnRows = JArr()
        record.turns.forEachIndexed { idx, t ->
            turnRows.add(
                jObj(
                    "turn" to (idx + 1),
                    "timestamp_ms" to t.timestampMs,
                    "user_prompt" to sanitizeText(t.userPrompt),
                    "assistant_output" to sanitizeText(t.assistantOutput),
                    "step_digest" to sanitizeText(t.stepDigest),
                    "key_facts" to sanitizeText(t.keyFacts),
                    "last_app_package" to t.lastAppPackage
                )
            )
        }

        val mcpCallRows = JArr()
        for (c in env.recentMcpCalls.take(20)) {
            mcpCallRows.add(
                jObj(
                    "timestamp_ms" to c.timestampMs,
                    "tool" to c.tool,
                    "ok" to c.ok,
                    "duration_ms" to c.durationMs,
                    "note" to sanitizeText(c.note)
                )
            )
        }

        return jObj(
            "schema_version" to SCHEMA_VERSION,
            "exported_at_ms" to exportedAtMs,
            "exported_at_iso" to formatIsoUtc(exportedAtMs),
            "device" to jObj(
                "app_version" to env.appVersion,
                "model" to env.deviceModel,
                "manufacturer" to env.manufacturer,
                "android_sdk" to env.androidSdk,
                "screen" to jObj("width" to env.screenWidth, "height" to env.screenHeight),
                "security_policy" to env.securityPolicy,
                "overlay_enabled" to env.overlayEnabled,
                "accessibility_ready" to env.accessibilityReady
            ),
            "runtime" to jObj(
                "provider" to env.provider,
                "model" to (record.model.ifBlank { env.model }),
                "vision" to env.vision,
                "max_steps" to env.maxSteps,
                "configured_context_window" to env.configuredContextWindow,
                "custom_system_prompt" to env.customSystemPrompt
            ),
            "task" to jObj(
                "id" to record.id,
                "goal" to sanitizeText(record.goal),
                "status" to record.status,
                "steps_used" to record.stepsUsed,
                "started_at_ms" to record.startedAtMs,
                "updated_at_ms" to record.updatedAtMs,
                "finished_at_ms" to record.finishedAtMs,
                "duration_ms" to record.durationMs,
                "final_text" to sanitizeText(record.finalText)
            ),
            "summary" to jObj(
                "turns_count" to record.turns.size,
                "trace_entries" to record.steps.size,
                "stats_source" to if (useRaw) "raw_events" else "steps",
                "execution_totals" to jObj(*timings.toList().toTypedArray()),
                "observation_strategies" to jObj(*strategies.toList().toTypedArray()),
                "progress_checkpoints" to checkpoints,
                "total_duration_ms" to record.durationMs,
                "llm_calls" to llmCalls,
                "llm_duration_ms" to llmDurationMs,
                "avg_llm_ms" to if (llmCalls > 0) llmDurationMs / llmCalls else 0L,
                "max_llm_ms" to maxLlmMs,
                "tool_calls" to toolCalls,
                "tool_errors" to toolErrors,
                "tool_duration_ms" to toolDurationMs,
                "avg_tool_ms" to if (toolCalls > 0) toolDurationMs / toolCalls else 0L,
                "max_tool_ms" to maxToolMs,
                "prompt_tokens" to totalPrompt,
                "completion_tokens" to totalCompletion,
                "total_tokens" to (totalPrompt + totalCompletion),
                "cached_tokens" to stepCachedTokens,
                "cache_hit_ratio" to cacheHitRatio,
                "compactions" to compactions,
                "loop_nudges" to loopNudges,
                "pauses" to pauses,
                "tools_breakdown" to toolsBreakdown,
                "errors" to errorRows
            ),
            "turns" to turnRows,
            "steps" to stepRows,
            "recent_mcp_calls" to mcpCallRows
        )
    }
}
