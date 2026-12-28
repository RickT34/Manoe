"""In-process HTTP and MCP tests. No external sockets or Android services."""
import asyncio
import base64
import io
import json
import ssl
from types import SimpleNamespace
from contextlib import asynccontextmanager
from urllib.parse import parse_qs, urlsplit

import httpx
import pytest
from mcp import ClientSession
from mcp.client.streamable_http import streamable_http_client
from PIL import Image

from app import production
from droidbox import agent
from droidbox import http as management
from droidbox.agent_driver import AgentDriver
from droidbox.agent_http import gateway
from droidbox.execution import Error

ORIGIN = "https://localhost:8000"
ROOT = "/agent/v1/"
META = dict(model="test", sdk=34, width=160, height=180, capabilities=sorted(agent.OPS))
INFO = dict(width=160, height=180, model="test", sdk=34, package="test.app", activity=".Main",
            rotation=0, screenOn=True)


@pytest.fixture
async def env(tmp_path, monkeypatch):
    monkeypatch.setenv("DROIDBOX_MCP_GATEWAY", "192.0.2.1")
    monkeypatch.setenv("DROIDBOX_NO_ADB", "1")
    monkeypatch.setenv("DROIDBOX_AGENT_ORIGIN", ORIGIN)
    monkeypatch.setenv("DROIDBOX_DATA", str(tmp_path))
    monkeypatch.setenv("ADB_ADDRESSES", "should-never:5555")
    monkeypatch.delenv("DROIDBOX_TLS_CERT", raising=False)
    monkeypatch.delenv("DROIDBOX_TLS_KEY", raising=False)
    monkeypatch.delenv("DROIDBOX_LEGACY_TOOLS", raising=False)
    monkeypatch.setenv("PATH", "")
    core, app, tls = production()
    assert core.adb is None
    await core.scan()
    assert not core.jobs and not core.listing()
    ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER).load_cert_chain(tls["ssl_certfile"], tls["ssl_keyfile"])
    store = core.agents.store
    link = store.pair_link(ORIGIN, tmp_path / "agent.crt")
    parts = parse_qs(urlsplit(link).query)
    assert len(parts["pin"][0]) == 64 and parts["url"] == [ORIGIN]
    code = parts["code"][0]
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url=ORIGIN) as client:
        body = dict(code=code, name="Example")
        response = (await client.post(ROOT+"pair", json=body)).raise_for_status().json()
        assert (await client.post(ROOT+"pair", json=body)).status_code == 401
        client.headers["Authorization"] = "Bearer " + response["token"]
        try:
            yield core, app, client, response["device_id"], store.rotate()
        finally:
            await core.close()


async def start(client, meta=META):
    return (await client.post(ROOT+"session", json=meta)).raise_for_status().json()


@asynccontextmanager
async def sdk(app, token, peer="127.0.0.1"):
    async with app.router.lifespan_context(app), httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app, client=(peer, 9456)), headers={"Authorization":"Bearer " + token},
    ) as http:
        async with streamable_http_client(ORIGIN+"/mcp", http_client=http) as (rx, tx, _):
            async with ClientSession(rx, tx) as client:
                await client.initialize()
                yield client


async def test_protocol(env):
    core, app, phone, uid, secret = env
    session = await start(phone)
    assert (await phone.post(ROOT+"session", json=META)).status_code == 409
    assert (await phone.post("/mcp", json={})).status_code == 401
    assert (await phone.post("http://localhost/agent/v1/stop", json=session)).status_code == 403
    assert (await phone.get("/devices")).status_code == 404
    assert (await phone.post(ROOT+"shell", json=session)).status_code == 404
    assert (await phone.post(ROOT+"stop", json={"session_id": "incorrect"})).status_code == 409
    assert (await phone.post(ROOT+"stop", json=session)).status_code == 200
    assert not core.listing()[0]["online"]
    first = session
    session = await start(phone)
    assert first != session
    core.edit(uid, enabled=False)
    assert (await phone.post(ROOT+"session", json=META)).status_code == 403
    assert (await phone.post(ROOT+"revoke", json={})).status_code == 200
    assert (await phone.post(ROOT+"session", json=META)).status_code == 401
    assert core.listing() == []


async def fake_phone(client, session, actions, info=INFO):
    png = io.BytesIO()
    Image.new("RGB", (160, 180), "white").save(png, "PNG")
    results = {
        "info": info,
        "screenshot": {"png": base64.b64encode(png.getvalue()).decode()},
        "tree": {"xml": '<hierarchy><node text="Go" bounds="[10,10][40,40]" clickable="true"/>'
                        '<node password="true" text="secret" bounds="[0,40][10,60]"/></hierarchy>'},
        "apps": {"apps": [{"name": "Test", "package": "test.app"}]},
    }
    while True:
        response = await client.post(ROOT+"poll", json=session)
        if response.status_code == 409:
            return
        job = response.raise_for_status().json()
        if not job:
            continue
        assert set(job) == {"id", "op", "args", "timeout_ms", "poll_wait_ms"}
        assert type(job["poll_wait_ms"]) is int and job["poll_wait_ms"] >= 0
        if job["op"] in {"tap", "swipe", "input"}:
            assert job["args"]["expected"] == {k: INFO[k] for k in ("package", "width", "height", "rotation")}
        assert 0 < job["timeout_ms"] <= 45000
        if job["op"] not in results:
            actions.append(job["op"])
        result = results.get(job["op"], {"ok": True})
        reply = dict(session, id=job["id"], result=result)
        (await client.post(ROOT+"result", json=reply)).raise_for_status()
        assert (await client.post(ROOT+"result", json=reply)).status_code == 409


@pytest.mark.parametrize("api", [31, 34])
async def test_real_mcp_without_adb(env, api):
    core, app, client, uid, secret = env
    session = await start(client, dict(META, sdk=api))
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=management.build(core)),
                                 base_url="http://localhost") as admin:
        record, = (await admin.get("/devices")).raise_for_status().json()
        assert record["sdk"] == api and set(record["capabilities"]) == agent.OPS
    actions = []
    async with asyncio.timeout(10), asyncio.TaskGroup() as group:
        group.create_task(fake_phone(client, session, actions, dict(INFO, sdk=api)))
        async with sdk(app, secret) as m:
            assert len((await m.list_tools()).tools) == 11
            assert (await m.call_tool("device_info", {})).isError
            devices = (await m.call_tool("device_list", {})).structuredContent["result"]
            assert devices[0]["id"] == uid and "session_id" not in devices[0]
            assert record == devices[0]

            async def call(tool, **args):
                reply = await m.call_tool(tool, dict(device_id=uid, **args))
                assert not reply.isError, reply.content[0].type
                return reply

            info = await call("device_info")
            assert (info.structuredContent or json.loads(info.content[0].text))["width"] == 160
            assert "secret" not in str(await call("ui_tree", compact=True))
            assert "secret" not in str(await call("find", xpath="//node"))
            await call("wait_for", condition="visible", selector={"text": "Go"})
            shot = await call("screenshot", annotate=True, include_ui=True)
            assert shot.content[0].type == "image"
            await call("click", snapshot_id=shot.structuredContent["snapshot_id"], target_id="T01")
            await call("swipe", direction="up")
            await call("input_text", text="hello", clear=True)
            await call("key", key="home")
            await call("app", action="list")
            await call("app", action="open", name="Test")
            for action in ("stop", "restart", "install"):
                assert (await m.call_tool("app", dict(device_id=uid, action=action, package="test.app"))).isError
        await client.post(ROOT+"stop", json=session)
    assert actions == ["tap", "swipe", "input", "key", "open"]


async def test_protected_diagnostics_and_dashboard_launch(env):
    _, app, phone, uid, secret = env
    session = await start(phone, dict(META, sdk=31))
    info = dict(INFO, sdk=31, package="", activity="must-not-escape")
    actions = []
    async with asyncio.timeout(10), asyncio.TaskGroup() as group:
        group.create_task(fake_phone(phone, session, actions, info))
        async with sdk(app, secret) as m:
            async def call(tool, **args):
                return await m.call_tool(tool, dict(device_id=uid, **args))
            reply = await call("device_info")
            assert not reply.isError
            data = reply.structuredContent or json.loads(reply.content[0].text)
            assert data["sdkInt"] == 31 and data["foregroundProtected"]
            assert data["current_app"] == {"package": "", "activity": ""}
            assert not data["canOpenFromDashboard"] and "must-not-escape" not in str(data)
            assert not (await call("app", action="info", package="test.app")).isError
            assert (await call("app", action="open", package="test.app")).isError
            info["canOpen"] = True
            for tool, args in (("input_text", dict(text="test")), ("key", dict(key="back")),
                               ("screenshot", {}), ("click", dict(x=10, y=12))):
                assert (await call(tool, **args)).isError
            assert not (await call("app", action="open", package="test.app")).isError
            assert actions == ["open"]
        await phone.post(ROOT+"stop", json=session)


async def test_revoke_pending_and_queued(env):
    core, _, client, uid, _ = env
    session = await start(client)
    lane = core.resolve(uid)
    async with asyncio.timeout(3):
        first = asyncio.create_task(lane.call("device_info", {}))
        cmd = (await client.post(ROOT+"poll", json=session)).json()
        queued = asyncio.create_task(lane.call("device_info", {}))
        await asyncio.sleep(0)
        assert (await client.post(ROOT+"poll", json=session)).status_code == 409
        await client.post(ROOT+"revoke", json={})
        for task in (first, queued):
            with pytest.raises(Error):
                await task
        late = dict(session, id=cmd["id"], result=INFO)
        assert (await client.post(ROOT+"result", json=late)).status_code == 401


@pytest.mark.parametrize("cancel", [False, True])
async def test_late_read_does_not_complete_successor(env, monkeypatch, cancel):
    core, _, client, uid, _ = env
    from droidbox.execution import TIMEOUTS
    if not cancel:
        monkeypatch.setitem(TIMEOUTS, "device_info", .1)
    session = await start(client)
    lane = core.resolve(uid)
    async with asyncio.timeout(3):
        task = asyncio.create_task(lane.call("device_info", {}))
        cmd = (await client.post(ROOT+"poll", json=session)).json()
        successor = asyncio.create_task(lane.call("window_size", {}))
        if cancel:
            task.cancel()
        with pytest.raises(asyncio.CancelledError if cancel else Error):
            await task
        second = (await client.post(ROOT+"poll", json=session)).raise_for_status().json()
        assert second["id"] != cmd["id"]
        late = dict(session, id=cmd["id"], result=INFO)
        assert (await client.post(ROOT+"result", json=dict(late, id="wrong"))).status_code == 409
        assert (await client.post(ROOT+"result", json=late)).raise_for_status().json() == {}
        assert (await client.post(ROOT+"result", json=late)).status_code == 409
        assert not successor.done()
        await respond(client, session, second, dict(INFO, width=240))
        assert await successor == dict(width=240, height=180)
        monkeypatch.setattr(agent, "POLL", .01)
        assert (await client.post(ROOT+"poll", json=session)).json() == {}


async def respond(client, session, cmd, result):
    response = await client.post(ROOT+"result", json=dict(session, id=cmd["id"], result=result))
    assert response.raise_for_status().json() == {}


@pytest.mark.parametrize("op", ["info", "tap"])
async def test_undelivered_command_removed(env, op):
    core, _, client, uid, _ = env
    session = await start(client)
    lane = core.resolve(uid)
    async with asyncio.timeout(3):
        task = asyncio.create_task(lane.command(op, {}, agent.time.monotonic()+1))
        await asyncio.sleep(0)
        assert lane.pending and not lane.pending.delivered
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        assert lane.pending is None
        next_read = asyncio.create_task(lane.call("device_info", {}))
        cmd = (await client.post(ROOT+"poll", json=session)).raise_for_status().json()
        assert cmd["op"] == "info"
        await respond(client, session, cmd, INFO)
        assert (await next_read)["width"] == 160


@pytest.mark.parametrize("cancel", [False, True])
async def test_ambiguous_write_closes_session_without_replay(env, monkeypatch, cancel):
    from droidbox.execution import TIMEOUTS
    core, _, client, uid, _ = env
    session = await start(client)
    lane = core.resolve(uid)
    if not cancel:
        monkeypatch.setitem(TIMEOUTS, "click", .2)
    async with asyncio.timeout(3):
        task = asyncio.create_task(lane.call("click", dict(x=1, y=2)))
        first = (await client.post(ROOT+"poll", json=session)).json()
        await respond(client, session, first, INFO)
        cmd = (await client.post(ROOT+"poll", json=session)).json()
        assert cmd["op"] == "tap"
        if cancel:
            task.cancel()
        with pytest.raises(asyncio.CancelledError if cancel else Error):
            await task
        assert lane.closed
        assert (await client.post(ROOT+"result", json=dict(session, id=cmd["id"], result={"ok": True}))).status_code == 409
        assert (await client.post(ROOT+"poll", json=session)).status_code == 409


async def test_observation_timeout_then_late_android_error(env, monkeypatch):
    from droidbox import execution
    core, _, client, uid, _ = env
    session = await start(client)
    lane = core.resolve(uid)
    assert execution.budget("screenshot", {"wait_ms": 500}, True) == 25.5
    assert execution.budget("screenshot", {}, False) == 10
    monkeypatch.setattr(execution, "AGENT_SCREENSHOT_SECONDS", .2)
    async with asyncio.timeout(3):
        task = asyncio.create_task(lane.call("click", dict(x=1, y=2), observation=dict(wait_ms=0)))
        for op, result in [("info", INFO), ("tap", {"ok": True}), ("info", INFO)]:
            cmd = (await client.post(ROOT+"poll", json=session)).json()
            assert cmd["op"] == op
            await respond(client, session, cmd, result)
        shot = (await client.post(ROOT+"poll", json=session)).json()
        assert shot["op"] == "screenshot"
        outcome = await task
        assert outcome["action_completed"] and outcome["retry"] is False and outcome["observation_error"]
        response = await client.post(ROOT+"result", json=dict(session, id=shot["id"], error="timeout"))
        assert response.raise_for_status().json() == {}
        assert core.resolve(uid) is lane


async def test_expiry_limits_and_peer_restrictions(env, tmp_path):
    core, app, phone, uid, secret = env
    store = core.agents.store
    link = store.pair_link(ORIGIN, tmp_path / "agent.crt")
    code = parse_qs(urlsplit(link).query)["code"][0]
    store.db.execute("UPDATE pairing SET expires=0")
    assert (await phone.post(ROOT+"pair", json={"name":"expired", "code":code})).status_code == 401
    assert (await phone.post(ROOT+"session", json=dict(META, model="x"*5000))).status_code == 413
    assert (await phone.post(ROOT+"session", json=dict(META, capabilities=["info", "shell"]))).status_code == 422
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app, client=("192.0.2.99", 9001)), base_url=ORIGIN,
        headers={"Authorization":"Bearer " + secret},
    ) as lan:
        assert (await lan.post("/mcp", json={})).status_code == 404
        assert (await lan.get("/health")).status_code == 404
        assert (await lan.post(ROOT+"session", json=META)).status_code == 401
    session = await start(phone, dict(META, capabilities=["info"]))
    lane = core.resolve(uid)
    for op, args in (("key", {"key":"home"}), ("screenshot", {}), ("files", {})):
        with pytest.raises(Error, match="unsupported"):
            await lane.call(op, args)
    with pytest.raises(Error, match="unsupported"):
        await lane.takeover()
    lane.deadline = 0
    core.agents.sweep()
    assert (await phone.post(ROOT+"poll", json=session)).status_code == 409


async def test_operator_revocation_and_no_fallback(env):
    core, _, phone, uid, _ = env
    await start(phone)
    with pytest.raises(Error, match="explicit"):
        core.resolve(None)
    with pytest.raises(Error, match="ADB disabled"):
        core.add("example:5555")
    assert core.agents.store.revoke(uid) == 1
    with pytest.raises(Error, match="offline"):
        core.resolve(uid)
    assert not core.listing()


async def test_temporary_mcp_cli(env, monkeypatch):
    from droidbox import agent_cli as cli
    core, app, phone, _, primary = env
    store = core.agents.store
    clock = SimpleNamespace(time=lambda: 1000)
    monkeypatch.setattr(cli, "time", clock)
    monkeypatch.setattr(cli.os, "umask", lambda _: None)
    printed = []
    monkeypatch.setattr(cli, "print", printed.append, raising=False)

    def issue(letter, action="mcp-test-token"):
        monkeypatch.setattr(cli, "secrets", SimpleNamespace(token_urlsafe=lambda _: letter * 43))
        monkeypatch.setattr("sys.argv", ["agent_cli", action])
        cli.main()
        assert printed == [letter * 43]
        return printed.pop()

    async def denied(token):
        auth = {"Authorization": "Bearer " + token}
        assert (await phone.post("/mcp", headers=auth, json={})).status_code == 401

    assert not store.db.execute("SELECT 1 FROM mcp_test_secret").fetchone()
    first = issue("a")
    second = issue("b")
    await denied(first)
    rows = store.db.execute("SELECT hash,expires FROM mcp_test_secret").fetchall()
    assert [tuple(row) for row in rows] == [(cli.digest(second), 1600)]
    assert store.allows_mcp(primary)
    assert (await phone.post("/mcp", json={})).status_code == 401
    headers = {"Authorization": "Bearer " + second}
    assert (await phone.post(ROOT+"revoke", headers=headers, json={})).status_code == 401
    clock.time = lambda: 1599
    async with sdk(app, second) as client:
        assert len((await client.list_tools()).tools) == 11
    clock.time = lambda: 1600
    await denied(second)
    assert store.allows_mcp(primary)
    third = issue("c")
    assert store.allows_mcp(third)
    replacement = issue("d", "mcp-token")
    await denied(primary)
    await denied(third)
    assert store.allows_mcp(replacement)


async def test_gateway_operator_access(env):
    _, app, phone, _, secret = env
    async with sdk(app, secret, "192.0.2.1") as client:
        assert len((await client.list_tools()).tools) == 11
    auth = {"Authorization": "Bearer " + secret}
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app, client=("192.0.2.1", 1)),
                                 base_url=ORIGIN) as client:
        for headers in ({}, {"Authorization": "Bearer " + "a"*43}, phone.headers):
            assert (await client.post("/mcp", headers=headers, json={})).status_code == 401
        assert (await client.post("https://192.0.2.2/mcp", headers=auth, json={})).status_code == 404
        assert (await client.post("http://localhost/mcp", headers=auth, json={})).status_code == 403
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app, client=("192.0.2.2", 1)),
                                 base_url=ORIGIN) as client:
        auth["X-Forwarded-For"] = "127.0.0.1"
        assert (await client.post("/mcp", headers=auth, json={})).status_code == 404


def test_gateway_auto(monkeypatch):
    from pathlib import Path
    import sys
    def route(n):
        raw = int.from_bytes(bytes([192, 0, 2, n]), sys.byteorder)
        return f"eth0 00000000 {raw:08X} 0003 0 0 0 00000000\n"
    monkeypatch.setattr(Path, "read_text", lambda _: "header\n" + route(1))
    assert str(gateway("auto")) == "192.0.2.1"
    monkeypatch.setattr(Path, "read_text", lambda _: "header\n" + route(1) + route(2))
    assert gateway("auto") is gateway("") is None
    with pytest.raises(ValueError):
        gateway("192.0.2.0/24")


async def test_poll_wait_is_not_added_to_remaining_budget(env, monkeypatch):
    core, _, phone, uid, _ = env
    await start(phone)
    lane = core.resolve(uid)
    clock = SimpleNamespace(monotonic=lambda: 100.0)
    monkeypatch.setattr(agent, "time", clock)
    lane.deadline = 120
    polling = asyncio.create_task(lane.poll(SimpleNamespace(is_disconnected=lambda: asyncio.sleep(0))))
    await asyncio.sleep(0)
    clock.monotonic = lambda: 100.12575
    job = asyncio.create_task(lane.command("info", {}, 101))
    reply = await polling
    assert (reply["poll_wait_ms"], reply["timeout_ms"]) == (125, 874 + agent.READ_GRACE * 1000)
    lane.result({"id": reply["id"], "result": INFO})
    await job


def simulated_driver(size=(160, 180)):
    driver = AgentDriver(SimpleNamespace(metadata=META))
    png = io.BytesIO()
    Image.new("RGB", size, "white").save(png, "PNG")
    display = dict(INFO)
    def rpc(op, **args):
        if op == "info":
            return display.copy()
        if op == "screenshot":
            return {"png": base64.b64encode(png.getvalue()).decode()}
        pytest.fail(f"unexpected dispatch: {op}")
    driver.rpc = rpc
    return driver, display


@pytest.mark.parametrize("change", [dict(package="other.app"), dict(width=161),
                                    dict(height=181), dict(rotation=1)])
async def test_change_after_snapshot_validation(change, monkeypatch):
    driver, display = simulated_driver()
    shot = driver.execute("screenshot", {})
    validate = driver.views.validate
    def switch(*args, **kwargs):
        validate(*args, **kwargs)
        display.update(change)
    monkeypatch.setattr(driver.views, "validate", switch)
    with pytest.raises(Error, match="display_changed"):
        driver.execute("click", dict(x=5, y=5, snapshot_id=shot["meta"]["snapshot_id"]))


async def test_input_foreground_race():
    driver, display = simulated_driver()
    states = iter([display, dict(display, package="other.app")])
    driver.rpc = lambda op, **args: next(states)
    with pytest.raises(Error, match="display_changed"):
        driver.execute("input_text", dict(method="auto", editor_action="none", clear=True, text="abc"))


@pytest.mark.parametrize("rotation,package", [("1", "test.app"), ("0", "other.app"), (None, None)])
async def test_xpath_stale_or_legacy_hierarchy(rotation, package):
    driver, display = simulated_driver()
    calls = []

    def rpc(op, **args):
        calls.append(op)
        if op == "info":
            return display.copy()
        assert op == "tree"
        display["width"] += 10
        rot = f' rotation="{rotation}"' if rotation else ""
        pkg = f' package="{package}"' if package else ""
        return {"xml": f'<hierarchy{rot}><node{pkg} bounds="[0,0][50,50]"/></hierarchy>'}

    driver.rpc = rpc
    with pytest.raises(Error, match="display_changed"):
        driver.execute("click", dict(xpath="//node"))
    assert calls == (["info", "tree", "info"] if not rotation else ["info", "tree"])


async def test_changed_during_png_capture():
    driver, display = simulated_driver()
    original = driver.rpc

    def rpc(op, **args):
        if op == "screenshot":
            display["rotation"] = 2
        return original(op, **args)

    driver.rpc = rpc
    with pytest.raises(Error, match="display_changed"):
        driver.execute("screenshot", {})
    assert not driver.views.views


async def test_expired_read_result_before_timer_fires_then_disconnect(env, monkeypatch):
    core, _, client, uid, _ = env
    session = await start(client)
    lane = core.resolve(uid)
    clock = SimpleNamespace(monotonic=lambda: 100.)
    monkeypatch.setattr(agent, "time", clock)
    lane.deadline = 120
    async with asyncio.timeout(2):
        read = asyncio.create_task(lane.command("info", {}, 101))
        cmd = (await client.post(ROOT+"poll", json=session)).json()
        clock.monotonic = lambda: 101.
        await respond(client, session, cmd, INFO)
        with pytest.raises(Error, match="agent_timeout"):
            await read
        assert not lane.closed
        disconnected = SimpleNamespace(is_disconnected=lambda: asyncio.sleep(0, result=True))
        with pytest.raises(Error, match="disconnected"):
            await lane.poll(disconnected)
        assert lane.closed


@pytest.mark.parametrize("size", [(80, 90), (180, 160)])
async def test_non_native_image_rejected_before_masking(size):
    driver, _ = simulated_driver(size)
    with pytest.raises(Error, match="image_size_mismatch"):
        driver.execute("screenshot", dict(include_ui=True))
    assert not driver.views.views
