package io.manoe.agent

import io.manoe.agent.core.device.CapturedFrame
import io.manoe.agent.core.device.DeviceBackend
import io.manoe.agent.core.device.policy.Rejected
import io.manoe.agent.core.device.vision.Box
import io.manoe.agent.core.device.vision.PixelImage
import io.manoe.agent.core.device.vision.Proposal
import io.manoe.agent.core.device.vision.VisualIds
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.jArr
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.tools.ToolRuntime
import io.manoe.agent.core.tools.act.ToolSession

internal fun checkStabilityIntegration() {
    val ids = VisualIds()
    fun proposal(x: Int) = Proposal("V", Box(x, 10, x + 60, 40), "V01")
    check(ids.assign(listOf(proposal(10))).single().id == "V01")
    check(ids.assign(listOf(proposal(120))).single().id == "V02")
    check(ids.assign(listOf(proposal(12))).single().id == "V01")

    val device = FakeDeviceBackend().apply {
        width = 360
        height = 720
        xml = """<hierarchy>
            <node class="android.view.SurfaceView" bounds="[0,0][360,720]"/>
            <node class="android.widget.Button" text="Menu" clickable="true" bounds="[8,8][60,45]"/>
        </hierarchy>"""
    }
    var frame = 0
    var blocked = -1
    var position: (Int) -> Int = { if (it == 1) 380 else 430 }
    val backend = object : DeviceBackend by device {
        override fun captureFrameWithTree(deadlineMs: Long): CapturedFrame {
            if (++frame == blocked) throw Rejected("protected_screen")
            val y = position(frame)
            device.frame = PixelImage(360, 720, IntArray(360 * 720)).apply {
                fillRect(Box(220, y, 300, y + 40), -1)
            }
            return device.captureFrameWithTree(deadlineMs)
        }
    }
    var now = 0L
    var cancel = false
    val renderer = FakeRenderer()
    val engine = ToolRuntime(backend, renderer, clockMs = { now }, sleeper = { now += it })
    val session = ToolSession(engine, true, { cancel }, { now += it }) { name, args ->
        engine.executeTool(name, args) { cancel }
    }
    fun step(vararg items: JObj, mode: String = "auto") =
        session.execute(jObj("steps" to jArr(*items), "observe" to jObj("mode" to mode)))
            .objOrNull("structuredContent")!!
    val action = jObj("key" to "back")
    val final = step(action)
    check(final["ok"] == true && frame == 3 && session.diagnostics["settled"] == true)
    check(renderer.encoded.pixels[450 * 360 + 260] == -1)
    check(renderer.encoded.pixels[400 * 360 + 260] == 0)
    position = { 380 }
    val rejected = step(jObj("tap" to jArr(260, 450)), action)
    check(rejected["code"] == "visual_target_changed" && rejected["completed"] == 0 && rejected.has("size"))
    check(device.recorded.none { it.startsWith("tap:") })
    check(step(jObj("tap" to jArr(260, 400)), jObj("wait" to 0))["ok"] == true)
    check(device.recorded.last() == "tap:260,400,80")

    position = { if (it % 2 == 0) 380 else 430 }
    val limited = step(action)
    check(limited["ok"] == true && limited.has("hint") && session.diagnostics["settled"] == false)
    check(session.diagnostics["stability_samples"] == 5)
    blocked = frame + 2
    val denied = step(action)
    check(denied["code"] == "protected_screen" && frame == blocked && !denied.has("size"))
    val noImages = frame
    check(step(action, mode = "ui")["ok"] == true && frame == noImages)
    check(session.diagnostics["stability_samples"] == 2)
    check(step(action, mode = "none")["ok"] == true && frame == noImages)
    position = { cancel = true; 380 }
    check(step(action)["code"] == "cancelled" && frame == noImages + 1)
}
