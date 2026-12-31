package io.manoe.agent

import io.manoe.agent.core.device.VisualEvent
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.JsonCodec
import io.manoe.agent.core.json.jArr
import io.manoe.agent.core.json.jArrFromList
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.llm.LlmConfig
import io.manoe.agent.core.llm.LlmProtocol
import io.manoe.agent.core.llm.ModelContextResolver
import io.manoe.agent.core.llm.ThoughtSummarizer
import io.manoe.agent.core.runner.ContextCompactor
import io.manoe.agent.core.runner.MiniHarness
import io.manoe.agent.core.runner.TurnContext
import io.manoe.agent.core.tools.ToolRuntime
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger

internal fun checkStreamingAndCompaction(backend: FakeDeviceBackend, engine: ToolRuntime) {
    // 7. MiniHarness multi-turn tool-calling test against mock OpenAI HTTP server
    val llmTurn = AtomicInteger(0)
    val mockLlm = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val mockThread = Thread {
        repeat(2) {
            val sock = mockLlm.accept()
            sock.use { s ->
                val inp = BufferedInputStream(s.getInputStream())
                val headerBuf = ByteArrayOutputStream()
                var prev = 0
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
                    prev = b
                }
                val reqBytes = ByteArray(len)
                var off = 0
                while (off < len) {
                    val n = inp.read(reqBytes, off, len - off)
                    if (n < 0) break
                    off += n
                }
                val reqStr = String(reqBytes, Charsets.UTF_8)
                val turn = llmTurn.incrementAndGet()
                val replyBody = if (turn == 1) {
                    check(reqStr.contains("\"tools\""))
                    """{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function","function":{"name":"act","arguments":"{\"steps\":[{\"wait\":0}],\"observe\":{\"annotate\":true}}"}}]}}]}"""
                } else {
                    check(reqStr.contains("data:image/jpeg;base64,"))
                    check(reqStr.contains("T02 [Button]") && reqStr.contains("安装"))
                    """{"choices":[{"message":{"role":"assistant","content":"屏幕检查完成，一切正常。"}}]}"""
                }
                val bytes = replyBody.toByteArray(Charsets.UTF_8)
                val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                s.getOutputStream().write(hdr.toByteArray(Charsets.ISO_8859_1))
                s.getOutputStream().write(bytes)
                s.getOutputStream().flush()
            }
        }
    }.apply { isDaemon = true }
    mockThread.start()
    try {
        // Verify default maxSteps = 0 (unlimited) runs cleanly until completion
        check(LlmConfig().maxSteps == 0)
        val harness = MiniHarness(
            engine = engine,
            config = LlmConfig(protocol = LlmProtocol.CHAT,
                baseUrl = "http://127.0.0.1:${mockLlm.localPort}/v1",
                apiKey = "sk-test",
                model = "mock-vl",
                vision = true,
                maxSteps = 0,
                contextWindow = 128_000
            )
        )
        val res = harness.run("帮我看一眼当前屏幕")
        check(res.ok && res.stepsUsed == 2 && res.finalText.contains("一切正常"))
    } finally {
        runCatching { mockLlm.close() }
    }

    // 8. ThoughtSummarizer paragraph-opening extraction & SSE streaming MiniHarness + VisualEvent test
    check(
        ThoughtSummarizer.extractOpeningSnippet(
            "第一步先看屏幕。\n\n**点击计算器按钮**\n准备点击数字 3 和 6，然后按乘号完成运算。这里还有非常非常长的补充分析内容，用来验证超长段落会自动在第一句句号处优雅截断，不会在浮窗里占满整个屏幕。"
        ) == "点击计算器按钮 准备点击数字 3 和 6，然后按乘号完成运算。"
    )
    check(
        ThoughtSummarizer.extractOpeningSnippet("### Checking settings\n- Open Wi-Fi panel first.") ==
            "Checking settings Open Wi-Fi panel first."
    )

    val visualEvents = ArrayList<VisualEvent>()
    val visualEngine = ToolRuntime(
        backend = backend,
        renderer = FakeRenderer(),
        clockMs = { 1_700_000_000_000L },
        sleeper = {},
        onVisualEvent = { visualEvents.add(it) }
    )
    val thoughtEvents = ArrayList<Pair<Int, String>>()
    val sseTurn = AtomicInteger(0)
    val sseServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val sseThread = Thread {
        repeat(2) {
            val sock = sseServer.accept()
            sock.use { s ->
                val inp = BufferedInputStream(s.getInputStream())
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
                val turn = sseTurn.incrementAndGet()
                val sseBody = if (turn == 1) {
                    listOf(
                        """data: {"choices":[{"delta":{"reasoning_content":"**定位搜索按钮**\n先点击搜索框"}}]}""",
                        """data: {"choices":[{"delta":{"reasoning_content":"准备输入关键词。"}}]}""",
                        """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_sse_1","type":"function","function":{"name":"act","arguments":"{\"steps\":[{\"tap\":\"安"}}]}}]}""",
                        """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"装\"}]}"}}]}}]}""",
                        "data: [DONE]"
                    ).joinToString("\n\n") + "\n\n"
                } else {
                    listOf(
                        """data: {"choices":[{"delta":{"content":"已点击搜索按钮，操作完成。"}}]}""",
                        "data: [DONE]"
                    ).joinToString("\n\n") + "\n\n"
                }
                val bytes = sseBody.toByteArray(Charsets.UTF_8)
                val hdr = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                s.getOutputStream().write(hdr.toByteArray(Charsets.ISO_8859_1))
                s.getOutputStream().write(bytes)
                s.getOutputStream().flush()
            }
        }
    }.apply { isDaemon = true }
    sseThread.start()
    try {
        val sseHarness = MiniHarness(
            engine = visualEngine,
            config = LlmConfig(protocol = LlmProtocol.CHAT,
                baseUrl = "http://127.0.0.1:${sseServer.localPort}/v1",
                apiKey = "sk-sse",
                model = "mock-r1",
                vision = false,
                maxSteps = 0,
                contextWindow = 128_000
            ),
            onThought = { step, snippet -> thoughtEvents.add(step to snippet) }
        )
        val sseRes = sseHarness.run("点击搜索")
        check(sseRes.ok && sseRes.stepsUsed == 2 && sseRes.finalText.contains("操作完成"))
        check(thoughtEvents.any { it.first == 1 && it.second.contains("定位搜索按钮") })
        val tapEv = visualEvents.filterIsInstance<VisualEvent.Tap>().firstOrNull()
        check(tapEv != null && tapEv.label == "安装" && tapEv.box != null)
    } finally {
        runCatching { sseServer.close() }
    }

    // 9. ModelContextResolver + dynamic ContextCompactor (1M vs 128K + real usage.prompt_tokens) tests
    check(ModelContextResolver.parseWindowInput("1M") == 1_000_000)
    check(ModelContextResolver.parseWindowInput("128k") == 128_000)
    check(ModelContextResolver.parseWindowInput("200000") == 200_000)
    check(ModelContextResolver.parseWindowInput("") == 0 && ModelContextResolver.parseWindowInput("0") == 0)
    check(ModelContextResolver.parseWindowInput("abc") == 0)
    check(ModelContextResolver.formatTokens(1_000_000) == "1M")
    check(ModelContextResolver.formatTokens(128_000) == "128K")
    check(ModelContextResolver.guessByModelName("gemini-2.5-pro") == 1_000_000)
    check(ModelContextResolver.guessByModelName("gpt-5") == 1_000_000)
    check(ModelContextResolver.guessByModelName("claude-sonnet-4") == 200_000)
    check(ModelContextResolver.guessByModelName("deepseek-chat") == 128_000)
    check(ModelContextResolver.extractLimitFromError("This model's maximum context length is 32768 tokens.") == 32_768)

    val ctxMsgs = ArrayList<JObj>()
    ctxMsgs.add(jObj("role" to "system", "content" to "sys"))
    ctxMsgs.add(jObj("role" to "user", "content" to "goal"))
    for (i in 1..13) {
        ctxMsgs.add(jObj("role" to "assistant", "content" to null, "tool_calls" to jArr(jObj("id" to "tc_$i", "type" to "function", "function" to jObj("name" to "ui_tree", "arguments" to "{}")))))
        val header = jObj("package" to "pkg", "activity" to "Main", "ok" to false, "code" to "changed")
        ctxMsgs.add(jObj("role" to "tool", "tool_call_id" to "tc_$i", "content" to "$header\nFirst" + "x".repeat(1300) + "Last"))
        ctxMsgs.add(jObj("role" to "user", "content" to jArr(jObj("type" to "image_url", "image_url" to jObj("url" to "data:image/jpeg;base64,AAA")))))
    }
    // Neither image nor message counts should invalidate an unchanged prefix below the token threshold.
    val prefix = JsonCodec.stringify(jArrFromList(ctxMsgs))
    check(!ContextCompactor.compactIfNeeded(ctxMsgs, 1_000_000, 50_000, ctxMsgs.size))
    check(!ContextCompactor.compactIfNeeded(ctxMsgs, 128_000))
    check(!ContextCompactor.compactIfNeeded(ctxMsgs, 128_000, 95_999, ctxMsgs.size, estimatedToolTokens = 2_000))
    check(JsonCodec.stringify(jArrFromList(ctxMsgs)) == prefix)
    val compacted = ArrayList(ctxMsgs)
    check(ContextCompactor.compactIfNeeded(compacted, 128000, 96000, compacted.size,
        turn = TurnContext("goal", 1), summarize = { error("folding should suffice") }))
    check(compacted.size == ctxMsgs.size)
    val manyShort = ArrayList(ctxMsgs.take(2))
    repeat(125) {
        manyShort.add(jObj("role" to "assistant", "content" to "ok"))
        manyShort.add(jObj("role" to "user", "content" to "next"))
    }
    check(!ContextCompactor.compactIfNeeded(manyShort, 1_000_000))
    check(!ContextCompactor.compactIfNeeded(manyShort, 1_000_000, 749_999, manyShort.size))
    check(manyShort.size == 252)

    // Count only the unsent suffix on top of usage. Estimate tools and reasoning when usage is unavailable.
    val delta = jObj("role" to "assistant", "content" to null, "reasoning_content" to "x".repeat(100))
    val withDelta = ctxMsgs + delta
    check(ContextCompactor.effectiveTokens(withDelta, 95_952, ctxMsgs.size, 2_000) == 96_000)
    check(ContextCompactor.shouldCompact(withDelta, 128_000, 95_952, ctxMsgs.size))
    check(ContextCompactor.effectiveTokens(listOf(delta), estimatedToolTokens = 2_000) == 2_048)
    check(ContextCompactor.shouldCompact(listOf(delta), 4_096, estimatedToolTokens = 3_024))
    val forced = ArrayList(ctxMsgs)
    check(ContextCompactor.compactIfNeeded(forced, 1_000_000, force = true))
    check(ContextCompactor.countInlineImages(forced) == ContextCompactor.KEEP_LATEST_IMAGES)
    // At exactly 75% of a 128K window, compact the older images and long tool results.
    check(ContextCompactor.compactIfNeeded(ctxMsgs, 128_000, 96_000, ctxMsgs.size))
    check(ContextCompactor.countInlineImages(ctxMsgs) == ContextCompactor.KEEP_LATEST_IMAGES)
    val compactedFirstTool = ctxMsgs.first { it.strOrNull("role") == "tool" }.strOrNull("content").orEmpty()
    for (part in listOf("Folded ui_tree", "pkg", "Main", "false", "changed", "First", "Last"))
        check(part in compactedFirstTool)
    check(ctxMsgs.count { it["role"] == "tool" && it.str("content").length > 1200 } == 10)
    // Immediately after sweep, below threshold again so subsequent turns stay cache-hot!
    check(!ContextCompactor.compactIfNeeded(ctxMsgs, contextWindow = 128_000))

    // 10. MiniHarness: live /v1/models auto-probe + preflight context + HTTP 429 retry + ask_user handover w/ reply + user pause w/ steering reply
    ModelContextResolver.clearCache()
    val advReqs = ArrayList<String>()
    val advTurn = AtomicInteger(0)
    val modelsProbed = AtomicInteger(0)
    val advServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val advThread = Thread {
        while (!advServer.isClosed) {
            val sock = try { advServer.accept() } catch (_: Exception) { break }
            sock.use { s ->
                val inp = BufferedInputStream(s.getInputStream())
                val headerBuf = ByteArrayOutputStream()
                var len = 0
                var firstLine = ""
                while (true) {
                    val b = inp.read()
                    if (b < 0) break
                    headerBuf.write(b)
                    val cur = headerBuf.toString("ISO-8859-1")
                    if (cur.endsWith("\r\n\r\n")) {
                        val lines = cur.split("\r\n")
                        firstLine = lines.firstOrNull().orEmpty()
                        for (line in lines) {
                            if (line.lowercase().startsWith("content-length:")) {
                                len = line.substringAfter(':').trim().toInt()
                            }
                        }
                        break
                    }
                }
                if (firstLine.startsWith("GET ") && firstLine.contains("/models")) {
                    modelsProbed.incrementAndGet()
                    val mBody = """{"data":[{"id":"mock-adv","context_length":1048576}]}""".toByteArray(Charsets.UTF_8)
                    val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${mBody.size}\r\nConnection: close\r\n\r\n"
                    s.getOutputStream().write(hdr.toByteArray(Charsets.ISO_8859_1))
                    s.getOutputStream().write(mBody)
                    s.getOutputStream().flush()
                    return@use
                }
                val reqBytes = ByteArray(len)
                var off = 0
                while (off < len) {
                    val n = inp.read(reqBytes, off, len - off)
                    if (n < 0) break
                    off += n
                }
                val reqStr = String(reqBytes, Charsets.UTF_8)
                advReqs.add(reqStr)
                val callNo = advTurn.incrementAndGet()
                val (statusLine, bodyStr) = when (callNo) {
                    1 -> "HTTP/1.1 429 Too Many Requests" to """{"error":{"message":"rate limited"}}"""
                    2 -> "HTTP/1.1 200 OK" to """{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[
                        {"id":"c_ask","type":"function","function":{"name":"ask_user","arguments":"{\"message\":\"请输入验证码\"}"}},
                        {"id":"c_home","type":"function","function":{"name":"act","arguments":"{\"steps\":[{\"key\":\"home\"}]}"}},
                        {"id":"c_back","type":"function","function":{"name":"act","arguments":"{\"steps\":[{\"key\":\"back\"}]}"}}
                    ]}}],"usage":{"prompt_tokens":1200}}"""
                    3 -> "HTTP/1.1 200 OK" to """{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[{"id":"c_skip","type":"function","function":{"name":"act","arguments":"{\"steps\":[{\"tap\":\"安装\"}]}"}}]}}],"usage":{"prompt_tokens":1500}}"""
                    else -> "HTTP/1.1 200 OK" to """{"choices":[{"message":{"role":"assistant","content":"已按你的补充指令直接结束。"}}],"usage":{"prompt_tokens":1800}}"""
                }
                val bytes = bodyStr.toByteArray(Charsets.UTF_8)
                val hdr = "$statusLine\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                s.getOutputStream().write(hdr.toByteArray(Charsets.ISO_8859_1))
                s.getOutputStream().write(bytes)
                s.getOutputStream().flush()
            }
        }
    }.apply { isDaemon = true }
    advThread.start()
    try {
        lateinit var advHarness: MiniHarness
        val pauseEvents = ArrayList<Pair<Boolean, String>>()
        val actionsBefore = backend.recorded.toList()
        val advCfg = LlmConfig(protocol = LlmProtocol.CHAT,
            baseUrl = "http://127.0.0.1:${advServer.localPort}/v1",
            apiKey = "sk-adv",
            model = "mock-adv",
            vision = false,
            maxSteps = 0,
            contextWindow = 0 // Auto-probe from /v1/models!
        )
        // Confirm async /v1/models probe resolves 1,048,576 and caches it
        val probeLatch = java.util.concurrent.CountDownLatch(1)
        var probedWin = 0
        ModelContextResolver.resolveFastAndProbeAsync(advCfg) { w ->
            probedWin = w
            probeLatch.countDown()
        }
        check(probeLatch.await(3, java.util.concurrent.TimeUnit.SECONDS))
        check(probedWin == 1_048_576 && modelsProbed.get() == 1)
        val (cachedWin, cachedSrc) = ModelContextResolver.resolveFastAndProbeAsync(advCfg) {}
        check(cachedWin == 1_048_576 && cachedSrc == "api")
        advHarness = MiniHarness(
            engine = engine,
            config = advCfg,
            onProgress = { entry ->
                if (entry.step == 2 && entry.kind == "think") {
                    advHarness.requestPause()
                }
            },
            onPauseState = { _, msg, fromAskUser, resume ->
                pauseEvents.add(fromAskUser to msg)
                if (fromAskUser) {
                    resume("验证码 8842 已输入，取消返回桌面")
                } else {
                    resume("别点安装，直接结束")
                }
            },
            sleeper = {}
        )
        val advRes = advHarness.run("登录并安装")
        check(advRes.ok && advRes.finalText.contains("直接结束"))
        // Verify preflight context injected on Turn 1
        check(advReqs[0].contains("[Device state: policy=${backend.policy.wire},") && "1080x2400" !in advReqs[0])
        // Verify 429 was retried automatically (4 HTTP calls total: 429 + ask_user + paused click + done)
        check(advReqs.size == 4)
        // Verify ask_user user_reply passed back to LLM
        val replies = JsonCodec.parseObject(advReqs[2]).arrOrNull("messages")!!.items
            .filterIsInstance<JObj>().filter { it["role"] == "tool" }
        check(replies.map { it["tool_call_id"] } == listOf("c_ask", "c_home", "c_back"))
        check(JsonCodec.parseObject(replies.first().str("content"))["user_reply"] == "验证码 8842 已输入，取消返回桌面")
        check(replies.drop(1).all { JsonCodec.parseObject(it.str("content"))["skipped"] == "manual_handover" })
        // Verify user pause halted BEFORE click executed and forwarded steering reply!
        check(backend.recorded == actionsBefore)
        check(advReqs[3].contains("paused_by_user") && advReqs[3].contains("别点安装，直接结束"))
        check(pauseEvents.size == 2 && pauseEvents[0].first && !pauseEvents[1].first)
    } finally {
        runCatching { advServer.close() }
    }
}
