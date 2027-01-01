package io.manoe.agent

import io.manoe.agent.core.device.policy.ForegroundCheck
import io.manoe.agent.core.device.policy.Frame
import io.manoe.agent.core.device.policy.Rejected
import io.manoe.agent.core.device.policy.TargetScreen
import io.manoe.agent.core.device.policy.WindowKey
import io.manoe.agent.core.device.policy.WindowProofs
import io.manoe.agent.core.device.policy.hasAsciiToken
import io.manoe.agent.core.device.policy.invalidatesWindow
import io.manoe.agent.core.device.vision.PixelImage
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.JsonCodec
import io.manoe.agent.core.json.jArr
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.llm.LlmConfig
import io.manoe.agent.core.llm.LlmProtocol
import io.manoe.agent.core.mcp.JsonRpcHandler
import io.manoe.agent.core.runner.ContextCompactor
import io.manoe.agent.core.runner.MiniHarness
import io.manoe.agent.core.tools.ToolRuntime
import java.net.InetSocketAddress

internal fun checkInlineObservations() {
    for (fail in listOf(false, true)) {
        val device = FakeDeviceBackend()
        device.xml = device.xml.replace("Search Notes", "shop A 39.80")
        val engine = ToolRuntime(device, FakeRenderer(), sleeper = {})
        val decisions = java.util.concurrent.CopyOnWriteArrayList<JObj>()
        val summaries = java.util.concurrent.CopyOnWriteArrayList<JObj>()
        val server = com.sun.net.httpserver.HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            val req = JsonCodec.parseObject(exchange.requestBody.bufferedReader().readText())
            val summary = !req.has("tools")
            val message = jObj("role" to "assistant")
            if (summary) {
                summaries.add(req)
                message.put("content", "history summarised after login Bearer secretToken12345")
            } else {
                decisions.add(req)
                val i = decisions.size
                if (i <= 4) {
                    val name = "act"
                    val args = when (i) {
                        2 -> jObj("steps" to jArr(jObj("tap" to "T02")), "observe" to jObj("mode" to "none"))
                        3 -> jObj("steps" to jArr(), "observe" to jObj("mode" to "ui"))
                        else -> jObj("steps" to jArr(jObj("wait" to 0)))
                    }
                    if (i == 1) message.put("reasoning_content", "x".repeat(35000))
                    message.put("content", "observed item $i " + "b".repeat(210))
                    val calls = jArr(jObj("id" to "t$i", "type" to "function",
                        "function" to jObj("name" to name, "arguments" to args.toString())))
                    if (i == 4) calls.add(jObj("id" to "second", "type" to "function",
                        "function" to jObj("name" to "act", "arguments" to args.toString())))
                    message.put("tool_calls", calls)
                } else message.put("content", "done")
            }
            val overflow = !summary && decisions.size == 5
            val usage = jObj("prompt_tokens" to if (summary) 77 else 1000,
                "completion_tokens" to 12)
            val response = jObj("choices" to jArr(jObj("message" to message)), "usage" to usage)
            val bytes = (if (overflow) """{"error":{"message":"context_length exceeded"}}""" else response.toString()).toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(if (overflow || (summary && fail)) 400 else 200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val cfg = LlmConfig("http://127.0.0.1:${server.address.port}/v1", "", "demo", true, 5, 32768, protocol = LlmProtocol.CHAT)
            val result = MiniHarness(engine, cfg, onPauseState = { _, _, _, _ -> error("unexpected pause") }).run("Compare only")
            check(result.ok && decisions.size == 6 && device.captures == 3) { result.toString() }
            check(device.recorded.single().startsWith("tap:910,350,"))
            check("shop A 39.80" in result.keyFacts && "secret123" !in result.keyFacts)
            check(summaries.size == 1 && "data:image" !in summaries.single().toString())
            check("xxxxxx" !in summaries.single().toString())
            check(summaries.single().intOrNull("max_tokens") == 2048)
            check("Compare only" in summaries.single().toString())
            check(result.promptTokens == 5000 + if (fail) 0 else 77)
            val firstSchema = decisions.first().arrOrNull("tools")!!
            check(firstSchema.size == 5 && "snapshot_id" !in firstSchema.toString())
            val prompt = cfg.defaultSystemPrompt()
            check("remember" !in prompt && "observe.annotate=true" in prompt && "observe.region" in prompt)
            check("timeout_ms" !in prompt && "{\"wait\":0}" in prompt && "resource_id" in prompt)
            val actSchema = firstSchema.items.map { (it as JObj).objOrNull("function")!! }
                .single { it.str("name") == "act" }
            check("controls to settle" in actSchema.str("description") && "norm1000" !in firstSchema.toString())
            val operations = actSchema.objOrNull("parameters")!!.objOrNull("properties")!!
                .objOrNull("steps")!!.objOrNull("items")!!.objOrNull("properties")!!
            val coord = operations.objOrNull("drag")!!.objOrNull("items")!!
            check(coord.intOrNull("minimum") == 0 && coord.intOrNull("maximum") == 65535)
            val finger = operations.objOrNull("parallel")!!.objOrNull("items")!!
            check(finger.intOrNull("minProperties") == 1 && finger.intOrNull("maxProperties") == 1)
            val paths = finger.objOrNull("properties")!!
            check(finger["additionalProperties"] == false && paths.keys() == setOf("tap", "swipe"))
            check(paths.objOrNull("tap")!!.intOrNull("maxItems") == 2 && paths.objOrNull("swipe")!!.intOrNull("minItems") == 4)
            for (request in decisions.subList(1, 4)) {
                val content = request.arrOrNull("messages")!!.toString()
                check("Screen from step 1" in content && "T01 [EditText]" in content && "@[288,96]" in content)
                check("T02 [Button]" in content && "@[485,186]" in content && "secret123" !in content)
            }
            val mcpSchema = JsonRpcHandler(engine).handleJsonRpc("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""").first!!
            val publicTools = JsonCodec.parseObject(mcpSchema).objOrNull("result")!!.arrOrNull("tools")!!
            check(publicTools.size == firstSchema.size)
            for (index in 0 until publicTools.size) {
                val mcp = publicTools[index] as JObj
                val builtIn = (firstSchema[index] as JObj).objOrNull("function")!!
                check(mcp["name"] == builtIn["name"] && mcp["description"] == builtIn["description"])
                check(mcp["inputSchema"].toString() == builtIn["parameters"].toString())
            }
            val requests = decisions.take(5).map { it.arrOrNull("messages")!!.items }
            for ((earlier, later) in requests.zipWithNext()) {
                check(later.take(earlier.size).toString() == earlier.toString())
            }
            val beforeOverflow = requests.last()
            check((beforeOverflow[3] as JObj)["tool_call_id"] == "t1")
            check("Screen from step 1" in beforeOverflow[4].toString())
            check((beforeOverflow[5] as JObj)["role"] == "assistant")
            val replies = beforeOverflow.takeLast(3).map { it as JObj }
            check(replies[0]["tool_call_id"] == "t4" && replies[1]["tool_call_id"] == "second")
            check(ContextCompactor.countInlineImages(replies) == 2)
            val images = replies.last().arrOrNull("content")!!
            check("t4" in images[0].toString() && "second" in images[2].toString())
            val last = decisions.last().arrOrNull("messages").toString()
            check(("history summarised after login" in last) == !fail)
            check("secretToken12345" !in last)
            check("shop A 39.80" in last && "Compare only" in last)
            check("Screen from step 1" !in last && "Screen from step 4" in last)
            check(decisions.last().arrOrNull("messages")!!.items.takeLast(3).toString() == replies.toString())
            check("Screen from step 2" !in last && "Screen from step 3" !in last)
        } finally {
            server.stop(0)
        }
    }
}

internal fun checkExecutionPaths() {
    for (label in listOf("OTP2", "2otp", "sendOTPCode", "OTP.Code", "___Otp", "otp-码", "OTP_验证码"))
        check(hasAsciiToken(label, "otp")) { label }
    for (label in listOf("", "hotpot", "OTPassword", "otp码", "myOTPABC", "oTp", "ot_p"))
        check(!hasAsciiToken(label, "otp")) { label }
    check(!hasAsciiToken("OTP", "") && hasAsciiToken("otp123Field", "123"))
    run {
        val fake = FakeDeviceBackend()
        var time = 0L
        val mcp = ToolRuntime(fake, FakeRenderer(), clockMs = { time }, sleeper = { time += it })
        fun act(tool: String, args: JObj) = check(mcp.executeTool(tool, args).boolOrNull("isError") == false)
        act("app", jObj("action" to "open", "package" to "com.example.demo"))
        check(time == 0L && fake.captures == 0 && fake.reads == 0 && fake.infoCalls == 0)
        for (pkg in listOf("io.manoe.agent", "com.android.settings", "com.android.permissioncontroller")) {
            check(mcp.executeTool("app", jObj("action" to "open", "package" to pkg)).boolOrNull("isError") == true)
        }
        val click = jObj("x" to 10, "y" to 20)
        act("click", click)
        check(time == 0L && fake.infoCalls == 0)
    }
    val device = FakeDeviceBackend()
    val engine = ToolRuntime(device, FakeRenderer(), sleeper = {})
    fun call(tool: String, args: JObj = JObj()) = engine.executeTool(tool, args)
    fun data(result: JObj) = result.objOrNull("structuredContent")!!
    fun shot() = data(call("screenshot", jObj("annotate" to true))).str("snapshot_id")
    fun target(snapshot: String, id: String) = call("click",
        jObj("snapshot_id" to snapshot, "target_id" to id))

    val snapshot = shot()
    val captures = device.captures
    device.frame = PixelImage(device.width, device.height, IntArray(device.width * device.height) { 0xff101820.toInt() })
    device.rotation = 1
    check(data(target(snapshot, "V01")).str("code") == "expired_snapshot_or_display_changed")
    device.rotation = 0
    device.currentPkg = "com.example.other"
    check(data(target(snapshot, "V01")).str("code") == "expired_snapshot_or_display_changed")
    device.currentPkg = "com.example.demo"
    device.width--
    check(data(target(snapshot, "V01")).str("code") == "expired_snapshot_or_display_changed")
    device.width++
    check(device.captures == captures && device.recorded.isEmpty())
    check(data(target(snapshot, "V01"))["code"] == "visual_target_changed")
    check(device.captures == captures + 1 && device.recorded.isEmpty())
    val coords = jObj("snapshot_id" to shot(), "x" to 50, "y" to 50)
    val beforePoint = device.captures
    check(call("click", coords).boolOrNull("isError") == false && device.captures == beforePoint)

    device.xml = """<hierarchy><node text="播放" clickable="true" bounds="[10,20][500,120]">
        <node text="00:59" bounds="[40,30][120,70]"/>
        <node text="12" bounds="[150,30][250,70]"/></node></hierarchy>"""
    val button = shot()
    val beforeControl = device.captures
    val beforeReads = device.reads
    device.xml = device.xml.replace("00:59", "00:58").replace("\"12\"", "\"11\"")
    check(target(button, "T01").boolOrNull("isError") == false)
    check(device.captures == beforeControl && device.reads == beforeReads + 1)
    val changed = shot()
    device.xml = device.xml.replace("播放", "删除")
    check(data(target(changed, "T01")).str("code") == "control_changed")
    device.xml = device.xml.replace("删除", "播放").replace("text=\"11\"", "text=\"11\" checked=\"true\"")
    check(data(target(changed, "T01")).str("code") == "control_changed")

    val key = WindowKey(TargetScreen(device.currentPkg, 1080, 2400, 0), 7, 1L, Frame(0, 0, 1080, 2400), null)
    val proof = ForegroundCheck(key, 0)
    check(proof.reusable("target", key, 7000))
    val proofs = WindowProofs()
    val initial = key.copy(generation = proofs.generation)
    proofs.select(initial)
    proofs.record(initial, 100)
    proofs.select(initial)
    check(proofs.verified != null)
    proofs.invalidate() // screen off, window event or session reset
    check(proofs.verified == null && proofs.active == null)
    check(runCatching { proofs.record(initial, 101) }.exceptionOrNull() is Rejected)
    proofs.select(key)
    proofs.record(key, 102)
    proofs.select(key.copy(id = 8))
    check(proofs.verified == null)
    for (changed in listOf(key.copy(generation = 2), key.copy(id = 8),
        key.copy(screen = key.screen.copy(pkg = "another.app")))) {
        check(!proof.reusable("target", changed, 1))
    }
    check(!invalidatesWindow(false, device.currentPkg, 7, key))
    check(invalidatesWindow(false, "com.example.other", 7, key))
    check(invalidatesWindow(false, device.currentPkg, 8, key))
    check(invalidatesWindow(true, null, 7, key))

    val selector = jObj("selector" to jObj("label" to "搜索"))
    device.xml = """<hierarchy><node text="搜索" bounds="[10,10][100,50]"/>
        <node clickable="true" text="搜索" bounds="[100,100][200,200]">
        <node text="搜索" bounds="[120,120][140,140]"/></node>
        <node text="搜索" clickable="true" enabled="false" bounds="[400,400][500,500]"/></hierarchy>"""
    check(call("click", selector).boolOrNull("isError") == false)
    check(device.recorded.last() == "tap:150,150,80")
    device.xml = (0..4).joinToString("", "<hierarchy>", "</hierarchy>") {
        """<node class="Button" clickable="true" text="${if (it == 2) "secretAA" else "搜索"}" password="${it == 2}" bounds="[10,${it*60}][90,${it*60+40}]"/>"""
    }
    val byClass = jObj("class_name" to "Button")
    val ambiguous = data(call("click", jObj("selector" to byClass)))
    check(ambiguous.str("code") == "ambiguous_or_missing_target")
    val detail = ambiguous.str("error")
    check("matched=5" in detail && "index=3" in detail && "index=4" !in detail && "@[50,20]" in detail)
    check("class_name=Button" in detail && "secretAA" !in detail && "[redacted]" in detail)
    check(call("click", jObj("selector" to byClass.put("index", 3))).boolOrNull("isError") == false)
    check(device.recorded.last() == "tap:50,200,80")

    for (reason in listOf("unknown_selection_use_clear", "set_text_rejected", "ignore_private")) {
        device.inputFailure = Rejected("no_focus", reason)
        val err = call("input_text", jObj("text" to "private"))
        check(data(err).str("code") == "no_focus" && data(err).boolOrNull("retry") == false)
        check("private" !in err.toString())
        if (reason != "ignore_private") check((err.arrOrNull("content")!![0] as JObj).str("text") == "no_focus ($reason)")
    }

    val buttons = (1..90).joinToString("") {
        """<node clickable="true" text="action $it" bounds="[10,${it*24}][300,${it*24+20}]"/>"""
    }
    val captions = (1..20).joinToString("") {
        """<node text="合计 $it" bounds="[330,${it*24}][600,${it*24+20}]"/>"""
    }
    device.xml = "<hierarchy>$buttons$captions</hierarchy>"
    val dense = data(call("screenshot"))
    for (summary in listOf(dense.objOrNull("ui")!!, data(call("ui_tree", JObj())))) {
        val targets = summary.arrOrNull("targets")!!
        check(summary.boolOrNull("truncated") == true && targets.size == 80)
        check(targets.items.count { (it as JObj).str("text").startsWith("合计") } == 15)
    }
    val sid = dense.str("snapshot_id")
    check(data(target(sid, "T66")).str("code") == "unknown_or_ambiguous_target")
    check(target(sid, "T65").boolOrNull("isError") == false)
}
