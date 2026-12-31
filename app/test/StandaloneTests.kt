package io.manoe.agent

import io.manoe.agent.core.device.CapturedFrame
import io.manoe.agent.core.device.DeviceInfoSnapshot
import io.manoe.agent.core.device.TouchStroke
import io.manoe.agent.core.device.VisualEvent
import io.manoe.agent.core.device.vision.Box
import io.manoe.agent.core.device.vision.DisplayState
import io.manoe.agent.core.device.vision.SelectorSpec
import io.manoe.agent.core.device.vision.SnapshotSource
import io.manoe.agent.core.device.vision.SnapshotStore
import io.manoe.agent.core.device.vision.UiEngine
import io.manoe.agent.core.device.vision.Vision
import io.manoe.agent.core.device.vision.VisionError
import io.manoe.agent.core.diagnostics.DebugTraceEnv
import io.manoe.agent.core.diagnostics.DebugTraceExporter
import io.manoe.agent.core.diagnostics.DebugTraceStore
import io.manoe.agent.core.diagnostics.GestureDebugEvent
import io.manoe.agent.core.diagnostics.HudPassThroughDebug
import io.manoe.agent.core.json.JArr
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.JsonCodec
import io.manoe.agent.core.json.jArr
import io.manoe.agent.core.json.jArrFromList
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.llm.LlmConfig
import io.manoe.agent.core.llm.LlmProfile
import io.manoe.agent.core.llm.LlmProfileStore
import io.manoe.agent.core.llm.LlmProtocol
import io.manoe.agent.core.llm.LlmProvider
import io.manoe.agent.core.llm.ModelContextResolver
import io.manoe.agent.core.llm.ResponsesSession
import io.manoe.agent.core.llm.ThoughtSummarizer
import io.manoe.agent.core.mcp.ApiKeyManager
import io.manoe.agent.core.mcp.JsonRpcHandler
import io.manoe.agent.core.mcp.McpCallLog
import io.manoe.agent.core.mcp.McpHttpServer
import io.manoe.agent.core.runner.ContextCompactor
import io.manoe.agent.core.runner.MiniHarness
import io.manoe.agent.core.runner.TurnContext
import io.manoe.agent.core.task.HarnessStepEntry
import io.manoe.agent.core.task.TaskHistoryStore
import io.manoe.agent.core.task.TaskRecord
import io.manoe.agent.core.tools.ToolRuntime
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

private fun postHttp(
    url: String,
    body: String,
    token: String? = null,
    method: String = "POST",
    extraHeaders: Map<String, String> = emptyMap()
): Pair<Int, String> {
    val conn = (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = method
        connectTimeout = 5000
        readTimeout = 5000
        if (token != null) setRequestProperty("Authorization", "Bearer $token")
        for ((k, v) in extraHeaders) setRequestProperty(k, v)
        if (method == "POST") {
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
    }
    val code = conn.responseCode
    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
    val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
    conn.disconnect()
    return code to text
}

internal fun checkStandaloneMcp() {
    checkSharedMemory()
    checkSnapshotRetirement()
    checkStreamNegotiation()
    checkResponsesApi()
    checkCaptureSequence()
    checkLaunchHint()
    checkToolSession()
    checkBatchAndZoom()
    checkGestureArguments()
    checkSingleObservation()
    checkVisualFeedback()
    // 1. JsonCodec round-trip & strictness
    val parsed = JsonCodec.parseObject("""{"a":1,"b":true,"c":"你好\n\"x\"","d":[1,2.5,null]}""")
    check(parsed.intOrNull("a") == 1 && parsed.boolOrNull("b") == true && parsed.str("c") == "你好\n\"x\"")
    check(JsonCodec.parseObject(JsonCodec.stringify(parsed)).str("c") == "你好\n\"x\"")
    check(runCatching { JsonCodec.parse("""{"a":1} trailing""") }.isFailure)

    // 2. UiEngine redaction, compact summary, label_contains, parseBounds
    val backend = FakeDeviceBackend()
    val tree = TestHierarchy.parseHierarchy(backend.xml)
    check(TestHierarchy.parseBounds("[-10,20][300,400]") == Box(-10, 20, 300, 400))
    check(TestHierarchy.parseBounds("") == Box(0, 0, 0, 0))
    val summary = UiEngine.summary("com.example.demo", ".MainActivity", null, tree.root)
    val targets = summary.arrOrNull("targets")!!
    check(targets.size == 3)
    val pwdTarget = targets[2] as JObj
    check(!pwdTarget.has("text") && !pwdTarget.has("description"))
    val foundInstall = UiEngine.match(tree, SelectorSpec(labelContains = "安装"))
    check(foundInstall.size == 1 && foundInstall[0].bounds.centerX == 910 && foundInstall[0].bounds.centerY == 350)
    check(runCatching { TestHierarchy.parseHierarchy("<!DOCTYPE foo><hierarchy/>") }.isFailure)

    // 3. Vision contours & proposals (T + V) & zero-area password regression
    val renderer = FakeRenderer()
    val img = backend.capturePixelImage(0).first
    val boxes = UiEngine.controls(tree.root, img.width, img.height)
    val proposals = Vision.propose(img, Box(0, 0, img.width, img.height), boxes)
    check(proposals.any { it.kind == "T" })
    check(proposals.any { it.kind == "V" })
    val form = TestHierarchy.parseHierarchy("""<hierarchy>
        <node editable="true" bounds="[5,10][150,60]"/>
        <node clickable="true" visible-to-user="false" bounds="[5,60][150,110]"/>
        <node password="true" clickable="true" bounds="[5,110][150,160]"/>
        <node password="true" bounds="[0,0][0,0]"/>
        <node clickable="true" bounds="[5,160][150,210]"><node text="Next" bounds="[20,170][120,195]"/></node>
    </hierarchy>""")
    val formTargets = UiEngine.controls(form.root, img.width, img.height)
    check(formTargets.size == 2 && formTargets[0].box.top == 10)
    check(formTargets[1].item.str("description") == "Next")
    var nowMs = 0L
    val store = SnapshotStore(FakeRenderer(), clockMs = { nowMs })
    val source = object : SnapshotSource {
        override fun displayState() = DisplayState(0, "test")
        override fun currentActivity() = "Main"
        override fun windowSize() = img.width to img.height
        override fun captureFrame(withTree: Boolean) =
            CapturedFrame(img.copy(), DeviceInfoSnapshot("T", 31, img.width, img.height, 0, true, "test", "Main", "balanced"), if (withTree) form else null)
        override fun dumpHierarchy() = form
    }
    // Zero-area hidden password node must not abort screenshot capture
    val oldId = store.screenshot(source).meta.str("snapshot_id")
    nowMs = SnapshotStore.TTL_MS - 1
    val childId = store.screenshot(source, snapshotId = oldId, annotateView = true).meta.str("snapshot_id")
    check(store.get(childId).frame === store.get(oldId).frame)
    nowMs++
    check(runCatching { store.get(childId) }.exceptionOrNull() is VisionError)
    // 4. ApiKeyManager
    val keys = ApiKeyManager()
    val k1 = keys.create("dsh")
    val k2 = keys.create("claude")
    check(k1.token.startsWith("mn_") && keys.verify(k1.token)?.id == k1.id)
    check(keys.verify("mn_wrong") == null)
    check(keys.revoke(k2.id) && keys.verify(k2.token) == null)

    checkFrameRegressions()
    checkExecutionPaths()
    checkRollingHistory()
    checkInlineObservations()
    // 5. Internal operations and public tool contract
    val engine = ToolRuntime(backend, renderer, sleeper = {})

    fun callTool(name: String, args: JObj = JObj()): JObj = engine.executeTool(name, args)
    val (listResp, _) = JsonRpcHandler(engine).handleJsonRpc("""{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""")
    val toolList = JsonCodec.parseObject(listResp!!).objOrNull("result")!!.arrOrNull("tools")!!
    check(toolList.items.map { (it as JObj).str("name") } == listOf("act", "app", "device", "ask_user", "memory"))
    val old = JsonRpcHandler(engine).handleJsonRpc("""{"jsonrpc":"2.0","id":10,"method":"tools/call","params":{"name":"click","arguments":{"x":100,"y":100}}}""")
    check(!old.third && "unknown_tool" in old.first!!)

    // preflight & compact ui_tree
    val (preflightText, preflightPkg) = engine.device.preflight()
    check(preflightPkg == "com.example.demo" && preflightText.contains("policy=balanced") && preflightText.contains("Search Notes"))
    val compactUi = callTool("ui_tree", JObj()).objOrNull("structuredContent")!!
    check(compactUi.arrOrNull("targets")!!.size == 3)

    // find
    val findRes = callTool("find", jObj("selector" to jObj("label_contains" to "搜索")))
    check(findRes.objOrNull("structuredContent")!!.arrOrNull("result")!!.size == 1)

    // Two accessible controls trigger labels. Reusing the frame keeps its pixels, IDs and tree.
    fun screen(args: JObj = JObj()) = callTool("screenshot", args).objOrNull("structuredContent")!!
    val readsBefore = backend.reads
    val original = screen()
    check(backend.reads == readsBefore)
    val originalId = original.str("snapshot_id")
    val list = original.objOrNull("ui")!!.arrOrNull("targets")!!
    check(original.has("labels") && renderer.lastRuler == Box(0, 0, 576, 1280) && !original.toString().contains("secret123"))
    check((list[0] as JObj).str("target_id") == "T01")
    check((list[1] as JObj).str("target_id") == "T02")
    check(!(list[2] as JObj).has("target_id"))
    val reads = backend.reads
    val captures = backend.captures
    val beforeChange = backend.xml
    backend.xml = beforeChange.replace("安装", "已有更新")
    val marked = screen(jObj("snapshot_id" to originalId, "annotate" to true))
    check(marked.objOrNull("labels")!!.keys().containsAll(listOf("T01", "T02", "V01")))
    check(marked.objOrNull("ui").toString() == original.objOrNull("ui").toString())
    val zoom = screen(jObj("snapshot_id" to originalId, "region" to "T02", "annotate" to true))
    check(zoom.objOrNull("labels")!!.has("T02") && !zoom.objOrNull("labels")!!.has("T01"))
    val tile = screen(jObj("snapshot_id" to originalId, "region" to "R05"))
    check(tile.arrOrNull("source").toString() == "[360,800,720,1600]")
    check(backend.captures == captures && backend.reads == reads)
    val ref = jObj("snapshot_id" to originalId, "target_id" to "T02")
    check(callTool("click", ref).objOrNull("structuredContent")!!.str("code") == "control_changed")
    backend.xml = beforeChange
    check(callTool("click", ref).boolOrNull("isError") == false)
    val afterTap = screen()
    check(backend.recorded.last().startsWith("tap:910,350,") && afterTap.has("ui") && afterTap.has("labels"))
    check(callTool("click", ref).boolOrNull("isError") == true)

    backend.xml = """<hierarchy><node text="caption" bounds="[1,1][40,40]"/><node clickable="true" enabled="false" bounds="[1,1][40,40]"/></hierarchy>"""
    check(screen().has("labels"))
    check(screen(jObj("annotate" to true)).objOrNull("labels")!!.has("V01"))
    check(!screen(jObj("annotate" to false)).has("labels"))
    val icon = """<node class="android.widget.ImageView" clickable="true" bounds="[40,40][120,120]"/>"""
    val back = """<node content-desc="返回" clickable="true" bounds="[800,40][920,120]"/>"""
    backend.xml = "<hierarchy>$icon$back</hierarchy>"
    val sparse = screen()
    check(sparse.has("labels"))
    val labeled = screen(jObj("snapshot_id" to sparse.str("snapshot_id"), "annotate" to true))
    check(labeled.objOrNull("labels")!!.keys().containsAll(listOf("T01", "T02", "V01")))
    check(renderer.jpegQuality == 80)
    check(!screen(jObj("annotate" to false)).has("labels"))
    check(screen().arrOrNull("size").toString() == "[576,1280]")
    for (type in listOf("android.view.SurfaceView", "android.webkit.WebView")) {
        backend.xml = """<hierarchy><node class="$type" bounds="[0,0][1080,2400]"/>$back</hierarchy>"""
        val game = screen()
        check(game.has("labels") && game.arrOrNull("size").toString() == "[576,1280]")
        check(renderer.jpegQuality == 80)
        val closeup = screen(jObj("snapshot_id" to game.str("snapshot_id"), "region" to "R01"))
        check(renderer.lastRuler != null && renderer.jpegQuality == 80)
        check(closeup.has("screen_size"))
        check(!screen(jObj("annotate" to false)).has("labels") && renderer.lastRuler != null)
        check(screen(jObj("ruler" to false)).has("labels") && renderer.lastRuler == null)
        check(callTool("click", jObj("x" to 300, "y" to 600)).boolOrNull("isError") == false)
        val clean = screen()
        check(clean.has("tap_marked") && clean.has("labels") && 0xffff2d95.toInt() in renderer.encoded.pixels)
        check(callTool("click", jObj("x" to 300, "y" to 600)).boolOrNull("isError") == false)
        val markedGame = screen(jObj("annotate" to true))
        check(markedGame.objOrNull("labels")!!.has("V01") && 0xffff2d95.toInt() in renderer.encoded.pixels)
    }
    backend.xml = "<hierarchy>$icon</hierarchy>".replace("120,120", "900,700")
    check(screen().has("labels"))
    backend.xml = "<hierarchy>$back</hierarchy>".replace("返回", "计算")
    check(screen().has("labels") && renderer.jpegQuality == 80)
    backend.xml = """<hierarchy><node clickable="true" bounds="[0,0][900,800]">
        <node text="套餐" bounds="[10,10][80,60]"/><node text="套餐" bounds="[10,60][80,110]"/>
        <node password="true" text="secret" bounds="[10,110][80,160]"/>
        <node text="隐藏" visible-to-user="false" bounds="[10,160][80,210]"/>
        <node text="双人份" bounds="[10,210][80,260]"/><node content-desc="￥39.80" bounds="[10,260][80,310]"/>
        <node text="售罄" bounds="[10,310][80,360]"/><node text="其他" bounds="[10,360][80,410]"/>
        </node></hierarchy>"""
    val card = screen().objOrNull("ui")!!.arrOrNull("targets")!![0] as JObj
    check(card.str("description") == "套餐 | 双人份 | ￥39.80 | 售罄") { card.toString() }
    backend.xml = (0 until 90).joinToString("", "<hierarchy>", "</hierarchy>") {
        """<node clickable="true" text="action $it" bounds="[10,${it*24}][300,${it*24+20}]"/>"""
    }
    val dense = screen()
    check(!dense.has("labels") && dense.objOrNull("ui")!!.arrOrNull("targets")!!.size == 80)
    check(renderer.lastRuler == Box(0, 0, 576, 1280) && renderer.jpegQuality == 80)
    val small = jObj("snapshot_id" to dense.str("snapshot_id"), "region" to jArr(0, 0, 200, 25))
    val detail = screen(small)
    check(detail.has("labels") && renderer.lastRuler == Box(0, 0, 200, 25))
    val hidden = screen(small.copy().put("ruler", false).put("annotate", false))
    check(!hidden.has("labels") && renderer.lastRuler == null && hidden["region"].toString() == detail["region"].toString())
    val denseLabels = screen(jObj("snapshot_id" to dense.str("snapshot_id"), "annotate" to true)).objOrNull("labels")!!
    check(denseLabels.size() <= Vision.LIMIT && denseLabels.keys().all { it.startsWith("T") })
    backend.xml = beforeChange

    // screenshot with annotate + click by target_id + selector
    val shot = callTool("screenshot", jObj("annotate" to true))
    val shotMeta = shot.objOrNull("structuredContent")!!
    val sid = shotMeta.str("snapshot_id")
    val labels = shotMeta.objOrNull("labels")!!
    val firstT = labels.keys().first { it.startsWith("T") }
    val clickT = callTool("click", jObj("snapshot_id" to sid, "target_id" to firstT))
    check(clickT.boolOrNull("isError") == false)
    check(callTool("click", jObj("selector" to jObj("label" to "安装"))).boolOrNull("isError") == false)

    // swipe direction & slowTail
    check(callTool("swipe", jObj("direction" to "up")).boolOrNull("isError") == false)
    val up = backend.swipes.last()
    check(up.holdMs == 120 && up.duration == 500)
    check(up.slowTail() == TouchStroke(up.endX, up.endY + 1, up.endX, up.endY, 120))
    check(TouchStroke(50, 10, 10, 50, 300, holdMs = 150).slowTail() == TouchStroke(11, 49, 10, 50, 150))
    check(TouchStroke(0, 0, 1, 0, 300, holdMs = 120).slowTail() == null)

    // input_text
    val inp = callTool("input_text", jObj("text" to "hello"))
    check(inp.boolOrNull("isError") == false && inp.objOrNull("structuredContent")!!.str("method") == "accessibility")

    // app open
    check(callTool("app", jObj("action" to "open", "name" to "Calculator")).boolOrNull("isError") == false)
    check(backend.currentPkg == "com.android.calculator2")

    // key
    check(callTool("key", jObj("key" to "home")).boolOrNull("isError") == false)
    check(backend.currentPkg == "com.android.launcher3")

    // Unknown argument rejection
    val badArg = callTool("key", jObj("key" to "home", "bogus" to 1))
    check(badArg.boolOrNull("isError") == true)

    // 6. Real loopback HTTP Server test (auth, initialize, tools/list, tools/call, /health, 405, 401)
    val server = McpHttpServer(
        bindHost = "127.0.0.1",
        port = 0,
        keys = keys,
        engine = engine,
        healthSupplier = { jObj("ok" to true, "server" to "manoe-standalone") }
    )
    server.start()
    try {
        val base = "http://127.0.0.1:${server.boundPort}"
        val (hCode, hBody) = postHttp("$base/health", "", method = "GET")
        check(hCode == 200 && hBody.contains("manoe-standalone"))

        val (getMcpCode, _) = postHttp("$base/mcp", "", token = k1.token, method = "GET")
        check(getMcpCode == 405)

        val initReq = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}"""
        val (noAuthCode, _) = postHttp("$base/mcp", initReq)
        check(noAuthCode == 401)

        val (initCode, initBody) = postHttp("$base/mcp", initReq, token = k1.token)
        check(initCode == 200 && initBody.contains("\"protocolVersion\":\"2025-03-26\""))

        val (notifCode, _) = postHttp("$base/mcp", """{"jsonrpc":"2.0","method":"notifications/initialized"}""", token = k1.token)
        check(notifCode == 202)

        val callReq = """{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"act","arguments":{"steps":[],"observe":{"mode":"ui"}}}}"""
        val (callCode, callBody) = postHttp("$base/mcp", callReq, token = k1.token)
        check(callCode == 200 && callBody.contains("\"completed\":0"))
    } finally {
        server.stop()
    }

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
                appVersion = "0.9.3", deviceModel = "TestPhone", manufacturer = "Test", androidSdk = 35,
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
            DebugTraceEnv(appVersion = "0.9.3", deviceModel = "TestPhone", androidSdk = 35),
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

    println("Standalone MCP engine, HTTP server, vision, and MiniHarness tests passed")
}
