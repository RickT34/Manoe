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
            assert init.serverInfo.version == "0.9.0", init.serverInfo

            tools = await session.list_tools()
            names = {t.name for t in tools.tools}
            expected = {
                "device_list", "device_info", "ui_tree", "screenshot",
                "find", "wait_for", "app", "click", "swipe", "input_text", "key", "batch",
            }
            assert names == expected, f"unexpected tools: {names}"
            assert all("remember" not in t.inputSchema["properties"] for t in tools.tools)
            click = next(t for t in tools.tools if t.name == "click")
            assert "optional visual correction" in click.description
            for tool in tools.tools:
                props = tool.inputSchema["properties"]
                if "quality" in props:
                    # A fixed schema default would override the server's surface-specific choice.
                    quality = props["quality"]
                    assert "default" not in quality
                    assert {"low", "standard"} <= set(quality["enum"])
                    assert all(q in quality["description"] for q in ("low", "standard"))
                if "observe" in props:
                    assert props["wait_ms"]["default"] == 300
            batch_props = next(t for t in tools.tools if t.name == "batch").inputSchema["properties"]
            assert batch_props["native_sequence"]["default"] is True
            assert batch_props["steps"]["items"]["properties"]["interval_ms"]["default"] == 0

            dev_list = await session.call_tool("device_list", {})
            assert not dev_list.isError
            assert dev_list.structuredContent["result"][0]["driver"] == "standalone"

            dev_info = await session.call_tool("device_info", {})
            assert not dev_info.isError
            assert dev_info.structuredContent["currentPackageName"] == "com.example.sdk"

            compact = await session.call_tool("ui_tree", {"compact": True})
            assert not compact.isError
            assert len(compact.structuredContent["targets"]) == 1

            found = await session.call_tool("find", {"selector": {"label_contains": "计算"}})
            assert not found.isError
            assert len(found.structuredContent["result"]) == 1

            clean = await session.call_tool("screenshot", {})
            assert not clean.isError and "labels" not in clean.structuredContent
            original = clean.structuredContent
            assert original["size"] == [432, 768]
            target = original["ui"]["targets"][0]["target_id"]
            assert target == "T01"
            assert original["ui"]["targets"][0]["center"] == [300, 260]
            shot = await session.call_tool(
                "screenshot", {"snapshot_id": original["snapshot_id"], "annotate": True, "grid": True, "include_ui": True}
            )
            assert not shot.isError
            assert shot.content[0].type == "image"
            assert shot.structuredContent["coord_grid"] == "norm1000"
            assert target in shot.structuredContent["labels"]
            assert original["ui"] == shot.structuredContent["ui"]

            numbered = await session.call_tool(
                "click", {"snapshot_id": original["snapshot_id"], "target_id": target, "observe": "screenshot"}
            )
            assert not numbered.isError and "labels" not in numbered.structuredContent
            assert numbered.structuredContent["ui"]["targets"][0]["target_id"] == "T01"
            assert numbered.structuredContent["snapshot_id"] != original["snapshot_id"]
            assert numbered.structuredContent["size"] == original["size"]

            clicked = await session.call_tool("click", {"selector": {"label": "计算"}, "observe": "screenshot"})
            assert not clicked.isError
            assert clicked.content[0].type == "image"

            batched = await session.call_tool(
                "batch",
                {
                    "steps": [
                        {"action": "tap", "x": 500, "y": 500, "coord_space": "norm1000"},
                        {"action": "sleep", "ms": 10},
                        {"action": "key", "key": "home"},
                    ]
                },
            )
            assert not batched.isError
            assert batched.structuredContent["completed"] == 3

            region = [100, 200, 500, 320]
            stable = await session.call_tool("wait_for", {"condition": "stable", "region": region, "timeout": 2})
            assert not stable.isError and stable.structuredContent["ok"]
            local = await session.call_tool("batch", {
                "steps": [
                    {"action": "repeat_tap", "x": 120, "y": 240, "count": 3, "interval_ms": 50},
                    {"action": "wait_stable", "region": region},
                ],
                "observe": "screenshot", "observe_region": region, "quality": "original",
            })
            assert not local.isError and local.structuredContent["touches"] == 3
            assert local.structuredContent["source"] == region and local.structuredContent["size"] == [400, 120]

            after = await session.call_tool("app", {"action": "current"})
            assert not after.isError
            assert after.structuredContent["package"] == "com.android.launcher3"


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
        override fun tree(deadlineMs: Long) = xml to mkInfo()
        override fun capturePixelImage(deadlineMs: Long) = PixelImage(1080, 1920, IntArray(1080 * 1920) { 0xff203040.toInt() }) to mkInfo()
        override fun apps(deadlineMs: Long) = listOf("com.example.sdk" to "SDK Demo")
        override fun tap(x: Int, y: Int, durationMs: Int, expected: TargetScreen, deadlineMs: Long) {}
        override fun swipe(stroke: TouchStroke, expected: TargetScreen, deadlineMs: Long) {}
        override fun input(text: String, clear: Boolean, expected: TargetScreen, deadlineMs: Long) {}
        override fun key(keyName: String, deadlineMs: Long) { if (keyName == "home") pkg = "com.android.launcher3" }
        override fun openApp(pkg: String, deadlineMs: Long) { this.pkg = pkg }
    }
    val renderer = object : ImageRenderer {
        override fun annotate(image: PixelImage, region: Box, proposals: List<Proposal>, fullFrame: Boolean) =
            Vision.computeLabels(image.width, image.height, region, proposals, fullFrame) { (it.length * 7) to 12 }.map { it.first }
        override fun drawGrid(image: PixelImage, region: Box, fullWidth: Int, fullHeight: Int, subtle: Boolean) {}
        override fun encodeJpeg(image: PixelImage, quality: Int) = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte())
        override fun encodePng(image: PixelImage) = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47)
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
                str(ROOT / "app/src/UiEngine.kt"),
                str(ROOT / "app/src/Vision.kt"),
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
            print("MCP Python SDK Streamable HTTP interop test passed (12 tools).")
        finally:
            proc.terminate()
            proc.wait(timeout=5)


if __name__ == "__main__":
    main()
