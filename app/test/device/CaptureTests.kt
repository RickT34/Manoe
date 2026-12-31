package io.manoe.agent

import io.manoe.agent.core.device.CaptureSequence
import io.manoe.agent.core.device.CapturedFrame
import io.manoe.agent.core.device.DeviceBackend
import io.manoe.agent.core.device.HudCaptureWait
import io.manoe.agent.core.device.policy.Rejected
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.jArr
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.tools.ToolRuntime

internal fun checkCaptureSequence() {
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
    val engine = ToolRuntime(backend, FakeRenderer(), clockMs = { now }, sleeper = { now += it })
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

internal fun checkSnapshotRetirement() {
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
    val engine = ToolRuntime(backend, FakeRenderer())
    val worker = java.util.concurrent.Executors.newFixedThreadPool(2)
    try {
        val shot = worker.submit<JObj> { engine.executeTool("screenshot", JObj()) }
        check(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
        worker.submit { engine.device.clearSnapshots() }.get(2, java.util.concurrent.TimeUnit.SECONDS)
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
