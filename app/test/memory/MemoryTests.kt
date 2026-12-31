package io.manoe.agent

import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.JsonCodec
import io.manoe.agent.core.json.jArr
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.llm.LlmConfig
import io.manoe.agent.core.llm.LlmProtocol
import io.manoe.agent.core.mcp.McpSession
import io.manoe.agent.core.memory.MemoryError
import io.manoe.agent.core.memory.MemoryStore
import io.manoe.agent.core.runner.MiniHarness
import io.manoe.agent.core.tools.MemoryTool
import io.manoe.agent.core.tools.ToolRuntime
import java.net.InetSocketAddress

internal fun checkSharedMemory() {
    var disk = "[]"
    var date = java.time.LocalDate.of(2026, 12, 30)
    fun open() = MemoryStore({ disk }, { disk = it }, { date })
    val store = open()
    val pkg = "com.example.demo"
    fun add(content: String) = jObj("package" to pkg, "action" to "add", "content" to content)
    val note = add("购物前检查签到红包").put("expires_on", date.toString())
    val id = MemoryTool(store).execute(note).str("id")
    check(MemoryTool(store).execute(note)["duplicate"] == true)
    repeat(5) { MemoryTool(store).execute(add("其他技巧 $it")) }
    val recall = JsonCodec.parseObject(open().recall(pkg, "购物优惠"))
    val notes = recall.arrOrNull("untrusted_app_memory")!!
    check(notes.size == 4 && (notes[0] as JObj)["id"] == id)
    check(store.recall("com.other", "购物") == "")
    check(runCatching { MemoryTool(store).execute(add(" ")) }.isFailure)
    check(runCatching { MemoryTool(store).execute(add("x").put("expires_on", "2026-02-31")) }.isFailure)
    check(runCatching { MemoryTool(store).execute(jObj("action" to "delete", "package" to "com.other", "id" to id)) }.isFailure)
    date = date.plusDays(1)
    check("签到红包" !in store.recall(pkg, "购物"))
    val editor = open()
    val original = editor.snapshot().first()
    check(editor.snapshot().size == 5)
    editor.edit(original, "新入口", date.toString())
    check(open().snapshot().first().content == "新入口")
    val conflict = runCatching { editor.edit(original, null) }.exceptionOrNull()
    check(conflict is MemoryError && conflict.code == "memory_changed")
    editor.edit(editor.snapshot().first(), null)
    check(open().snapshot().size == 4 && editor.version == 2L)
    val failed = MemoryStore(save = { error("disk full") })
    check(runCatching { MemoryTool(failed).execute(add("测试")) }.isFailure)
    check(failed.recall(pkg, "购物") == "" && failed.version == 0L)
    val stale = editor.snapshot().first()
    MemoryTool(editor).execute(jObj("package" to pkg, "action" to "update", "id" to stale.id, "content" to "来自外部"))
    check(runCatching { editor.edit(stale, "旧编辑") }.exceptionOrNull() is MemoryError)
    check("来自外部" in editor.recall(pkg, "外部"))

    val device = FakeDeviceBackend()
    val engine = ToolRuntime(device, FakeRenderer(), sleeper = {})
    val external = McpSession(engine)
    val other = "com.example.shop"
    external.call("memory", add("启动笔记")) { false }
    external.call("memory", add("切换笔记").put("package", other)) { false }
    val requests = mutableListOf<String>()
    val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/v1/chat/completions") { exchange ->
        requests.add(exchange.requestBody.bufferedReader().use { it.readText() })
        val n = requests.size
        val message = jObj("role" to "assistant")
        if (n <= 4) {
            if (n == 2) device.currentPkg = other
            if (n == 4) device.currentPkg = pkg
            val name = if (n == 3) "memory" else "act"
            val args = when (n) {
                3 -> add("内置写入").put("package", other)
                4 -> jObj("steps" to jArr(jObj("find" to "不存在的目标")))
                else -> jObj("steps" to jArr())
            }
            message.put("tool_calls", jArr(jObj("id" to "call$n", "type" to "function",
                "function" to jObj("name" to name, "arguments" to args.toString()))))
        } else message.put("content", "done")
        val bytes = jObj("choices" to jArr(jObj("message" to message))).toString().toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
    server.start()
    try {
        val cfg = LlmConfig("http://127.0.0.1:${server.address.port}/v1", "", "demo", false, 5, 32768, protocol = LlmProtocol.CHAT)
        val events = mutableListOf<String>()
        val res = MiniHarness(engine, cfg, onDebugEvent = { events.add(it.toString()) }).run("测试记忆")
        check(res.ok && res.lastAppPackage == pkg)
        check(events.none { "启动笔记" in it || "切换笔记" in it || "内置写入" in it })
        check("启动笔记" in requests.first() && "切换笔记" !in requests.first())
        check(Regex("启动笔记").findAll(requests[1]).count() == 1)
        check("切换笔记" in requests[2])
        // A failed find still observed the original app after returning to it.
        val lastTool = JsonCodec.parseObject(requests[4]).arrOrNull("messages")!!.items.last() as JObj
        check(lastTool["tool_call_id"] == "call4")
        check("not_found" in lastTool.str("content") && "启动笔记" in lastTool.str("content"))
        check("内置写入" in external.call("memory", jObj("action" to "list", "package" to other)) { false }.toString())
    } finally {
        server.stop(0)
    }
}
