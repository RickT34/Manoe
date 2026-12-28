import asyncio
import logging
import time

from .adb import Adb, address, transport_key
from .execution import Error, Lane, Worker
from .registry import Registry

log = logging.getLogger("droidbox")


class Core:
    def __init__(self, path=":memory:", configured="", adb=None, factory=Worker, ime_targets="",
                 *, adb_enabled=True, agents=False):
        self.registry = Registry(path, configured if adb_enabled else "", adb_enabled=adb_enabled)
        self.agents = None
        if agents:
            from .agent import Hub
            self.agents = Hub(self.registry.db)
        self.sources = self.registry.aliases()
        self.adb = (adb or Adb()) if adb_enabled else None
        self.factory = factory
        self.ime_targets = {transport_key(target) for target in ime_targets.replace(",", " ").split()}
        self.lanes = {}
        self.states = {}
        self.online = {}
        self.retry = {}
        self.jobs = {}
        self.refresh()

    def refresh(self):
        self.devices = self.registry.devices() if self.adb else {}
        self.owners = {s: key for key, row in self.devices.items() for s in row["aliases"]}
        for device_id in self.lanes.keys() - self.devices.keys():
            self.lanes[device_id].bind(None, False)
        for device_id, row in self.devices.items():
            if device_id not in self.lanes:
                self.lanes[device_id] = Lane(device_id, self.factory, self.adb)
            self.sync_lane(device_id)

    def sync_lane(self, device_id):
        row = self.devices[device_id]
        lane = self.lanes[device_id]
        live = {self.online[s][2]: self.online[s][1] for s in row["aliases"] if s in self.online}
        serial = lane.serial if lane.serial in live else next(iter(live), None)
        lane.bind(serial, row["enabled"], live.get(serial))
        lane.ime_allowed = bool(serial and transport_key(serial) in self.ime_targets)
        row["serial"] = serial
        row["transport_id"] = lane.transport_id
        row["adb"] = "device" if serial else next(
            (self.states[s][0] for s in row["aliases"] if s in self.states), "offline")
        row["online"] = bool(serial)

    def listing(self):
        result = []
        for key, row in self.devices.items():
            lane = self.lanes[key]
            result.append(dict(row, heartbeat=lane.heartbeat, rpc=lane.rpc, busy=lane.active,
                               restore_pending=lane.pending_ime is not None or lane.pending_clip is not None,
                               takeover=lane.leased or lane.claiming))
        return result + (self.agents.listing() if self.agents else [])

    def resolve(self, device_id):
        if self.agents:
            if device_id is None:
                raise Error("explicit device_id required")
            if device_id.startswith("agent_"):
                return self.agents.resolve(device_id)
        if device_id is None:
            enabled = [k for k, row in self.devices.items() if row["enabled"]]
            if len(enabled) != 1:
                raise Error("specify device_id unless exactly one device is enabled")
            device_id = enabled[0]
        if device_id not in self.devices:
            raise Error("unknown device", 404)
        return self.lanes[device_id]

    def edit(self, device_id, **changes):
        if self.agents and device_id.startswith("agent_"):
            return self.agents.edit(device_id, **changes)
        self.resolve(device_id)
        self.registry.edit(device_id, **changes)
        self.refresh()
        return self.devices[device_id]

    def add(self, serial):
        if not self.adb:
            raise Error("ADB disabled", 403)
        serial = address(serial)
        device_id = self.registry.add(serial)
        if self.sources.get(serial) != "env":
            self.sources[serial] = "web"
        self.refresh()
        return self.devices[device_id]

    async def remove(self, serial):
        if not self.adb:
            raise Error("ADB disabled", 403)
        serial = address(serial)
        self.registry.remove(serial)
        self.sources[serial] = "removed"
        self.cancel_identity(serial)
        self.online.pop(serial, None)
        self.retry.pop(serial, None)
        self.refresh()
        job = self.jobs.get(("connect", serial))
        if job:
            job.cancel()
            await asyncio.gather(job, return_exceptions=True)
        if self.sources.get(serial) == "removed":
            await self.adb.disconnect(self.states[serial][2] if serial in self.states else serial)

    async def reconnect(self, device_id):
        lane = self.resolve(device_id)
        if lane.remote:
            raise Error("unsupported_agent_capability", 422)
        if lane.claiming or lane.leased or lane.active:
            raise Error("device busy")
        serial = lane.serial or self.devices[device_id]["aliases"][0]
        key = transport_key(serial)
        transport_id = lane.transport_id
        self.cancel_identity(key)
        self.online.pop(key, None)
        self.retry.pop(key, None)
        lane.bind(None, lane.enabled)
        self.refresh()
        if ":" in serial:
            await self.adb.connect(serial)
        elif transport_id:
            await self.adb.reconnect(transport_id)
        else:
            raise Error("no verified transport", 503)

    def schedule(self, key, operation, *args):
        if key in self.jobs:
            return

        async def run():
            try:
                await operation(*args)
            except (OSError, Error):
                log.warning("operation=%s status=failed", key[0])

        def finished(task):
            if self.jobs.get(key) is task:
                self.jobs.pop(key)

        task = self.jobs[key] = asyncio.create_task(run())
        task.add_done_callback(finished)

    def cancel_identity(self, serial):
        job = self.jobs.get(("identity", serial))
        if job:
            job.cancel()

    async def identify(self, serial, state):
        hardware = await self.adb.identity(state[1])
        if (not asyncio.current_task().cancelling() and self.states.get(serial) == state
                and self.sources.get(serial) != "removed"):
            owner = self.registry.identify(serial, hardware)
            if owner is None:
                return
            self.online[serial] = state
            self.retry.pop(serial, None)
            if self.owners.get(serial) == owner:
                self.sync_lane(owner)
            else:
                self.refresh()

    async def scan(self):
        if self.agents:
            self.agents.sweep()
        if not self.adb:
            return
        old = self.states
        try:
            self.states = await self.adb.devices()
        except OSError:
            self.states = {}
            log.warning("operation=discovery status=failed")
        changed = set()
        for serial, state in old.items():
            if self.states.get(serial) != state:
                self.online.pop(serial, None)
                self.cancel_identity(serial)
                changed.add(serial)
        added = False
        sources = self.sources
        for serial, state in self.states.items():
            if sources.get(serial) == "removed":
                continue
            if serial not in sources:
                # Count even an unidentified transport when choosing the default.
                self.registry.identify(serial, None)
                sources[serial] = "adb"
                added = True
            if old.get(serial) != state:
                changed.add(serial)
            if state[0] == "device" and state[1]:
                if serial not in self.online:
                    self.schedule(("identity", serial), self.identify, serial, state)
        if added:
            self.refresh()
        else:
            for owner in {self.owners[s] for s in changed if s in self.owners}:
                self.sync_lane(owner)
        now = time.monotonic()
        for serial, source in sources.items():
            if source not in ("env", "web") or self.states.get(serial, (None,))[0] == "device":
                continue
            delay, due = self.retry.get(serial, (2, 0))
            if now >= due and ("connect", serial) not in self.jobs:
                self.retry[serial] = (min(60, delay * 2), now + delay)
                self.schedule(("connect", serial), self.adb.connect, serial)
        for device_id in self.devices:
            lane = self.lanes[device_id]
            if (lane.serial and lane.enabled and not lane.active and not lane.waiters
                    and not lane.claiming and not lane.leased and now >= lane.next_probe):
                self.schedule(("probe", device_id), lane.probe)

    async def monitor(self):
        while True:
            await self.scan()
            await asyncio.sleep(2)

    async def close(self):
        if self.agents:
            for session in list(self.agents.sessions.values()):
                session.stop()
        for job in self.jobs.values():
            job.cancel()
        await asyncio.gather(*self.jobs.values(), return_exceptions=True)
        for lane in self.lanes.values():
            lane.bind(None, False, force=True)
            await lane.reaped()
            try:
                await lane.restore()
            except Error:
                log.warning("device=%s shutdown with IME restoration pending", lane.id)
        self.registry.db.close()
