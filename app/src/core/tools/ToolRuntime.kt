package io.manoe.agent.core.tools

import io.manoe.agent.core.device.DeviceBackend
import io.manoe.agent.core.device.DeviceExecutor
import io.manoe.agent.core.device.VisualEvent
import io.manoe.agent.core.device.toolErrorResult
import io.manoe.agent.core.device.vision.ImageRenderer
import io.manoe.agent.core.device.wrapDataResult
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.memory.MemoryError
import io.manoe.agent.core.memory.MemoryStore

/** One device executor and one shared notebook per application. */
internal class ToolRuntime(
    backend: DeviceBackend,
    renderer: ImageRenderer,
    clockMs: () -> Long = { System.currentTimeMillis() },
    val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    val memory: MemoryStore = MemoryStore(),
    onVisualEvent: (VisualEvent) -> Unit = {}
) {
    val device = DeviceExecutor(backend, renderer, clockMs, onVisualEvent, sleeper)
    private val notes = MemoryTool(memory)

    internal fun executeTool(name: String, args: JObj, cancelled: () -> Boolean = { false }): JObj {
        if (name == "memory") {
            if (cancelled() || Thread.currentThread().isInterrupted) return toolErrorResult("cancelled", "Cancelled")
            return try {
                wrapDataResult(notes.execute(args))
            } catch (e: MemoryError) {
                toolErrorResult(e.code, e.message ?: e.code)
            } catch (e: IllegalArgumentException) {
                toolErrorResult("invalid_arguments", e.message ?: "Invalid memory arguments")
            } catch (_: Exception) {
                toolErrorResult("memory_unavailable", "Cannot read or save app memory")
            }
        }
        return device.executeTool(name, args, cancelled)
    }
}
