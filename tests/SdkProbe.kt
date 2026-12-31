package io.manoe.agent

import io.manoe.agent.core.device.DeviceBackend
import io.manoe.agent.core.device.DeviceInfoSnapshot
import io.manoe.agent.core.device.DeviceMeta
import io.manoe.agent.core.device.TouchStroke
import io.manoe.agent.core.device.policy.SecurityPolicy
import io.manoe.agent.core.device.policy.TargetScreen
import io.manoe.agent.core.device.sessionCapabilities
import io.manoe.agent.core.device.vision.Box
import io.manoe.agent.core.device.vision.ImageRenderer
import io.manoe.agent.core.device.vision.PixelImage
import io.manoe.agent.core.device.vision.Proposal
import io.manoe.agent.core.device.vision.RenderedFrame
import io.manoe.agent.core.device.vision.Vision
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.mcp.ApiKeyManager
import io.manoe.agent.core.mcp.ApiKeyRecord
import io.manoe.agent.core.mcp.McpHttpServer
import io.manoe.agent.core.tools.ToolRuntime
fun main(args: Array<String>) {
    val port = args[0].toInt()
    val token = args[1]
    val keys = ApiKeyManager(listOf(ApiKeyRecord("k1", "sdk-test", token, 1L)))
    val backend = object : DeviceBackend {
        var pkg = "com.example.sdk"
        val xml = """<hierarchy rotation="0"><node index="0" text="Calculate" content-desc="计算" resource-id="com.example.sdk:id/calc" class="android.widget.Button" package="com.example.sdk" clickable="true" enabled="true" visible-to-user="true" bounds="[100,200][500,320]" /></hierarchy>"""
        fun mkInfo() = DeviceInfoSnapshot("AndroidTest", 35, 1080, 1920, 0, true, pkg, ".Main", "balanced")
        override fun isAccessibilityReady() = true
        override fun deviceMetadata() = DeviceMeta("AndroidTest", 35, 1080, 1920, SecurityPolicy.BALANCED, sessionCapabilities(35))
        override fun info(deadlineMs: Long) = mkInfo()
        override fun tree(deadlineMs: Long) = TestHierarchy.parseHierarchy(xml) to mkInfo()
        override fun capturePixelImage(deadlineMs: Long) = PixelImage(1080, 1920, IntArray(1080 * 1920) { 0xff203040.toInt() }) to mkInfo()
        override fun apps(deadlineMs: Long) = listOf("com.example.sdk" to "SDK Demo")
        override fun tap(x: Int, y: Int, durationMs: Int, expected: TargetScreen, deadlineMs: Long) {}
        override fun swipe(stroke: TouchStroke, expected: TargetScreen, deadlineMs: Long) {}
        override fun input(text: String, expected: TargetScreen, deadlineMs: Long) {}
        override fun key(keyName: String, deadlineMs: Long) { if (keyName == "home") pkg = "com.android.launcher3" }
        override fun openApp(pkg: String, deadlineMs: Long) { this.pkg = pkg }
    }
    val renderer = object : ImageRenderer {
        override fun render(
            image: PixelImage, region: Box, width: Int, height: Int,
            proposals: List<Proposal>?, jpegQuality: Int, tap: Pair<Int, Int>?, ruler: Box?
        ): RenderedFrame {
            val full = region == Box(0, 0, image.width, image.height)
            var out = if (full) image else image.crop(region)
            if (width != out.width || height != out.height) out = resize(out, width, height)
            val labels = proposals?.let {
                Vision.computeLabels(out.width, out.height, region, it, full) { s -> (s.length * 7) to 12 }.map { p -> p.first }
            }.orEmpty()
            check(jpegQuality == 80)
            val bytes = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte())
            return RenderedFrame(out.width, out.height, bytes, labels)
        }
    }
    val engine = ToolRuntime(backend, renderer, sleeper = {})
    val server = McpHttpServer("127.0.0.1", port, keys, engine, { jObj("ok" to true) })
    server.start()
    println("READY " + server.boundPort)
    System.out.flush()
    Thread.sleep(30000)
}
