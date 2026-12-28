"""Local, ephemeral fixtures only. No ADB or external connections."""
import asyncio
from contextlib import asynccontextmanager
from urllib.parse import parse_qs, urlsplit

import httpx
import pytest
from websockets.asyncio.server import serve

from app import production
from droidbox import http
from droidbox.public import listen_port, origin, port
from droidbox.router import router


@asynccontextmanager
async def clients(monkeypatch, tmp_path, public):
    for key in ("DROIDBOX_AGENT_ORIGIN", "DROIDBOX_TLS_CERT", "DROIDBOX_TLS_KEY", "WEB_ORIGIN"):
        monkeypatch.delenv(key, raising=False)
    monkeypatch.setenv("DROIDBOX_DATA", str(tmp_path))
    monkeypatch.setenv("DROIDBOX_AGENT_MODE", "1")
    monkeypatch.setenv("DROIDBOX_AGENT_BIND", "10.1.2.3")
    monkeypatch.setenv("DROIDBOX_NO_ADB", "1")
    monkeypatch.setenv("DROIDBOX_PUBLIC_URL", public)
    monkeypatch.setenv("DROIDBOX_PORT", "18000")
    core, app, options = production()
    assert not options.get("ssl_keyfile") and not (tmp_path/"agent.key").exists()
    url = public or "http://10.1.2.3:18000"
    private = http.build(core, pairing=(url, None, None))
    try:
        async with app.router.lifespan_context(app), httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app, client=("10.1.2.6", 45678)),
            base_url="http://" + urlsplit(url).netloc,
        ) as client, httpx.AsyncClient(transport=httpx.ASGITransport(app=private), base_url="http://unix") as web:
            yield core, url, client, web
    finally:
        await core.close()


@pytest.mark.parametrize("public", ["", "https://desk.example.org"])
async def test_pinless_pairing_and_separate_credentials(tmp_path, monkeypatch, public):
    async with clients(monkeypatch, tmp_path, public) as (core, url, client, web):
        qr = (await web.post("/pairing")).raise_for_status().json()
        cli = core.agents.store.pair_link(url, None)
        for link in [qr["link"], cli]:
            assert link.startswith("droidbox://pair?url=")
            params = parse_qs(urlsplit(link).query)
            assert set(params) == {"url", "code"} and params["url"] == [url]
        code = parse_qs(urlsplit(qr["link"]).query)["code"][0]
        registration = {"code": code, "name": "test"}
        reply = (await client.post("/agent/v1/pair", json=registration)).raise_for_status().json()
        assert (await client.post("/agent/v1/pair", json=registration)).status_code == 401
        status = (await web.get("/pairing/" + qr["id"])).json()
        assert status["device_id"] == reply["device_id"]
        ticket = (await web.post("/pairing")).json()
        assert (await web.delete("/pairing/"+ticket["id"])).status_code == 200
        secret = core.agents.store.rotate()
        for token in ("", "Basic abc", "Bearer " + reply["token"]):
            assert (await client.post("/mcp", headers={"Authorization": token}, json={})).status_code == 401
        auth = {"Authorization": "Bearer " + secret}
        assert (await client.post("/agent/v1/session", headers=auth, json={})).status_code == 401
        for path in ("/health", "/devices", "/api/devices", "/agent/v1/pairing", "/pairing", "/mcp/"):
            assert (await client.post(path, headers=auth, json={})).status_code == 404
        headers = {**auth, "Host": "attacker.invalid", "X-Forwarded-Host": urlsplit(url).netloc}
        assert (await client.post("/mcp", headers=headers, json={})).status_code == 404
        auth.update({"Accept": "application/json, text/event-stream", "Origin": url})
        response = await client.post("/mcp", headers=auth, json={
            "jsonrpc":"2.0", "id":1, "method":"tools/list", "params":{}})
        assert len(response.raise_for_status().json()["result"]["tools"]) == 11
        assert (await web.delete("/pairing/devices/"+reply["device_id"])).status_code == 200
        assert (await client.post("/agent/v1/session", headers={"Authorization": "Bearer "+reply["token"]},
                                  json={})).status_code == 401


@pytest.mark.parametrize("value", ["0", "10080", "6000", "6667", "8080:8000", "65536"])
def test_blocked_port(value):
    with pytest.raises(ValueError):
        port({"DROIDBOX_PORT": value})


@pytest.mark.parametrize("bad", [
    {"DROIDBOX_AGENT_BIND":"0.0.0.0"}, {"DROIDBOX_AGENT_BIND":"8.8.8.8"},
    {"DROIDBOX_PUBLIC_URL":"http://example.org"}, {"DROIDBOX_PUBLIC_URL":"https://example.org/ui/"},
    {"DROIDBOX_PUBLIC_URL":"https://example.org", "DROIDBOX_AGENT_ORIGIN":"https://old.example"},
    {"DROIDBOX_TLS_KEY":"stale"}, {"WEB_ORIGIN":"https://wrong.example.org"},
])
def test_invalid_modes(bad):
    with pytest.raises(ValueError):
        origin({"DROIDBOX_AGENT_MODE":"1", **bad})


@pytest.mark.parametrize("values,expected", [
    ({}, "8000"),
    ({"WEB_PORT": "8123"}, "8123"),
    ({"MCP_PORT": "18000", "WEB_PORT": "10080"}, "18000"),
    ({"DROIDBOX_PORT": "9443", "MCP_PORT": "18000", "WEB_PORT": "10080"}, "9443"),
    ({"DROIDBOX_LISTEN_PORT": "8443"}, "8443"),
])
def test_direct_pinned_port_resolution(values, expected):
    url = "https://desk.example:" + expected
    config = dict(values, DROIDBOX_AGENT_ORIGIN=url)
    assert origin(config) == url and listen_port(config) == int(expected)
    assert listen_port(dict(config, DROIDBOX_COMPOSE="1")) == 8000
    with pytest.raises(ValueError, match="DROIDBOX_PORT=" + expected):
        origin(dict(config, DROIDBOX_PORT="8080"))


def test_https_default_and_external_proxy_ports():
    assert origin({"DROIDBOX_AGENT_ORIGIN": "https://desk.example", "MCP_PORT": "443"}) == "https://desk.example"
    with pytest.raises(ValueError, match="DROIDBOX_PORT=443"):
        origin({"DROIDBOX_AGENT_ORIGIN": "https://desk.example", "DROIDBOX_PORT": "8080"})
    with pytest.raises(ValueError, match="DROIDBOX_LISTEN_PORT"):
        origin({"DROIDBOX_AGENT_ORIGIN": "https://desk.example:8000", "MCP_PORT": "8000",
                "DROIDBOX_LISTEN_PORT": "8080"})
    assert origin({"DROIDBOX_PUBLIC_URL": "https://desk.example:9443",
                   "DROIDBOX_PORT": "18000"}) == "https://desk.example:9443"


@pytest.mark.parametrize("public", ["https://desk.example", "https://desk.example:8000"])
async def test_prefix_proxy_and_redirect(public):
    requests = []

    async def backend(reader, writer):
        headers = (await reader.readuntil(b"\r\n\r\n")).decode()
        requests.append(headers)
        writer.write(b"HTTP/1.1 200 OK\r\nContent-Length: 5\r\nContent-Type: text/plain\r\n\r\nhello")
        await writer.drain()
        writer.close()

    async with await asyncio.start_server(backend, "127.0.0.1", 0) as server:
        upstream = server.sockets[0].getsockname()[1]
        app = router(None, origin=public, web=True, port=upstream)
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app),
                                     base_url=public) as client:
            r = await client.get("/ui?hello=1%202&lang=zh")
            assert r.status_code == 308 and r.headers["location"] == "/ui/?hello=1%202&lang=zh"
            for path in ["/", "/app.js", "/api/devices", "/stream/123", "/ui/unknown",
                         "/ui/%2e%2e/mcp", "/ui//api/devices", "/ui%2fapi/devices", "/ui/stream/abc",
                         "/ui/api/devices/%2f", "/ui/api/../bogus", "/m%63p"]:
                assert (await client.get(path)).status_code == 404
            assert not requests
            for path in ["/ui/?lang=zh", "/ui/app.js", "/ui/app.css", "/ui/api/devices"]:
                r = await client.get(path, headers={"Authorization":"Bearer unused", "Forwarded":"host=evil"})
                assert r.text == "hello" and requests[-1].startswith("GET "+path+" HTTP")
                assert "unused" not in requests[-1] and "evil" not in requests[-1]
            r = await client.get("/ui/api/devices", headers={"Authorization":"Basic abc"})
            assert "Basic abc" in requests[-1] and "Host: desk.example".lower() in requests[-1].lower()


async def test_mcp_stream_passthrough():
    frames = []
    async def mcp(scope, receive, send):
        await send({"type":"http.response.start","status":200,"headers":[]})
        await send({"type":"http.response.body","body":b"data: one\n\n","more_body":True})
        assert len(frames) == 2
        await send({"type":"http.response.body","body":b"data: two\n\n"})
    async def send(event):
        frames.append(event)
    await router(mcp, web=True)({"type":"http", "path":"/mcp", "headers":[]}, None, send)
    assert [f["body"] for f in frames[1:]] == [b"data: one\n\n", b"data: two\n\n"]


async def test_websocket_preserves_binary_and_origin():
    path = "/ui/stream/" + "a"*32 + "/view"
    received = []
    async def echo(ws):
        received.append((ws.request.path, ws.request.headers["Origin"], ws.request.headers["Authorization"]))
        await ws.send(await ws.recv())
        await ws.close(4000, "ended")
    async with serve(echo, "127.0.0.1", 0) as server:
        app = router(None, origin="https://desk.example", web=True, port=server.sockets[0].getsockname()[1])
        queue = asyncio.Queue()
        queue.put_nowait({"type":"websocket.connect"})
        queue.put_nowait({"type":"websocket.receive", "bytes":b"\x00\xff\x01"})
        replies = []
        async def send(event):
            replies.append(event)
        scope = dict(type="websocket", path=path, query_string=b"", headers=[
            (b"host",b"desk.example"), (b"origin",b"https://desk.example"), (b"authorization", b"Basic abc")])
        async with asyncio.timeout(4):
            await app(scope, queue.get, send)
        assert received == [(path, "https://desk.example", "Basic abc")]
        assert replies[1]["bytes"] == b"\x00\xff\x01" and replies[-1]["code"] == 4000
        await app(dict(scope, path=path[3:]), queue.get, send)
        assert replies[-1]["code"] == 1008 and len(received) == 1
