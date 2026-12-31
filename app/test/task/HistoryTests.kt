package io.manoe.agent

import io.manoe.agent.core.json.jArr
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.runner.ContextCompactor
import io.manoe.agent.core.runner.TurnContext

internal fun checkRollingHistory() {
    val messages = mutableListOf(
        jObj("role" to "system", "content" to "system"),
        jObj("role" to "user", "content" to "first task"),
        jObj("role" to "assistant", "content" to "first answer"),
        jObj("role" to "user", "content" to "second task"),
        jObj("role" to "assistant", "content" to "second answer"),
        jObj("role" to "user", "content" to "compare prices")
    )
    val turn = TurnContext("compare prices", messages.lastIndex)
    fun addExchange(i: Int) {
        val args = if (i == 2) """{"steps":[{"type":"private input"}]}""" else """{"steps":[{"tap":[123,456]}]}"""
        val fn = jObj("name" to "act", "arguments" to args)
        val call = jObj("id" to "c$i", "function" to fn)
        messages.add(jObj("role" to "assistant", "tool_calls" to jArr(call),
            "reasoning_content" to "hidden thinking".repeat(120), "content" to null))
        messages.add(jObj("role" to "tool", "tool_call_id" to "c$i", "content" to "price $i.99"))
        if (i == 1 || i == 9) {
            turn.followUp(messages.size, "limit $i")
            messages.add(jObj("role" to "user", "content" to "limit $i"))
        }
    }
    for (i in 1..10) addExchange(i)
    fun compress(summary: (String) -> String?) {
        check(ContextCompactor.compactIfNeeded(messages, 8192, 7500, messages.size, turn = turn, summarize = summary))
        check(messages.map { it["role"] }.take(5) == listOf("system", "user", "assistant", "user", "assistant"))
        check(messages.count { it.has("tool_calls") } >= 6)
        check(messages.count { it["role"] == "tool" } == messages.count { it.has("tool_calls") })
        check(messages.any { it.has("reasoning_content") })
        for (token in listOf("compare prices", "limit 1", "limit 9")) {
            check(messages.toString().split(token).size == 2) { token }
        }
    }
    compress { text ->
        for (token in listOf("first task", "second answer", "compare prices", "limit 1", "limit 9",
            "action act", "123", "price 1.99", "[input omitted]")) check(token in text) { token }
        check("hidden thinking" !in text && "private input" !in text)
        "first handoff"
    }
    for (i in 11..16) addExchange(i)
    compress { check("first handoff" in it && "price 5.99" in it); null }
    for (i in 17..23) addExchange(i)
    compress { check("first handoff" in it && "price 11.99" in it); "third handoff" }
    check("third handoff" in messages.toString() && "first handoff" !in messages.toString())
}
