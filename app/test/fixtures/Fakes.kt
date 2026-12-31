package io.manoe.agent

import io.manoe.agent.core.device.CapturedFrame
import io.manoe.agent.core.device.DeviceBackend
import io.manoe.agent.core.device.DeviceInfoSnapshot
import io.manoe.agent.core.device.DeviceMeta
import io.manoe.agent.core.device.TouchStroke
import io.manoe.agent.core.device.policy.Rejected
import io.manoe.agent.core.device.policy.SecurityPolicy
import io.manoe.agent.core.device.policy.TargetScreen
import io.manoe.agent.core.device.sessionCapabilities
import io.manoe.agent.core.device.vision.Box
import io.manoe.agent.core.device.vision.ImageRenderer
import io.manoe.agent.core.device.vision.ParsedHierarchy
import io.manoe.agent.core.device.vision.PixelImage
import io.manoe.agent.core.device.vision.Proposal
import io.manoe.agent.core.device.vision.RenderedFrame
import io.manoe.agent.core.device.vision.Vision

internal class FakeRenderer : ImageRenderer {
    var lastRuler: Box? = null
    var draws = 0
    lateinit var encoded: PixelImage
    var jpegQuality = 0

    override fun render(
        image: PixelImage,
        region: Box,
        width: Int,
        height: Int,
        proposals: List<Proposal>?,
        jpegQuality: Int,
        tap: Pair<Int, Int>?, ruler: Box?
    ): RenderedFrame {
        lastRuler = ruler
        val full = region == Box(0, 0, image.width, image.height)
        var output = if (full) image else image.crop(region)
        if (width != output.width || height != output.height) output = resize(output, width, height)
        else if (full && (proposals != null || tap != null)) output = output.copy()
        val labels = proposals?.let {
            draws++
            Vision.computeLabels(output.width, output.height, region, it, full) { label ->
                (label.length * 7) to 12
            }.map { p -> p.first }
        }.orEmpty()
        if (tap != null) Vision.drawTap(output, region, tap.first, tap.second)
        encoded = output
        this.jpegQuality = jpegQuality
        val size = maxOf(64, (width * height * jpegQuality) / 3000)
        return RenderedFrame(width, height, ByteArray(size) { (it and 0xff).toByte() }, labels)
    }
}

internal class FakeDeviceBackend : DeviceBackend {
    var ready = true
    var currentPkg = "com.example.demo"
    var currentActivity = ".MainActivity"
    var width = 1080
    var height = 2400
    var rotation = 0
    var policy = SecurityPolicy.BALANCED
    var keyboard: Boolean? = null
    var imeBounds: Box? = null
    var transientTreeFailures = 0
    var inputFailure: Rejected? = null
    var captures = 0
    var combinedCaptures = 0
    var blankTree = false
    var reads = 0
    val captureCount get() = captures
    val treeCount get() = reads
    var frame: PixelImage? = null
    val recorded = ArrayList<String>()
    var animate = false
    var markOnTap = false
    var xml: String = """
        <hierarchy rotation="0">
          <node index="0" text="Search Notes" content-desc="搜索笔记" resource-id="com.example.demo:id/search"
                class="android.widget.EditText" package="com.example.demo" clickable="true" enabled="true"
                focused="true" visible-to-user="true" bounds="[40,120][1040,240]" />
          <node index="1" text="" content-desc="安装" resource-id="com.example.demo:id/install"
                class="android.widget.Button" package="com.example.demo" clickable="true" enabled="true"
                visible-to-user="true" bounds="[800,300][1020,400]" />
          <node index="2" text="secret123" content-desc="pwd" resource-id="com.example.demo:id/pwd"
                class="android.widget.EditText" package="com.example.demo" clickable="true" enabled="true"
                password="true" visible-to-user="true" bounds="[40,500][600,600]" />
        </hierarchy>
    """.trimIndent()
    var failSecondTap = false
    var ignoreOpen = false
    private var tapCount = 0

    private fun makeImage(): PixelImage {
        val pixels = IntArray(width * height) { 0xff101820.toInt() }
        // Draw a high-contrast visual icon box (no a11y node) at [100..260, 800..960] so V01 detects it.
        for (y in 800 until 960) {
            val row = y * width
            for (x in 100 until 260) {
                pixels[row + x] = 0xfff8fafc.toInt()
            }
        }
        val frame = PixelImage(width, height, pixels)
        if (animate && captures % 2 == 0) frame.fillRect(Box(600, 800, 1050, 1750), -1)
        if (markOnTap && recorded.isNotEmpty()) frame.fillRect(Box(20, 800, 80, 900), -1)
        return frame
    }

    private fun currentInfo() = DeviceInfoSnapshot(
        model = "RedroidTest",
        sdk = 31,
        width = width,
        height = height,
        rotation = rotation,
        screenOn = true,
        pkg = currentPkg,
        activity = currentActivity,
        policy = policy.wire,
        keyboard = keyboard,
        imeBounds = imeBounds
    )

    override fun isAccessibilityReady(): Boolean = ready

    override fun deviceMetadata() = DeviceMeta(
        model = "RedroidTest",
        sdk = 31,
        width = width,
        height = height,
        policy = policy,
        capabilities = sessionCapabilities(31)
    )

    var infoCalls = 0
    override fun info(deadlineMs: Long): DeviceInfoSnapshot {
        infoCalls++
        return currentInfo()
    }
    override fun actionTarget(deadlineMs: Long) = currentInfo()
    override fun tree(deadlineMs: Long): Pair<ParsedHierarchy, DeviceInfoSnapshot> {
        reads++
        if (currentPkg == "io.manoe.agent") throw Rejected("protected_package")
        if (transientTreeFailures > 0) {
            transientTreeFailures--
            throw Rejected("not_ready", "window_changed")
        }
        return TestHierarchy.parseHierarchy(xml) to currentInfo()
    }
    override fun capturePixelImage(deadlineMs: Long): Pair<PixelImage, DeviceInfoSnapshot> {
        captures++
        return (frame?.copy() ?: makeImage()) to currentInfo()
    }
    override fun captureFrameWithTree(deadlineMs: Long): CapturedFrame {
        combinedCaptures++
        val (image, info) = capturePixelImage(deadlineMs)
        return CapturedFrame(image, info, if (blankTree) null else TestHierarchy.parseHierarchy(xml))
    }
    override fun apps(deadlineMs: Long): List<Pair<String, String>> = listOf(
        "com.example.demo" to "Demo App",
        "com.android.calculator2" to "Calculator"
    )

    override fun tap(x: Int, y: Int, durationMs: Int, expected: TargetScreen, deadlineMs: Long) {
        tapCount++
        if (failSecondTap && tapCount == 2) throw Rejected("display_changed", "expected_mismatch")
        recorded.add("tap:$x,$y,$durationMs")
    }

    val swipes = mutableListOf<TouchStroke>()
    val gestures = mutableListOf<List<TouchStroke>>()
    override fun gesture(paths: List<TouchStroke>, expected: TargetScreen, deadlineMs: Long) {
        gestures.add(paths)
    }
    override fun swipe(stroke: TouchStroke, expected: TargetScreen, deadlineMs: Long) {
        swipes.add(stroke)
        val (x1, y1, x2, y2, durationMs) = stroke
        recorded.add("swipe:$x1,$y1,$x2,$y2,$durationMs")
    }

    override fun input(text: String, expected: TargetScreen, deadlineMs: Long) {
        inputFailure?.let { throw it }
        recorded.add("input:$text")
    }

    override fun key(keyName: String, deadlineMs: Long) {
        recorded.add("key:$keyName")
        if (keyName == "home") currentPkg = "com.android.launcher3"
    }

    override fun openApp(pkg: String, deadlineMs: Long) {
        recorded.add("open:$pkg")
        if (!ignoreOpen) currentPkg = pkg
    }
}
