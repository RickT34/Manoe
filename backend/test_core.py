import asyncio
import base64

import httpx
import pytest

from droidbox import http, mcp
from droidbox.adb import Adb, hardware_id
from droidbox.core import Core
from droidbox.execution import Error


class FakeAdb:
    def __init__(self, **ids):
        self.ids = ids
        self.transports = {}
        self.actions = []

    async def devices(self):
        for serial in self.ids:
            self.transports.setdefault(serial, str(len(self.transports) + 1))
        return {s: ("device", self.transports[s], s) for s in self.ids}

    async def connect(self, serial):
        self.actions.append(("connect", serial))

    async def disconnect(self, serial):
        self.actions.append(("disconnect", serial))

    async def reconnect(self, serial):
        self.actions.append(("reconnect", serial))

    async def identity(self, transport_id):
        return next(self.ids[s] for s in self.ids if self.transports[s] == transport_id)


class FakeWorker:
    def __init__(self, transport_id):
        self.transport_id = transport_id
        self.calls = []

    async def call(self, method, args):
        self.calls.append(method)
        if method == "screenshot":
            return {"data": base64.b64encode(b"image").decode(),
                    "mime": "image/jpeg", "meta": {"snapshot_id": "fixture"}}
        return {"transport_id": self.transport_id}

    async def close(self):
        pass


async def scan(core):
    await core.scan()
    await asyncio.gather(*core.jobs.values())


async def test_alias_persistence_and_no_fallback(tmp_path):
    path = tmp_path / "core.sqlite"
    adb = FakeAdb(usb="abcdef1234")
    core = Core(path, adb=adb, factory=FakeWorker)
    await scan(core)
    usb = core.resolve(None)
    core.edit(usb.id, name="Personal", enabled=False)
    core.add("phone:5555")
    adb.ids["phone:5555"] = "abcdef1234"
    await scan(core)
    assert len(core.listing()) == 1
    assert core.listing()[0]["aliases"] == ["usb", "phone:5555"]
    with pytest.raises(Error):
        await usb.call("click", {})
    await core.close()
    del adb.ids["usb"]
    core = Core(path, adb=adb, factory=FakeWorker)
    await scan(core)
    row, = core.listing()
    assert row["name"] == "Personal" and not row["enabled"] and row["id"] == usb.id
    assert row["serial"] == "phone:5555"
    core.edit(row["id"], enabled=True)
    offline = core.add("other:5555")
    with pytest.raises(Error, match="exactly one"):
        core.resolve(None)
    with pytest.raises(Error, match="offline"):
        await core.resolve(offline["id"]).call("key", {})
    await core.remove("other:5555")
    assert core.resolve(None).id == usb.id
    await core.close()


async def test_reused_target_requires_hardware_after_restart(tmp_path):
    adb = FakeAdb(**{"phone:5555": "first-device"})
    path = tmp_path / "db"
    core = Core(path, "phone:5555", adb, FakeWorker)
    await scan(core)
    old = core.resolve(None).id
    core.edit(old, name="Original")
    await core.close()
    adb.ids["phone:5555"] = None
    core = Core(path, "phone:5555", adb, FakeWorker)
    await scan(core)
    assert not core.listing()[0]["online"]
    with pytest.raises(Error, match="offline"):
        await core.resolve(old).call("click", {})
    adb.ids["phone:5555"] = "different-device"
    await scan(core)
    assert core.resolve(None).id != old
    with pytest.raises(Error, match="unknown"):
        core.resolve(old)
    assert core.listing()[0]["name"] != "Original"
    await core.close()


async def test_upgrade_duplicate_tcp_aliases(tmp_path):
    path = tmp_path / "db"
    core = Core(path)
    core.add("phone:5555")
    original = core.registry.identify("Phone:5555", "original")
    await core.close()
    core = Core(path, adb=FakeAdb(**{"phone:5555": None}), factory=FakeWorker)
    await scan(core)
    row, = core.listing()
    assert row["id"] == original and row["removable"] == ["phone:5555"]
    assert not row["online"]
    await core.close()


async def test_mixed_case_transport_preserves_adb_serial():
    class Mixed(Adb):
        async def run(self, *args):
            if args == ("devices", "-l"):
                return "List of devices attached\nMyPhone:5555 device transport_id:7\n"
            if args == ("-t", "7", "shell", "getprop"):
                return "[ro.serialno]: [ZX17BG4D]"
            assert args == ("disconnect", "MyPhone:5555")
            return ""

    core = Core(adb=Mixed(), factory=FakeWorker)
    core.add("MYPHONE:5555")
    await scan(core)
    row, = core.listing()
    assert row["serial"] == "MyPhone:5555" and row["aliases"] == ["myphone:5555"]
    assert (await core.resolve(None).call("device_info", {}))["transport_id"] == "7"
    await core.remove("myPhone:5555")
    await scan(core)
    assert core.listing() == []
    await core.close()


async def test_address_reused_before_scan():
    serial = "phone:5555"
    adb = FakeAdb(**{serial: None})
    attempts = []

    class Pinned(FakeWorker):
        async def call(self, method, args):
            attempts.append((self.transport_id, method))
            if self.transport_id != adb.transports[serial]:
                raise ConnectionError
            return await super().call(method, args)

    core = Core(adb=adb, factory=Pinned)
    await scan(core)
    lane = core.resolve(None)
    await lane.call("window_size", {})
    adb.transports[serial] = "2"
    for method in ("click", "upload"):
        with pytest.raises(Error, match="worker failed"):
            await lane.call(method, {})
    assert attempts == [("1", "window_size"), ("1", "click"), ("1", "upload")]
    lease = await lane.takeover()
    assert lease["transport_id"] == "1"
    await scan(core)
    assert lane.transport_id == "2"
    with pytest.raises(Error, match="transport"):
        lane.lease(lease["token"])
    lane.lease(lease["token"], release=True)
    await lane.call("window_size", {})
    assert attempts[-1] == ("2", "window_size")
    await core.close()


@pytest.mark.parametrize("field", ["", "transport_id:0", "transport_id:bad"])
async def test_no_transport_no_dispatch(field):
    class Missing(Adb):
        async def run(self, *args):
            assert args == ("devices", "-l")
            return f"List of devices attached\nusb device {field}\n"

    core = Core(adb=Missing(), factory=FakeWorker)
    await scan(core)
    with pytest.raises(Error, match="offline"):
        await core.resolve(None).takeover()
    await core.close()


async def test_redroids_watchdog_and_backoff():
    assert hardware_id("[ro.serialno]: [ZX17BG4D]") == "zx17bg4d"
    assert not hardware_id("[ro.serialno]: [0123456789ABCDEF]")
    generic = hardware_id("[ro.product.name]: [redroid_arm64]\n[ro.serialno]: [ZX17BG4D]")
    assert generic is None
    adb = FakeAdb(**{"a:5555": generic, "b:5555": generic})
    core = Core(configured="a:5555,b:5555,late:5555", adb=adb, factory=FakeWorker)
    await scan(core)
    a, b, late = core.lanes.values()
    lease = await a.takeover()
    await scan(core)
    assert adb.actions == [("connect", "late:5555")]
    assert b.heartbeat and b.rpc == "ok" and b.worker.calls == ["probe"]
    assert a.worker is None
    a.lease(lease["token"], release=True)
    await scan(core)
    assert a.worker.calls == ["probe"]
    previous = b.worker
    del adb.ids["a:5555"]
    await scan(core)
    assert not a.serial and not a.worker and b.worker is previous
    adb.ids["a:5555"] = generic
    await scan(core)
    await scan(core)
    assert a.worker.calls == ["probe"]
    assert not late.serial
    await core.close()


async def test_web_api(tmp_path):
    adb = FakeAdb()
    core = Core(tmp_path / "web", adb=adb, factory=FakeWorker)
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=http.build(core)),
                                 base_url="http://core") as client:
        assert (await client.post("/tcp", json={"address": "-p 123"})).status_code == 422
        body = {"address": "phone:5555"}
        row = (await client.post("/tcp", json=body)).json()
        path = "/devices/" + row["id"]
        assert (await client.post(path + "/takeover")).status_code == 503
        adb.ids["phone:5555"] = "ABCDE12345"
        await scan(core)
        assert (await client.patch(path, json={"enabled": "false"})).status_code == 422
        assert (await client.patch(path, json={"name": "Main"})).json()["name"] == "Main"
        lease = (await client.post(path + "/takeover")).json()
        assert lease["serial"] == "phone:5555"
        assert (await client.post(path + "/takeover")).status_code == 423
        assert (await client.post(path + "/renew", json={"token": "bad"})).status_code == 409
        assert (await client.post(path + "/renew", json=lease)).json() == lease
        assert (await client.get(path + "/files")).status_code == 423
        assert (await client.post(path + "/release", json=lease)).status_code == 200
        assert (await client.post(path + "/reconnect")).status_code == 202
        assert (await client.request("DELETE", "/tcp", json=body)).status_code == 200
        await scan(core)
        assert (await client.get("/devices")).json() == []
        assert adb.actions == [("connect", "phone:5555"), ("disconnect", "phone:5555")]
    await core.close()


async def test_lease_survives_transport_change():
    adb = FakeAdb(usb="hardware1")
    core = Core(adb=adb, factory=FakeWorker)
    await scan(core)
    lane = core.resolve(None)
    token = (await lane.takeover())["token"]
    adb.ids.clear()
    await scan(core)
    adb.ids["phone:5555"] = "hardware1"
    await scan(core)
    assert core.resolve(None) is lane and lane.serial == "phone:5555"
    with pytest.raises(Error, match="transport"):
        lane.lease(token)
    with pytest.raises(Error, match="manual"):
        await lane.call("click", {})
    lane.lease(token, release=True)
    await core.close()


async def test_unidentified_phone_prevents_default_selection():
    adb = FakeAdb(first="serial1")
    core = Core(adb=adb, factory=FakeWorker)
    await scan(core)
    assert core.resolve(None).serial == "first"
    adb.ids["second"] = "serial2"
    await core.scan()
    with pytest.raises(Error, match="exactly one"):
        core.resolve(None)
    await core.close()


async def test_rpc_failure_recovers_only_affected_device():
    class Unhealthy(FakeWorker):
        broken = True

        async def call(self, method, args):
            if self.transport_id == "1" and self.broken:
                raise ConnectionError
            return await super().call(method, args)

    core = Core(adb=FakeAdb(bad=None, healthy=None), factory=Unhealthy)
    await scan(core)
    await scan(core)
    bad, good = core.lanes.values()
    unaffected = good.worker
    assert bad.rpc == "failed" and bad.worker is None
    assert bad.failures == 1 and bad.next_probe > 0
    Unhealthy.broken = False
    bad.next_probe = 0
    await scan(core)
    assert bad.rpc == "ok" and bad.heartbeat and good.worker is unaffected
    await core.close()


async def test_streamable_protocol_with_shared_lease():
    core = Core(adb=FakeAdb(usb=None), factory=FakeWorker)
    await scan(core)
    app = mcp.build(core).streamable_http_app()
    async with app.router.lifespan_context(app), httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app), base_url="http://test",
        headers={"accept": "application/json, text/event-stream"},
    ) as client:
        async def rpc(method, **params):
            result = await client.post("/mcp", json={
                "jsonrpc": "2.0", "id": 10, "method": method, "params": params,
            })
            assert result.status_code == 200
            return result.json()["result"]

        init = await rpc("initialize", protocolVersion="2025-06-18", capabilities={},
                         clientInfo={"name": "test", "version": "1"})
        client.headers["MCP-Protocol-Version"] = init["protocolVersion"]
        assert {tool["name"] for tool in (await rpc("tools/list"))["tools"]} == {
            "device_list", "device_info", "ui_tree", "screenshot",
            "find", "wait_for", "app", "click", "swipe", "input_text", "key", "batch",
        }
        shot = await rpc("tools/call", name="screenshot", arguments={})
        image, = shot["content"]
        assert image["type"] == "image" and image["mimeType"] == "image/jpeg"
        assert shot["structuredContent"]["snapshot_id"] == "fixture"
        assert base64.b64decode(image["data"]) == b"image"
        lane = core.resolve(None)
        await lane.takeover()
        denied = await rpc("tools/call", name="click", arguments={"x": 1, "y": 2})
        assert denied["isError"]
        lane.lease(lane.token, release=True)
        invalid = await rpc("tools/call", name="app", arguments={"action": "open", "package": "a.b;id"})
        assert invalid["isError"]
        assert lane.worker.calls == ["screenshot"]
    await core.close()
