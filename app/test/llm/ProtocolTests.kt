package io.manoe.agent

import io.manoe.agent.core.json.JArr
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.JsonCodec
import io.manoe.agent.core.json.jArr
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.llm.LlmConfig
import io.manoe.agent.core.llm.ResponsesApi
import io.manoe.agent.core.runner.MiniHarness
import io.manoe.agent.core.tools.ToolRuntime
import java.net.InetSocketAddress

internal fun checkStreamNegotiation() {
    val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
    val options = mutableListOf<Boolean>()
    server.createContext("/v1/chat/completions") { exchange ->
        val request = JsonCodec.parseObject(exchange.requestBody.bufferedReader().use { it.readText() })
        val withUsage = request.has("stream_options")
        options.add(withUsage)
        val body = when {
            withUsage -> """{"error":{"message":"stream_options unsupported"}}"""
            options.size == 2 -> """{"choices":[{"message":{"tool_calls":[{"id":"a","type":"function","function":{"name":"device","arguments":"{}"}}]}}]}"""
            else -> """{"choices":[{"message":{"content":"done"}}]}"""
        }.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(if (withUsage) 400 else 200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }
    server.start()
    try {
        val cfg = LlmConfig("http://127.0.0.1:${server.address.port}/v1/chat/completions", "", "demo",
            maxSteps = 3, contextWindow = 128000)
        val result = MiniHarness(ToolRuntime(FakeDeviceBackend(), FakeRenderer()), cfg).run("demo")
        check(result.ok && options == listOf(true, false, false))
    } finally {
        server.stop(0)
    }
}

internal fun checkResponsesApi() {
    val device = FakeDeviceBackend()
    val engine = ToolRuntime(device, FakeRenderer(), sleeper = {})
    val requests = mutableListOf<JObj>()
    val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/v1/responses") { exchange ->
        val request = JsonCodec.parseObject(exchange.requestBody.bufferedReader().use { it.readText() })
        requests.add(request)
        val n = requests.size
        if (n == 10 || n == 11) {
            exchange.sendResponseHeaders(if (n == 10) 405 else 501, -1)
            exchange.close()
            return@createContext
        }
        fun call(id: String, steps: JArr) = jObj("id" to "resp_$id", "status" to "completed",
            "output" to jArr(jObj("type" to "function_call", "name" to "act", "id" to "fc_$id",
                "call_id" to "call_$id", "arguments" to jObj("steps" to steps).toString())))
        val body = when (n) {
            1 -> {
                val event = jObj("type" to "response.completed", "response" to call("a", jArr(jObj("tap" to "安装"))))
                "event: response.output_text.delta\ndata: {\"type\":\"response.output_text.delta\",\"delta\":\"正在操作\"}\n\n" +
                    "event: response.completed\ndata: $event\n\n"
            }
            2 -> call("b", jArr()).toString()
            3 -> """{"error":{"code":"previous_response_not_found","message":"litellm.BadRequestError: Previous response with id 'resp_b' not found."}}"""
            4 -> call("c", jArr()).toString()
            5 -> call("d", jArr()).toString()
            7 -> call("e", jArr()).toString()
            8 -> """{"error":{"code":"previous_response_not_found","message":"Previous response expired"}}"""
            else -> """{"id":"resp_c","output":[{"type":"message","content":[{"type":"output_text","text":"已完成"}]}],"usage":{"input_tokens":99,"output_tokens":11}}"""
        }.toByteArray()
        exchange.responseHeaders.add("Content-Type", if (n == 1) "text/event-stream" else "application/json")
        val status = when (n) {
            3 -> 400
            8 -> 404
            else -> 200
        }
        exchange.sendResponseHeaders(status, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }
    server.start()
    try {
        val cfg = LlmConfig("http://127.0.0.1:${server.address.port}/v1/responses", "", "demo", maxSteps = 6, contextWindow = 128000)
        val thoughts = mutableListOf<String>()
        val progress = mutableListOf<String>()
        val harness = MiniHarness(engine, cfg, onThought = { _, snippet -> thoughts.add(snippet) },
            onProgress = { progress.add(it.summary) })
        val result = harness.run("Test response chain")
        check(result.ok && result.finalText == "已完成" && result.promptTokens == 99 && result.completionTokens == 11) { result }
        check(thoughts.any { "正在操作" in it })
        check(requests.size == 6 && device.recorded.size == 1 && device.captures == 5)
        check(progress.count { "本地历史" in it } == 1)
        for (r in requests) {
            check(!r.has("messages") && !r.has("stream_options"))
            check(r["instructions"] == cfg.defaultSystemPrompt())
            check(r.arrOrNull("tools")!!.items.all { it is JObj && it["strict"] == false && it.has("parameters") })
        }
        check(!requests[0].has("previous_response_id"))
        for ((index,id) in listOf(1 to "a", 2 to "b")) {
            check(requests[index]["previous_response_id"] == "resp_$id")
            val input = requests[index].arrOrNull("input")!!
            check(input.size == 2 && "Test response chain" !in input.toString())
            check((input[0] as JObj)["type"] == "function_call_output" && (input[0] as JObj)["call_id"] == "call_$id")
            check("input_image" in input[1].toString() && "data:image/" in input[1].toString())
        }
        check(requests.take(3).all { it["store"] == true })
        for ((i, replay) in requests.drop(3).withIndex()) {
            check(!replay.has("previous_response_id") && replay["store"] == false)
            val input = replay.arrOrNull("input")!!
            check("Test response chain" in input.toString())
            for (type in listOf("function_call", "function_call_output")) {
                check(input.items.count { (it as JObj)["type"] == type } == i + 2)
            }
        }
        check(harness.run("Fresh task").ok)
        check(requests.size == 9 && requests[6]["store"] == true && !requests[6].has("previous_response_id"))
        check(requests[7]["previous_response_id"] == "resp_e")
        check(!requests[8].has("previous_response_id") && requests[8]["store"] == false)
        for (status in listOf(405, 501)) {
            val failure = harness.run("Unsupported endpoint")
            check(!failure.ok && "HTTP $status" in failure.finalText && "Chat Completions" in failure.finalText) { failure }
        }
        check(requests.size == 11)

        val incomplete = jObj("status" to "incomplete", "incomplete_details" to jObj("reason" to "max_output_tokens"))
        val event = jObj("type" to "response.incomplete", "response" to incomplete)
        val jsonError = runCatching { ResponsesApi.decode(incomplete) }.exceptionOrNull()
        val streamError = runCatching { harness.readSseResponse("data: $event\n\n".byteInputStream(), 1) }.exceptionOrNull()
        check("max_output_tokens" in jsonError?.message.orEmpty() && streamError?.message == jsonError?.message)

        val reasoning = jObj("type" to "reasoning", "summary" to jArr(jObj("text" to "first"), jObj("text" to "second")))
        val completed = jObj("type" to "response.completed", "response" to jObj("output" to jArr(reasoning)))
        val bytes = "data: $completed\n\ndata: [DONE]\n\n".toByteArray()
        val stream = object : java.io.ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (available() == 0) throw java.net.SocketTimeoutException("read after completion")
                return super.read(b, off, len)
            }
        }
        val parsed = harness.readSseResponse(stream, 1)
        check((parsed.arrOrNull("choices")!![0] as JObj).objOrNull("message")!!["reasoning_content"] == "first\nsecond")
    } finally {
        server.stop(0)
    }
}
