package io.manoe.agent.core.task

import io.manoe.agent.core.json.JArr
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.JsonCodec
import io.manoe.agent.core.json.jObj
import java.security.SecureRandom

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
