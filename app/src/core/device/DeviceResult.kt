package io.manoe.agent.core.device

import io.manoe.agent.core.device.vision.Box
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.jArr
import io.manoe.agent.core.json.jObj

internal sealed class VisualEvent {
    data class Tap(val x: Int, val y: Int, val label: String = "", val box: Box? = null, val gesture: String = "tap") : VisualEvent()
    data class Swipe(val x1: Int, val y1: Int, val x2: Int, val y2: Int, val label: String = "") : VisualEvent()
    data class Input(val charCount: Int, val cleared: Boolean = false) : VisualEvent()
    data class Action(val badge: String, val detail: String = "") : VisualEvent()
}

internal class DeviceError(val code: String, message: String = code) : Exception(message)

internal fun toolErrorResult(code: String, text: String): JObj = jObj(
    "isError" to true,
    "content" to jArr(jObj("type" to "text", "text" to text)),
    "structuredContent" to jObj("ok" to false, "code" to code, "error" to text)
)

internal fun wrapDataResult(data: Any): JObj = jObj(
    "isError" to false,
    "structuredContent" to if (data is JObj) data else jObj("result" to data)
)
