import asyncio
import time
from urllib.parse import parse_qs, urlsplit

import httpx
import pytest

from app import production
from droidbox import http
from droidbox.core import Core

ORIGIN = "https://localhost:8000"


@pytest.fixture
async def clients(monkeypatch, tmp_path):
    monkeypatch.setenv("DROIDBOX_AGENT_ORIGIN", ORIGIN)
    monkeypatch.setenv("DROIDBOX_DATA", str(tmp_path))
    monkeypatch.setenv("DROIDBOX_NO_ADB", "1")
    for key in ("DROIDBOX_TLS_CERT", "DROIDBOX_TLS_KEY"):
        monkeypatch.delenv(key, raising=False)
    core, public, tls = production()
    private = http.build(core, pairing=(ORIGIN, tmp_path / "agent.crt"))
    try:
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=private), base_url="http://unix") as web, \
                httpx.AsyncClient(transport=httpx.ASGITransport(app=public), base_url=ORIGIN) as phone:
            yield core, web, phone
    finally:
        await core.close()


async def issue(web, path="/pairing"):
    reply = await web.post(path)
    assert reply.status_code == 201 and reply.headers["cache-control"] == "no-store"
    data = reply.json()
    assert data["expires_at"] - data["server_time"] == 120
    assert urlsplit(data["link"]).scheme == "droidbox"
    params = parse_qs(urlsplit(data["link"]).query)
    assert params["url"] == [ORIGIN] and len(params["pin"][0]) == 64
    return "/pairing/" + data["id"], {"code": params["code"][0], "name": "同名设备"}


async def test_unavailable_without_private_agent_socket(clients):
    core, _, phone = clients
    assert (await phone.post("/pairing")).status_code == 404
    adb = Core()
    for app in (http.build(core), http.build(adb, pairing=(ORIGIN, None))):
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url=ORIGIN) as client:
            assert (await client.post("/pairing")).status_code == 404
            assert (await client.get("/pairing/options")).status_code == 404
    await adb.close()


async def test_invalidate_expire_and_cleanup(clients):
    core, web, phone = clients
    assert (await web.get("/pairing/options")).json() == {"adb": False, "agent": True}
    path, first = await issue(web)
    status = await web.get(path)
    assert status.json()["status"] == "pending" and first["code"] not in status.text
    new, second = await issue(web, path + "/refresh")
    assert path != new and first != second
    assert (await phone.post("/agent/v1/pair", json=first)).status_code == 401
    assert (await web.delete(new)).json() == {"status": "cancelled"}
    assert (await phone.post("/agent/v1/pair", json=second)).status_code == 401
    path, third = await issue(web)
    db = core.agents.db
    with db:
        for table in ("pairing", "web_pairings"):
            db.execute(f"UPDATE {table} SET expires=0")
    assert (await web.get(path)).json()["status"] == "expired"
    assert (await phone.post("/agent/v1/pair", json=third)).status_code == 401
    with db:
        core.agents.store.cleanup(time.time())
    assert (await web.get(path)).status_code == 404


async def test_pair_exact_ticket_and_revoke_live_poll(clients):
    core, web, phone = clients
    path, first = await issue(web)
    other, _ = await issue(web)
    paired = (await phone.post("/agent/v1/pair", json=first)).json()
    uid = paired["device_id"]
    assert (await phone.post("/agent/v1/pair", json=first)).status_code == 401
    assert (await web.get(other)).json()["status"] == "pending"
    for reply in (await web.get(path), await web.post(path+"/refresh"), await web.delete(path)):
        assert reply.json() == {"id": path.split("/")[-1], "status": "paired", "device_id": uid}
    assert not core.listing()[0]["online"]
    phone.headers["Authorization"] = "Bearer " + paired["token"]
    meta = dict(model="Example", sdk=35, width=100, height=200, capabilities=["info", "tap"])
    async def start():
        return (await phone.post("/agent/v1/session", json=meta)).raise_for_status().json()

    await phone.post("/agent/v1/stop", json=await start())
    row, = core.listing()
    assert not row["online"] and row["last_seen"] and row["capabilities"] == meta["capabilities"]
    session = await start()
    lane = core.resolve(uid)
    async with asyncio.timeout(2):
        poll = asyncio.create_task(phone.post("/agent/v1/poll", json=session))
        while not lane.polling:
            await asyncio.sleep(0)
        assert (await web.delete("/pairing/devices/" + uid)).status_code == 200
        assert (await poll).status_code == 409
    assert lane.closed and core.listing() == []
    assert (await phone.post("/agent/v1/session", json=meta)).status_code == 401
    assert (await web.get(path)).status_code == 404


async def test_only_one_refresh_wins(clients):
    _, web, phone = clients
    path, original = await issue(web)
    replies = await asyncio.gather(*(web.post(path+"/refresh") for _ in range(4)))
    assert sorted(r.status_code for r in replies) == [201, 404, 404, 404]
    assert (await phone.post("/agent/v1/pair", json=original)).status_code == 401


async def test_web_mcp_api_keys_lifecycle(clients):
    core, web, phone = clients
    assert (await web.get("/mcp-keys")).json() == {"keys": []}
    assert (await web.post("/mcp-keys", json={"name": "  "})).status_code == 422
    assert (await web.post("/mcp-keys", json={"name": "bad", "ttl_seconds": 5})).status_code == 422
    assert (await web.post("/mcp-keys", json={"name": "bad", "extra": 1})).status_code == 422

    created = await web.post("/mcp-keys", json={"name": "Claude Desktop", "ttl_seconds": 3600})
    assert created.status_code == 201 and created.headers["cache-control"] == "no-store"
    item = created.json()
    token = item["token"]
    assert item["id"].startswith("mcp_") and item["prefix"] == token[:8]
    assert item["expires_at"] - item["created_at"] == 3600

    # Plaintext token never returned again on list
    listing = (await web.get("/mcp-keys")).json()["keys"]
    assert len(listing) == 1 and "token" not in listing[0] and token not in str(listing)
    assert listing[0]["last_used"] is None and not listing[0]["expired"]

    # Token authenticates /mcp and updates last_used
    assert core.agents.store.allows_mcp(token)
    listed_after = (await web.get("/mcp-keys")).json()["keys"][0]
    assert isinstance(listed_after["last_used"], int)

    # Expired key is rejected
    with core.agents.db:
        core.agents.db.execute("UPDATE mcp_keys SET expires_at=1 WHERE id=?", (item["id"],))
    assert not core.agents.store.allows_mcp(token)
    assert (await web.get("/mcp-keys")).json()["keys"][0]["expired"] is True

    # Revoke deletes key and returns 404 on repeat
    assert (await web.delete("/mcp-keys/" + item["id"])).status_code == 200
    assert (await web.delete("/mcp-keys/" + item["id"])).status_code == 404
    assert (await web.delete("/mcp-keys/invalid")).status_code == 404
    assert (await web.get("/mcp-keys")).json() == {"keys": []}
    assert (await phone.get("/mcp-keys")).status_code == 404


async def test_internal_token_protects_native_management_api(tmp_path):
    core = Core(tmp_path / "devices.sqlite3", adb_enabled=False, agents=True)
    origin = "http://192.168.1.10:18099"
    token = "x" * 43
    app = http.build(core, pairing=(origin, None, None), internal_token=token)
    client = httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://127.0.0.1:9000")
    assert (await client.get("/health")).status_code == 200
    for path in ("/devices", "/pairing/options", "/mcp-keys"):
        assert (await client.get(path)).status_code == 401
        assert (await client.get(path, headers={"X-DroidBox-Internal-Token": "wrong"})).status_code == 401
    auth = {"X-DroidBox-Internal-Token": token}
    assert (await client.get("/pairing/options", headers=auth)).json() == {"adb": False, "agent": True}
    created = await client.post("/mcp-keys", json={"name": "win-cli"}, headers=auth)
    assert created.status_code == 201
    key_id = created.json()["id"]
    assert len((await client.get("/mcp-keys", headers=auth)).json()["keys"]) == 1
    assert (await client.delete("/mcp-keys/" + key_id, headers=auth)).status_code == 200


def test_agent_cli_mcp_key_commands(tmp_path, monkeypatch, capsys):
    import json
    import sys
    from droidbox import agent_cli

    monkeypatch.setenv("DROIDBOX_DATA", str(tmp_path))
    monkeypatch.setenv("DROIDBOX_AGENT_MODE", "1")
    monkeypatch.setenv("DROIDBOX_AGENT_BIND", "192.168.1.20")
    monkeypatch.setenv("DROIDBOX_PORT", "18080")
    monkeypatch.delenv("DROIDBOX_PUBLIC_URL", raising=False)
    monkeypatch.delenv("DROIDBOX_AGENT_ORIGIN", raising=False)

    monkeypatch.setattr(sys, "argv", ["agent_cli", "mcp-key-create", "--name", "agy-win", "--json"])
    agent_cli.main()
    created = json.loads(capsys.readouterr().out)
    assert created["name"] == "agy-win"
    assert created["mcp_url"] == "http://192.168.1.20:18080/mcp"
    assert len(created["token"]) == 43

    monkeypatch.setattr(sys, "argv", ["agent_cli", "mcp-key-list", "--json"])
    agent_cli.main()
    listed = json.loads(capsys.readouterr().out)
    assert [k["id"] for k in listed["keys"]] == [created["id"]]

    monkeypatch.setattr(sys, "argv", ["agent_cli", "mcp-key-revoke", created["id"]])
    agent_cli.main()
    monkeypatch.setattr(sys, "argv", ["agent_cli", "mcp-key-list", "--json"])
    agent_cli.main()
    assert json.loads(capsys.readouterr().out) == {"keys": []}
