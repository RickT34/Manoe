package io.manoe.agent

import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal data class TaskStepDetail(
    val step: Int,
    val kind: String, // "user" | "think" | "note" | "tool" | "wait" | "done" | "error"
    val summary: String,
    val detail: String = "",
    val toolName: String = "",
    val ok: Boolean = true,
    val durationMs: Long = 0L,
    val timestampMs: Long = 0L,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cachedTokens: Int = 0
) {
    fun toJson(): JObj = jObj(
        "step" to step,
        "kind" to kind,
        "summary" to summary,
        "detail" to detail,
        "tool_name" to toolName,
        "ok" to ok,
        "duration_ms" to durationMs,
        "timestamp_ms" to timestampMs
    ).also { obj ->
        if (promptTokens > 0) obj.put("prompt_tokens", promptTokens)
        if (completionTokens > 0) obj.put("completion_tokens", completionTokens)
        if (cachedTokens > 0) obj.put("cached_tokens", cachedTokens)
    }

    companion object {
        fun fromJson(obj: JObj): TaskStepDetail = TaskStepDetail(
            step = obj.intOrNull("step") ?: 0,
            kind = obj.strOrNull("kind") ?: "note",
            summary = obj.strOrNull("summary").orEmpty(),
            detail = obj.strOrNull("detail").orEmpty(),
            toolName = obj.strOrNull("tool_name").orEmpty(),
            ok = obj.boolOrNull("ok") ?: true,
            durationMs = (obj["duration_ms"] as? Number)?.toLong() ?: 0L,
            timestampMs = (obj["timestamp_ms"] as? Number)?.toLong() ?: 0L,
            promptTokens = obj.intOrNull("prompt_tokens") ?: 0,
            completionTokens = obj.intOrNull("completion_tokens") ?: 0,
            cachedTokens = obj.intOrNull("cached_tokens") ?: 0
        )
    }
}

internal data class TaskTurn(
    val userPrompt: String,
    val assistantOutput: String = "",
    val stepDigest: String = "",
    val keyFacts: String = "",
    val lastAppPackage: String = "",
    val timestampMs: Long = 0L
) {
    fun toJson(): JObj = jObj(
        "user_prompt" to userPrompt,
        "assistant_output" to assistantOutput,
        "step_digest" to stepDigest,
        "key_facts" to keyFacts,
        "last_app_package" to lastAppPackage,
        "timestamp_ms" to timestampMs
    )

    companion object {
        fun fromJson(obj: JObj): TaskTurn = TaskTurn(
            userPrompt = obj.strOrNull("user_prompt").orEmpty(),
            assistantOutput = obj.strOrNull("assistant_output").orEmpty(),
            stepDigest = obj.strOrNull("step_digest").orEmpty(),
            keyFacts = obj.strOrNull("key_facts").orEmpty(),
            lastAppPackage = obj.strOrNull("last_app_package").orEmpty(),
            timestampMs = (obj["timestamp_ms"] as? Number)?.toLong() ?: 0L
        )
    }
}

internal data class TaskRecord(
    val id: String,
    val goal: String,
    val status: String, // "running" | "completed" | "stopped" | "failed"
    val finalText: String = "",
    val model: String = "",
    val stepsUsed: Int = 0,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val startedAtMs: Long,
    val updatedAtMs: Long = startedAtMs,
    val finishedAtMs: Long = 0L,
    val steps: List<TaskStepDetail> = emptyList(),
    val turns: List<TaskTurn> = emptyList()
) {
    val sortTimeMs: Long get() = maxOf(updatedAtMs, finishedAtMs, startedAtMs)
    val durationMs: Long get() = if (finishedAtMs > startedAtMs) finishedAtMs - startedAtMs else 0L
    val totalTokens: Int get() = promptTokens + completionTokens

    fun toMarkdown(): String = buildString {
        append("# Manoe 任务轨迹\n\n")
        append("- **任务目标**：").append(goal).append('\n')
        append("- **状态**：").append(status).append(" · ").append(stepsUsed).append(" 步\n")
        if (model.isNotBlank()) append("- **模型**：").append(model).append('\n')
        if (totalTokens > 0) {
            append("- **Token 用量**：输入 ").append(promptTokens)
                .append(" / 输出 ").append(completionTokens)
                .append("（合计 ").append(totalTokens).append("）\n")
        }
        append("\n## 最终输出\n\n")
        append(finalText.ifBlank { "（无）" }).append("\n\n## 执行轨迹\n\n")
        for (s in steps) {
            append("### 第 ").append(s.step).append(" 步 · ").append(s.summary)
            val meta = ArrayList<String>(3)
            if (s.durationMs > 0L) meta.add("${s.durationMs}ms")
            if (s.promptTokens > 0 || s.completionTokens > 0) {
                val tok = buildString {
                    append("${s.promptTokens}↑/${s.completionTokens}↓")
                    if (s.cachedTokens > 0) append(" cache=${s.cachedTokens}")
                }
                meta.add(tok)
            }
            if (meta.isNotEmpty()) append(" (").append(meta.joinToString(", ")).append(")")
            append('\n')
            if (s.detail.isNotBlank()) {
                append("```text\n").append(s.detail).append("\n```\n")
            }
            append('\n')
        }
    }

    fun toJson(): JObj = jObj(
        "id" to id,
        "goal" to goal,
        "status" to status,
        "final_text" to finalText,
        "model" to model,
        "steps_used" to stepsUsed,
        "prompt_tokens" to promptTokens,
        "completion_tokens" to completionTokens,
        "started_at_ms" to startedAtMs,
        "updated_at_ms" to updatedAtMs,
        "finished_at_ms" to finishedAtMs,
        "steps" to JArr().also { arr -> steps.forEach { arr.add(it.toJson()) } },
        "turns" to JArr().also { arr -> turns.forEach { arr.add(it.toJson()) } }
    )

    companion object {
        fun fromJson(obj: JObj): TaskRecord {
            val stepsArr = obj.arrOrNull("steps")
            val steps = ArrayList<TaskStepDetail>(stepsArr?.size ?: 0)
            if (stepsArr != null) {
                for (i in 0 until stepsArr.size) {
                    val s = stepsArr[i] as JObj
                    steps.add(TaskStepDetail.fromJson(s))
                }
            }
            val turnsArr = obj.arrOrNull("turns")
            val turns = ArrayList<TaskTurn>(turnsArr?.size ?: 0)
            if (turnsArr != null) {
                for (i in 0 until turnsArr.size) {
                    val t = turnsArr[i] as JObj
                    turns.add(TaskTurn.fromJson(t))
                }
            }
            val started = (obj["started_at_ms"] as? Number)?.toLong() ?: 0L
            val finished = (obj["finished_at_ms"] as? Number)?.toLong() ?: 0L
            val updated = (obj["updated_at_ms"] as? Number)?.toLong() ?: maxOf(started, finished)
            return TaskRecord(
                id = obj.strOrNull("id").orEmpty(),
                goal = obj.strOrNull("goal").orEmpty(),
                status = obj.strOrNull("status") ?: "stopped",
                finalText = obj.strOrNull("final_text").orEmpty(),
                model = obj.strOrNull("model").orEmpty(),
                stepsUsed = obj.intOrNull("steps_used") ?: 0,
                promptTokens = obj.intOrNull("prompt_tokens") ?: 0,
                completionTokens = obj.intOrNull("completion_tokens") ?: 0,
                startedAtMs = started,
                updatedAtMs = updated,
                finishedAtMs = finished,
                steps = steps,
                turns = turns
            )
        }
    }
}

internal data class TaskPage(
    val items: List<TaskRecord>,
    val totalMatching: Int,
    val hasMore: Boolean,
    val remaining: Int
)

internal class TaskHistoryStore(
    initial: List<TaskRecord> = emptyList(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onChanged: (List<TaskRecord>) -> Unit = {}
) {
    companion object {
        const val MAX_RECORDS = 100
        const val MAX_STEPS_PER_TASK = 250
        const val MAX_TURNS_PER_TASK = 24
        const val MAX_DETAIL_CHARS = 4_500
        const val MAX_FINAL_CHARS = 24_000

        fun writeTo(out: Appendable, records: List<TaskRecord>) {
            out.append('[')
            records.forEachIndexed { index, record ->
                if (index > 0) out.append(',')
                JsonCodec.writeTo(out, record.toJson())
            }
            out.append(']')
        }

        fun serialize(records: List<TaskRecord>): String = buildString { writeTo(this, records) }

        fun readPersisted(raw: String): List<TaskRecord> {
            // The old streaming writer omitted only the final array delimiter.
            val missingEnd = raw == "[" || (raw.startsWith("[{") && raw.endsWith('}'))
            return deserialize(if (missingEnd) raw + "]" else raw)
        }

        fun deserialize(raw: String): List<TaskRecord> {
            val parsed = JsonCodec.parse(raw) as JArr
            val ids = HashSet<String>()
            return parsed.items.map {
                val record = TaskRecord.fromJson(it as JObj)
                require(record.id.isNotBlank() && ids.add(record.id) && record.goal.isNotBlank())
                record
            }
        }
    }

    private val rng = SecureRandom()
    private val records = ArrayList<TaskRecord>()

    init { restore(initial) }

    // Tasks may already have started while the disk read was in flight.
    @Synchronized
    fun restore(initial: List<TaskRecord>) {
        val currentIds = records.mapTo(HashSet()) { it.id }
        val normalized = initial.filterNot { it.id in currentIds }.map { rec ->
            if (rec.status == "running") {
                rec.copy(
                    status = "stopped",
                    finalText = rec.finalText.ifBlank { "应用重启，任务已中断。" },
                    finishedAtMs = if (rec.finishedAtMs > 0L) rec.finishedAtMs else rec.updatedAtMs
                )
            } else rec
        }
        records.addAll(normalized)
        sortAndTrim()
    }

    private fun nextId(): String {
        val bytes = ByteArray(6)
        rng.nextBytes(bytes)
        return "task_" + bytes.joinToString("") { "%02x".format(it) }
    }

    private fun sortAndTrim() {
        records.sortByDescending { it.sortTimeMs }
        while (records.size > MAX_RECORDS) {
            records.removeAt(records.lastIndex)
        }
    }

    private fun emit() {
        onChanged(records.toList())
    }

    @Synchronized
    fun listAll(): List<TaskRecord> = records.toList()

    @Synchronized
    fun get(id: String?): TaskRecord? = if (id.isNullOrBlank()) null else records.firstOrNull { it.id == id }

    @Synchronized
    fun search(query: String): List<TaskRecord> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return records.toList()
        return records.filter { rec -> matchesQuery(rec, q) }
    }

    @Synchronized
    fun page(query: String, limit: Int): TaskPage {
        val matched = search(query)
        val cap = limit.coerceAtLeast(1)
        val shown = if (matched.size <= cap) matched else matched.subList(0, cap)
        val rem = (matched.size - shown.size).coerceAtLeast(0)
        return TaskPage(
            items = shown.toList(),
            totalMatching = matched.size,
            hasMore = rem > 0,
            remaining = rem
        )
    }

    @Synchronized
    fun startTask(goal: String, model: String): TaskRecord {
        val now = clockMs()
        val cleanGoal = goal.trim()
        val rec = TaskRecord(
            id = nextId(),
            goal = cleanGoal,
            status = "running",
            finalText = "",
            model = model.trim(),
            stepsUsed = 0,
            startedAtMs = now,
            updatedAtMs = now,
            finishedAtMs = 0L,
            steps = emptyList(),
            turns = listOf(TaskTurn(userPrompt = cleanGoal, timestampMs = now))
        )
        records.add(0, rec)
        sortAndTrim()
        emit()
        return rec
    }

    @Synchronized
    fun resumeTask(taskId: String, followUp: String, model: String): TaskRecord? {
        val idx = records.indexOfFirst { it.id == taskId }
        if (idx < 0) return null
        val prev = records[idx]
        val now = clockMs()
        val cleanFollowUp = followUp.trim()
        val nextStepNum = prev.stepsUsed + 1
        val dividerStep = TaskStepDetail(
            step = nextStepNum,
            kind = "user",
            summary = "追加指令：$cleanFollowUp",
            detail = cleanFollowUp,
            ok = true,
            timestampMs = now
        )
        val nextSteps = (prev.steps + dividerStep).takeLast(MAX_STEPS_PER_TASK)
        val nextTurns = (prev.turns + TaskTurn(userPrompt = cleanFollowUp, timestampMs = now)).takeLast(MAX_TURNS_PER_TASK)
        val updated = prev.copy(
            status = "running",
            model = model.trim().ifEmpty { prev.model },
            updatedAtMs = now,
            steps = nextSteps,
            turns = nextTurns
        )
        records[idx] = updated
        sortAndTrim()
        emit()
        return updated
    }

    @Synchronized
    fun appendStep(taskId: String, entry: HarnessStepEntry, stepOffset: Int = 0) {
        if (entry.kind == "think") return
        val idx = records.indexOfFirst { it.id == taskId }
        if (idx < 0) return
        val prev = records[idx]
        val now = if (entry.timestampMs > 0L) entry.timestampMs else clockMs()
        val stepDetail = TaskStepDetail(
            step = entry.step + stepOffset,
            kind = entry.kind,
            summary = entry.summary.take(300),
            detail = entry.detail.take(MAX_DETAIL_CHARS),
            toolName = entry.toolName,
            ok = entry.ok,
            durationMs = entry.durationMs,
            timestampMs = now,
            promptTokens = entry.promptTokens,
            completionTokens = entry.completionTokens,
            cachedTokens = entry.cachedTokens
        )
        val nextSteps = (prev.steps + stepDetail).takeLast(MAX_STEPS_PER_TASK)
        val nextStepsUsed = maxOf(prev.stepsUsed, stepDetail.step)
        records[idx] = prev.copy(
            stepsUsed = nextStepsUsed,
            updatedAtMs = now,
            steps = nextSteps
        )
        val time = records[idx].sortTimeMs
        if ((idx > 0 && records[idx - 1].sortTimeMs < time) ||
            (idx < records.lastIndex && records[idx + 1].sortTimeMs > time)) {
            val updated = records.removeAt(idx)
            val insert = records.indexOfFirst { it.sortTimeMs < time }
            records.add(if (insert < 0) records.size else insert, updated)
        }
    }

    @Synchronized
    fun finishTask(
        taskId: String,
        ok: Boolean,
        cancelled: Boolean,
        finalText: String,
        stepsUsedInRound: Int,
        stepOffset: Int = 0,
        promptTokensDelta: Int = 0,
        completionTokensDelta: Int = 0,
        keyFacts: String = "",
        lastAppPackage: String = ""
    ): TaskRecord? {
        val idx = records.indexOfFirst { it.id == taskId }
        if (idx < 0) return null
        val prev = records[idx]
        val now = clockMs()
        val status = when {
            cancelled -> "stopped"
            ok -> "completed"
            else -> "failed"
        }
        val cleanFinal = finalText.trim().take(MAX_FINAL_CHARS)
        val totalSteps = maxOf(prev.stepsUsed, stepOffset + stepsUsedInRound)

        // Build compact digest of this round's actions for multi-turn continuation context
        val roundSteps = prev.steps.filter { it.step > stepOffset && it.kind in setOf("tool", "note", "wait", "error") }
        val digest = roundSteps.takeLast(8).joinToString(" -> ") { it.summary.take(80) }.take(600)
        val cleanFacts = keyFacts.trim().take(900)
        val cleanPkg = lastAppPackage.trim().take(128)

        val updatedTurns = if (prev.turns.isEmpty()) {
            listOf(
                TaskTurn(
                    userPrompt = prev.goal,
                    assistantOutput = cleanFinal,
                    stepDigest = digest,
                    keyFacts = cleanFacts,
                    lastAppPackage = cleanPkg,
                    timestampMs = now
                )
            )
        } else {
            val copy = ArrayList(prev.turns)
            val last = copy.last()
            copy[copy.lastIndex] = last.copy(
                assistantOutput = cleanFinal.take(3_000),
                stepDigest = digest,
                keyFacts = cleanFacts,
                lastAppPackage = cleanPkg,
                timestampMs = now
            )
            copy
        }

        val updated = prev.copy(
            status = status,
            finalText = cleanFinal,
            stepsUsed = totalSteps,
            promptTokens = prev.promptTokens + promptTokensDelta.coerceAtLeast(0),
            completionTokens = prev.completionTokens + completionTokensDelta.coerceAtLeast(0),
            updatedAtMs = now,
            finishedAtMs = now,
            turns = updatedTurns
        )
        records[idx] = updated
        sortAndTrim()
        emit()
        return updated
    }

    fun delete(taskId: String): Boolean = deleteAll(setOf(taskId)).isNotEmpty()

    @Synchronized
    fun deleteAll(ids: Set<String>): Set<String> {
        val deleted = mutableSetOf<String>()
        records.removeAll { it.status != "running" && it.id in ids && deleted.add(it.id) }
        if (deleted.isNotEmpty()) emit()
        return deleted
    }

    private fun matchesQuery(rec: TaskRecord, q: String): Boolean {
        if (rec.goal.lowercase().contains(q)) return true
        if (rec.finalText.lowercase().contains(q)) return true
        if (rec.model.lowercase().contains(q)) return true
        val statusText = when (rec.status) {
            "completed" -> "已完成 completed"
            "running" -> "执行中 running"
            "stopped" -> "已停止 stopped"
            else -> "失败 failed"
        }
        if (statusText.contains(q)) return true
        if (rec.turns.any { it.userPrompt.lowercase().contains(q) || it.assistantOutput.lowercase().contains(q) }) return true
        if (rec.steps.any { it.summary.lowercase().contains(q) || it.toolName.lowercase().contains(q) }) return true
        return false
    }
}

internal data class DebugTraceEnv(
    val appVersion: String = McpEngine.VERSION,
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
