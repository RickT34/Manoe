import asyncio
import subprocess
import time

import pytest

from droidbox import execution
from droidbox.execution import Error, Lane, Worker


class Simulation:
    def __init__(self):
        self.events = []
        self.block = asyncio.Event()
        self.started = asyncio.Event()
        self.reap = asyncio.Event()
        self.reap.set()

    def lane(self, serial):
        lane = Lane(serial, self.worker)
        lane.bind(serial, True, serial)
        return lane

    def worker(self, serial):
        sim = self
        sim.events.append((serial, "start"))

        class Fake:
            async def call(self, method, args):
                sim.events.append((serial, method))
                if method == "slow":
                    sim.started.set()
                    await sim.block.wait()
                if method == "fail":
                    raise ConnectionError("private contents")
                return method

            async def close(self):
                await sim.reap.wait()
                sim.events.append((serial, "reaped"))

        return Fake()


async def test_queue_parallel_cancel_and_expire(monkeypatch):
    sim = Simulation()
    a, b = sim.lane("a"), sim.lane("b")
    monkeypatch.setattr(execution, "QUEUE_SECONDS", 0.05)
    monkeypatch.setattr(execution, "MAX_WAITERS", 2)
    slow = asyncio.create_task(a.call("slow", {}))
    await asyncio.sleep(0)
    expired = asyncio.create_task(a.call("expired", {}))
    cancel = asyncio.create_task(a.call("cancel", {}))
    await asyncio.sleep(0)
    with pytest.raises(Error, match="full"):
        await a.call("overflow", {})
    cancel.cancel()
    with pytest.raises(asyncio.CancelledError):
        await cancel
    assert await b.call("parallel", {}) == "parallel"
    with pytest.raises(Error, match="queue timeout"):
        await expired
    assert not a.waiters
    sim.block.set()
    await slow
    await asyncio.gather(a.call("first", {}), a.call("second", {}))
    assert sim.events == [("a", "start"), ("a", "slow"), ("b", "start"),
                          ("b", "parallel"), ("a", "first"), ("a", "second")]


@pytest.mark.parametrize("reason", ["timeout", "cancel", "fail"])
async def test_reap_and_never_replay(monkeypatch, reason, caplog):
    sim = Simulation()
    sim.reap.clear()
    lane = sim.lane("a")
    monkeypatch.setitem(execution.TIMEOUTS, "slow", 0.03)
    task = asyncio.create_task(lane.call("fail" if reason == "fail" else "slow",
                                         {"text": "private contents"}))
    await asyncio.sleep(0)
    if reason == "cancel":
        await asyncio.wait_for(sim.started.wait(), 1)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
    else:
        with pytest.raises(Error, match="outcome unknown"):
            await task
    new = asyncio.create_task(lane.call("next", {}))
    await asyncio.sleep(0)
    assert not new.done()
    sim.reap.set()
    await new
    assert [op for _, op in sim.events] == [
        "start", "fail" if reason == "fail" else "slow", "reaped", "start", "next"]
    assert "private contents" not in caplog.text


async def test_disconnect_interrupts_active_and_discards_old_queued_work():
    sim = Simulation()
    lane = sim.lane("old")
    async with asyncio.timeout(2):
        active = asyncio.create_task(lane.call("slow", {}))
        await sim.started.wait()
        queued = asyncio.create_task(lane.call("queued", {}))
        await asyncio.sleep(0)
        assert len(lane.waiters) == 1
        lane.bind(None, True)
        lane.bind("new", True, "new")
        for task in (active, queued):
            with pytest.raises(Error, match="device changed"):
                await task
        assert not lane.active and not lane.waiters and lane.inflight is None
        await lane.call("recovered", {})
    assert sim.events == [("old", "start"), ("old", "slow"), ("old", "reaped"),
                          ("new", "start"), ("new", "recovered")]


@pytest.mark.parametrize("claim", [False, True])
async def test_queue_deadline_includes_reap(monkeypatch, claim):
    monkeypatch.setattr(execution, "QUEUE_SECONDS", 0.05)
    sim = Simulation()
    sim.reap.clear()
    lane = sim.lane("a")
    running = asyncio.create_task(lane.call("slow", {}))
    await asyncio.sleep(0)
    waiting = asyncio.create_task(lane.takeover() if claim else lane.call("click", {}))
    await asyncio.sleep(0.01)
    running.cancel()
    with pytest.raises(asyncio.CancelledError):
        await running
    with pytest.raises(Error, match="queue timeout"):
        await asyncio.wait_for(waiting, 1)
    assert not lane.active and not lane.claiming and not lane.leased
    assert lane.reaping and not lane.reaping.done()
    sim.reap.set()
    await lane.call("next", {})
    assert [op for _, op in sim.events] == ["start", "slow", "reaped", "start", "next"]


async def test_exclusive_takeover_drains_and_invalidates():
    sim = Simulation()
    lane = sim.lane("a")
    running = asyncio.create_task(lane.call("slow", {}))
    pending = asyncio.create_task(lane.call("click", {}))
    claim = asyncio.create_task(lane.takeover())
    with pytest.raises(Error, match="manual"):
        await pending
    assert not claim.done()
    with pytest.raises(Error, match="manual"):
        await lane.takeover()
    sim.block.set()
    await running
    grant = await claim
    assert grant["serial"] == "a"
    with pytest.raises(Error):
        lane.lease("wrong", release=True)
    with pytest.raises(Error):
        await lane.call("click", {})
    lane.expires = time.monotonic() + 1
    lane.lease(grant["token"])
    assert lane.expires > time.monotonic() + 20
    lane.expires = 0
    with pytest.raises(Error):
        lane.lease(grant["token"])
    next_grant = await lane.takeover()
    with pytest.raises(Error):
        lane.lease(grant["token"], release=True)
    lane.lease(next_grant["token"], release=True)
    await lane.call("click", {})
    assert sim.events.count(("a", "click")) == 1


async def test_process_persistent_then_killed(monkeypatch):
    # Real IPC and OS processes, with no Android libraries in the child.
    popen = subprocess.Popen
    script = """
import os, socket, sys, time
from droidbox.worker import serve
class Device:
    info = {"pid": os.getpid()}
    def app_current(self):
        return {"package": "test", "activity": "Test"}
    def window_size(self):
        return (720, 1280)
    def dump_hierarchy(self):
        time.sleep(60)
serve(socket.socket(fileno=int(sys.argv[1])), Device())
"""

    def simulated(command, **opts):
        assert command[1:4] == ["-m", "droidbox.worker", "mock"]
        return popen([command[0], "-c", script, command[-1]], **opts)

    monkeypatch.setattr(subprocess, "Popen", simulated)
    lane = Lane("mock", Worker)
    lane.bind("mock", True, "mock")
    try:
        first = await lane.call("device_info", {})
        assert await lane.call("device_info", {}) == first
        process = lane.worker.process
        monkeypatch.setitem(execution.TIMEOUTS, "ui_tree", 0.03)
        with pytest.raises(Error, match="timeout"):
            await lane.call("ui_tree", {})
        assert await lane.call("device_info", {}) != first
        assert process.returncode is not None
    finally:
        lane.recycle()
        await lane.reaped()
