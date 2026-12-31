package io.manoe.agent

import io.manoe.agent.core.device.vision.Box
import io.manoe.agent.core.device.vision.Vision
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.JsonCodec
import io.manoe.agent.core.json.jArr
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.llm.LlmConfig
import io.manoe.agent.core.llm.LlmProfile
import io.manoe.agent.core.llm.LlmProfileStore
import io.manoe.agent.core.llm.LlmProtocol
import io.manoe.agent.core.llm.LlmProvider
import io.manoe.agent.core.llm.ModelContextResolver
import io.manoe.agent.core.llm.ResponsesSession
import io.manoe.agent.core.mcp.ApiKeyManager
import io.manoe.agent.core.mcp.ApiKeyRecord
import io.manoe.agent.core.mcp.McpHttpServer
import io.manoe.agent.core.runner.MiniHarness
import io.manoe.agent.core.tools.ToolRuntime
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger

internal fun checkSessionBehavior(backend: FakeDeviceBackend, engine: ToolRuntime, keys: ApiKeyManager, k1: ApiKeyRecord) {
    // 12. Keyboard metadata, non-interactive container filtering,
    //     app fuzzy match + candidates, HTTP/1.1 keep-alive, LlmProfileStore,
    //     and reasoning_content + token accounting + keyFacts.
    fun rpc(method: String, params: JObj): JObj {
        check(method == "tools/call")
        return jObj("result" to engine.executeTool(params.str("name"), params.objOrNull("arguments")!!))
    }
    backend.keyboard = true
    backend.imeBounds = Box(0, 1500, 1080, 2400)

    // Non-interactive container with only resource-id must be filtered out of compact ui_tree targets
    val origXml = backend.xml
    backend.xml = """
        <hierarchy rotation="0">
          <node index="0" text="" content-desc="" resource-id="com.example.demo:id/empty_container"
                class="android.widget.FrameLayout" package="com.example.demo" clickable="false" enabled="true"
                visible-to-user="true" bounds="[0,0][1080,2400]">
            <node index="0" text="Search Notes" content-desc="搜索笔记" resource-id="com.example.demo:id/search"
                  class="android.widget.EditText" package="com.example.demo" clickable="true" enabled="true"
                  focused="true" visible-to-user="true" bounds="[40,120][1040,240]" />
            <node index="1" text="" content-desc="安装" resource-id="com.example.demo:id/install"
                  class="android.widget.Button" package="com.example.demo" clickable="true" enabled="true"
                  visible-to-user="true" bounds="[800,300][1020,400]" />
          </node>
        </hierarchy>
    """.trimIndent()
    val filteredTree = rpc("tools/call", jObj("name" to "ui_tree", "arguments" to JObj()))
        .objOrNull("result")!!.objOrNull("structuredContent")!!
    check(filteredTree.boolOrNull("keyboard") == true)
    val fTargets = filteredTree.arrOrNull("targets")!!
    check(fTargets.size == 2)
    check((0 until fTargets.size).none { (fTargets[it] as JObj).strOrNull("resource_id") == "com.example.demo:id/empty_container" })
    backend.xml = origXml
    backend.keyboard = null
    backend.imeBounds = null

    // app(open) supports unique case-insensitive fuzzy name match and lists candidates on miss
    val fuzzyOpen = rpc("tools/call", jObj("name" to "app", "arguments" to jObj("action" to "open", "name" to "calc")))
        .objOrNull("result")!!
    check(fuzzyOpen.boolOrNull("isError") == false)
    check(fuzzyOpen.objOrNull("structuredContent")?.strOrNull("package") == "com.android.calculator2")
    backend.currentPkg = "com.example.demo"
    val missingOpen = rpc("tools/call", jObj("name" to "app", "arguments" to jObj("action" to "open", "name" to "nonexistent_xyz")))
        .objOrNull("result")!!
    check(missingOpen.boolOrNull("isError") == true)
    check(missingOpen.objOrNull("structuredContent")?.strOrNull("error")?.contains("Calculator") == false)

    // LlmProfileStore multi-profile CRUD
    var profStore = LlmProfileStore(
        "default",
        listOf(LlmProfile("default", "默认模型", LlmConfig("https://api.example.com/v1", "sk-1", "gpt-4.1", true, 0, 1_000_000)))
    )
    check(profStore.profiles.size == 1 && profStore.activeConfig.model == "gpt-4.1")
    check(profStore.activeConfig.provider == LlmProvider.CUSTOM && profStore.activeConfig.systemPrompt.isEmpty())
    check(profStore.activeConfig.effectiveSystemPrompt == LlmConfig(vision = true).defaultSystemPrompt())
    check(profStore.activeConfig.copy(vision = false).effectiveSystemPrompt.contains("Vision is disabled"))
    for (provider in LlmProvider.entries) {
        val url = provider.baseUrl.ifEmpty { "https://proxy.example/v1" }
        val expected = when (provider) {
            LlmProvider.GEMINI, LlmProvider.SILICONFLOW, LlmProvider.CUSTOM -> LlmProtocol.CHAT
            else -> LlmProtocol.RESPONSES
        }
        check(provider.defaultProtocol == expected && LlmConfig(url).protocol == expected)
        check(LlmConfig.fromJson(jObj("base_url" to url)).protocol == expected)
        if (expected == LlmProtocol.RESPONSES) {
            val stored = provider in setOf(LlmProvider.OPENAI, LlmProvider.QWEN, LlmProvider.QWEN_INTL)
            val session = ResponsesSession(provider.useContinuation)
            val history = listOf(jObj("role" to "user", "content" to "begin"))
            check(session.request("demo", history, jArr())["store"] == stored)
            session.accepted(jObj("id" to "resp_1"), history.size)
            val next = session.request("demo", history + jObj("role" to "user", "content" to "next"), jArr())
            check(next.has("previous_response_id") == stored && next["store"] == stored)
            check(next.arrOrNull("input")!!.size == if (stored) 1 else 2)
        }
        for (protocol in LlmProtocol.entries) {
            val endpoint = "$url/${protocol.path}"
            val cfg = LlmConfig.fromJson(jObj("base_url" to "$endpoint/"))
            check(cfg.provider == provider && cfg.protocol == protocol && cfg.chatEndpoint() == endpoint)
            check(LlmConfig("$endpoint/").protocol == protocol && cfg.modelsEndpoint() == "$url/models")
            val override = cfg.copy(protocol = LlmProtocol.entries.single { it != protocol })
            check(LlmConfig.fromJson(override.toJson()) == override)
            check(override.chatEndpoint() == "$url/${override.protocol.path}")
        }
    }
    check(LlmProvider.infer("https://api.openai.com.proxy.example/v1") == LlmProvider.CUSTOM)
    val legacyDeepSeek = LlmConfig.fromJson(jObj("base_url" to "https://api.deepseek.com/v1"))
    check(legacyDeepSeek.provider == LlmProvider.DEEPSEEK && legacyDeepSeek.protocol == LlmProtocol.RESPONSES)
    check(LlmConfig("https://api.deepseek.com").chatEndpoint() == "https://api.deepseek.com/responses")
    val custom = LlmConfig(LlmProvider.OPENAI.baseUrl, provider = LlmProvider.CUSTOM)
    check(custom.protocol == LlmProtocol.CHAT)
    check(LlmConfig.fromJson(jObj("base_url" to custom.baseUrl, "provider" to "custom")).protocol == LlmProtocol.CHAT)
    check(LlmConfig.fromJson(custom.toJson()) == custom)
    profStore = profStore.upsert(LlmProfile("p2", "DeepSeek", LlmConfig("https://api.deepseek.com/v1", "sk-2", "deepseek-reasoner")))
    check(profStore.profiles.size == 2 && profStore.activeId == "p2" && profStore.activeConfig.model == "deepseek-reasoner")
    val roundTripProf = LlmProfileStore.fromJson(profStore.toJson())
    check(roundTripProf.profiles.size == 2 && roundTripProf.activeId == "p2")
    val promptA = "使用简体中文。\n保留列表格式。"
    val promptB = "只输出结果，使用 \"JSON\"。"
    val customized = roundTripProf.copy(profiles = roundTripProf.profiles.map {
        it.copy(config = it.config.copy(systemPrompt = if (it.id == "p2") promptB else promptA))
    })
    val restored = LlmProfileStore.fromJson(JsonCodec.parseObject(customized.toJson().toString()))
    check(restored.activeConfig.provider == LlmProvider.DEEPSEEK && restored.activeConfig.effectiveSystemPrompt == promptB)
    check(restored.select("default").activeConfig.effectiveSystemPrompt == promptA)
    check(restored.activeConfig.copy(systemPrompt = "  ").effectiveSystemPrompt == restored.activeConfig.defaultSystemPrompt())
    profStore = roundTripProf.delete("p2")
    check(profStore.profiles.size == 1 && profStore.activeConfig.model == "gpt-4.1")

    // HTTP/1.1 Keep-Alive reuses one TCP socket across multiple sequential requests
    val kaServer = McpHttpServer(
        bindHost = "127.0.0.1",
        port = 0,
        keys = keys,
        engine = engine,
        healthSupplier = { jObj("ok" to true) }
    )
    kaServer.start()
    try {
        java.net.Socket("127.0.0.1", kaServer.boundPort).use { sock ->
            sock.soTimeout = 5_000
            val out = sock.getOutputStream()
            val inp = BufferedInputStream(sock.getInputStream())
            fun readResp(): String {
                val hdr = ByteArrayOutputStream()
                while (true) {
                    val b = inp.read()
                    check(b >= 0)
                    hdr.write(b)
                    if (hdr.toString("ISO-8859-1").endsWith("\r\n\r\n")) break
                }
                val hStr = hdr.toString("ISO-8859-1")
                val cLen = hStr.split("\r\n").firstOrNull { it.lowercase().startsWith("content-length:") }
                    ?.substringAfter(':')?.trim()?.toInt() ?: 0
                val body = ByteArray(cLen)
                var off = 0
                while (off < cLen) {
                    val n = inp.read(body, off, cLen - off)
                    check(n > 0)
                    off += n
                }
                return hStr + String(body, Charsets.UTF_8)
            }
            out.write("GET /health HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: keep-alive\r\n\r\n".toByteArray())
            out.flush()
            val r1 = readResp()
            check(r1.contains("200 OK") && r1.lowercase().contains("connection: keep-alive"))
            out.write("GET /health HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
            val r2 = readResp()
            check(r2.contains("200 OK") && r2.lowercase().contains("connection: close"))
        }
    } finally {
        kaServer.stop()
    }

    // MiniHarness preserves reasoning_content across tool calls, accumulates token usage, and fetches /models
    val thinkReqs = ArrayList<String>()
    val thinkTurn = AtomicInteger(0)
    val thinkServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val thinkThread = Thread {
        while (!thinkServer.isClosed) {
            val sock = try { thinkServer.accept() } catch (_: Exception) { break }
            sock.use { s ->
                val inp = BufferedInputStream(s.getInputStream())
                val hdrBuf = ByteArrayOutputStream()
                var firstLine = ""
                var len = 0
                while (true) {
                    val b = inp.read()
                    if (b < 0) break
                    hdrBuf.write(b)
                    val cur = hdrBuf.toString("ISO-8859-1")
                    if (cur.endsWith("\r\n\r\n")) {
                        val lines = cur.split("\r\n")
                        firstLine = lines.firstOrNull().orEmpty()
                        for (line in lines) {
                            if (line.lowercase().startsWith("content-length:")) len = line.substringAfter(':').trim().toInt()
                        }
                        break
                    }
                }
                if (firstLine.startsWith("GET ") && firstLine.contains("/models")) {
                    val mBody = """{"data":[{"id":"deepseek-reasoner","context_length":131072},{"id":"gpt-4.1","context_length":1048576}]}""".toByteArray(Charsets.UTF_8)
                    val h = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${mBody.size}\r\nConnection: close\r\n\r\n"
                    s.getOutputStream().write(h.toByteArray(Charsets.ISO_8859_1))
                    s.getOutputStream().write(mBody)
                    s.getOutputStream().flush()
                    return@use
                }
                val buf = ByteArray(len)
                var off = 0
                while (off < len) {
                    val n = inp.read(buf, off, len - off)
                    if (n < 0) break
                    off += n
                }
                thinkReqs.add(String(buf, Charsets.UTF_8))
                val cNo = thinkTurn.incrementAndGet()
                val respBody = (if (cNo == 3) {
                    """{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[{"id":"first","type":"function","function":{"name":"act","arguments":"{\"steps\":[]}"}},{"id":"next","type":"function","function":{"name":"act","arguments":"{\"steps\":[]}"}}]}}],"usage":{"prompt_tokens":600,"completion_tokens":90}}"""
                } else if (cNo == 1) {
                    """{"choices":[{"message":{"role":"assistant","reasoning_content":"First check the UI tree","content":null,"tool_calls":[{"id":"tc_r1","type":"function","function":{"name":"act","arguments":"{\"steps\":[]}"}}]}}],"usage":{"prompt_tokens":500,"completion_tokens":80}}"""
                } else {
                    """{"choices":[{"message":{"role":"assistant","content":"完成检查"}}],"usage":{"prompt_tokens":900,"completion_tokens":40}}"""
                }).toByteArray(Charsets.UTF_8)
                val h = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${respBody.size}\r\nConnection: close\r\n\r\n"
                s.getOutputStream().write(h.toByteArray(Charsets.ISO_8859_1))
                s.getOutputStream().write(respBody)
                s.getOutputStream().flush()
            }
        }
    }.apply { isDaemon = true }
    thinkThread.start()
    try {
        val thinkCfg = LlmConfig("http://127.0.0.1:${thinkServer.localPort}/v1", "sk-t", "deepseek-reasoner", false, 0, 131_072, protocol = LlmProtocol.CHAT)
        val fetched = ModelContextResolver.fetchModels(thinkCfg).getOrThrow()
        check(fetched.size == 2 && fetched.any { it.id == "gpt-4.1" && it.contextWindow == 1_048_576 })
        val th = MiniHarness(engine = engine, config = thinkCfg.copy(systemPrompt = promptA))
        val framesBefore = backend.captures
        val res = th.run("检查页面")
        check(backend.captures == framesBefore && thinkReqs.none { "data:image/" in it })
        check(JsonCodec.parseObject(thinkReqs[0]).arrOrNull("tools")!!.items.none {
            (it as JObj).objOrNull("function")!!.str("name") == "screenshot"
        })
        check("[EditText]" in thinkReqs[1])
        check(res.ok && res.promptTokens == 1400 && res.completionTokens == 120)
        for (body in thinkReqs) {
            val messages = JsonCodec.parseObject(body).arrOrNull("messages")!!
            val system = messages[0] as JObj
            check(system.str("role") == "system" && system.str("content") == promptA)
            check(!body.contains("只输出结果"))
        }
        check(res.lastAppPackage == "com.example.demo" && res.keyFacts.contains("Search Notes"))
        // Preflight injected Visible UI digest on Turn 1, and reasoning_content was preserved on Turn 2
        check(thinkReqs[0].contains("[Visible UI digest:"))
        check(thinkReqs[1].contains("First check the UI tree"))
        lateinit var stopping: MiniHarness
        var toolsCompleted = 0
        stopping = MiniHarness(engine, thinkCfg.copy(vision = true), onProgress = { event ->
            if (event.kind == "tool") {
                toolsCompleted++
                stopping.cancel()
            }
        })
        val stopped = stopping.run("查看当前页面后停止")
        check(stopped.cancelled && toolsCompleted == 1 && stopped.promptTokens == 600 && stopped.completionTokens == 90)
        check(stopped.lastAppPackage == "com.example.demo" && stopped.keyFacts.contains("Search Notes"))
    } finally {
        runCatching { thinkServer.close() }
    }
}
