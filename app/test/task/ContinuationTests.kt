package io.manoe.agent

import io.manoe.agent.core.device.TouchStroke
import io.manoe.agent.core.device.vision.Box
import io.manoe.agent.core.diagnostics.DebugTraceEnv
import io.manoe.agent.core.diagnostics.DebugTraceExporter
import io.manoe.agent.core.diagnostics.DebugTraceStore
import io.manoe.agent.core.diagnostics.GestureDebugEvent
import io.manoe.agent.core.diagnostics.HudPassThroughDebug
import io.manoe.agent.core.json.JArr
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.JsonCodec
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.llm.LlmConfig
import io.manoe.agent.core.llm.LlmProtocol
import io.manoe.agent.core.mcp.McpCallLog
import io.manoe.agent.core.runner.MiniHarness
import io.manoe.agent.core.task.HarnessStepEntry
import io.manoe.agent.core.task.TaskHistoryStore
import io.manoe.agent.core.task.TaskRecord
import io.manoe.agent.core.tools.ToolRuntime
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket

internal fun checkHistoryAndContinuation(engine: ToolRuntime) {
    // 10. TaskHistoryStore: sorting, search, pagination, persistence, and multi-turn continuation
    var fakeClock = 1_700_000_000_000L
    var persistedRaw = ""
    val historyStore = TaskHistoryStore(
        clockMs = { fakeClock += 1_000L; fakeClock },
        onChanged = { list -> persistedRaw = TaskHistoryStore.serialize(list) }
    )
    val t1 = historyStore.startTask("查今天北京天气", "gpt-4.1")
    historyStore.appendStep(t1.id, HarnessStepEntry(1, "think", "思考中")) // skipped in trace
    historyStore.appendStep(
        t1.id,
        HarnessStepEntry(1, "tool", "调用 app(open)", detail = "工具：app\n结果：ok", toolName = "app", ok = true, durationMs = 210L)
    )
    historyStore.finishTask(t1.id, ok = true, cancelled = false, finalText = "北京今天晴，24°C", stepsUsedInRound = 2)

    val t2 = historyStore.startTask("打开计算器算 365x24", "qwen3-vl")
    historyStore.finishTask(t2.id, ok = true, cancelled = false, finalText = "结果为 8760", stepsUsedInRound = 4)

    for (i in 3..8) {
        val ti = historyStore.startTask("批量任务 #$i", "deepseek-chat")
        historyStore.finishTask(ti.id, ok = true, cancelled = false, finalText = "输出 #$i", stepsUsedInRound = 1)
    }

    // Newest task is first; pagination splits 8 tasks into 5 + remaining 3
    val p1 = historyStore.page("", 5)
    check(p1.totalMatching == 8 && p1.items.size == 5 && p1.hasMore && p1.remaining == 3)
    check(p1.items.first().goal == "批量任务 #8")

    // Search filters by goal, output, model, and tool name
    check(historyStore.search("8760").map { it.id } == listOf(t2.id))
    check(historyStore.search("gpt-4.1").map { it.id } == listOf(t1.id))
    check(historyStore.search("北京").map { it.id } == listOf(t1.id))
    check(historyStore.search("不存在的关键词").isEmpty())

    // Continuing an earlier task (t1) bubbles it to the top, adds a "user" divider step, and accumulates turns
    val resumedT1 = historyStore.resumeTask(t1.id, "顺便查一下明天降水概率", "gpt-4.1")
    check(resumedT1 != null && resumedT1.status == "running" && resumedT1.turns.size == 2)
    check(resumedT1.steps.last().kind == "user" && resumedT1.steps.last().detail == "顺便查一下明天降水概率")
    check(!historyStore.delete(t1.id)) // cannot delete running task
    historyStore.appendStep(
        t1.id,
        HarnessStepEntry(1, "tool", "调用 click(明天)", detail = "工具：click\n结果：ok", toolName = "click", ok = true, durationMs = 150L),
        stepOffset = resumedT1.stepsUsed
    )
    val finishedT1 = historyStore.finishTask(
        t1.id,
        ok = true,
        cancelled = false,
        finalText = "明天多云，降水概率 10%",
        stepsUsedInRound = 1,
        stepOffset = resumedT1.stepsUsed
    )
    check(finishedT1 != null && finishedT1.status == "completed" && finishedT1.stepsUsed == 3 && finishedT1.turns.size == 2)
    check(historyStore.listAll().first().id == t1.id) // bubbled to top!
    check(historyStore.search("降水概率").map { it.id } == listOf(t1.id))

    // Round-trip serialization + stale running task recovery on reload
    check(persistedRaw.isNotEmpty())
    val tRunning = historyStore.startTask("进行中任务", "gpt-4.1")
    check(runCatching { TaskHistoryStore.deserialize(persistedRaw.dropLast(1)) }.isFailure)
    check(runCatching { TaskHistoryStore.deserialize("[{}]") }.isFailure)
    // Exercise the UTF-8 writer used by Vault, including old files lacking the closing bracket.
    fun savedHistory(rows: List<TaskRecord>): String {
        val bytes = java.io.ByteArrayOutputStream()
        bytes.bufferedWriter(Charsets.UTF_8).use { TaskHistoryStore.writeTo(it, rows) }
        return bytes.toString("UTF-8")
    }
    check(savedHistory(emptyList()) == "[]")
    check(TaskHistoryStore.readPersisted("[").isEmpty())
    val oldFile = persistedRaw.dropLast(1)
    val recovered = TaskHistoryStore.readPersisted(oldFile)
    check(recovered == historyStore.listAll())
    val afterRestart = TaskHistoryStore(recovered)
    val added = afterRestart.startTask("重启后新增任务", "demo")
    val rewritten = savedHistory(afterRestart.listAll())
    check(TaskHistoryStore.deserialize(rewritten) == afterRestart.listAll())
    val again = TaskHistoryStore(TaskHistoryStore.readPersisted(rewritten))
    check(again.get(added.id) != null && again.get(t1.id) == finishedT1)
    check(runCatching { TaskHistoryStore.readPersisted(oldFile.dropLast(1)) }.isFailure)
    check(runCatching { TaskHistoryStore.readPersisted("[{}") }.isFailure)
    val loading = TaskHistoryStore()
    val early = loading.startTask("new", "demo")
    loading.restore(TaskHistoryStore.deserialize(persistedRaw))
    check(loading.get(early.id)?.status == "running" && loading.get(t1.id) != null)
    val reloaded = TaskHistoryStore(initial = TaskHistoryStore.deserialize(persistedRaw))
    check(reloaded.get(tRunning.id)?.status == "stopped")
    check(reloaded.get(t1.id)?.finalText == "明天多云，降水概率 10%")
    check(reloaded.get(t1.id)?.turns?.size == 2)
    check(reloaded.delete(t2.id) && reloaded.get(t2.id) == null)
    val batch = historyStore.search("批量任务").map { it.id }.toSet()
    check(batch.size == 6)
    check(historyStore.deleteAll(batch + tRunning.id + "missing") == batch)
    check(historyStore.deleteAll(batch).isEmpty())
    check(historyStore.get(tRunning.id)?.status == "running")
    check(TaskHistoryStore.deserialize(persistedRaw).map { it.id }.toSet() == setOf(t1.id, t2.id, tRunning.id))

    // 10b. DebugTraceExporter: LLM/tool telemetry, summary aggregation, pretty JSON, and strict redaction
    val traceTask = historyStore.startTask("验证调试导出 Bearer superSecretToken12345", "gpt-5")
    historyStore.appendStep(
        traceTask.id,
        HarnessStepEntry(
            step = 1, kind = "note", summary = "模型决策", detail = "[思考]\n先看屏幕 sk-secretKey1234567890",
            durationMs = 1850L, promptTokens = 2000, completionTokens = 120, cachedTokens = 1500
        )
    )
    historyStore.appendStep(
        traceTask.id,
        HarnessStepEntry(
            step = 1, kind = "tool", summary = "调用 screenshot({})",
            detail = "工具：screenshot\n返回：data:image/jpeg;base64,AAAAAAAAAAAAAAAAAAAAAA==",
            toolName = "screenshot", ok = true, durationMs = 420L
        )
    )
    historyStore.appendStep(
        traceTask.id,
        HarnessStepEntry(
            step = 2, kind = "tool", summary = "调用 input_text({\"text\":\"123456\"})",
            detail = "工具：input_text\n参数：{\"text\":\"123456\",\"token\":\"mn_abcdefghijklmnop\"}\n状态：失败",
            toolName = "input_text", ok = false, durationMs = 95L
        )
    )
    historyStore.appendStep(
        traceTask.id,
        HarnessStepEntry(step = 2, kind = "note", summary = "上下文占用达到窗口的 75%，已自动压缩历史", detail = "window=128000")
    )
    val finishedTrace = historyStore.finishTask(
        traceTask.id, ok = true, cancelled = false, finalText = "完成导出验证",
        stepsUsedInRound = 2, promptTokensDelta = 2000, completionTokensDelta = 120
    )!!
    val traceReloaded = TaskHistoryStore.deserialize(TaskHistoryStore.serialize(listOf(finishedTrace))).single()
    check(traceReloaded.steps.first().promptTokens == 2000 && traceReloaded.steps.first().cachedTokens == 1500)
    check(traceReloaded.toMarkdown().contains("cache=1500"))
    val tracePretty = JsonCodec.prettyStringify(
        DebugTraceExporter.buildTrace(
            traceReloaded,
            DebugTraceEnv(
                appVersion = "0.9.4", deviceModel = "TestPhone", manufacturer = "Test", androidSdk = 35,
                screenWidth = 1080, screenHeight = 2400, securityPolicy = "balanced",
                provider = "openai", model = "gpt-5", vision = true,
                recentMcpCalls = listOf(McpCallLog(1000L, "default", "screenshot", true, 310L, "mn_secretToken123456"))
            )
        )
    )
    check(tracePretty.contains("\n  \"schema_version\": 1"))
    check(!tracePretty.contains("superSecretToken12345"))
    check(!tracePretty.contains("sk-secretKey1234567890"))
    check(!tracePretty.contains("mn_abcdefghijklmnop"))
    check(!tracePretty.contains("mn_secretToken123456"))
    check(!tracePretty.contains("AAAAAAAAAAAAAAAAAAAAAA=="))
    check(tracePretty.contains("123456")) // raw test input preserved
    val parsedTrace = JsonCodec.parseObject(tracePretty)
    val traceSummary = parsedTrace.objOrNull("summary")!!
    check(traceSummary.intOrNull("llm_calls") == 1 && traceSummary.intOrNull("llm_duration_ms") == 1850)
    check(traceSummary.intOrNull("tool_calls") == 2 && traceSummary.intOrNull("tool_errors") == 1)
    check(traceSummary.intOrNull("cached_tokens") == 1500 && traceSummary.doubleOrNull("cache_hit_ratio") == 0.75)
    check(traceSummary.intOrNull("compactions") == 1)
    check((traceSummary.arrOrNull("tools_breakdown")?.size ?: 0) == 2)
    check((traceSummary.arrOrNull("errors")?.size ?: 0) == 1)

    // 10c. DebugTraceStore ZIP bundle: raw untruncated events, screenshots, and gesture/HUD diagnostics
    val longRun = JArr()
    repeat(134) { i ->
        longRun.add(jObj("event" to "llm_turn", "step" to i, "llm_ms" to 9, "cached_tokens" to 7))
        longRun.add(jObj("event" to "tool_call", "step" to i, "duration_ms" to 20,
            "tool_name" to "act", "ok" to (i >= 9), "execution" to jObj("strategy" to "short", "capture_ms" to 5)))
    }
    longRun.add(jObj("event" to "checkpoint", "reason" to "loop"))
    longRun.add(jObj("event" to "error", "step" to 135, "message" to "执行失败：HTTP 502"))
    val totals = DebugTraceExporter.buildTrace(finishedTrace, rawEvents = longRun).objOrNull("summary")!!
    check(totals["llm_calls"] == 134 && totals["tool_calls"] == 134 && totals["tool_errors"] == 9)
    check((totals.arrOrNull("errors")?.size ?: 0) == 10)
    check(totals["cached_tokens"] == 938 && totals["tool_duration_ms"] == 2680L && totals["loop_nudges"] == 1)
    check(totals.objOrNull("execution_totals")!!["capture_ms"] == 670L)
    check(totals.objOrNull("observation_strategies")!!["short"] == 134)
    val tmpDebugRoot = java.nio.file.Files.createTempDirectory("manoe-debug-test").toFile()
    try {
        val debugStore = DebugTraceStore(tmpDebugRoot, maxBundles = 2)
        val session = debugStore.startSession(finishedTrace.id)
        val rawPngBytes = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10, 1, 2, 3, 4)
        val saved = session.saveFrame(1, 1, "screenshot", "image/png", java.util.Base64.getEncoder().encodeToString(rawPngBytes))
        check(saved != null && saved.first == "frames/step001_01_screenshot.png" && saved.second == rawPngBytes.size)
        session.recordEvent(
            jObj(
                "event" to "llm_turn",
                "step" to 1,
                "llm_ms" to 1850L,
                "reasoning_content" to "完整原始思考内容".repeat(500)
            )
        )
        session.recordGesture(
            GestureDebugEvent(
                timestampMs = 123456L,
                op = "tap",
                pkg = "com.game.demo",
                width = 2400,
                height = 1080,
                rotation = 1,
                surfaceBounds = Box(0, 0, 2400, 1080),
                imeBounds = null,
                gestureRect = Box(539, 399, 541, 401),
                hud = HudPassThroughDebug(
                    enabled = true, visible = true, attached = true,
                    lpRect = Box(500, 350, 900, 500), screenRect = Box(500, 350, 900, 500),
                    intersected = true, action = "moved", movedTo = 1404 to 60, waitMs = 61L
                ),
                strokes = listOf(TouchStroke(540, 400, 540, 400, 80)),
                result = "completed",
                totalMs = 135L
            )
        )
        val zipOut = ByteArrayOutputStream()
        val bundleStats = debugStore.writeZipBundle(
            finishedTrace,
            DebugTraceEnv(appVersion = "0.9.4", deviceModel = "TestPhone", androidSdk = 35),
            zipOut
        )
        check(bundleStats.fileName.endsWith(".zip") && bundleStats.frameCount == 1 && bundleStats.rawEventCount == 1 && bundleStats.gestureCount == 1)
        val entries = LinkedHashMap<String, ByteArray>()
        java.util.zip.ZipInputStream(zipOut.toByteArray().inputStream()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                entries[entry.name] = zis.readBytes()
                zis.closeEntry()
            }
        }
        check("trace.json" in entries && "frames/step001_01_screenshot.png" in entries)
        check(entries["frames/step001_01_screenshot.png"]!!.contentEquals(rawPngBytes))
        val zipTrace = JsonCodec.parseObject(String(entries["trace.json"]!!, Charsets.UTF_8))
        check(zipTrace.intOrNull("schema_version") == 2)
        val rawEvents = zipTrace.arrOrNull("raw_events")!!
        check(rawEvents.size == 1 && (rawEvents[0] as JObj).str("reasoning_content").length == "完整原始思考内容".length * 500)
        val gesturesArr = zipTrace.arrOrNull("gestures")!!
        check(gesturesArr.size == 1)
        val g0 = gesturesArr[0] as JObj
        check(g0.objOrNull("screen")?.intOrNull("rotation") == 1)
        check(g0.objOrNull("hud")?.strOrNull("action") == "moved")
    } finally {
        tmpDebugRoot.deleteRecursively()
    }

    // 11. MiniHarness multi-turn continuation injects prior turns before new follow-up instruction
    val contReqs = ArrayList<String>()
    val contServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val contThread = Thread {
        contServer.accept().use { s ->
            val inp = s.getInputStream()
            val headerBuf = ByteArrayOutputStream()
            var len = 0
            while (true) {
                val b = inp.read()
                if (b < 0) break
                headerBuf.write(b)
                val cur = headerBuf.toString("ISO-8859-1")
                if (cur.endsWith("\r\n\r\n")) {
                    for (line in cur.split("\r\n")) {
                        if (line.lowercase().startsWith("content-length:")) {
                            len = line.substringAfter(':').trim().toInt()
                        }
                    }
                    break
                }
            }
            val reqBytes = ByteArray(len)
            var off = 0
            while (off < len) {
                val n = inp.read(reqBytes, off, len - off)
                if (n < 0) break
                off += n
            }
            contReqs.add(String(reqBytes, Charsets.UTF_8))
            val body = """{"choices":[{"message":{"role":"assistant","content":"已基于之前天气结果补充明天建议：带一件薄外套。"}}]}""".toByteArray(Charsets.UTF_8)
            val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
            s.getOutputStream().write(hdr.toByteArray(Charsets.ISO_8859_1))
            s.getOutputStream().write(body)
            s.getOutputStream().flush()
        }
    }.apply { isDaemon = true }
    contThread.start()
    try {
        val contHarness = MiniHarness(
            engine = engine,
            config = LlmConfig(protocol = LlmProtocol.CHAT,
                baseUrl = "http://127.0.0.1:${contServer.localPort}/v1",
                apiKey = "sk-cont",
                model = "mock-cont",
                vision = false,
                contextWindow = 128_000
            )
        )
        val contRes = contHarness.run("给我穿衣建议", priorTurns = finishedT1.turns)
        check(contRes.ok && contRes.finalText.contains("薄外套"))
        check(contReqs.size == 1)
        check(contReqs[0].contains("查今天北京天气"))
        check(contReqs[0].contains("北京今天晴，24°C"))
        check(contReqs[0].contains("明天多云，降水概率 10%"))
        check(contReqs[0].contains("给我穿衣建议"))
        check(contReqs[0].contains("permission popups") && contReqs[0].contains("ask_user"))
        check(contReqs[0].contains("ordered list of single-key steps"))
    } finally {
        runCatching { contServer.close() }
    }
}
