package io.manoe.agent

import io.manoe.agent.core.device.DeviceBackend
import io.manoe.agent.core.device.VisualEvent
import io.manoe.agent.core.device.policy.Rejected
import io.manoe.agent.core.json.JArr
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.jArr
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.mcp.McpSession
import io.manoe.agent.core.runner.protectedHandover
import io.manoe.agent.core.tools.ToolRuntime
import io.manoe.agent.core.tools.act.ToolSession

internal fun checkGestureArguments() {
    val device = FakeDeviceBackend()
    var now = 0L
    val engine = ToolRuntime(device, FakeRenderer(), clockMs = { now }, sleeper = { now += it })
    val act = ToolSession(engine, true, { false }, { now += it }) { name, args ->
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

internal fun checkBatchAndZoom() {
    val device = FakeDeviceBackend()
    var now = 0L
    val events = mutableListOf<VisualEvent>()
    val engine = ToolRuntime(device, FakeRenderer(), clockMs = { now }, sleeper = { now += it },
        onVisualEvent = { events.add(it) })
    val session = McpSession(engine)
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

internal fun checkLaunchHint() {
    val device = FakeDeviceBackend()
    val hint = "Check background launch permission."
    val backend = object : DeviceBackend by device {
        override fun dashboardFocused() = true
        override fun deviceMetadata() = device.deviceMetadata().copy(launchHint = hint)
    }
    var now = 0L
    val engine = ToolRuntime(backend, FakeRenderer(), clockMs = { now }, sleeper = { now += it })
    var protected = false
    val actions = ToolSession(engine, true, { false }, { now += it }) { name, args ->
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
    val badBounds = ToolSession(engine, true, { false }, { now += it }) { name, args ->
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
    for ((pkg, name) in device.apps(now)) {
        device.transientTreeFailures = 2 // Both stability samples lack a hierarchy.
        val imageOnly = open(name)
        check(imageOnly["opened"] == pkg && imageOnly["ok"] == true && !imageOnly.has("ui"))
    }
    device.ignoreOpen = true
    val wrongApp = open("Demo App")
    check(wrongApp["code"] == "launch_unverified" && !wrongApp.has("opened"))
}

internal fun checkToolSession() {
    val device = FakeDeviceBackend()
    var now = 100L
    val engine = ToolRuntime(device, FakeRenderer(), clockMs = { now }, sleeper = { now += it })
    val act = ToolSession(engine, true, { false }, { now += it }) { name, args ->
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
        val settling = steps.isNotEmpty() && !steps.last().has("wait") && !steps.last().has("find")
        check(now - before == ms.toLong() && device.captures == captures + (if (settling) 2 else 1)) { steps.toList() }
        if (settling) check(act.diagnostics["settled"] == true && act.diagnostics["stability_samples"] == 2)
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
    val cancelled = McpSession(engine).call("act", jObj("steps" to jArr(jObj("wait" to 60000), tap))) { now >= cancelAt }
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
