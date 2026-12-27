"""Offline only. Increase DROIDBOX_STRESS_ROUNDS for longer runs."""

import asyncio
import os

import pytest

from droidbox.core import Core
from droidbox.execution import Error
from test_core import FakeAdb, FakeWorker, scan


async def test_sustained_simulated_devices():
    rounds = int(os.getenv("DROIDBOX_STRESS_ROUNDS", "20"))
    assert 1 <= rounds <= 10000
    count = 12
    seen, busy = set(), set()

    class Checked(FakeWorker):
        async def call(self, method, args):
            assert self.transport_id not in busy
            busy.add(self.transport_id)
            try:
                await asyncio.sleep(0)
                if method == "probe":
                    return {}
                key = (self.transport_id, args["sequence"])
                assert key not in seen
                seen.add(key)
                return key
            finally:
                busy.remove(self.transport_id)

    adb = FakeAdb(**{f"test{i}": None for i in range(count)})
    core = Core(adb=adb, factory=Checked)
    reads = []
    core.registry.db.set_trace_callback(lambda s: reads.append(1) if "SELECT" in s else None)
    try:
        async with asyncio.timeout(10 + .1 * rounds):
            await scan(core)
            assert len(reads) <= 2 * count + 1
            reads.clear()
            lanes = [core.resolve(row["id"]) for row in core.listing()]
            assert len(lanes) == count
            for iteration in range(rounds):
                await scan(core)
                async with asyncio.TaskGroup() as tasks:
                    batch = [(lane.transport_id, i, tasks.create_task(lane.call("read", {"sequence": i})))
                             for lane in lanes for i in range(iteration * 4, iteration * 4 + 4)]
                for transport, seq, task in batch:
                    assert task.result() == (transport, seq)
                assert not busy
                assert all(not lane.waiters and not lane.active and lane.inflight is None for lane in lanes)
            assert not reads and len(seen) == rounds * 4 * count
    finally:
        await core.close()


async def test_delayed_identity_cannot_revive_removed_alias():
    started = asyncio.Event()
    old = "old:5555"

    class SlowIdentity(FakeAdb):
        async def identity(self, tid):
            if tid == self.transports[old]:
                started.set()
                try:
                    await asyncio.Event().wait()
                except asyncio.CancelledError:
                    # An underlying I/O request can finish after cancellation.
                    await asyncio.sleep(0)
                    return "previous-device"
            return "previous-device"

    adb = SlowIdentity(**{old: None, "usb": None})
    core = Core(adb=adb, factory=FakeWorker)
    try:
        async with asyncio.timeout(2):
            original = core.add(old)["id"]
            await core.scan()
            await started.wait()
            await core.remove(old)
            await asyncio.gather(*core.jobs.values())
            await scan(core)
            assert old not in core.online
            row, = core.listing()
            assert row["aliases"] == ["usb"] and row["serial"] == "usb"
            with pytest.raises(Error, match="unknown device"):
                core.resolve(original)
            assert core.resolve(None).serial == "usb"
    finally:
        await core.close()


async def test_discovery_outage_then_transport_recovery():
    class Unstable(FakeAdb):
        outage = False

        async def devices(self):
            if self.outage:
                raise TimeoutError
            return await super().devices()

    adb = Unstable(usb="phone-one")
    core = Core(adb=adb, factory=FakeWorker)
    try:
        async with asyncio.timeout(2):
            await scan(core)
            lane = core.resolve(None)
            await lane.call("device_info", {})
            old_worker = lane.worker
            adb.outage = True
            await scan(core)
            with pytest.raises(Error, match="offline"):
                await lane.call("click", {})
            adb.outage = False
            adb.transports["usb"] = "765"
            await scan(core)
            assert core.resolve(None) is lane
            assert (await lane.call("device_info", {}))["transport_id"] == "765"
            assert lane.worker is not old_worker and old_worker.calls == ["device_info"]
    finally:
        await core.close()
