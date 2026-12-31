"""End-to-end Streamable HTTP interoperability test using the official MCP Python SDK
against the compiled Kotlin McpHttpServer and DeviceExecutor in app/src/."""

import asyncio
import pathlib
import subprocess
import tempfile

from mcp import ClientSession
from mcp.client.streamable_http import streamablehttp_client

ROOT = pathlib.Path(__file__).resolve().parent.parent
async def verify_mcp(port: int, token: str) -> None:
    url = f"http://127.0.0.1:{port}/mcp"
    headers = {"Authorization": f"Bearer {token}"}
    async with streamablehttp_client(url, headers=headers) as (read, write, _):
        async with ClientSession(read, write) as session:
            init = await session.initialize()
            assert init.serverInfo.name == "Manoe", init.serverInfo
            assert init.serverInfo.version == "0.9.3", init.serverInfo

            tools = await session.list_tools()
            names = {t.name for t in tools.tools}
            assert names == {"device", "app", "act", "ask_user", "memory"}, names
            info = await session.call_tool("device", {})
            assert info.structuredContent["package"] == "com.example.sdk"
            apps = await session.call_tool("app", {"action": "list", "query": "sdk"})
            assert apps.structuredContent["total"] == 1
            launch = await session.call_tool("app", {"action": "open", "name": "SDK Demo"})
            assert launch.structuredContent["opened"] == "com.example.sdk"
            assert launch.content[0].type == "image"
            found = await session.call_tool("act", {"steps": [
                {"wait": 50},
                {"find": "Calculate"}], "observe": {"mode": "none"}})
            assert not found.isError and found.structuredContent["completed"] == 2
            act = next(t for t in tools.tools if t.name == "act")
            assert set(act.inputSchema["properties"]) == {"steps", "observe"}
            assert act.inputSchema["required"] == ["steps"]
            assert "norm1000" not in str(act.inputSchema)
            ops = act.inputSchema["properties"]["steps"]["items"]["properties"]
            for name, count in (("tap", 2), ("hold", 2), ("swipe", 4)):
                shape = next(s for s in ops[name]["anyOf"] if s["type"] == "array")
                assert shape["minItems"] == shape["maxItems"] == count
                assert shape["items"]["type"] == "integer"
            assert "wait" not in act.inputSchema["properties"]["observe"]["properties"]
            assert ops["wait"]["type"] == "integer"
            assert ops["wait"]["minimum"] == 0 and ops["wait"]["maximum"] == 60000
            assert (await session.call_tool("act", {"steps": [{"wait": "stable"}]})).isError
            obsolete = await session.call_tool("act", {"steps": [{"wait": {"stable": True}}]})
            assert obsolete.isError
            immediate = await session.call_tool("act", {"steps": [{"wait": 0}]})
            assert not immediate.isError and "stable" not in immediate.structuredContent
            assert "frame_signature" not in immediate.structuredContent
            clean = await session.call_tool("act", {"steps": []})
            assert not clean.isError and clean.content[0].type == "image"
            original = clean.structuredContent
            assert original["size"] == [720, 1280] and "stable" not in original
            assert "T01" in original["labels"]
            assert "quality" not in act.inputSchema["properties"]["observe"]["properties"]
            assert "snapshot_id" not in original
            target = original["ui"]["targets"][0]
            assert target["target_id"] == "T01" and target["center"] == [200, 173]
            tap = {"steps": [{"tap": "T01"}]}
            package = {"package": "com.example.sdk"}
            note = await session.call_tool("memory", {**package, "action": "add", "content": "签到领红包"})
            assert not note.isError
            note_id = note.structuredContent["id"]
            async with streamablehttp_client(url, headers=headers) as (r2, w2, _):
                async with ClientSession(r2, w2) as second:
                    await second.initialize()
                    notes = await second.call_tool("memory", {**package, "action": "list", "query": "红包"})
                    assert notes.structuredContent["notes"][0]["id"] == note_id
                    updated = await second.call_tool("memory", {
                        **package, "action": "update", "id": note_id, "content": "每日签到"
                    })
                    assert not updated.isError
                    stale = await second.call_tool("act", tap)
                    assert stale.isError and stale.structuredContent["completed"] == 0
            notes = await session.call_tool("memory", {**package, "action": "list"})
            assert notes.structuredContent["notes"][0]["content"] == "每日签到"
            deleted = await session.call_tool("memory", {**package, "action": "delete", "id": note_id})
            assert not deleted.isError
            assert (await session.call_tool("memory", {**package, "action": "list"})).structuredContent["notes"] == []
            clicked = await session.call_tool("act", tap)
            assert not clicked.isError and clicked.structuredContent["completed"] == 1
            result = await session.call_tool("act", {"steps": [{"tap": [288, 605]}]})
            assert not result.isError and result.structuredContent["completed"] == 1
            string_label = await session.call_tool("act", {"steps": [{"tap": "[288,605]"}]})
            assert string_label.isError
            crop = await session.call_tool("act", {
                "steps": [], "observe": {"region": [100, 90, 150, 120]}
            })
            assert not crop.isError and crop.structuredContent["size"] == [300, 180]
            assert crop.structuredContent["screen_size"] == [720, 1280]
            assert crop.structuredContent["region"] == [100, 90, 150, 120]
            gestures = await session.call_tool("act", {
                "steps": [{"tap": [200, 400]}, {"tap": [100, 90]}, {"swipe": [111, 444, 111, 150]}]
            })
            assert not gestures.isError and gestures.structuredContent["completed"] == 3
            ask = await session.call_tool("ask_user", {"message": "Please confirm"})
            assert ask.structuredContent["needs_user"] and ask.structuredContent["message"] == "Please confirm"
            assert (await session.call_tool("act", tap)).isError
            assert (await session.call_tool("click", {"x": 10, "y": 10})).isError
            batch = await session.call_tool("act", {
                "steps": [{"tap": "计算"}, {"wait": 10}, {"key": "home"}],
                "observe": {"mode": "ui"}
            })
            assert not batch.isError and batch.structuredContent["completed"] == 3
            assert batch.structuredContent["ui"]["package"] == "com.android.launcher3"


def main() -> None:
    with tempfile.TemporaryDirectory() as td:
        jar = pathlib.Path(td) / "probe.jar"
        subprocess.run(["bash", str(ROOT / "app/build.sh"), "probe", str(jar)], check=True)
        token = "mn_interop_test_token_0123456789"
        proc = subprocess.Popen(
            ["java", "-cp", f"{jar}:{jar.parent / 'stdlib.jar'}", "io.manoe.agent.SdkProbeKt", "0", token],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        try:
            ready = proc.stdout.readline().strip()
            if not ready.startswith("READY "):
                err = proc.stderr.read()
                raise RuntimeError(f"Kotlin server failed to start: {ready!r}\n{err}")
            port = int(ready.split()[1])
            asyncio.run(verify_mcp(port, token))
            print("MCP Python SDK Streamable HTTP interop test passed (device, app, act, ask_user, memory).")
        finally:
            proc.terminate()
            proc.wait(timeout=5)


if __name__ == "__main__":
    main()
