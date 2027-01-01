package io.manoe.agent

import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.jArr
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.runner.protectedHandover
import io.manoe.agent.core.tools.ToolRuntime
import io.manoe.agent.core.tools.act.LoopDetector
import io.manoe.agent.core.tools.act.ToolSession

internal fun checkSingleObservation() {
    checkLoadingRetries()
    val device = FakeDeviceBackend()
    var now = 0L
    val engine = ToolRuntime(device, FakeRenderer(), clockMs = { now }, sleeper = { now += it })
    var failures = 0
    var code = "display_changed"
    val act = ToolSession(engine, true, { false }, { now += it }) { name, args ->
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
    val busyAct = ToolSession(engine, true, { false }, { now += it }) { name, args ->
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
    val transientAct = ToolSession(engine, true, { false }, { now += it }) { name, args ->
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

private fun checkLoadingRetries() {
    val device = FakeDeviceBackend()
    var now = 0L
    var stopAt = Long.MAX_VALUE
    val engine = ToolRuntime(device, FakeRenderer(), clockMs = { now }, sleeper = { now += it })
    var launches = 0
    var reads = 0
    val failures = ArrayDeque<String>()
    val session = ToolSession(engine, true, { now >= stopAt }, { now += it }) { name, args ->
        if (name == "app") launches++
        if (name == "screenshot") reads++
        if (name == "screenshot" && failures.isNotEmpty()) {
            val message = failures.removeFirst()
            jObj("isError" to true, "structuredContent" to jObj(
                "code" to message.substringBefore(' '), "error" to message))
        } else engine.executeTool(name, args)
    }
    fun act(vararg steps: JObj) = session.execute(jObj("steps" to jArr(*steps))).objOrNull("structuredContent")!!
    val blank = "secure_surface (blank_or_secure_capture)"
    failures.addAll(listOf(blank, blank, blank))
    val opened = session.execute("app", jObj("action" to "open", "name" to "Demo App"))
        .objOrNull("structuredContent")!!
    check(launches == 1 && reads == 4 && opened["ok"] == true && opened.has("size"))
    check(session.diagnostics["observation_retries"] == 3 && protectedHandover(opened) == null)

    failures.addAll(listOf("window_mismatch (empty_root_bounds)", "secure_surface (capture_failed_5)"))
    check(act(jObj("tap" to "T02"))["ok"] == true)
    check(device.recorded == listOf("open:com.example.demo", "tap:910,350,80"))
    check(session.diagnostics["observation_retries"] == 2)

    repeat(4) { failures.add(blank) }
    val failed = act()
    check(failures.isEmpty() && failed["observation_error"] == blank && protectedHandover(failed) != null)
    for (error in listOf("secure_surface (capture_failed_6)", "secure_surface (capture_failed_2)",
            "protected_screen", "screen_locked", "protected_package")) {
        failures.add(error)
        val before = reads
        val denied = act()
        check(reads == before + 1 && denied["observation_error"] == error && protectedHandover(denied) != null)
    }
    failures.add(blank)
    stopAt = now + 100
    val before = reads
    check(act()["code"] == "cancelled" && now == stopAt && reads == before + 1)
}
