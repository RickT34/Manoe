from starlette.testclient import TestClient

from app import management, transport


def test_management():
    with TestClient(management) as client:
        assert client.get("/health").json() == {"status": "ok"}
        assert client.get("/device_list").json() == []
        assert client.get("/mcp").status_code == 404


def test_mcp():
    with TestClient(transport) as client:
        client.headers["accept"] = "application/json, text/event-stream"
        assert client.get("/health").status_code == 404
        init = client.post("/mcp", json={
            "jsonrpc": "2.0", "id": 1, "method": "initialize",
            "params": {
                "protocolVersion": "2025-06-18", "capabilities": {},
                "clientInfo": {"name": "test", "version": "1"},
            },
        })
        assert init.json()["result"]["serverInfo"]["name"] == "DroidBox"
        client.headers["MCP-Protocol-Version"] = init.json()["result"]["protocolVersion"]
        ready = client.post("/mcp", json={
            "jsonrpc": "2.0", "method": "notifications/initialized",
        })
        assert ready.status_code == 202
        call = client.post("/mcp", json={
            "jsonrpc": "2.0", "id": 2, "method": "tools/call",
            "params": {"name": "device_list", "arguments": {}},
        })
        assert call.json()["result"]["structuredContent"] == {"result": []}
