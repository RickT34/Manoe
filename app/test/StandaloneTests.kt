package io.manoe.agent

import io.manoe.agent.core.device.CapturedFrame
import io.manoe.agent.core.device.DeviceInfoSnapshot
import io.manoe.agent.core.device.TouchStroke
import io.manoe.agent.core.device.vision.Box
import io.manoe.agent.core.device.vision.DisplayState
import io.manoe.agent.core.device.vision.SelectorSpec
import io.manoe.agent.core.device.vision.SnapshotSource
import io.manoe.agent.core.device.vision.SnapshotStore
import io.manoe.agent.core.device.vision.UiEngine
import io.manoe.agent.core.device.vision.Vision
import io.manoe.agent.core.device.vision.VisionError
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.JsonCodec
import io.manoe.agent.core.json.jArr
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.mcp.ApiKeyManager
import io.manoe.agent.core.mcp.JsonRpcHandler
import io.manoe.agent.core.mcp.McpHttpServer
import io.manoe.agent.core.runner.MiniHarness
import io.manoe.agent.core.tools.ToolRuntime
import java.net.HttpURLConnection
import java.net.URL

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
    checkTargetStability()
    checkStabilityIntegration()
    checkVisualCandidates()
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

    checkStreamingAndCompaction(backend, engine)
    checkHistoryAndContinuation(engine)
    checkSessionBehavior(backend, engine, keys, k1)
    println("Standalone MCP engine, HTTP server, vision, and MiniHarness tests passed")
}
