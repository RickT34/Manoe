package io.manoe.agent

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

private class FakeRenderer : ImageRenderer {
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

private class FakeDeviceBackend : DeviceBackend {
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

private fun postHttp(
    url: String,
    body: String,
    token: String? = null,
    method: String = "POST",
    extraHeaders: Map<String, String> = emptyMap()
): Pair<Int, String> {
    val conn = (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = method
        connectTimeout = 5000
        readTimeout = 5000
        if (token != null) setRequestProperty("Authorization", "Bearer $token")
        for ((k, v) in extraHeaders) setRequestProperty(k, v)
        if (method == "POST") {
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
    }
    val code = conn.responseCode
    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
    val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
    conn.disconnect()
    return code to text
}

private fun checkVisualFeedback() {
    var now = 1_000L
    val device = FakeDeviceBackend().apply {
        width = 1001
        height = 801
        frame = PixelImage(width, height, IntArray(width * height) { 0xffeeeeee.toInt() })
    }
    val renderer = FakeRenderer()
    val engine = McpEngine(device, renderer, clockMs = { now }, sleeper = {})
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

private fun checkSingleObservation() {
    val device = FakeDeviceBackend()
    var now = 0L
    val engine = McpEngine(device, FakeRenderer(), clockMs = { now }, sleeper = { now += it })
    var failures = 0
    var code = "display_changed"
    val act = HarnessAct(engine, true, { false }, { now += it }) { name, args ->
        when {
            name == "screenshot" && failures > 0 -> {
                failures--
                jObj("isError" to true, "structuredContent" to jObj("code" to code, "error" to code))
            }
            else -> engine.executeTool(name, args)
        }
    }
    fun run(vararg steps: JObj) = act.execute(jObj("steps" to jArr(*steps))).objOrNull("structuredContent")!!
    device.xml = """<hierarchy><node class="android.view.SurfaceView" content-desc="Game view" focused="true" bounds="[0,0][1080,2400]"/></hierarchy>"""
    val first = run()
    check(first["visual_only"] == true && first["package"] == "com.example.demo" && !first.has("ui") && !first.has("frame_signature"))
    val start = now
    check(!run().has("stable") && now == start && device.captures == 2)
    val tap = jObj("tap" to jArr(100, 200))
    check(run(tap)["no_visual_change"] == true)
    val secondMiss = run(jObj("hold" to jArr(102, 201)))
    check(secondMiss.has("region") && secondMiss.has("screen_size"))
    val missedTwice = secondMiss.str("hint")
    check("Nearby" in missedTwice && "Last tap marked" !in missedTwice)
    check(act.diagnostics["loop"] == "miss")
    val before = now
    val count = device.recorded.size
    failures = 2
    check(run(tap, jObj("wait" to 50))["ok"] == true)
    check(now - before == 650L && device.recorded.size == count + 1)
    check(act.diagnostics["observation_retries"] == 2 && act.diagnostics["strategy"] == "explicit")
    val busyAct = HarnessAct(engine, true, { false }, { now += it }) { name, args ->
        if (name == "screenshot" && failures > 0) {
            failures--
            jObj("isError" to true, "structuredContent" to jObj("code" to "not_ready", "error" to "not_ready (overlay_busy)"))
        } else engine.executeTool(name, args)
    }
    val refresh = jObj("steps" to jArr())
    failures = 1
    check(busyAct.execute(refresh)["isError"] == false && busyAct.diagnostics["observation_retries"] == 1)
    failures = 4
    val exhausted = busyAct.execute(refresh).objOrNull("structuredContent")!!
    check(exhausted["observation_error"] == "not_ready (overlay_busy)" && failures == 1)
    check(busyAct.diagnostics["observation_retries"] == 2)
    // Transient not_ready(no_active_root) also retries observation cleanly
    code = "not_ready"
    failures = 1
    val transientAct = HarnessAct(engine, true, { false }, { now += it }) { name, args ->
        if (name == "screenshot" && failures > 0) {
            failures--
            jObj("isError" to true, "structuredContent" to jObj("code" to "not_ready", "error" to "not_ready (no_active_root)"))
        } else engine.executeTool(name, args)
    }
    check(transientAct.execute(jObj("steps" to jArr()))["isError"] == false && transientAct.diagnostics["observation_retries"] == 1)
    val doubleTap = jObj("steps" to jArr(jObj("double" to jArr(100,200))))
    check(transientAct.execute(doubleTap).objOrNull("structuredContent")!!["no_visual_change"] == true)
    val zoomed = transientAct.execute(doubleTap).objOrNull("structuredContent")!!
    check(transientAct.diagnostics["loop"] == "miss" && zoomed.has("region") && zoomed.has("screen_size"))
    check(device.gestures.size == 2)
    val capturesBeforeWait = device.captures
    check(run(jObj("wait" to "stable"))["ok"] == false && device.captures == capturesBeforeWait)
    check(run()["ok"] == true && device.captures == capturesBeforeWait + 1)
    code = "protected_screen"
    failures = 2
    check(run(tap)["observation_error"] == code && failures == 1)
    check(device.recorded.size == count + 2)

    val loops = LoopDetector()
    // Repeated empty observations and repeated multi-step batches are caught
    repeat(2) { check(loops.record("app", "observe", "", jObj("frame_signature" to 0L)) == null) }
    check(loops.record("app", "observe", "", jObj("frame_signature" to 0L))?.kind == "repeat")
    loops.reset()
    repeat(2) { check(loops.record("app", "batch", "swipe:up;tap:More", jObj("frame_signature" to 0L)) == null) }
    check(loops.record("app", "batch", "swipe:up;tap:More", jObj("frame_signature" to 0L))?.kind == "repeat")
    fun record(i: Int, frame: Long = i.toLong(), pkg: String = "game") =
        loops.record(pkg, "tap", null, jObj("tapped_native" to jArr(100 * i, 25), "frame_signature" to frame))
    for ((period, kind) in listOf(1 to "repeat", 2 to "alternating", 3 to "cycle")) {
        loops.reset()
        repeat(period * 3 - 1) { check(record(it % period) == null) }
        check(record(period - 1)?.kind == kind)
        check(record(0) == null)
    }
    loops.reset()
    check(record(0, 0) == null && record(0, -1) == null && record(0, 0) == null)
    check(record(0, 0, "other") == null)
    loops.reset()
    fun page(label: String) = jObj("targets" to jArr(jObj("text" to label)))
    repeat(18) { i ->
        val result = jObj("ui" to page("Page $i"), "frame_signature" to 0L, "tapped_native" to jArr(50, 100))
        check(loops.record("catalog", "tap", "Next", result) == null)
        check(loops.record("catalog", "swipe", "up", page("Item $i")) == null)
    }
    repeat(9) { i ->
        check(loops.record("form", "type", "answer", page("Input")) == null)
        check(loops.record("form", "tap", "Next", page("Input")) == null)
    }
    repeat(3) { i ->
        val warning = loops.record("search", "find", "item", page("item"))
        check(warning?.kind == if (i == 2) "repeat" else null)
    }
    repeat(12) {
        val result = jObj("frame_signature" to 0L, "regional_change" to true, "tapped_native" to jArr(50, 100))
        check(loops.record("counter", "tap", "Add", result) == null)
    }
    val missed = jObj("frame_signature" to 0L, "no_visual_change" to true, "tapped_native" to jArr(50, 100))
    check(loops.record("canvas", "double", null, missed) == null)
    check(loops.record("canvas", "double", null, missed)?.kind == "miss")
}

private fun checkGestureArguments() {
    val device = FakeDeviceBackend()
    var now = 0L
    val engine = McpEngine(device, FakeRenderer(), clockMs = { now }, sleeper = { now += it })
    val act = HarnessAct(engine, true, { false }, { now += it }) { name, args ->
        engine.executeTool(name, args)
    }
    fun run(vararg steps: JObj) = act.execute(jObj("steps" to jArr(*steps))).objOrNull("structuredContent")!!
    val tap = jObj("tap" to jArr(288, 605))
    check(run(tap)["ok"] == false)
    check(run()["ok"] == true)
    val switched = run(jObj("key" to "home"), tap)
    check(switched["completed"] == 1 && switched["failed_step"] == 2 && switched.has("ui"))
    check(device.recorded == listOf("key:home"))
    device.recorded.clear()
    run()
    check(run(jObj("tap" to "[12.3,45]"))["ok"] == false)
    check(run(jObj("tap" to "[-1,45]"))["ok"] == false)
    check(run(jObj("tap" to "[9999,9999]"))["ok"] == false)
    check(device.recorded.isEmpty())
    fun invalidStep(step: JObj, message: String) {
        val result = run(jObj("key" to "back"), step)
        check(result["completed"] == 0 && result["ok"] == false && message in result.str("error"))
        check(device.recorded.isEmpty() && device.gestures.isEmpty())
    }
    for (old in listOf("visible","focused","gone","foreground","leave","stable","changed","timeout_ms")) {
        invalidStep(jObj("wait" to jObj(old to true)), "wait must")
    }
    for (bad in listOf(-1, 60001, 1.5, "300", "stable", "immediate")) invalidStep(jObj("wait" to bad), "wait must")
    invalidStep(jObj("parallel" to jArr(tap, jObj("hold" to "[20,30]"))), "tap or swipe")
    invalidStep(jObj("parallel" to jArr(tap, jObj("swipe" to "[20,30]"))), "4 integer")
    invalidStep(jObj("parallel" to jArr(tap, jObj("tap" to jArr(20,65536)))), "65535")
    val fingers = jArr(jObj("tap" to jArr(288,605)), jObj("swipe" to jArr(172,600,172,250)))
    check(run(jObj("parallel" to fingers))["ok"] == true)
    check(device.gestures.size == 1)
    check(run(jObj("swipe" to "[172,600,172,250]"))["ok"] == false)
    val count = device.recorded.size
    for (label in listOf("1,234", "(285,575)", "[Inbox, 2]")) {
        check(run(jObj("tap" to label))["code"] == "not_found")
    }
    check(device.recorded.size == count)
    check(run(jObj("type" to "[288,605]"))["ok"] == true && device.recorded.last() == "input:[288,605]")
    val encodedCrop = act.execute(jObj("steps" to jArr(), "observe" to jObj("region" to "[100,30,300,150]")))
        .objOrNull("structuredContent")!!
    check(encodedCrop["ok"] == false)
    val badCrop = act.execute(jObj("steps" to jArr(), "observe" to jObj("region" to "[12.3,30,300,150]")))
        .objOrNull("structuredContent")!!
    check(badCrop["ok"] == false)
}

private fun checkBatchAndZoom() {
    val device = FakeDeviceBackend()
    var now = 0L
    val events = mutableListOf<VisualEvent>()
    val engine = McpEngine(device, FakeRenderer(), clockMs = { now }, sleeper = { now += it },
        onVisualEvent = { events.add(it) })
    val session = engine.Session()
    fun act(vararg steps: JObj, observe: JObj = JObj()) =
        session.call("act", jObj("steps" to jArr(*steps), "observe" to observe)) { false }
            .objOrNull("structuredContent")!!
    fun zoom(box: JArr) = act(observe = jObj("region" to box))
    val full = act()
    val hits = device.captures
    val area = jArr(100, 30, 300, 150)
    val crop = zoom(area)
    check(crop["region"].toString() == area.toString() && crop["screen_size"].toString() == full["size"].toString())
    check((crop.objOrNull("ui")!!.arrOrNull("targets")!![0] as JObj)["center"].toString() == "[288,96]")
    check(zoom(jArr(0, 600, 346, 768))["region"].toString() == "[0,600,346,768]")
    check(device.captures == hits)
    val tap = jObj("tap" to jArr(120, 130))
    device.failSecondTap = true
    val partial = act(tap, tap, jObj("key" to "home"))
    check(partial["completed"] == 1 && partial["failed_step"] == 2 && partial["code"] == "display_changed" && partial.has("ui"))
    check(device.recorded == listOf("tap:225,244,80"))
    act()
    val before = device.captures
    val done = act(tap, jObj("wait" to 100), jObj("swipe" to jArr(20,50,100,150)),
        jObj("hold" to jArr(120,130)), tap, jObj("wait" to 0))
    check(done["completed"] == 6 && done["ok"] == true && device.captures == before + 1)
    check(done["no_visual_change"] == true)
    check(device.recorded.takeLast(2) == listOf("tap:225,244,800", "tap:225,244,80"))
    val outside = act(tap, jObj("tap" to jArr(576, 780)), tap)
    check(outside["completed"] == 1 && outside["failed_step"] == 2 && outside["code"] == "pixel_outside_image")
    check(device.recorded.size == 6)
    check(act(jObj("open" to "Calculator"))["ok"] == false)
    fun tool(name: String, vararg args: Pair<String, Any?>) =
        session.call(name, jObj(*args)) { false }.objOrNull("structuredContent")!!
    check(tool("device")["package"] == device.currentPkg)
    check(tool("app", "action" to 123)["code"] == "invalid_arguments")
    check(tool("app", "action" to "list", "query" to "calc")["total"] == 1)
    val opened = tool("app", "action" to "open", "name" to "Calculator")
    check(opened["opened"] == "com.android.calculator2" && opened.has("size"))
    check(act(observe = jObj("mode" to "ui"))["ok"] == true)
    check(act(jObj("double" to jArr(120,130)), jObj("drag" to jArr(120,130,30,40)),
        jObj("parallel" to jArr(jObj("tap" to jArr(120,130)), jObj("swipe" to jArr(40,90,20,100)))))["completed"] == 3)
    check(device.gestures.first().map { it.start } == listOf(0,150))
    check(device.gestures.last().map { it.start } == listOf(0,0) && device.swipes.last().drag)
    val feedback = events.takeLast(3)
    check((feedback[0] as VisualEvent.Tap).gesture == "double")
    check((feedback[1] as VisualEvent.Swipe).label == "拖动")
    check(feedback[2] == VisualEvent.Action("多指手势", "2 指"))
    check(act(jObj("wait" to 1), tap, jObj("wait" to 0))["completed"] == 3)
    check(act(tap, tap)["completed"] == 2)
    device.ignoreOpen = true
    val blocked = tool("app", "action" to "open", "name" to "Demo App")
    check(blocked["code"] == "launch_unverified" && blocked["ok"] == false && !blocked.has("opened"))
    check(!blocked.has("stable"))
}

private fun checkCaptureSequence() {
    val pending = HudCaptureWait()
    var removed = 0
    repeat(2) { pending.onFinish { removed++ } }
    check(!pending.await(0))
    pending.finish()
    check(pending.await(0) && removed == 2)
    val next = HudCaptureWait()
    pending.finish() // A late frame callback cannot release the next capture.
    check(!next.await(0) && removed == 2)
    next.finish()
    val device = FakeDeviceBackend()
    var now = 0L
    val events = mutableListOf<String>()
    var busy = false
    val sequence = CaptureSequence({
        events.add("hide")
        if (busy) throw Rejected("not_ready", "overlay_busy")
    }, { events.add("restore") })
    val backend = object : DeviceBackend by device {
        override fun captureFrameWithTree(deadlineMs: Long) = sequence.run {
            events.add("capture")
            device.captureFrameWithTree(deadlineMs)
        }
    }
    val engine = McpEngine(backend, FakeRenderer(), clockMs = { now }, sleeper = { now += it })
    fun expect(vararg expected: String) {
        check(events == expected.toList()) { events }
        events.clear()
    }
    fun shot() = engine.executeTool("screenshot", JObj()).objOrNull("structuredContent")!!
    val first = shot()
    expect("hide", "capture", "restore")
    val crop = jObj("snapshot_id" to first.str("snapshot_id"), "region" to jArr(10, 10, 80, 80))
    check(engine.executeTool("screenshot", crop)["isError"] == false)
    expect()
    busy = true
    check(shot()["code"] == "not_ready")
    expect("hide", "restore")
    busy = false
    check(runCatching { sequence.run { throw Rejected("cancelled") } }.exceptionOrNull() is Rejected)
    expect("hide", "restore")
    check(shot().has("size"))
    expect("hide", "capture", "restore")
}

private fun checkLaunchHint() {
    val device = FakeDeviceBackend()
    val hint = "Check background launch permission."
    val backend = object : DeviceBackend by device {
        override fun dashboardFocused() = true
        override fun deviceMetadata() = device.deviceMetadata().copy(launchHint = hint)
    }
    var now = 0L
    val engine = McpEngine(backend, FakeRenderer(), clockMs = { now }, sleeper = { now += it })
    var protected = false
    val actions = HarnessAct(engine, true, { false }, { now += it }) { name, args ->
        if (protected && name == "screenshot") throw Rejected("protected_package")
        engine.executeTool(name, args)
    }
    fun open(name: String = "Calculator") = actions.execute("app", jObj("action" to "open", "name" to name))
        .objOrNull("structuredContent")!!
    device.ignoreOpen = true
    val unverified = open()
    check(unverified["code"] == "launch_unverified" && unverified["hint"] == hint)
    protected = true
    val blocked = open()
    check(blocked["code"] == "protected_package" && blocked["hint"] == hint)
    device.ignoreOpen = false
    val hidden = open()
    check(hidden["opened"] == "com.android.calculator2" && hidden["observation_error"] == "protected_package")
    check(hidden["retry"] == false && hidden["hint"] != hint)
    check(protectedHandover(hidden)!!.startsWith("目标应用已打开"))
    check(protectedHandover(jObj("code" to "secure_surface")) != null)
    check(protectedHandover(jObj("code" to "window_access_denied")) == null)
    check(protectedHandover(unverified) == null)
    val badBounds = HarnessAct(engine, true, { false }, { now += it }) { name, args ->
        if (name == "screenshot") throw Rejected("window_mismatch", "empty_root_bounds")
        engine.executeTool(name, args)
    }
    val blockedLaunch = badBounds.execute("app", jObj("action" to "open", "name" to "Demo App"))
        .objOrNull("structuredContent")!!
    check(blockedLaunch["opened"] == "com.example.demo")
    check(protectedHandover(blockedLaunch)!!.contains("有效区域"))
    val blockedRead = badBounds.execute(jObj("steps" to jArr())).objOrNull("structuredContent")!!
    check(protectedHandover(blockedRead)!!.contains("有效区域"))
    check(protectedHandover(jObj("code" to "window_mismatch", "error" to "window_mismatch (review_cancelled)")) == null)
    protected = false
    val confirmed = open()
    check(confirmed["opened"] == "com.android.calculator2" && !confirmed.has("hint"))
    device.blankTree = true
    device.transientTreeFailures = 3
    for ((pkg, name) in device.apps(now)) {
        val imageOnly = open(name)
        check(imageOnly["opened"] == pkg && imageOnly["ok"] == true && !imageOnly.has("ui"))
    }
    device.ignoreOpen = true
    val wrongApp = open("Demo App")
    check(wrongApp["code"] == "launch_unverified" && !wrongApp.has("opened"))
}

private fun checkHarnessAct() {
    val device = FakeDeviceBackend()
    var now = 100L
    val engine = McpEngine(device, FakeRenderer(), clockMs = { now }, sleeper = { now += it })
    val act = HarnessAct(engine, true, { false }, { now += it }) { name, args ->
        engine.executeTool(name, args)
    }
    fun run(vararg steps: JObj, opts: JObj = JObj()) =
        act.execute(jObj("steps" to jArr(*steps), "observe" to opts)).objOrNull("structuredContent")!!
    val none = jObj("mode" to "none")
    val first = run()
    check(!first.has("stable") && !first.has("waited_ms") && device.captures == 1 && now == 100L)
    check("snapshot_id" !in first.toString() && "norm1000" !in first.toString())
    check(run(jObj("tap" to "T01"), jObj("tap" to "T02"))["completed"] == 2)
    check(device.recorded == listOf("tap:540,180,80", "tap:910,350,80"))
    device.recorded.clear()
    check(run(jObj("tap" to "T01"), jObj("type" to "hi"), opts = none)["completed"] == 2)
    check(device.recorded == listOf("tap:540,180,80", "input:hi"))
    check(run(jObj("tap" to jArr(20, 30)))["ok"] == false)
    check(run(opts = jObj("wait" to 0))["ok"] == false)
    run(jObj("wait" to 0))
    val cropped = run(opts = jObj("region" to jArr(0, 0, 173, 192)))
    check(cropped["ok"] == true)
    check(run(jObj("tap" to jArr(120,130)), opts = none)["ok"] == true)
    check(device.recorded.last() == "tap:225,244,80")
    val beforeFailure = now
    val partial = run(jObj("tap" to "安装"), jObj("tap" to "missing"), jObj("key" to "home"))
    check(now == beforeFailure && partial.has("size"))
    check(partial["completed"] == 1 && partial["failed_step"] == 2 && partial["ok"] == false)
    check(device.recorded.last() == "tap:910,350,80")
    device.animate = true
    fun expectDelay(ms: Int, vararg steps: JObj) {
        val before = now
        val captures = device.captures
        val out = run(*steps)
        check(out["ok"] == true && !out.has("stable") && !out.has("waited_ms")) { out }
        check(now - before == ms.toLong() && device.captures == captures + 1) { steps.toList() }
    }
    val tap = jObj("tap" to jArr(20, 30))
    val swipe = jObj("swipe" to jArr(20, 30, 100, 200))
    expectDelay(0)
    expectDelay(0, jObj("find" to "安装"))
    expectDelay(100, tap, jObj("type" to "test"))
    expectDelay(150, jObj("hold" to jArr(20,30)))
    expectDelay(200, swipe, tap)
    expectDelay(200, jObj("double" to jArr(20,30)))
    expectDelay(200, jObj("drag" to jArr(20,30,100,200)))
    expectDelay(250, jObj("parallel" to jArr(tap, swipe)))
    expectDelay(300, swipe)
    expectDelay(250, jObj("key" to "back"))
    for (key in listOf("recent", "notifications", "quick_settings", "home")) {
        expectDelay(300, jObj("key" to key))
    }
    expectDelay(0, tap, jObj("wait" to 0))
    expectDelay(350, tap, jObj("wait" to 350))
    expectDelay(500, tap, jObj("wait" to 300), tap)
    expectDelay(60000, jObj("wait" to 60000))
    val cancelAt = now + 200
    val cancelled = engine.Session().call("act", jObj("steps" to jArr(jObj("wait" to 60000), tap))) { now >= cancelAt }
    check(cancelled.objOrNull("structuredContent")!!["code"] == "cancelled" && now == cancelAt)
    device.animate = false
    val launchStart = now
    check(act.execute("app", jObj("action" to "open", "name" to "Demo App"))["isError"] == false)
    check(now - launchStart == 600L)
    check(run(jObj("tap" to "安装"), opts = none)["completed"] == 1)
    device.xml = """<hierarchy>
        <node class="android.widget.RelativeLayout" content-desc="PigBot, 2条未读" clickable="true" bounds="[0,100][1000,300]"/>
        <node class="android.widget.Button" content-desc="取消发送" clickable="true" bounds="[0,500][100,600]"/>
    </hierarchy>"""
    val before = device.treeCount
    check(run(jObj("tap" to "PigBot"), opts = none)["ok"] == true)
    check(device.treeCount == before + 1)
    check(device.recorded.last() == "tap:500,200,80")
    val count = device.recorded.size
    check(run(jObj("tap" to "发送"), opts = none)["ok"] == false)
    check(device.treeCount == before + 2)
    check(run(jObj("tap" to jObj("label" to "PigBot")), opts = none)["ok"] == false)
    check(device.recorded.size == count)
}

private fun checkSnapshotRetirement() {
    val started = java.util.concurrent.CountDownLatch(1)
    val resume = java.util.concurrent.CountDownLatch(1)
    val device = FakeDeviceBackend()
    val backend = object : DeviceBackend by device {
        override fun captureFrameWithTree(deadlineMs: Long): CapturedFrame {
            started.countDown()
            check(resume.await(5, java.util.concurrent.TimeUnit.SECONDS))
            return device.captureFrameWithTree(deadlineMs)
        }
    }
    val engine = McpEngine(backend, FakeRenderer())
    val worker = java.util.concurrent.Executors.newFixedThreadPool(2)
    try {
        val shot = worker.submit<JObj> { engine.executeTool("screenshot", JObj()) }
        check(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
        worker.submit { engine.clearSnapshots() }.get(2, java.util.concurrent.TimeUnit.SECONDS)
        resume.countDown()
        val oldId = shot.get().objOrNull("structuredContent")!!.str("snapshot_id")
        val click = engine.executeTool("click", jObj("snapshot_id" to oldId, "x" to 10, "y" to 10))
        check(click.objOrNull("structuredContent")!!["code"] == "unknown_or_expired_snapshot")
        check(device.recorded.isEmpty())
    } finally {
        resume.countDown()
        worker.shutdownNow()
    }
}

private fun checkStreamNegotiation() {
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
        val result = MiniHarness(McpEngine(FakeDeviceBackend(), FakeRenderer()), cfg).run("demo")
        check(result.ok && options == listOf(true, false, false))
    } finally {
        server.stop(0)
    }
}

private fun checkResponsesApi() {
    val device = FakeDeviceBackend()
    val engine = McpEngine(device, FakeRenderer(), sleeper = {})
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
        check(requests.size == 6 && device.recorded.size == 1 && device.captures == 4)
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

private fun checkSharedMemory() {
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
    val engine = McpEngine(device, FakeRenderer(), sleeper = {})
    val external = engine.Session()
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

internal fun checkStandaloneMcp() {
    checkSharedMemory()
    checkSnapshotRetirement()
    checkStreamNegotiation()
    checkResponsesApi()
    checkCaptureSequence()
    checkLaunchHint()
    checkHarnessAct()
    checkBatchAndZoom()
    checkGestureArguments()
    checkSingleObservation()
    checkVisualFeedback()
    // 1. JsonCodec round-trip & strictness
    val parsed = JsonCodec.parseObject("""{"a":1,"b":true,"c":"你好\n\"x\"","d":[1,2.5,null]}""")
    check(parsed.intOrNull("a") == 1 && parsed.boolOrNull("b") == true && parsed.str("c") == "你好\n\"x\"")
    check(JsonCodec.parseObject(JsonCodec.stringify(parsed)).str("c") == "你好\n\"x\"")
    check(runCatching { JsonCodec.parse("""{"a":1} trailing""") }.isFailure)

    // 2. UiEngine redaction, compact summary, label_contains, parseBounds
    val backend = FakeDeviceBackend()
    val tree = TestHierarchy.parseHierarchy(backend.xml)
    check(TestHierarchy.parseBounds("[-10,20][300,400]") == Box(-10, 20, 300, 400))
    check(TestHierarchy.parseBounds("") == Box(0, 0, 0, 0))
    val summary = UiEngine.summary("com.example.demo", ".MainActivity", null, tree.root)
    val targets = summary.arrOrNull("targets")!!
    check(targets.size == 3)
    val pwdTarget = targets[2] as JObj
    check(!pwdTarget.has("text") && !pwdTarget.has("description"))
    val foundInstall = UiEngine.match(tree, SelectorSpec(labelContains = "安装"))
    check(foundInstall.size == 1 && foundInstall[0].bounds.centerX == 910 && foundInstall[0].bounds.centerY == 350)
    check(runCatching { TestHierarchy.parseHierarchy("<!DOCTYPE foo><hierarchy/>") }.isFailure)

    // 3. Vision contours & proposals (T + V) & zero-area password regression
    val renderer = FakeRenderer()
    val img = backend.capturePixelImage(0).first
    val boxes = UiEngine.controls(tree.root, img.width, img.height)
    val proposals = Vision.propose(img, Box(0, 0, img.width, img.height), boxes)
    check(proposals.any { it.kind == "T" })
    check(proposals.any { it.kind == "V" })
    val form = TestHierarchy.parseHierarchy("""<hierarchy>
        <node editable="true" bounds="[5,10][150,60]"/>
        <node clickable="true" visible-to-user="false" bounds="[5,60][150,110]"/>
        <node password="true" clickable="true" bounds="[5,110][150,160]"/>
        <node password="true" bounds="[0,0][0,0]"/>
        <node clickable="true" bounds="[5,160][150,210]"><node text="Next" bounds="[20,170][120,195]"/></node>
    </hierarchy>""")
    val formTargets = UiEngine.controls(form.root, img.width, img.height)
    check(formTargets.size == 2 && formTargets[0].box.top == 10)
    check(formTargets[1].item.str("description") == "Next")
    var nowMs = 0L
    val store = SnapshotStore(FakeRenderer(), clockMs = { nowMs })
    val source = object : SnapshotSource {
        override fun displayState() = DisplayState(0, "test")
        override fun currentActivity() = "Main"
        override fun windowSize() = img.width to img.height
        override fun captureFrame(withTree: Boolean) =
            CapturedFrame(img.copy(), DeviceInfoSnapshot("T", 31, img.width, img.height, 0, true, "test", "Main", "balanced"), if (withTree) form else null)
        override fun dumpHierarchy() = form
    }
    // Zero-area hidden password node must not abort screenshot capture
    val oldId = store.screenshot(source).meta.str("snapshot_id")
    nowMs = SnapshotStore.TTL_MS - 1
    val childId = store.screenshot(source, snapshotId = oldId, annotateView = true).meta.str("snapshot_id")
    check(store.get(childId).frame === store.get(oldId).frame)
    nowMs++
    check(runCatching { store.get(childId) }.exceptionOrNull() is VisionError)
    // 4. ApiKeyManager
    val keys = ApiKeyManager()
    val k1 = keys.create("dsh")
    val k2 = keys.create("claude")
    check(k1.token.startsWith("mn_") && keys.verify(k1.token)?.id == k1.id)
    check(keys.verify("mn_wrong") == null)
    check(keys.revoke(k2.id) && keys.verify(k2.token) == null)

    checkFrameRegressions()
    checkExecutionPaths()
    checkRollingHistory()
    checkInlineObservations()
    // 5. Internal operations and public tool contract
    val engine = McpEngine(backend, renderer, sleeper = {})

    fun callTool(name: String, args: JObj = JObj()): JObj = engine.executeTool(name, args)
    val (listResp, _) = engine.handleJsonRpc("""{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""")
    val toolList = JsonCodec.parseObject(listResp!!).objOrNull("result")!!.arrOrNull("tools")!!
    check(toolList.items.map { (it as JObj).str("name") } == listOf("act", "app", "device", "ask_user", "memory"))
    val old = engine.handleJsonRpc("""{"jsonrpc":"2.0","id":10,"method":"tools/call","params":{"name":"click","arguments":{"x":100,"y":100}}}""")
    check(!old.third && "unknown_tool" in old.first!!)

    // preflight & compact ui_tree
    val (preflightText, preflightPkg) = engine.preflight()
    check(preflightPkg == "com.example.demo" && preflightText.contains("policy=balanced") && preflightText.contains("Search Notes"))
    val compactUi = callTool("ui_tree", JObj()).objOrNull("structuredContent")!!
    check(compactUi.arrOrNull("targets")!!.size == 3)

    // find
    val findRes = callTool("find", jObj("selector" to jObj("label_contains" to "搜索")))
    check(findRes.objOrNull("structuredContent")!!.arrOrNull("result")!!.size == 1)

    // Two accessible controls trigger labels. Reusing the frame keeps its pixels, IDs and tree.
    fun screen(args: JObj = JObj()) = callTool("screenshot", args).objOrNull("structuredContent")!!
    val readsBefore = backend.reads
    val original = screen()
    check(backend.reads == readsBefore)
    val originalId = original.str("snapshot_id")
    val list = original.objOrNull("ui")!!.arrOrNull("targets")!!
    check(original.has("labels") && renderer.lastRuler == Box(0, 0, 576, 1280) && !original.toString().contains("secret123"))
    check((list[0] as JObj).str("target_id") == "T01")
    check((list[1] as JObj).str("target_id") == "T02")
    check(!(list[2] as JObj).has("target_id"))
    val reads = backend.reads
    val captures = backend.captures
    val beforeChange = backend.xml
    backend.xml = beforeChange.replace("安装", "已有更新")
    val marked = screen(jObj("snapshot_id" to originalId, "annotate" to true))
    check(marked.objOrNull("labels")!!.keys().containsAll(listOf("T01", "T02", "V01")))
    check(marked.objOrNull("ui").toString() == original.objOrNull("ui").toString())
    val zoom = screen(jObj("snapshot_id" to originalId, "region" to "T02", "annotate" to true))
    check(zoom.objOrNull("labels")!!.has("T02") && !zoom.objOrNull("labels")!!.has("T01"))
    val tile = screen(jObj("snapshot_id" to originalId, "region" to "R05"))
    check(tile.arrOrNull("source").toString() == "[360,800,720,1600]")
    check(backend.captures == captures && backend.reads == reads)
    val ref = jObj("snapshot_id" to originalId, "target_id" to "T02")
    check(callTool("click", ref).objOrNull("structuredContent")!!.str("code") == "control_changed")
    backend.xml = beforeChange
    check(callTool("click", ref).boolOrNull("isError") == false)
    val afterTap = screen()
    check(backend.recorded.last().startsWith("tap:910,350,") && afterTap.has("ui") && afterTap.has("labels"))
    check(callTool("click", ref).boolOrNull("isError") == true)

    backend.xml = """<hierarchy><node text="caption" bounds="[1,1][40,40]"/><node clickable="true" enabled="false" bounds="[1,1][40,40]"/></hierarchy>"""
    check(screen().has("labels"))
    check(screen(jObj("annotate" to true)).objOrNull("labels")!!.has("V01"))
    check(!screen(jObj("annotate" to false)).has("labels"))
    val icon = """<node class="android.widget.ImageView" clickable="true" bounds="[40,40][120,120]"/>"""
    val back = """<node content-desc="返回" clickable="true" bounds="[800,40][920,120]"/>"""
    backend.xml = "<hierarchy>$icon$back</hierarchy>"
    val sparse = screen()
    check(sparse.has("labels"))
    val labeled = screen(jObj("snapshot_id" to sparse.str("snapshot_id"), "annotate" to true))
    check(labeled.objOrNull("labels")!!.keys().containsAll(listOf("T01", "T02", "V01")))
    check(renderer.jpegQuality == 80)
    check(!screen(jObj("annotate" to false)).has("labels"))
    check(screen().arrOrNull("size").toString() == "[576,1280]")
    for (type in listOf("android.view.SurfaceView", "android.webkit.WebView")) {
        backend.xml = """<hierarchy><node class="$type" bounds="[0,0][1080,2400]"/>$back</hierarchy>"""
        val game = screen()
        check(game.has("labels") && game.arrOrNull("size").toString() == "[576,1280]")
        check(renderer.jpegQuality == 80)
        val closeup = screen(jObj("snapshot_id" to game.str("snapshot_id"), "region" to "R01"))
        check(renderer.lastRuler != null && renderer.jpegQuality == 80)
        check(closeup.has("screen_size"))
        check(!screen(jObj("annotate" to false)).has("labels") && renderer.lastRuler != null)
        check(screen(jObj("ruler" to false)).has("labels") && renderer.lastRuler == null)
        check(callTool("click", jObj("x" to 300, "y" to 600)).boolOrNull("isError") == false)
        val clean = screen()
        check(clean.has("tap_marked") && clean.has("labels") && 0xffff2d95.toInt() in renderer.encoded.pixels)
        check(callTool("click", jObj("x" to 300, "y" to 600)).boolOrNull("isError") == false)
        val markedGame = screen(jObj("annotate" to true))
        check(markedGame.objOrNull("labels")!!.has("V01") && 0xffff2d95.toInt() in renderer.encoded.pixels)
    }
    backend.xml = "<hierarchy>$icon</hierarchy>".replace("120,120", "900,700")
    check(screen().has("labels"))
    backend.xml = "<hierarchy>$back</hierarchy>".replace("返回", "计算")
    check(screen().has("labels") && renderer.jpegQuality == 80)
    backend.xml = """<hierarchy><node clickable="true" bounds="[0,0][900,800]">
        <node text="套餐" bounds="[10,10][80,60]"/><node text="套餐" bounds="[10,60][80,110]"/>
        <node password="true" text="secret" bounds="[10,110][80,160]"/>
        <node text="隐藏" visible-to-user="false" bounds="[10,160][80,210]"/>
        <node text="双人份" bounds="[10,210][80,260]"/><node content-desc="￥39.80" bounds="[10,260][80,310]"/>
        <node text="售罄" bounds="[10,310][80,360]"/><node text="其他" bounds="[10,360][80,410]"/>
        </node></hierarchy>"""
    val card = screen().objOrNull("ui")!!.arrOrNull("targets")!![0] as JObj
    check(card.str("description") == "套餐 | 双人份 | ￥39.80 | 售罄") { card.toString() }
    backend.xml = (0 until 90).joinToString("", "<hierarchy>", "</hierarchy>") {
        """<node clickable="true" text="action $it" bounds="[10,${it*24}][300,${it*24+20}]"/>"""
    }
    val dense = screen()
    check(!dense.has("labels") && dense.objOrNull("ui")!!.arrOrNull("targets")!!.size == 80)
    check(renderer.lastRuler == Box(0, 0, 576, 1280) && renderer.jpegQuality == 80)
    val small = jObj("snapshot_id" to dense.str("snapshot_id"), "region" to jArr(0, 0, 200, 25))
    val detail = screen(small)
    check(detail.has("labels") && renderer.lastRuler == Box(0, 0, 200, 25))
    val hidden = screen(small.copy().put("ruler", false).put("annotate", false))
    check(!hidden.has("labels") && renderer.lastRuler == null && hidden["region"].toString() == detail["region"].toString())
    val denseLabels = screen(jObj("snapshot_id" to dense.str("snapshot_id"), "annotate" to true)).objOrNull("labels")!!
    check(denseLabels.size() <= Vision.LIMIT && denseLabels.keys().all { it.startsWith("T") })
    backend.xml = beforeChange

    // screenshot with annotate + click by target_id + selector
    val shot = callTool("screenshot", jObj("annotate" to true))
    val shotMeta = shot.objOrNull("structuredContent")!!
    val sid = shotMeta.str("snapshot_id")
    val labels = shotMeta.objOrNull("labels")!!
    val firstT = labels.keys().first { it.startsWith("T") }
    val clickT = callTool("click", jObj("snapshot_id" to sid, "target_id" to firstT))
    check(clickT.boolOrNull("isError") == false)
    check(callTool("click", jObj("selector" to jObj("label" to "安装"))).boolOrNull("isError") == false)

    // swipe direction & slowTail
    check(callTool("swipe", jObj("direction" to "up")).boolOrNull("isError") == false)
    val up = backend.swipes.last()
    check(up.holdMs == 120 && up.duration == 500)
    check(up.slowTail() == TouchStroke(up.endX, up.endY + 1, up.endX, up.endY, 120))
    check(TouchStroke(50, 10, 10, 50, 300, holdMs = 150).slowTail() == TouchStroke(11, 49, 10, 50, 150))
    check(TouchStroke(0, 0, 1, 0, 300, holdMs = 120).slowTail() == null)

    // input_text
    val inp = callTool("input_text", jObj("text" to "hello"))
    check(inp.boolOrNull("isError") == false && inp.objOrNull("structuredContent")!!.str("method") == "accessibility")

    // app open
    check(callTool("app", jObj("action" to "open", "name" to "Calculator")).boolOrNull("isError") == false)
    check(backend.currentPkg == "com.android.calculator2")

    // key
    check(callTool("key", jObj("key" to "home")).boolOrNull("isError") == false)
    check(backend.currentPkg == "com.android.launcher3")

    // Unknown argument rejection
    val badArg = callTool("key", jObj("key" to "home", "bogus" to 1))
    check(badArg.boolOrNull("isError") == true)

    // 6. Real loopback HTTP Server test (auth, initialize, tools/list, tools/call, /health, 405, 401)
    val server = McpHttpServer(
        bindHost = "127.0.0.1",
        port = 0,
        keys = keys,
        engine = engine,
        healthSupplier = { jObj("ok" to true, "server" to "manoe-standalone") }
    )
    server.start()
    try {
        val base = "http://127.0.0.1:${server.boundPort}"
        val (hCode, hBody) = postHttp("$base/health", "", method = "GET")
        check(hCode == 200 && hBody.contains("manoe-standalone"))

        val (getMcpCode, _) = postHttp("$base/mcp", "", token = k1.token, method = "GET")
        check(getMcpCode == 405)

        val initReq = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}"""
        val (noAuthCode, _) = postHttp("$base/mcp", initReq)
        check(noAuthCode == 401)

        val (initCode, initBody) = postHttp("$base/mcp", initReq, token = k1.token)
        check(initCode == 200 && initBody.contains("\"protocolVersion\":\"2025-03-26\""))

        val (notifCode, _) = postHttp("$base/mcp", """{"jsonrpc":"2.0","method":"notifications/initialized"}""", token = k1.token)
        check(notifCode == 202)

        val callReq = """{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"act","arguments":{"steps":[],"observe":{"mode":"ui"}}}}"""
        val (callCode, callBody) = postHttp("$base/mcp", callReq, token = k1.token)
        check(callCode == 200 && callBody.contains("\"completed\":0"))
    } finally {
        server.stop()
    }

    // 7. MiniHarness multi-turn tool-calling test against mock OpenAI HTTP server
    val llmTurn = AtomicInteger(0)
    val mockLlm = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val mockThread = Thread {
        repeat(2) {
            val sock = mockLlm.accept()
            sock.use { s ->
                val inp = BufferedInputStream(s.getInputStream())
                val headerBuf = ByteArrayOutputStream()
                var prev = 0
                var len = 0
                while (true) {
                    val b = inp.read()
                    if (b < 0) break
                    headerBuf.write(b)
                    val cur = headerBuf.toString("ISO-8859-1")
                    if (cur.endsWith("\r\n\r\n")) {
                        for (line in cur.split("\r\n")) {
                            if (line.lowercase().startsWith("content-length:")) {
                                len = line.substringAfter(':').trim().toInt()
                            }
                        }
                        break
                    }
                    prev = b
                }
                val reqBytes = ByteArray(len)
                var off = 0
                while (off < len) {
                    val n = inp.read(reqBytes, off, len - off)
                    if (n < 0) break
                    off += n
                }
                val reqStr = String(reqBytes, Charsets.UTF_8)
                val turn = llmTurn.incrementAndGet()
                val replyBody = if (turn == 1) {
                    check(reqStr.contains("\"tools\""))
                    """{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function","function":{"name":"act","arguments":"{\"steps\":[{\"wait\":0}],\"observe\":{\"annotate\":true}}"}}]}}]}"""
                } else {
                    check(reqStr.contains("data:image/jpeg;base64,"))
                    check(reqStr.contains("T02 [Button]") && reqStr.contains("安装"))
                    """{"choices":[{"message":{"role":"assistant","content":"屏幕检查完成，一切正常。"}}]}"""
                }
                val bytes = replyBody.toByteArray(Charsets.UTF_8)
                val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                s.getOutputStream().write(hdr.toByteArray(Charsets.ISO_8859_1))
                s.getOutputStream().write(bytes)
                s.getOutputStream().flush()
            }
        }
    }.apply { isDaemon = true }
    mockThread.start()
    try {
        // Verify default maxSteps = 0 (unlimited) runs cleanly until completion
        check(LlmConfig().maxSteps == 0)
        val harness = MiniHarness(
            engine = engine,
            config = LlmConfig(protocol = LlmProtocol.CHAT,
                baseUrl = "http://127.0.0.1:${mockLlm.localPort}/v1",
                apiKey = "sk-test",
                model = "mock-vl",
                vision = true,
                maxSteps = 0,
                contextWindow = 128_000
            )
        )
        val res = harness.run("帮我看一眼当前屏幕")
        check(res.ok && res.stepsUsed == 2 && res.finalText.contains("一切正常"))
    } finally {
        runCatching { mockLlm.close() }
    }

    // 8. ThoughtSummarizer paragraph-opening extraction & SSE streaming MiniHarness + VisualEvent test
    check(
        ThoughtSummarizer.extractOpeningSnippet(
            "第一步先看屏幕。\n\n**点击计算器按钮**\n准备点击数字 3 和 6，然后按乘号完成运算。这里还有非常非常长的补充分析内容，用来验证超长段落会自动在第一句句号处优雅截断，不会在浮窗里占满整个屏幕。"
        ) == "点击计算器按钮 准备点击数字 3 和 6，然后按乘号完成运算。"
    )
    check(
        ThoughtSummarizer.extractOpeningSnippet("### Checking settings\n- Open Wi-Fi panel first.") ==
            "Checking settings Open Wi-Fi panel first."
    )

    val visualEvents = ArrayList<VisualEvent>()
    val visualEngine = McpEngine(
        backend = backend,
        renderer = FakeRenderer(),
        clockMs = { 1_700_000_000_000L },
        sleeper = {},
        onVisualEvent = { visualEvents.add(it) }
    )
    val thoughtEvents = ArrayList<Pair<Int, String>>()
    val sseTurn = AtomicInteger(0)
    val sseServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val sseThread = Thread {
        repeat(2) {
            val sock = sseServer.accept()
            sock.use { s ->
                val inp = BufferedInputStream(s.getInputStream())
                val headerBuf = ByteArrayOutputStream()
                var len = 0
                while (true) {
                    val b = inp.read()
                    if (b < 0) break
                    headerBuf.write(b)
                    val cur = headerBuf.toString("ISO-8859-1")
                    if (cur.endsWith("\r\n\r\n")) {
                        for (line in cur.split("\r\n")) {
                            if (line.lowercase().startsWith("content-length:")) {
                                len = line.substringAfter(':').trim().toInt()
                            }
                        }
                        break
                    }
                }
                val reqBytes = ByteArray(len)
                var off = 0
                while (off < len) {
                    val n = inp.read(reqBytes, off, len - off)
                    if (n < 0) break
                    off += n
                }
                val turn = sseTurn.incrementAndGet()
                val sseBody = if (turn == 1) {
                    listOf(
                        """data: {"choices":[{"delta":{"reasoning_content":"**定位搜索按钮**\n先点击搜索框"}}]}""",
                        """data: {"choices":[{"delta":{"reasoning_content":"准备输入关键词。"}}]}""",
                        """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_sse_1","type":"function","function":{"name":"act","arguments":"{\"steps\":[{\"tap\":\"安"}}]}}]}""",
                        """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"装\"}]}"}}]}}]}""",
                        "data: [DONE]"
                    ).joinToString("\n\n") + "\n\n"
                } else {
                    listOf(
                        """data: {"choices":[{"delta":{"content":"已点击搜索按钮，操作完成。"}}]}""",
                        "data: [DONE]"
                    ).joinToString("\n\n") + "\n\n"
                }
                val bytes = sseBody.toByteArray(Charsets.UTF_8)
                val hdr = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                s.getOutputStream().write(hdr.toByteArray(Charsets.ISO_8859_1))
                s.getOutputStream().write(bytes)
                s.getOutputStream().flush()
            }
        }
    }.apply { isDaemon = true }
    sseThread.start()
    try {
        val sseHarness = MiniHarness(
            engine = visualEngine,
            config = LlmConfig(protocol = LlmProtocol.CHAT,
                baseUrl = "http://127.0.0.1:${sseServer.localPort}/v1",
                apiKey = "sk-sse",
                model = "mock-r1",
                vision = false,
                maxSteps = 0,
                contextWindow = 128_000
            ),
            onThought = { step, snippet -> thoughtEvents.add(step to snippet) }
        )
        val sseRes = sseHarness.run("点击搜索")
        check(sseRes.ok && sseRes.stepsUsed == 2 && sseRes.finalText.contains("操作完成"))
        check(thoughtEvents.any { it.first == 1 && it.second.contains("定位搜索按钮") })
        val tapEv = visualEvents.filterIsInstance<VisualEvent.Tap>().firstOrNull()
        check(tapEv != null && tapEv.label == "安装" && tapEv.box != null)
    } finally {
        runCatching { sseServer.close() }
    }

    // 9. ModelContextResolver + dynamic ContextCompactor (1M vs 128K + real usage.prompt_tokens) tests
    check(ModelContextResolver.parseWindowInput("1M") == 1_000_000)
    check(ModelContextResolver.parseWindowInput("128k") == 128_000)
    check(ModelContextResolver.parseWindowInput("200000") == 200_000)
    check(ModelContextResolver.parseWindowInput("") == 0 && ModelContextResolver.parseWindowInput("0") == 0)
    check(ModelContextResolver.parseWindowInput("abc") == 0)
    check(ModelContextResolver.formatTokens(1_000_000) == "1M")
    check(ModelContextResolver.formatTokens(128_000) == "128K")
    check(ModelContextResolver.guessByModelName("gemini-2.5-pro") == 1_000_000)
    check(ModelContextResolver.guessByModelName("gpt-5") == 1_000_000)
    check(ModelContextResolver.guessByModelName("claude-sonnet-4") == 200_000)
    check(ModelContextResolver.guessByModelName("deepseek-chat") == 128_000)
    check(ModelContextResolver.extractLimitFromError("This model's maximum context length is 32768 tokens.") == 32_768)

    val ctxMsgs = ArrayList<JObj>()
    ctxMsgs.add(jObj("role" to "system", "content" to "sys"))
    ctxMsgs.add(jObj("role" to "user", "content" to "goal"))
    for (i in 1..13) {
        ctxMsgs.add(jObj("role" to "assistant", "content" to null, "tool_calls" to jArr(jObj("id" to "tc_$i", "type" to "function", "function" to jObj("name" to "ui_tree", "arguments" to "{}")))))
        val header = jObj("package" to "pkg", "activity" to "Main", "ok" to false, "code" to "changed")
        ctxMsgs.add(jObj("role" to "tool", "tool_call_id" to "tc_$i", "content" to "$header\nFirst" + "x".repeat(1300) + "Last"))
        ctxMsgs.add(jObj("role" to "user", "content" to jArr(jObj("type" to "image_url", "image_url" to jObj("url" to "data:image/jpeg;base64,AAA")))))
    }
    // Neither image nor message counts should invalidate an unchanged prefix below the token threshold.
    val prefix = JsonCodec.stringify(jArrFromList(ctxMsgs))
    check(!ContextCompactor.compactIfNeeded(ctxMsgs, 1_000_000, 50_000, ctxMsgs.size))
    check(!ContextCompactor.compactIfNeeded(ctxMsgs, 128_000))
    check(!ContextCompactor.compactIfNeeded(ctxMsgs, 128_000, 95_999, ctxMsgs.size, estimatedToolTokens = 2_000))
    check(JsonCodec.stringify(jArrFromList(ctxMsgs)) == prefix)
    val compacted = ArrayList(ctxMsgs)
    check(ContextCompactor.compactIfNeeded(compacted, 128000, 96000, compacted.size,
        turn = TurnContext("goal", 1), summarize = { error("folding should suffice") }))
    check(compacted.size == ctxMsgs.size)
    val manyShort = ArrayList(ctxMsgs.take(2))
    repeat(125) {
        manyShort.add(jObj("role" to "assistant", "content" to "ok"))
        manyShort.add(jObj("role" to "user", "content" to "next"))
    }
    check(!ContextCompactor.compactIfNeeded(manyShort, 1_000_000))
    check(!ContextCompactor.compactIfNeeded(manyShort, 1_000_000, 749_999, manyShort.size))
    check(manyShort.size == 252)

    // Count only the unsent suffix on top of usage. Estimate tools and reasoning when usage is unavailable.
    val delta = jObj("role" to "assistant", "content" to null, "reasoning_content" to "x".repeat(100))
    val withDelta = ctxMsgs + delta
    check(ContextCompactor.effectiveTokens(withDelta, 95_952, ctxMsgs.size, 2_000) == 96_000)
    check(ContextCompactor.shouldCompact(withDelta, 128_000, 95_952, ctxMsgs.size))
    check(ContextCompactor.effectiveTokens(listOf(delta), estimatedToolTokens = 2_000) == 2_048)
    check(ContextCompactor.shouldCompact(listOf(delta), 4_096, estimatedToolTokens = 3_024))
    val forced = ArrayList(ctxMsgs)
    check(ContextCompactor.compactIfNeeded(forced, 1_000_000, force = true))
    check(ContextCompactor.countInlineImages(forced) == ContextCompactor.KEEP_LATEST_IMAGES)
    // At exactly 75% of a 128K window, compact the older images and long tool results.
    check(ContextCompactor.compactIfNeeded(ctxMsgs, 128_000, 96_000, ctxMsgs.size))
    check(ContextCompactor.countInlineImages(ctxMsgs) == ContextCompactor.KEEP_LATEST_IMAGES)
    val compactedFirstTool = ctxMsgs.first { it.strOrNull("role") == "tool" }.strOrNull("content").orEmpty()
    for (part in listOf("Folded ui_tree", "pkg", "Main", "false", "changed", "First", "Last"))
        check(part in compactedFirstTool)
    check(ctxMsgs.count { it["role"] == "tool" && it.str("content").length > 1200 } == 10)
    // Immediately after sweep, below threshold again so subsequent turns stay cache-hot!
    check(!ContextCompactor.compactIfNeeded(ctxMsgs, contextWindow = 128_000))

    // 10. MiniHarness: live /v1/models auto-probe + preflight context + HTTP 429 retry + ask_user handover w/ reply + user pause w/ steering reply
    ModelContextResolver.clearCache()
    val advReqs = ArrayList<String>()
    val advTurn = AtomicInteger(0)
    val modelsProbed = AtomicInteger(0)
    val advServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val advThread = Thread {
        while (!advServer.isClosed) {
            val sock = try { advServer.accept() } catch (_: Exception) { break }
            sock.use { s ->
                val inp = BufferedInputStream(s.getInputStream())
                val headerBuf = ByteArrayOutputStream()
                var len = 0
                var firstLine = ""
                while (true) {
                    val b = inp.read()
                    if (b < 0) break
                    headerBuf.write(b)
                    val cur = headerBuf.toString("ISO-8859-1")
                    if (cur.endsWith("\r\n\r\n")) {
                        val lines = cur.split("\r\n")
                        firstLine = lines.firstOrNull().orEmpty()
                        for (line in lines) {
                            if (line.lowercase().startsWith("content-length:")) {
                                len = line.substringAfter(':').trim().toInt()
                            }
                        }
                        break
                    }
                }
                if (firstLine.startsWith("GET ") && firstLine.contains("/models")) {
                    modelsProbed.incrementAndGet()
                    val mBody = """{"data":[{"id":"mock-adv","context_length":1048576}]}""".toByteArray(Charsets.UTF_8)
                    val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${mBody.size}\r\nConnection: close\r\n\r\n"
                    s.getOutputStream().write(hdr.toByteArray(Charsets.ISO_8859_1))
                    s.getOutputStream().write(mBody)
                    s.getOutputStream().flush()
                    return@use
                }
                val reqBytes = ByteArray(len)
                var off = 0
                while (off < len) {
                    val n = inp.read(reqBytes, off, len - off)
                    if (n < 0) break
                    off += n
                }
                val reqStr = String(reqBytes, Charsets.UTF_8)
                advReqs.add(reqStr)
                val callNo = advTurn.incrementAndGet()
                val (statusLine, bodyStr) = when (callNo) {
                    1 -> "HTTP/1.1 429 Too Many Requests" to """{"error":{"message":"rate limited"}}"""
                    2 -> "HTTP/1.1 200 OK" to """{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[
                        {"id":"c_ask","type":"function","function":{"name":"ask_user","arguments":"{\"message\":\"请输入验证码\"}"}},
                        {"id":"c_home","type":"function","function":{"name":"act","arguments":"{\"steps\":[{\"key\":\"home\"}]}"}},
                        {"id":"c_back","type":"function","function":{"name":"act","arguments":"{\"steps\":[{\"key\":\"back\"}]}"}}
                    ]}}],"usage":{"prompt_tokens":1200}}"""
                    3 -> "HTTP/1.1 200 OK" to """{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[{"id":"c_skip","type":"function","function":{"name":"act","arguments":"{\"steps\":[{\"tap\":\"安装\"}]}"}}]}}],"usage":{"prompt_tokens":1500}}"""
                    else -> "HTTP/1.1 200 OK" to """{"choices":[{"message":{"role":"assistant","content":"已按你的补充指令直接结束。"}}],"usage":{"prompt_tokens":1800}}"""
                }
                val bytes = bodyStr.toByteArray(Charsets.UTF_8)
                val hdr = "$statusLine\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                s.getOutputStream().write(hdr.toByteArray(Charsets.ISO_8859_1))
                s.getOutputStream().write(bytes)
                s.getOutputStream().flush()
            }
        }
    }.apply { isDaemon = true }
    advThread.start()
    try {
        lateinit var advHarness: MiniHarness
        val pauseEvents = ArrayList<Pair<Boolean, String>>()
        val actionsBefore = backend.recorded.toList()
        val advCfg = LlmConfig(protocol = LlmProtocol.CHAT,
            baseUrl = "http://127.0.0.1:${advServer.localPort}/v1",
            apiKey = "sk-adv",
            model = "mock-adv",
            vision = false,
            maxSteps = 0,
            contextWindow = 0 // Auto-probe from /v1/models!
        )
        // Confirm async /v1/models probe resolves 1,048,576 and caches it
        val probeLatch = java.util.concurrent.CountDownLatch(1)
        var probedWin = 0
        ModelContextResolver.resolveFastAndProbeAsync(advCfg) { w ->
            probedWin = w
            probeLatch.countDown()
        }
        check(probeLatch.await(3, java.util.concurrent.TimeUnit.SECONDS))
        check(probedWin == 1_048_576 && modelsProbed.get() == 1)
        val (cachedWin, cachedSrc) = ModelContextResolver.resolveFastAndProbeAsync(advCfg) {}
        check(cachedWin == 1_048_576 && cachedSrc == "api")
        advHarness = MiniHarness(
            engine = engine,
            config = advCfg,
            onProgress = { entry ->
                if (entry.step == 2 && entry.kind == "think") {
                    advHarness.requestPause()
                }
            },
            onPauseState = { _, msg, fromAskUser, resume ->
                pauseEvents.add(fromAskUser to msg)
                if (fromAskUser) {
                    resume("验证码 8842 已输入，取消返回桌面")
                } else {
                    resume("别点安装，直接结束")
                }
            },
            sleeper = {}
        )
        val advRes = advHarness.run("登录并安装")
        check(advRes.ok && advRes.finalText.contains("直接结束"))
        // Verify preflight context injected on Turn 1
        check(advReqs[0].contains("[Device state: policy=${backend.policy.wire},") && "1080x2400" !in advReqs[0])
        // Verify 429 was retried automatically (4 HTTP calls total: 429 + ask_user + paused click + done)
        check(advReqs.size == 4)
        // Verify ask_user user_reply passed back to LLM
        val replies = JsonCodec.parseObject(advReqs[2]).arrOrNull("messages")!!.items
            .filterIsInstance<JObj>().filter { it["role"] == "tool" }
        check(replies.map { it["tool_call_id"] } == listOf("c_ask", "c_home", "c_back"))
        check(JsonCodec.parseObject(replies.first().str("content"))["user_reply"] == "验证码 8842 已输入，取消返回桌面")
        check(replies.drop(1).all { JsonCodec.parseObject(it.str("content"))["skipped"] == "manual_handover" })
        // Verify user pause halted BEFORE click executed and forwarded steering reply!
        check(backend.recorded == actionsBefore)
        check(advReqs[3].contains("paused_by_user") && advReqs[3].contains("别点安装，直接结束"))
        check(pauseEvents.size == 2 && pauseEvents[0].first && !pauseEvents[1].first)
    } finally {
        runCatching { advServer.close() }
    }

    // 10. TaskHistoryStore: sorting, search, pagination, persistence, and multi-turn continuation
    var fakeClock = 1_700_000_000_000L
    var persistedRaw = ""
    val historyStore = TaskHistoryStore(
        clockMs = { fakeClock += 1_000L; fakeClock },
        onChanged = { list -> persistedRaw = TaskHistoryStore.serialize(list) }
    )
    val t1 = historyStore.startTask("查今天北京天气", "gpt-4.1")
    historyStore.appendStep(t1.id, HarnessStepEntry(1, "think", "思考中")) // skipped in trace
    historyStore.appendStep(
        t1.id,
        HarnessStepEntry(1, "tool", "调用 app(open)", detail = "工具：app\n结果：ok", toolName = "app", ok = true, durationMs = 210L)
    )
    historyStore.finishTask(t1.id, ok = true, cancelled = false, finalText = "北京今天晴，24°C", stepsUsedInRound = 2)

    val t2 = historyStore.startTask("打开计算器算 365x24", "qwen3-vl")
    historyStore.finishTask(t2.id, ok = true, cancelled = false, finalText = "结果为 8760", stepsUsedInRound = 4)

    for (i in 3..8) {
        val ti = historyStore.startTask("批量任务 #$i", "deepseek-chat")
        historyStore.finishTask(ti.id, ok = true, cancelled = false, finalText = "输出 #$i", stepsUsedInRound = 1)
    }

    // Newest task is first; pagination splits 8 tasks into 5 + remaining 3
    val p1 = historyStore.page("", 5)
    check(p1.totalMatching == 8 && p1.items.size == 5 && p1.hasMore && p1.remaining == 3)
    check(p1.items.first().goal == "批量任务 #8")

    // Search filters by goal, output, model, and tool name
    check(historyStore.search("8760").map { it.id } == listOf(t2.id))
    check(historyStore.search("gpt-4.1").map { it.id } == listOf(t1.id))
    check(historyStore.search("北京").map { it.id } == listOf(t1.id))
    check(historyStore.search("不存在的关键词").isEmpty())

    // Continuing an earlier task (t1) bubbles it to the top, adds a "user" divider step, and accumulates turns
    val resumedT1 = historyStore.resumeTask(t1.id, "顺便查一下明天降水概率", "gpt-4.1")
    check(resumedT1 != null && resumedT1.status == "running" && resumedT1.turns.size == 2)
    check(resumedT1.steps.last().kind == "user" && resumedT1.steps.last().detail == "顺便查一下明天降水概率")
    check(!historyStore.delete(t1.id)) // cannot delete running task
    historyStore.appendStep(
        t1.id,
        HarnessStepEntry(1, "tool", "调用 click(明天)", detail = "工具：click\n结果：ok", toolName = "click", ok = true, durationMs = 150L),
        stepOffset = resumedT1.stepsUsed
    )
    val finishedT1 = historyStore.finishTask(
        t1.id,
        ok = true,
        cancelled = false,
        finalText = "明天多云，降水概率 10%",
        stepsUsedInRound = 1,
        stepOffset = resumedT1.stepsUsed
    )
    check(finishedT1 != null && finishedT1.status == "completed" && finishedT1.stepsUsed == 3 && finishedT1.turns.size == 2)
    check(historyStore.listAll().first().id == t1.id) // bubbled to top!
    check(historyStore.search("降水概率").map { it.id } == listOf(t1.id))

    // Round-trip serialization + stale running task recovery on reload
    check(persistedRaw.isNotEmpty())
    val tRunning = historyStore.startTask("进行中任务", "gpt-4.1")
    check(runCatching { TaskHistoryStore.deserialize(persistedRaw.dropLast(1)) }.isFailure)
    check(runCatching { TaskHistoryStore.deserialize("[{}]") }.isFailure)
    // Exercise the UTF-8 writer used by Vault, including old files lacking the closing bracket.
    fun savedHistory(rows: List<TaskRecord>): String {
        val bytes = java.io.ByteArrayOutputStream()
        bytes.bufferedWriter(Charsets.UTF_8).use { TaskHistoryStore.writeTo(it, rows) }
        return bytes.toString("UTF-8")
    }
    check(savedHistory(emptyList()) == "[]")
    check(TaskHistoryStore.readPersisted("[").isEmpty())
    val oldFile = persistedRaw.dropLast(1)
    val recovered = TaskHistoryStore.readPersisted(oldFile)
    check(recovered == historyStore.listAll())
    val afterRestart = TaskHistoryStore(recovered)
    val added = afterRestart.startTask("重启后新增任务", "demo")
    val rewritten = savedHistory(afterRestart.listAll())
    check(TaskHistoryStore.deserialize(rewritten) == afterRestart.listAll())
    val again = TaskHistoryStore(TaskHistoryStore.readPersisted(rewritten))
    check(again.get(added.id) != null && again.get(t1.id) == finishedT1)
    check(runCatching { TaskHistoryStore.readPersisted(oldFile.dropLast(1)) }.isFailure)
    check(runCatching { TaskHistoryStore.readPersisted("[{}") }.isFailure)
    val loading = TaskHistoryStore()
    val early = loading.startTask("new", "demo")
    loading.restore(TaskHistoryStore.deserialize(persistedRaw))
    check(loading.get(early.id)?.status == "running" && loading.get(t1.id) != null)
    val reloaded = TaskHistoryStore(initial = TaskHistoryStore.deserialize(persistedRaw))
    check(reloaded.get(tRunning.id)?.status == "stopped")
    check(reloaded.get(t1.id)?.finalText == "明天多云，降水概率 10%")
    check(reloaded.get(t1.id)?.turns?.size == 2)
    check(reloaded.delete(t2.id) && reloaded.get(t2.id) == null)
    val batch = historyStore.search("批量任务").map { it.id }.toSet()
    check(batch.size == 6)
    check(historyStore.deleteAll(batch + tRunning.id + "missing") == batch)
    check(historyStore.deleteAll(batch).isEmpty())
    check(historyStore.get(tRunning.id)?.status == "running")
    check(TaskHistoryStore.deserialize(persistedRaw).map { it.id }.toSet() == setOf(t1.id, t2.id, tRunning.id))

    // 10b. DebugTraceExporter: LLM/tool telemetry, summary aggregation, pretty JSON, and strict redaction
    val traceTask = historyStore.startTask("验证调试导出 Bearer superSecretToken12345", "gpt-5")
    historyStore.appendStep(
        traceTask.id,
        HarnessStepEntry(
            step = 1, kind = "note", summary = "模型决策", detail = "[思考]\n先看屏幕 sk-secretKey1234567890",
            durationMs = 1850L, promptTokens = 2000, completionTokens = 120, cachedTokens = 1500
        )
    )
    historyStore.appendStep(
        traceTask.id,
        HarnessStepEntry(
            step = 1, kind = "tool", summary = "调用 screenshot({})",
            detail = "工具：screenshot\n返回：data:image/jpeg;base64,AAAAAAAAAAAAAAAAAAAAAA==",
            toolName = "screenshot", ok = true, durationMs = 420L
        )
    )
    historyStore.appendStep(
        traceTask.id,
        HarnessStepEntry(
            step = 2, kind = "tool", summary = "调用 input_text({\"text\":\"123456\"})",
            detail = "工具：input_text\n参数：{\"text\":\"123456\",\"token\":\"mn_abcdefghijklmnop\"}\n状态：失败",
            toolName = "input_text", ok = false, durationMs = 95L
        )
    )
    historyStore.appendStep(
        traceTask.id,
        HarnessStepEntry(step = 2, kind = "note", summary = "上下文占用达到窗口的 75%，已自动压缩历史", detail = "window=128000")
    )
    val finishedTrace = historyStore.finishTask(
        traceTask.id, ok = true, cancelled = false, finalText = "完成导出验证",
        stepsUsedInRound = 2, promptTokensDelta = 2000, completionTokensDelta = 120
    )!!
    val traceReloaded = TaskHistoryStore.deserialize(TaskHistoryStore.serialize(listOf(finishedTrace))).single()
    check(traceReloaded.steps.first().promptTokens == 2000 && traceReloaded.steps.first().cachedTokens == 1500)
    check(traceReloaded.toMarkdown().contains("cache=1500"))
    val tracePretty = JsonCodec.prettyStringify(
        DebugTraceExporter.buildTrace(
            traceReloaded,
            DebugTraceEnv(
                appVersion = "0.9.3", deviceModel = "TestPhone", manufacturer = "Test", androidSdk = 35,
                screenWidth = 1080, screenHeight = 2400, securityPolicy = "balanced",
                provider = "openai", model = "gpt-5", vision = true,
                recentMcpCalls = listOf(McpCallLog(1000L, "default", "screenshot", true, 310L, "mn_secretToken123456"))
            )
        )
    )
    check(tracePretty.contains("\n  \"schema_version\": 1"))
    check(!tracePretty.contains("superSecretToken12345"))
    check(!tracePretty.contains("sk-secretKey1234567890"))
    check(!tracePretty.contains("mn_abcdefghijklmnop"))
    check(!tracePretty.contains("mn_secretToken123456"))
    check(!tracePretty.contains("AAAAAAAAAAAAAAAAAAAAAA=="))
    check(tracePretty.contains("123456")) // raw test input preserved
    val parsedTrace = JsonCodec.parseObject(tracePretty)
    val traceSummary = parsedTrace.objOrNull("summary")!!
    check(traceSummary.intOrNull("llm_calls") == 1 && traceSummary.intOrNull("llm_duration_ms") == 1850)
    check(traceSummary.intOrNull("tool_calls") == 2 && traceSummary.intOrNull("tool_errors") == 1)
    check(traceSummary.intOrNull("cached_tokens") == 1500 && traceSummary.doubleOrNull("cache_hit_ratio") == 0.75)
    check(traceSummary.intOrNull("compactions") == 1)
    check((traceSummary.arrOrNull("tools_breakdown")?.size ?: 0) == 2)
    check((traceSummary.arrOrNull("errors")?.size ?: 0) == 1)

    // 10c. DebugTraceStore ZIP bundle: raw untruncated events, screenshots, and gesture/HUD diagnostics
    val longRun = JArr()
    repeat(134) { i ->
        longRun.add(jObj("event" to "llm_turn", "step" to i, "llm_ms" to 9, "cached_tokens" to 7))
        longRun.add(jObj("event" to "tool_call", "step" to i, "duration_ms" to 20,
            "tool_name" to "act", "ok" to (i >= 9), "execution" to jObj("strategy" to "short", "capture_ms" to 5)))
    }
    longRun.add(jObj("event" to "checkpoint", "reason" to "loop"))
    longRun.add(jObj("event" to "error", "step" to 135, "message" to "执行失败：HTTP 502"))
    val totals = DebugTraceExporter.buildTrace(finishedTrace, rawEvents = longRun).objOrNull("summary")!!
    check(totals["llm_calls"] == 134 && totals["tool_calls"] == 134 && totals["tool_errors"] == 9)
    check((totals.arrOrNull("errors")?.size ?: 0) == 10)
    check(totals["cached_tokens"] == 938 && totals["tool_duration_ms"] == 2680L && totals["loop_nudges"] == 1)
    check(totals.objOrNull("execution_totals")!!["capture_ms"] == 670L)
    check(totals.objOrNull("observation_strategies")!!["short"] == 134)
    val tmpDebugRoot = java.nio.file.Files.createTempDirectory("manoe-debug-test").toFile()
    try {
        val debugStore = DebugTraceStore(tmpDebugRoot, maxBundles = 2)
        val session = debugStore.startSession(finishedTrace.id)
        val rawPngBytes = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10, 1, 2, 3, 4)
        val saved = session.saveFrame(1, 1, "screenshot", "image/png", java.util.Base64.getEncoder().encodeToString(rawPngBytes))
        check(saved != null && saved.first == "frames/step001_01_screenshot.png" && saved.second == rawPngBytes.size)
        session.recordEvent(
            jObj(
                "event" to "llm_turn",
                "step" to 1,
                "llm_ms" to 1850L,
                "reasoning_content" to "完整原始思考内容".repeat(500)
            )
        )
        session.recordGesture(
            GestureDebugEvent(
                timestampMs = 123456L,
                op = "tap",
                pkg = "com.game.demo",
                width = 2400,
                height = 1080,
                rotation = 1,
                surfaceBounds = Box(0, 0, 2400, 1080),
                imeBounds = null,
                gestureRect = Box(539, 399, 541, 401),
                hud = HudPassThroughDebug(
                    enabled = true, visible = true, attached = true,
                    lpRect = Box(500, 350, 900, 500), screenRect = Box(500, 350, 900, 500),
                    intersected = true, action = "moved", movedTo = 1404 to 60, waitMs = 61L
                ),
                strokes = listOf(TouchStroke(540, 400, 540, 400, 80)),
                result = "completed",
                totalMs = 135L
            )
        )
        val zipOut = ByteArrayOutputStream()
        val bundleStats = debugStore.writeZipBundle(
            finishedTrace,
            DebugTraceEnv(appVersion = "0.9.3", deviceModel = "TestPhone", androidSdk = 35),
            zipOut
        )
        check(bundleStats.fileName.endsWith(".zip") && bundleStats.frameCount == 1 && bundleStats.rawEventCount == 1 && bundleStats.gestureCount == 1)
        val entries = LinkedHashMap<String, ByteArray>()
        java.util.zip.ZipInputStream(zipOut.toByteArray().inputStream()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                entries[entry.name] = zis.readBytes()
                zis.closeEntry()
            }
        }
        check("trace.json" in entries && "frames/step001_01_screenshot.png" in entries)
        check(entries["frames/step001_01_screenshot.png"]!!.contentEquals(rawPngBytes))
        val zipTrace = JsonCodec.parseObject(String(entries["trace.json"]!!, Charsets.UTF_8))
        check(zipTrace.intOrNull("schema_version") == 2)
        val rawEvents = zipTrace.arrOrNull("raw_events")!!
        check(rawEvents.size == 1 && (rawEvents[0] as JObj).str("reasoning_content").length == "完整原始思考内容".length * 500)
        val gesturesArr = zipTrace.arrOrNull("gestures")!!
        check(gesturesArr.size == 1)
        val g0 = gesturesArr[0] as JObj
        check(g0.objOrNull("screen")?.intOrNull("rotation") == 1)
        check(g0.objOrNull("hud")?.strOrNull("action") == "moved")
    } finally {
        tmpDebugRoot.deleteRecursively()
    }

    // 11. MiniHarness multi-turn continuation injects prior turns before new follow-up instruction
    val contReqs = ArrayList<String>()
    val contServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val contThread = Thread {
        contServer.accept().use { s ->
            val inp = s.getInputStream()
            val headerBuf = ByteArrayOutputStream()
            var len = 0
            while (true) {
                val b = inp.read()
                if (b < 0) break
                headerBuf.write(b)
                val cur = headerBuf.toString("ISO-8859-1")
                if (cur.endsWith("\r\n\r\n")) {
                    for (line in cur.split("\r\n")) {
                        if (line.lowercase().startsWith("content-length:")) {
                            len = line.substringAfter(':').trim().toInt()
                        }
                    }
                    break
                }
            }
            val reqBytes = ByteArray(len)
            var off = 0
            while (off < len) {
                val n = inp.read(reqBytes, off, len - off)
                if (n < 0) break
                off += n
            }
            contReqs.add(String(reqBytes, Charsets.UTF_8))
            val body = """{"choices":[{"message":{"role":"assistant","content":"已基于之前天气结果补充明天建议：带一件薄外套。"}}]}""".toByteArray(Charsets.UTF_8)
            val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
            s.getOutputStream().write(hdr.toByteArray(Charsets.ISO_8859_1))
            s.getOutputStream().write(body)
            s.getOutputStream().flush()
        }
    }.apply { isDaemon = true }
    contThread.start()
    try {
        val contHarness = MiniHarness(
            engine = engine,
            config = LlmConfig(protocol = LlmProtocol.CHAT,
                baseUrl = "http://127.0.0.1:${contServer.localPort}/v1",
                apiKey = "sk-cont",
                model = "mock-cont",
                vision = false,
                contextWindow = 128_000
            )
        )
        val contRes = contHarness.run("给我穿衣建议", priorTurns = finishedT1.turns)
        check(contRes.ok && contRes.finalText.contains("薄外套"))
        check(contReqs.size == 1)
        check(contReqs[0].contains("查今天北京天气"))
        check(contReqs[0].contains("北京今天晴，24°C"))
        check(contReqs[0].contains("明天多云，降水概率 10%"))
        check(contReqs[0].contains("给我穿衣建议"))
        check(contReqs[0].contains("permission popups") && contReqs[0].contains("ask_user"))
        check(contReqs[0].contains("ordered list of single-key steps"))
    } finally {
        runCatching { contServer.close() }
    }

    // 12. Keyboard metadata, non-interactive container filtering,
    //     app fuzzy match + candidates, HTTP/1.1 keep-alive, LlmProfileStore,
    //     and reasoning_content + token accounting + keyFacts.
    fun rpc(method: String, params: JObj): JObj {
        check(method == "tools/call")
        return jObj("result" to engine.executeTool(params.str("name"), params.objOrNull("arguments")!!))
    }
    backend.keyboard = true
    backend.imeBounds = Box(0, 1500, 1080, 2400)

    // Non-interactive container with only resource-id must be filtered out of compact ui_tree targets
    val origXml = backend.xml
    backend.xml = """
        <hierarchy rotation="0">
          <node index="0" text="" content-desc="" resource-id="com.example.demo:id/empty_container"
                class="android.widget.FrameLayout" package="com.example.demo" clickable="false" enabled="true"
                visible-to-user="true" bounds="[0,0][1080,2400]">
            <node index="0" text="Search Notes" content-desc="搜索笔记" resource-id="com.example.demo:id/search"
                  class="android.widget.EditText" package="com.example.demo" clickable="true" enabled="true"
                  focused="true" visible-to-user="true" bounds="[40,120][1040,240]" />
            <node index="1" text="" content-desc="安装" resource-id="com.example.demo:id/install"
                  class="android.widget.Button" package="com.example.demo" clickable="true" enabled="true"
                  visible-to-user="true" bounds="[800,300][1020,400]" />
          </node>
        </hierarchy>
    """.trimIndent()
    val filteredTree = rpc("tools/call", jObj("name" to "ui_tree", "arguments" to JObj()))
        .objOrNull("result")!!.objOrNull("structuredContent")!!
    check(filteredTree.boolOrNull("keyboard") == true)
    val fTargets = filteredTree.arrOrNull("targets")!!
    check(fTargets.size == 2)
    check((0 until fTargets.size).none { (fTargets[it] as JObj).strOrNull("resource_id") == "com.example.demo:id/empty_container" })
    backend.xml = origXml
    backend.keyboard = null
    backend.imeBounds = null

    // app(open) supports unique case-insensitive fuzzy name match and lists candidates on miss
    val fuzzyOpen = rpc("tools/call", jObj("name" to "app", "arguments" to jObj("action" to "open", "name" to "calc")))
        .objOrNull("result")!!
    check(fuzzyOpen.boolOrNull("isError") == false)
    check(fuzzyOpen.objOrNull("structuredContent")?.strOrNull("package") == "com.android.calculator2")
    backend.currentPkg = "com.example.demo"
    val missingOpen = rpc("tools/call", jObj("name" to "app", "arguments" to jObj("action" to "open", "name" to "nonexistent_xyz")))
        .objOrNull("result")!!
    check(missingOpen.boolOrNull("isError") == true)
    check(missingOpen.objOrNull("structuredContent")?.strOrNull("error")?.contains("Calculator") == false)

    // LlmProfileStore multi-profile CRUD
    var profStore = LlmProfileStore(
        "default",
        listOf(LlmProfile("default", "默认模型", LlmConfig("https://api.example.com/v1", "sk-1", "gpt-4.1", true, 0, 1_000_000)))
    )
    check(profStore.profiles.size == 1 && profStore.activeConfig.model == "gpt-4.1")
    check(profStore.activeConfig.provider == LlmProvider.CUSTOM && profStore.activeConfig.systemPrompt.isEmpty())
    check(profStore.activeConfig.effectiveSystemPrompt == LlmConfig(vision = true).defaultSystemPrompt())
    check(profStore.activeConfig.copy(vision = false).effectiveSystemPrompt.contains("Vision is disabled"))
    for (provider in LlmProvider.entries) {
        val url = provider.baseUrl.ifEmpty { "https://proxy.example/v1" }
        val expected = when (provider) {
            LlmProvider.GEMINI, LlmProvider.SILICONFLOW, LlmProvider.CUSTOM -> LlmProtocol.CHAT
            else -> LlmProtocol.RESPONSES
        }
        check(provider.defaultProtocol == expected && LlmConfig(url).protocol == expected)
        check(LlmConfig.fromJson(jObj("base_url" to url)).protocol == expected)
        if (expected == LlmProtocol.RESPONSES) {
            val stored = provider in setOf(LlmProvider.OPENAI, LlmProvider.QWEN, LlmProvider.QWEN_INTL)
            val session = ResponsesSession(provider.useContinuation)
            val history = listOf(jObj("role" to "user", "content" to "begin"))
            check(session.request("demo", history, jArr())["store"] == stored)
            session.accepted(jObj("id" to "resp_1"), history.size)
            val next = session.request("demo", history + jObj("role" to "user", "content" to "next"), jArr())
            check(next.has("previous_response_id") == stored && next["store"] == stored)
            check(next.arrOrNull("input")!!.size == if (stored) 1 else 2)
        }
        for (protocol in LlmProtocol.entries) {
            val endpoint = "$url/${protocol.path}"
            val cfg = LlmConfig.fromJson(jObj("base_url" to "$endpoint/"))
            check(cfg.provider == provider && cfg.protocol == protocol && cfg.chatEndpoint() == endpoint)
            check(LlmConfig("$endpoint/").protocol == protocol && cfg.modelsEndpoint() == "$url/models")
            val override = cfg.copy(protocol = LlmProtocol.entries.single { it != protocol })
            check(LlmConfig.fromJson(override.toJson()) == override)
            check(override.chatEndpoint() == "$url/${override.protocol.path}")
        }
    }
    check(LlmProvider.infer("https://api.openai.com.proxy.example/v1") == LlmProvider.CUSTOM)
    val legacyDeepSeek = LlmConfig.fromJson(jObj("base_url" to "https://api.deepseek.com/v1"))
    check(legacyDeepSeek.provider == LlmProvider.DEEPSEEK && legacyDeepSeek.protocol == LlmProtocol.RESPONSES)
    check(LlmConfig("https://api.deepseek.com").chatEndpoint() == "https://api.deepseek.com/responses")
    val custom = LlmConfig(LlmProvider.OPENAI.baseUrl, provider = LlmProvider.CUSTOM)
    check(custom.protocol == LlmProtocol.CHAT)
    check(LlmConfig.fromJson(jObj("base_url" to custom.baseUrl, "provider" to "custom")).protocol == LlmProtocol.CHAT)
    check(LlmConfig.fromJson(custom.toJson()) == custom)
    profStore = profStore.upsert(LlmProfile("p2", "DeepSeek", LlmConfig("https://api.deepseek.com/v1", "sk-2", "deepseek-reasoner")))
    check(profStore.profiles.size == 2 && profStore.activeId == "p2" && profStore.activeConfig.model == "deepseek-reasoner")
    val roundTripProf = LlmProfileStore.fromJson(profStore.toJson())
    check(roundTripProf.profiles.size == 2 && roundTripProf.activeId == "p2")
    val promptA = "使用简体中文。\n保留列表格式。"
    val promptB = "只输出结果，使用 \"JSON\"。"
    val customized = roundTripProf.copy(profiles = roundTripProf.profiles.map {
        it.copy(config = it.config.copy(systemPrompt = if (it.id == "p2") promptB else promptA))
    })
    val restored = LlmProfileStore.fromJson(JsonCodec.parseObject(customized.toJson().toString()))
    check(restored.activeConfig.provider == LlmProvider.DEEPSEEK && restored.activeConfig.effectiveSystemPrompt == promptB)
    check(restored.select("default").activeConfig.effectiveSystemPrompt == promptA)
    check(restored.activeConfig.copy(systemPrompt = "  ").effectiveSystemPrompt == restored.activeConfig.defaultSystemPrompt())
    profStore = roundTripProf.delete("p2")
    check(profStore.profiles.size == 1 && profStore.activeConfig.model == "gpt-4.1")

    // HTTP/1.1 Keep-Alive reuses one TCP socket across multiple sequential requests
    val kaServer = McpHttpServer(
        bindHost = "127.0.0.1",
        port = 0,
        keys = keys,
        engine = engine,
        healthSupplier = { jObj("ok" to true) }
    )
    kaServer.start()
    try {
        java.net.Socket("127.0.0.1", kaServer.boundPort).use { sock ->
            sock.soTimeout = 5_000
            val out = sock.getOutputStream()
            val inp = BufferedInputStream(sock.getInputStream())
            fun readResp(): String {
                val hdr = ByteArrayOutputStream()
                while (true) {
                    val b = inp.read()
                    check(b >= 0)
                    hdr.write(b)
                    if (hdr.toString("ISO-8859-1").endsWith("\r\n\r\n")) break
                }
                val hStr = hdr.toString("ISO-8859-1")
                val cLen = hStr.split("\r\n").firstOrNull { it.lowercase().startsWith("content-length:") }
                    ?.substringAfter(':')?.trim()?.toInt() ?: 0
                val body = ByteArray(cLen)
                var off = 0
                while (off < cLen) {
                    val n = inp.read(body, off, cLen - off)
                    check(n > 0)
                    off += n
                }
                return hStr + String(body, Charsets.UTF_8)
            }
            out.write("GET /health HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: keep-alive\r\n\r\n".toByteArray())
            out.flush()
            val r1 = readResp()
            check(r1.contains("200 OK") && r1.lowercase().contains("connection: keep-alive"))
            out.write("GET /health HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
            val r2 = readResp()
            check(r2.contains("200 OK") && r2.lowercase().contains("connection: close"))
        }
    } finally {
        kaServer.stop()
    }

    // MiniHarness preserves reasoning_content across tool calls, accumulates token usage, and fetches /models
    val thinkReqs = ArrayList<String>()
    val thinkTurn = AtomicInteger(0)
    val thinkServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val thinkThread = Thread {
        while (!thinkServer.isClosed) {
            val sock = try { thinkServer.accept() } catch (_: Exception) { break }
            sock.use { s ->
                val inp = BufferedInputStream(s.getInputStream())
                val hdrBuf = ByteArrayOutputStream()
                var firstLine = ""
                var len = 0
                while (true) {
                    val b = inp.read()
                    if (b < 0) break
                    hdrBuf.write(b)
                    val cur = hdrBuf.toString("ISO-8859-1")
                    if (cur.endsWith("\r\n\r\n")) {
                        val lines = cur.split("\r\n")
                        firstLine = lines.firstOrNull().orEmpty()
                        for (line in lines) {
                            if (line.lowercase().startsWith("content-length:")) len = line.substringAfter(':').trim().toInt()
                        }
                        break
                    }
                }
                if (firstLine.startsWith("GET ") && firstLine.contains("/models")) {
                    val mBody = """{"data":[{"id":"deepseek-reasoner","context_length":131072},{"id":"gpt-4.1","context_length":1048576}]}""".toByteArray(Charsets.UTF_8)
                    val h = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${mBody.size}\r\nConnection: close\r\n\r\n"
                    s.getOutputStream().write(h.toByteArray(Charsets.ISO_8859_1))
                    s.getOutputStream().write(mBody)
                    s.getOutputStream().flush()
                    return@use
                }
                val buf = ByteArray(len)
                var off = 0
                while (off < len) {
                    val n = inp.read(buf, off, len - off)
                    if (n < 0) break
                    off += n
                }
                thinkReqs.add(String(buf, Charsets.UTF_8))
                val cNo = thinkTurn.incrementAndGet()
                val respBody = (if (cNo == 3) {
                    """{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[{"id":"first","type":"function","function":{"name":"act","arguments":"{\"steps\":[]}"}},{"id":"next","type":"function","function":{"name":"act","arguments":"{\"steps\":[]}"}}]}}],"usage":{"prompt_tokens":600,"completion_tokens":90}}"""
                } else if (cNo == 1) {
                    """{"choices":[{"message":{"role":"assistant","reasoning_content":"First check the UI tree","content":null,"tool_calls":[{"id":"tc_r1","type":"function","function":{"name":"act","arguments":"{\"steps\":[]}"}}]}}],"usage":{"prompt_tokens":500,"completion_tokens":80}}"""
                } else {
                    """{"choices":[{"message":{"role":"assistant","content":"完成检查"}}],"usage":{"prompt_tokens":900,"completion_tokens":40}}"""
                }).toByteArray(Charsets.UTF_8)
                val h = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${respBody.size}\r\nConnection: close\r\n\r\n"
                s.getOutputStream().write(h.toByteArray(Charsets.ISO_8859_1))
                s.getOutputStream().write(respBody)
                s.getOutputStream().flush()
            }
        }
    }.apply { isDaemon = true }
    thinkThread.start()
    try {
        val thinkCfg = LlmConfig("http://127.0.0.1:${thinkServer.localPort}/v1", "sk-t", "deepseek-reasoner", false, 0, 131_072, protocol = LlmProtocol.CHAT)
        val fetched = ModelContextResolver.fetchModels(thinkCfg).getOrThrow()
        check(fetched.size == 2 && fetched.any { it.id == "gpt-4.1" && it.contextWindow == 1_048_576 })
        val th = MiniHarness(engine = engine, config = thinkCfg.copy(systemPrompt = promptA))
        val framesBefore = backend.captures
        val res = th.run("检查页面")
        check(backend.captures == framesBefore && thinkReqs.none { "data:image/" in it })
        check(JsonCodec.parseObject(thinkReqs[0]).arrOrNull("tools")!!.items.none {
            (it as JObj).objOrNull("function")!!.str("name") == "screenshot"
        })
        check("[EditText]" in thinkReqs[1])
        check(res.ok && res.promptTokens == 1400 && res.completionTokens == 120)
        for (body in thinkReqs) {
            val messages = JsonCodec.parseObject(body).arrOrNull("messages")!!
            val system = messages[0] as JObj
            check(system.str("role") == "system" && system.str("content") == promptA)
            check(!body.contains("只输出结果"))
        }
        check(res.lastAppPackage == "com.example.demo" && res.keyFacts.contains("Search Notes"))
        // Preflight injected Visible UI digest on Turn 1, and reasoning_content was preserved on Turn 2
        check(thinkReqs[0].contains("[Visible UI digest:"))
        check(thinkReqs[1].contains("First check the UI tree"))
        lateinit var stopping: MiniHarness
        var toolsCompleted = 0
        stopping = MiniHarness(engine, thinkCfg.copy(vision = true), onProgress = { event ->
            if (event.kind == "tool") {
                toolsCompleted++
                stopping.cancel()
            }
        })
        val stopped = stopping.run("查看当前页面后停止")
        check(stopped.cancelled && toolsCompleted == 1 && stopped.promptTokens == 600 && stopped.completionTokens == 90)
        check(stopped.lastAppPackage == "com.example.demo" && stopped.keyFacts.contains("Search Notes"))
    } finally {
        runCatching { thinkServer.close() }
    }

    println("Standalone MCP engine, HTTP server, vision, and MiniHarness tests passed")
}

private fun checkRollingHistory() {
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

private fun checkInlineObservations() {
    for (fail in listOf(false, true)) {
        val device = FakeDeviceBackend()
        device.xml = device.xml.replace("Search Notes", "shop A 39.80")
        val engine = McpEngine(device, FakeRenderer(), sleeper = {})
        val decisions = java.util.concurrent.CopyOnWriteArrayList<JObj>()
        val summaries = java.util.concurrent.CopyOnWriteArrayList<JObj>()
        val server = com.sun.net.httpserver.HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            val req = JsonCodec.parseObject(exchange.requestBody.bufferedReader().readText())
            val summary = !req.has("tools")
            val message = jObj("role" to "assistant")
            if (summary) {
                summaries.add(req)
                message.put("content", "history summarised after login Bearer secretToken12345")
            } else {
                decisions.add(req)
                val i = decisions.size
                if (i <= 4) {
                    val name = "act"
                    val args = when (i) {
                        2 -> jObj("steps" to jArr(jObj("tap" to "T02")), "observe" to jObj("mode" to "none"))
                        3 -> jObj("steps" to jArr(), "observe" to jObj("mode" to "ui"))
                        else -> jObj("steps" to jArr(jObj("wait" to 0)))
                    }
                    if (i == 1) message.put("reasoning_content", "x".repeat(35000))
                    message.put("content", "observed item $i " + "b".repeat(210))
                    val calls = jArr(jObj("id" to "t$i", "type" to "function",
                        "function" to jObj("name" to name, "arguments" to args.toString())))
                    if (i == 4) calls.add(jObj("id" to "second", "type" to "function",
                        "function" to jObj("name" to "act", "arguments" to args.toString())))
                    message.put("tool_calls", calls)
                } else message.put("content", "done")
            }
            val overflow = !summary && decisions.size == 5
            val usage = jObj("prompt_tokens" to if (summary) 77 else 1000,
                "completion_tokens" to 12)
            val response = jObj("choices" to jArr(jObj("message" to message)), "usage" to usage)
            val bytes = (if (overflow) """{"error":{"message":"context_length exceeded"}}""" else response.toString()).toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(if (overflow || (summary && fail)) 400 else 200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val cfg = LlmConfig("http://127.0.0.1:${server.address.port}/v1", "", "demo", true, 5, 32768, protocol = LlmProtocol.CHAT)
            val result = MiniHarness(engine, cfg, onPauseState = { _, _, _, _ -> error("unexpected pause") }).run("Compare only")
            check(result.ok && decisions.size == 6 && device.captures == 3) { result.toString() }
            check(device.recorded.single().startsWith("tap:910,350,"))
            check("shop A 39.80" in result.keyFacts && "secret123" !in result.keyFacts)
            check(summaries.size == 1 && "data:image" !in summaries.single().toString())
            check("xxxxxx" !in summaries.single().toString())
            check(summaries.single().intOrNull("max_tokens") == 2048)
            check("Compare only" in summaries.single().toString())
            check(result.promptTokens == 5000 + if (fail) 0 else 77)
            val firstSchema = decisions.first().arrOrNull("tools")!!
            check(firstSchema.size == 5 && "snapshot_id" !in firstSchema.toString())
            val prompt = cfg.defaultSystemPrompt()
            check("remember" !in prompt && "observe.annotate=true" in prompt && "observe.region" in prompt)
            check("timeout_ms" !in prompt && "{\"wait\":0}" in prompt && "resource_id" in prompt)
            val actSchema = firstSchema.items.map { (it as JObj).objOrNull("function")!! }
                .single { it.str("name") == "act" }
            check("automatically observe" in actSchema.str("description") && "norm1000" !in firstSchema.toString())
            val operations = actSchema.objOrNull("parameters")!!.objOrNull("properties")!!
                .objOrNull("steps")!!.objOrNull("items")!!.objOrNull("properties")!!
            val coord = operations.objOrNull("drag")!!.objOrNull("items")!!
            check(coord.intOrNull("minimum") == 0 && coord.intOrNull("maximum") == 65535)
            val finger = operations.objOrNull("parallel")!!.objOrNull("items")!!
            check(finger.intOrNull("minProperties") == 1 && finger.intOrNull("maxProperties") == 1)
            val paths = finger.objOrNull("properties")!!
            check(finger["additionalProperties"] == false && paths.keys() == setOf("tap", "swipe"))
            check(paths.objOrNull("tap")!!.intOrNull("maxItems") == 2 && paths.objOrNull("swipe")!!.intOrNull("minItems") == 4)
            for (request in decisions.subList(1, 4)) {
                val content = request.arrOrNull("messages")!!.toString()
                check("Screen from step 1" in content && "T01 [EditText]" in content && "@[288,96]" in content)
                check("T02 [Button]" in content && "@[485,186]" in content && "secret123" !in content)
            }
            val mcpSchema = engine.handleJsonRpc("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""").first!!
            val publicTools = JsonCodec.parseObject(mcpSchema).objOrNull("result")!!.arrOrNull("tools")!!
            check(publicTools.size == firstSchema.size)
            for (index in 0 until publicTools.size) {
                val mcp = publicTools[index] as JObj
                val builtIn = (firstSchema[index] as JObj).objOrNull("function")!!
                check(mcp["name"] == builtIn["name"] && mcp["description"] == builtIn["description"])
                check(mcp["inputSchema"].toString() == builtIn["parameters"].toString())
            }
            val requests = decisions.take(5).map { it.arrOrNull("messages")!!.items }
            for ((earlier, later) in requests.zipWithNext()) {
                check(later.take(earlier.size).toString() == earlier.toString())
            }
            val beforeOverflow = requests.last()
            check((beforeOverflow[3] as JObj)["tool_call_id"] == "t1")
            check("Screen from step 1" in beforeOverflow[4].toString())
            check((beforeOverflow[5] as JObj)["role"] == "assistant")
            val replies = beforeOverflow.takeLast(3).map { it as JObj }
            check(replies[0]["tool_call_id"] == "t4" && replies[1]["tool_call_id"] == "second")
            check(ContextCompactor.countInlineImages(replies) == 2)
            val images = replies.last().arrOrNull("content")!!
            check("t4" in images[0].toString() && "second" in images[2].toString())
            val last = decisions.last().arrOrNull("messages").toString()
            check(("history summarised after login" in last) == !fail)
            check("secretToken12345" !in last)
            check("shop A 39.80" in last && "Compare only" in last)
            check("Screen from step 1" !in last && "Screen from step 4" in last)
            check(decisions.last().arrOrNull("messages")!!.items.takeLast(3).toString() == replies.toString())
            check("Screen from step 2" !in last && "Screen from step 3" !in last)
        } finally {
            server.stop(0)
        }
    }
}

private fun checkExecutionPaths() {
    for (label in listOf("OTP2", "2otp", "sendOTPCode", "OTP.Code", "___Otp", "otp-码", "OTP_验证码"))
        check(hasAsciiToken(label, "otp")) { label }
    for (label in listOf("", "hotpot", "OTPassword", "otp码", "myOTPABC", "oTp", "ot_p"))
        check(!hasAsciiToken(label, "otp")) { label }
    check(!hasAsciiToken("OTP", "") && hasAsciiToken("otp123Field", "123"))
    run {
        val fake = FakeDeviceBackend()
        var time = 0L
        val mcp = McpEngine(fake, FakeRenderer(), clockMs = { time }, sleeper = { time += it })
        fun act(tool: String, args: JObj) = check(mcp.executeTool(tool, args).boolOrNull("isError") == false)
        act("app", jObj("action" to "open", "package" to "com.example.demo"))
        check(time == 0L && fake.captures == 0 && fake.reads == 0 && fake.infoCalls == 0)
        for (pkg in listOf("io.manoe.agent", "com.android.settings", "com.android.permissioncontroller")) {
            check(mcp.executeTool("app", jObj("action" to "open", "package" to pkg)).boolOrNull("isError") == true)
        }
        val click = jObj("x" to 10, "y" to 20)
        act("click", click)
        check(time == 0L && fake.infoCalls == 0)
    }
    val device = FakeDeviceBackend()
    val engine = McpEngine(device, FakeRenderer(), sleeper = {})
    fun call(tool: String, args: JObj = JObj()) = engine.executeTool(tool, args)
    fun data(result: JObj) = result.objOrNull("structuredContent")!!
    fun shot() = data(call("screenshot", jObj("annotate" to true))).str("snapshot_id")
    fun target(snapshot: String, id: String) = call("click",
        jObj("snapshot_id" to snapshot, "target_id" to id))

    val snapshot = shot()
    val captures = device.captures
    device.frame = PixelImage(device.width, device.height, IntArray(device.width * device.height) { 0xff101820.toInt() })
    device.rotation = 1
    check(data(target(snapshot, "V01")).str("code") == "expired_snapshot_or_display_changed")
    device.rotation = 0
    device.currentPkg = "com.example.other"
    check(data(target(snapshot, "V01")).str("code") == "expired_snapshot_or_display_changed")
    device.currentPkg = "com.example.demo"
    device.width--
    check(data(target(snapshot, "V01")).str("code") == "expired_snapshot_or_display_changed")
    device.width++
    check(device.captures == captures && device.recorded.isEmpty())
    check(target(snapshot, "V01").boolOrNull("isError") == false && device.captures == captures)
    val coords = jObj("snapshot_id" to shot(), "x" to 50, "y" to 50)
    val beforePoint = device.captures
    check(call("click", coords).boolOrNull("isError") == false && device.captures == beforePoint)

    device.xml = """<hierarchy><node text="播放" clickable="true" bounds="[10,20][500,120]">
        <node text="00:59" bounds="[40,30][120,70]"/>
        <node text="12" bounds="[150,30][250,70]"/></node></hierarchy>"""
    val button = shot()
    val beforeControl = device.captures
    val beforeReads = device.reads
    device.xml = device.xml.replace("00:59", "00:58").replace("\"12\"", "\"11\"")
    check(target(button, "T01").boolOrNull("isError") == false)
    check(device.captures == beforeControl && device.reads == beforeReads + 1)
    val changed = shot()
    device.xml = device.xml.replace("播放", "删除")
    check(data(target(changed, "T01")).str("code") == "control_changed")
    device.xml = device.xml.replace("删除", "播放").replace("text=\"11\"", "text=\"11\" checked=\"true\"")
    check(data(target(changed, "T01")).str("code") == "control_changed")

    val key = WindowKey(TargetScreen(device.currentPkg, 1080, 2400, 0), 7, 1L, Frame(0, 0, 1080, 2400), null)
    val proof = ForegroundCheck(key, 0)
    check(proof.reusable("target", key, 7000))
    val proofs = WindowProofs()
    val initial = key.copy(generation = proofs.generation)
    proofs.select(initial)
    proofs.record(initial, 100)
    proofs.select(initial)
    check(proofs.verified != null)
    proofs.invalidate() // screen off, window event or session reset
    check(proofs.verified == null && proofs.active == null)
    check(runCatching { proofs.record(initial, 101) }.exceptionOrNull() is Rejected)
    proofs.select(key)
    proofs.record(key, 102)
    proofs.select(key.copy(id = 8))
    check(proofs.verified == null)
    for (changed in listOf(key.copy(generation = 2), key.copy(id = 8),
        key.copy(screen = key.screen.copy(pkg = "another.app")))) {
        check(!proof.reusable("target", changed, 1))
    }
    check(!invalidatesWindow(false, device.currentPkg, 7, key))
    check(invalidatesWindow(false, "com.example.other", 7, key))
    check(invalidatesWindow(false, device.currentPkg, 8, key))
    check(invalidatesWindow(true, null, 7, key))

    val selector = jObj("selector" to jObj("label" to "搜索"))
    device.xml = """<hierarchy><node text="搜索" bounds="[10,10][100,50]"/>
        <node clickable="true" text="搜索" bounds="[100,100][200,200]">
        <node text="搜索" bounds="[120,120][140,140]"/></node>
        <node text="搜索" clickable="true" enabled="false" bounds="[400,400][500,500]"/></hierarchy>"""
    check(call("click", selector).boolOrNull("isError") == false)
    check(device.recorded.last() == "tap:150,150,80")
    device.xml = (0..4).joinToString("", "<hierarchy>", "</hierarchy>") {
        """<node class="Button" clickable="true" text="${if (it == 2) "secretAA" else "搜索"}" password="${it == 2}" bounds="[10,${it*60}][90,${it*60+40}]"/>"""
    }
    val byClass = jObj("class_name" to "Button")
    val ambiguous = data(call("click", jObj("selector" to byClass)))
    check(ambiguous.str("code") == "ambiguous_or_missing_target")
    val detail = ambiguous.str("error")
    check("matched=5" in detail && "index=3" in detail && "index=4" !in detail && "@[50,20]" in detail)
    check("class_name=Button" in detail && "secretAA" !in detail && "[redacted]" in detail)
    check(call("click", jObj("selector" to byClass.put("index", 3))).boolOrNull("isError") == false)
    check(device.recorded.last() == "tap:50,200,80")

    for (reason in listOf("unknown_selection_use_clear", "set_text_rejected", "ignore_private")) {
        device.inputFailure = Rejected("no_focus", reason)
        val err = call("input_text", jObj("text" to "private"))
        check(data(err).str("code") == "no_focus" && data(err).boolOrNull("retry") == false)
        check("private" !in err.toString())
        if (reason != "ignore_private") check((err.arrOrNull("content")!![0] as JObj).str("text") == "no_focus ($reason)")
    }

    val buttons = (1..90).joinToString("") {
        """<node clickable="true" text="action $it" bounds="[10,${it*24}][300,${it*24+20}]"/>"""
    }
    val captions = (1..20).joinToString("") {
        """<node text="合计 $it" bounds="[330,${it*24}][600,${it*24+20}]"/>"""
    }
    device.xml = "<hierarchy>$buttons$captions</hierarchy>"
    val dense = data(call("screenshot"))
    for (summary in listOf(dense.objOrNull("ui")!!, data(call("ui_tree", JObj())))) {
        val targets = summary.arrOrNull("targets")!!
        check(summary.boolOrNull("truncated") == true && targets.size == 80)
        check(targets.items.count { (it as JObj).str("text").startsWith("合计") } == 15)
    }
    val sid = dense.str("snapshot_id")
    check(data(target(sid, "T66")).str("code") == "unknown_or_ambiguous_target")
    check(target(sid, "T65").boolOrNull("isError") == false)
}

private fun checkFrameRegressions() {
    val device = FakeDeviceBackend()
    val renderer = FakeRenderer()
    var time = 0L
    val engine = McpEngine(device, renderer, clockMs = { time }, sleeper = { time += it })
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
