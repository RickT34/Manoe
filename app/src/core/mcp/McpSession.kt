package io.manoe.agent.core.mcp

import io.manoe.agent.core.device.toolErrorResult
import io.manoe.agent.core.device.wrapDataResult
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.tools.ToolRuntime
import io.manoe.agent.core.tools.act.ToolSession

internal class McpSession(private val runtime: ToolRuntime) {
    private var stop: () -> Boolean = { false }
    private val actions = ToolSession(runtime, true, { stop() }, runtime.sleeper) { name, args ->
        runtime.executeTool(name, args, stop)
    }
    fun schemas() = actions.mcpTools()

    @Synchronized
    fun call(name: String, args: JObj, cancelled: () -> Boolean): JObj {
        stop = cancelled
        try {
            return when (name) {
                "device", "app", "act", "memory" -> actions.execute(name, args)
                "ask_user" -> {
                    val message = args["message"] as? String
                    if (message.isNullOrBlank() || args.size() != 1) {
                        return toolErrorResult("invalid_arguments", "Provide one nonempty message.")
                    }
                    actions.invalidate()
                    wrapDataResult(jObj("ok" to true, "needs_user" to true, "message" to message,
                        "instruction" to "Show this message to the user. Wait for their reply, then refresh with act steps=[]."))
                }
                else -> toolErrorResult("unknown_tool", "Use device, app, act, memory or ask_user.")
            }
        } finally {
            stop = { false }
        }
    }
}
