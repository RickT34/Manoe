package io.manoe.agent

import io.manoe.agent.core.device.policy.SecurityPolicy
import io.manoe.agent.core.device.vision.Box
import io.manoe.agent.core.device.vision.PixelImage
import io.manoe.agent.core.device.vision.Proposal
import io.manoe.agent.core.device.vision.SnapshotStore
import io.manoe.agent.core.device.vision.Vision
import io.manoe.agent.core.json.JArr
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.JsonCodec
import io.manoe.agent.core.json.jArr
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.llm.ThoughtBuffer
import io.manoe.agent.core.llm.ThoughtSummarizer
import io.manoe.agent.core.tools.ToolRuntime

internal fun checkVisualFeedback() {
    var now = 1_000L
    val device = FakeDeviceBackend().apply {
        width = 1001
        height = 801
        frame = PixelImage(width, height, IntArray(width * height) { 0xffeeeeee.toInt() })
    }
    val renderer = FakeRenderer()
    val engine = ToolRuntime(device, renderer, clockMs = { now }, sleeper = {})
    val pink = 0xffff2d95.toInt()
    fun pixel(x: Int, y: Int) = renderer.encoded.pixels[y * renderer.encoded.width + x]
    fun call(name: String, vararg args: Pair<String, Any?>): JObj {
        val result = engine.executeTool(name, jObj(*args))
        val meta = result.objOrNull("structuredContent")!!
        check(result.boolOrNull("isError") == false) { JsonCodec.stringify(meta) }
        if (name == "screenshot") check(result.has("image") && !result.has("content"))
        return meta
    }
    fun tap() = call("click", "x" to 250, "y" to 600)
    fun shot() = call("screenshot")
    fun unchanged(meta: JObj) {
        check(meta.boolOrNull("screen_changed") == false)
        check(meta.boolOrNull("touch_area_changed") == false)
        check(meta.boolOrNull("no_visual_change") == true)
    }

    // No baseline: coordinates are available, but a miss cannot be inferred.
    val first = tap()
    check(JsonCodec.stringify(first["tapped_native"]) == "[250,600]")
    check(device.captureCount == 0 && !first.has("screen_changed"))
    check(!shot().has("screen_changed") && renderer.encoded.width == 1001 && renderer.jpegQuality == 80)
    check(pixel(250, 600) != pink)

    // Ending a turn changes only a small counter far from the tap.
    tap()
    val counter = Box(640, 60, 648, 92)
    device.frame!!.fillRect(counter, -1 shl 24)
    val feedback = shot()
    check(feedback.boolOrNull("screen_changed") == false && feedback.boolOrNull("touch_area_changed") == false)
    check(feedback.boolOrNull("regional_change") == true && !feedback.has("no_visual_change"))
    val area = feedback.arrOrNull("changed_regions")!!.items.single() as JArr
    val zoomed = call("screenshot", "snapshot_id" to feedback.str("snapshot_id"), "region" to area)
    val coords = zoomed.arrOrNull("source")!!.items.map { (it as Number).toInt() }
    check(Box(coords[0], coords[1], coords[2], coords[3]).intersect(counter) == counter)

    device.xml = "<hierarchy rotation=\"0\"/>"
    val trees = device.treeCount
    val auto = call("screenshot", "annotate" to true)
    check(device.treeCount == trees && renderer.encoded.width == 1001 && renderer.jpegQuality == 80)
    call("screenshot", "snapshot_id" to auto.str("snapshot_id"), "region" to jArr(20, 20, 220, 220))
    check(renderer.encoded.width == 800 && device.treeCount == trees && renderer.jpegQuality == 80)
    check(renderer.lastRuler == Box(20, 20, 220, 220))

    val captures = device.captureCount
    call("click", "x" to 250, "y" to 600)
    val observed = call("screenshot")
    check(device.captureCount == captures + 1 && device.recorded.last() == "tap:250,600,80")
    unchanged(observed)
    check(pixel(250, 600) == pink && pixel(260, 610) == pink && pixel(252, 605) == 0xff170b1d.toInt())
    val id = observed.str("snapshot_id")
    val crop = call("screenshot", "snapshot_id" to id, "region" to jArr(225, 575, 275, 625))
    check(!crop.has("tapped_native") && renderer.encoded.pixels.all { it == 0xffeeeeee.toInt() })
    call("click", "snapshot_id" to id, "x" to 250, "y" to 600)
    val zoom = call("screenshot", "region" to jArr(220, 560, 320, 660), "annotate" to true)
    unchanged(zoom)
    check(renderer.encoded.width == 400 && pixel(122, 162) == pink)
    check(!shot().has("tapped_native") && pink !in renderer.encoded.pixels)

    tap()
    device.frame!!.fillRect(Box(230, 580, 270, 620), 0xff000000.toInt())
    val local = call("screenshot", "region" to jArr(0, 0, 250, 600))
    check(local.boolOrNull("screen_changed") == false && local.boolOrNull("touch_area_changed") == true)
    check(!local.has("no_visual_change") && pink !in renderer.encoded.pixels)
    tap()
    device.frame!!.fillRect(Box(0, 0, 1001, 200), 0xff000000.toInt())
    val global = shot()
    check(global.boolOrNull("screen_changed") == true && global.boolOrNull("touch_area_changed") == false)
    check(!global.has("no_visual_change"))
    call("click", "x" to 0, "y" to 0)
    unchanged(shot())
    check(renderer.encoded.width == 1001 && renderer.jpegQuality == 80 && pixel(0, 0) == pink)

    fun invalidatedBy(change: () -> Unit) {
        tap()
        change()
        val after = shot()
        check(!after.has("tapped_native") && !after.has("screen_changed") && pink !in renderer.encoded.pixels)
    }
    invalidatedBy { now += SnapshotStore.TAP_TTL_MS }
    invalidatedBy { device.rotation = 1 }
    invalidatedBy { device.currentPkg = "com.example.other" }
    invalidatedBy { call("key", "key" to "back") }
    invalidatedBy { call("app", "action" to "open", "package" to device.currentPkg) }

    // Re-rendering an older snapshot must not replace the latest pre-click frame.
    val older = shot().str("snapshot_id")
    now++
    device.frame!!.fillRect(Box(0, 300, 1001, 801), 0xff555555.toInt())
    shot()
    call("screenshot", "snapshot_id" to older, "region" to jArr(0, 0, 200, 200))
    tap()
    unchanged(shot())
    now += SnapshotStore.TTL_MS
    tap()
    check(!shot().has("screen_changed"))

    val small = Vision.computeLabels(100, 100, Box(0, 0, 100, 100),
        listOf(Proposal("V", Box(40, 40, 50, 50), "V01")), true) { 21 to 12 }
    check(small.single().second.intersect(Box(42, 42, 49, 49)).area == 0L)
}

internal fun checkFrameRegressions() {
    val device = FakeDeviceBackend()
    val renderer = FakeRenderer()
    var time = 0L
    val engine = ToolRuntime(device, renderer, clockMs = { time }, sleeper = { time += it })
    val args = jObj("annotate" to false)
    device.blankTree = true
    device.policy = SecurityPolicy.FULL_ACCESS
    device.currentPkg = "io.manoe.agent"
    val ownFrame = engine.executeTool("screenshot", args)
    check(ownFrame["isError"] == false && ownFrame.objOrNull("structuredContent")?.has("ui") == false)
    device.policy = SecurityPolicy.BALANCED
    device.currentPkg = "com.example.demo"
    check(engine.executeTool("screenshot", args).objOrNull("structuredContent")?.has("ui") == true)
    device.blankTree = false
    device.combinedCaptures = 0
    device.captures = 0
    device.reads = 0
    val observation = engine.executeTool("screenshot", JObj())
    check(observation.objOrNull("structuredContent")?.has("ui") == true)
    check(device.captures == 1 && device.reads == 0 && device.combinedCaptures == 1)

    val buffer = ThoughtBuffer()
    buffer.append("first\r")
    buffer.append("\n  \t\r\n次段开始" + "长".repeat(900))
    check(buffer.opening().length == 400 && buffer.opening().startsWith("次段开始"))
    buffer.append("\r\n\r\n   ")
    check(buffer.opening().startsWith("次段开始"))
    buffer.append("最后一段\n\n")
    check(buffer.opening() == "最后一段")
    buffer.append("Next\r\nLine")
    check(ThoughtSummarizer.extractOpeningSnippet(buffer.opening()) == "Next Line")

    val region = Box(0, 0, 400, 600)
    val target = Box(300, 480, 400, 600)
    val output = renderer.render(PixelImage(400, 600, IntArray(400 * 600)), region, 400, 600,
        listOf(Proposal("target", target, "T01")), Vision.STANDARD_JPEG_QUALITY)
    val label = output.labels.single()
    check(output.width == 400 && output.height == 600 && renderer.jpegQuality == 80)
    // The rendered outline ends on the last pixel inside the native rectangle.
    check(label.nativeBox == target && label.imageBox == Box(300, 480, 399, 599))
}
