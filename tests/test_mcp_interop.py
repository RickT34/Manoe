"""End-to-end Streamable HTTP interoperability test using the official MCP Python SDK
against the compiled Kotlin McpHttpServer and McpEngine in app/src/."""

import asyncio
import pathlib
import subprocess
import sys
import tempfile

from mcp import ClientSession
from mcp.client.streamable_http import streamablehttp_client

ROOT = pathlib.Path(__file__).resolve().parent.parent
CACHE_CANDIDATES = [
    pathlib.Path.home() / ".cache" / "manoe-toolchain",
]


def find_cache() -> pathlib.Path:
    for path in CACHE_CANDIDATES:
        if (path / "kotlin-stdlib-2.1.21.jar").exists():
            return path
    raise RuntimeError("Toolchain cache not found. Run `bash app/build.sh` first.")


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
    cache = find_cache()
    stdlib = str(cache / "kotlin-stdlib-2.1.21.jar")
    compiler_jars = [str(p) for p in cache.glob("*.jar") if p.name != "android.jar"]

    with tempfile.TemporaryDirectory() as td:
        td_path = pathlib.Path(td)
        subprocess.run(
            ["unzip", "-qj", str(cache / "platform-34-ext7_r03.zip"), "*/android.jar", "-d", td],
            check=True,
        )
        runner_kt = td_path / "SdkProbe.kt"
        runner_kt.write_text(
            """
package io.manoe.agent
fun main(args: Array<String>) {
    val port = args[0].toInt()
    val token = args[1]
    val keys = ApiKeyManager(listOf(ApiKeyRecord("k1", "sdk-test", token, 1L)))
    val backend = object : DeviceBackend {
        var pkg = "com.example.sdk"
        val xml = \"\"\"<hierarchy rotation="0"><node index="0" text="Calculate" content-desc="计算" resource-id="com.example.sdk:id/calc" class="android.widget.Button" package="com.example.sdk" clickable="true" enabled="true" visible-to-user="true" bounds="[100,200][500,320]" /></hierarchy>\"\"\"
        fun mkInfo() = DeviceInfoSnapshot("AndroidTest", 35, 1080, 1920, 0, true, pkg, ".Main", "balanced")
        override fun isAccessibilityReady() = true
        override fun deviceMetadata() = DeviceMeta("AndroidTest", 35, 1080, 1920, SecurityPolicy.BALANCED, sessionCapabilities(35))
        override fun info(deadlineMs: Long) = mkInfo()
        override fun tree(deadlineMs: Long) = TestHierarchy.parseHierarchy(xml) to mkInfo()
        override fun capturePixelImage(deadlineMs: Long) = PixelImage(1080, 1920, IntArray(1080 * 1920) { 0xff203040.toInt() }) to mkInfo()
        override fun apps(deadlineMs: Long) = listOf("com.example.sdk" to "SDK Demo")
        override fun tap(x: Int, y: Int, durationMs: Int, expected: TargetScreen, deadlineMs: Long) {}
        override fun swipe(stroke: TouchStroke, expected: TargetScreen, deadlineMs: Long) {}
        override fun input(text: String, expected: TargetScreen, deadlineMs: Long) {}
        override fun key(keyName: String, deadlineMs: Long) { if (keyName == "home") pkg = "com.android.launcher3" }
        override fun openApp(pkg: String, deadlineMs: Long) { this.pkg = pkg }
    }
    val renderer = object : ImageRenderer {
        override fun render(
            image: PixelImage, region: Box, width: Int, height: Int,
            proposals: List<Proposal>?, jpegQuality: Int, tap: Pair<Int, Int>?, ruler: Box?
        ): RenderedFrame {
            val full = region == Box(0, 0, image.width, image.height)
            var out = if (full) image else image.crop(region)
            if (width != out.width || height != out.height) out = resize(out, width, height)
            val labels = proposals?.let {
                Vision.computeLabels(out.width, out.height, region, it, full) { s -> (s.length * 7) to 12 }.map { p -> p.first }
            }.orEmpty()
            check(jpegQuality == 80)
            val bytes = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte())
            return RenderedFrame(out.width, out.height, bytes, labels)
        }
    }
    val engine = McpEngine(backend, renderer, sleeper = {})
    val server = McpHttpServer("127.0.0.1", port, keys, engine, { jObj("ok" to true) })
    server.start()
    println("READY " + server.boundPort)
    System.out.flush()
    Thread.sleep(30000)
}
""",
            encoding="utf-8",
        )
        subprocess.run(
            [
                "java", "-Xmx768m", "-cp", ":".join(compiler_jars),
                "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                "-no-stdlib", "-no-reflect", "-jvm-target", "1.8",
                "-classpath", f"{stdlib}:{td}/android.jar",
                str(ROOT / "app/src/Policy.kt"),
                str(ROOT / "app/src/DeviceBackend.kt"),
                str(ROOT / "app/src/DeviceProfile.kt"),
                str(ROOT / "app/src/JsonCodec.kt"),
                str(ROOT / "app/src/MemoryStore.kt"),
                str(ROOT / "app/src/UiEngine.kt"),
                str(ROOT / "app/test/TestHierarchy.kt"),
                str(ROOT / "app/src/Vision.kt"),
                str(ROOT / "app/src/HarnessAct.kt"),
                str(ROOT / "app/src/McpEngine.kt"),
                str(ROOT / "app/src/McpHttpServer.kt"),
                str(runner_kt),
                "-d", str(td_path / "probe.jar"),
            ],
            check=True,
        )

        token = "mn_interop_test_token_0123456789"
        proc = subprocess.Popen(
            ["java", "-cp", f"{td_path / 'probe.jar'}:{stdlib}", "io.manoe.agent.SdkProbeKt", "0", token],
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
