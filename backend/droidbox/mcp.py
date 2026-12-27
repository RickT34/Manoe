import json
import os
from typing import Annotated, Literal

from mcp.server.fastmcp import FastMCP
from mcp.server.fastmcp.exceptions import ToolError
from mcp.types import CallToolResult, ImageContent, TextContent
from pydantic import Field, StrictBool

from .execution import Error

Pixel = Annotated[int, Field(strict=True, ge=0, le=65535)]
Quality = Literal["low", "standard", "high", "original"]
Observe = Literal["none", "screenshot", "annotated"]
Wait = Annotated[int, Field(strict=True, ge=0, le=2000)]
Region = Annotated[list[Pixel], Field(min_length=4, max_length=4)]
XPath = Annotated[str, Field(min_length=1, max_length=4096)]
Package = Annotated[str, Field(pattern=r"^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$", max_length=255)]


class StrictFastMCP(FastMCP):
    async def list_tools(self):
        tools = await super().list_tools()
        for tool in tools:
            tool.inputSchema["additionalProperties"] = False
        return tools

    async def call_tool(self, name, arguments):
        # FastMCP's generated argument models silently drop extra keys.
        tool = self._tool_manager.get_tool(name)
        if tool and arguments.keys() - tool.parameters.get("properties", {}).keys():
            raise ToolError("Unknown argument. Use the exact names from tools/list.")
        return await super().call_tool(name, arguments)


def build(core):
    legacy = os.getenv("DROIDBOX_LEGACY_TOOLS") == "1"
    server = StrictFastMCP(
        "DroidBox", host="0.0.0.0", port=8000, streamable_http_path="/mcp",
        stateless_http=True, json_response=True,
        instructions="Use device_list ids. Omit device_id only with one enabled device. "
                     "Do not retry uncertain actions automatically.",
    )

    async def run(device_id, operation, **args):
        return await core.resolve(device_id).call(operation, args)

    def response(data, frame=None):
        if frame is not None:
            data.update(frame["meta"])
            content = [ImageContent(type="image", mimeType=frame["mime"], data=frame["data"])]
        else:
            content = [TextContent(type="text", text=json.dumps(data, separators=(",", ":")))]
        return CallToolResult(structuredContent=data, content=content)

    async def act(device_id, operation, observe, quality, wait_ms, **args):
        observation = None if observe == "none" else {
            "annotate_view": observe == "annotated", "quality": quality, "wait_ms": wait_ms}
        result = await core.resolve(device_id).call(operation, args, observation=observation)
        return response(result, result.pop("frame", None))

    @server.tool()
    async def device_list() -> list[dict]:
        """List devices with stable ids, availability and manual control state."""
        return core.listing()

    @server.tool()
    async def device_info(device_id: str | None = None) -> dict:
        """Get device information including width and height in native pixels."""
        return await run(device_id, "device_info")

    async def window_size(device_id: str | None = None) -> dict:
        """Read display width and height in pixels."""
        return await run(device_id, "window_size")

    @server.tool()
    async def ui_tree(device_id: str | None = None) -> str:
        """Return the current UI hierarchy as XML."""
        return await run(device_id, "ui_tree")

    @server.tool()
    async def screenshot(device_id: str | None = None, quality: Quality = "standard",
                         annotate: bool = False, region: Region | str | None = None,
                         snapshot_id: str | None = None) -> CallToolResult:
        """Native image + snapshot_id. Zoom by parent label or [left,top,right,bottom)
        in parent pixels (native if no parent). T=UI, V=visual, R=zoom only.
        JPEG long edge 768/1280/1920 or original PNG."""
        frame = await run(device_id, "screenshot", quality=quality, annotate_view=annotate,
                          region=region, snapshot_id=snapshot_id)
        return response({}, frame)

    @server.tool()
    async def xpath_find(xpath: XPath, device_id: str | None = None) -> list[dict]:
        """Return attributes for up to 100 matching UI nodes."""
        return await run(device_id, "xpath_find", xpath=xpath)

    async def xpath_click(xpath: XPath, device_id: str | None = None, observe: Observe = "none",
                          quality: Quality = "standard", wait_ms: Wait = 500) -> CallToolResult:
        """Tap the first matching node once."""
        return await act(device_id, "xpath_click", observe, quality, wait_ms, xpath=xpath)

    if legacy:
        server.tool()(window_size)
        server.tool()(xpath_click)

    @server.tool()
    async def click(x: Pixel | None = None, y: Pixel | None = None, device_id: str | None = None,
                    xpath: XPath | None = None, target_id: str | None = None,
                    snapshot_id: str | None = None, observe: Observe = "none",
                    quality: Quality = "standard", wait_ms: Wait = 500,
                    strict_snapshot: StrictBool = False) -> CallToolResult:
        """Tap by XPath, by snapshot_id + target_id, or by x,y pixels
        (snapshot pixels with snapshot_id, native otherwise). Snapshot coordinates allow
        changing pixels. T checks control identity and bounds, V checks local pixels.
        strict_snapshot adds global and local pixel checks."""
        if strict_snapshot and not snapshot_id:
            raise ValueError("strict_snapshot requires snapshot_id")
        if xpath is not None and all(v is None for v in (x, y, target_id, snapshot_id)):
            return await xpath_click(xpath, device_id, observe, quality, wait_ms)
        if xpath is None and target_id is None and x is not None and y is not None:
            return await act(device_id, "click", observe, quality, wait_ms,
                             x=x, y=y, snapshot_id=snapshot_id, strict_snapshot=strict_snapshot)
        if xpath is None and x is None and y is None and target_id and snapshot_id:
            return await act(device_id, "click", observe, quality, wait_ms,
                             target_id=target_id, snapshot_id=snapshot_id, strict_snapshot=strict_snapshot)
        raise ValueError("choose exactly one complete click mode")

    @server.tool()
    async def swipe(x1: Pixel, y1: Pixel, x2: Pixel, y2: Pixel,
                    duration: Annotated[float, Field(gt=0, le=10)] = 0.5,
                    device_id: str | None = None, snapshot_id: str | None = None,
                    observe: Observe = "none", quality: Quality = "standard",
                    wait_ms: Wait = 500, strict_snapshot: StrictBool = False) -> CallToolResult:
        """Swipe in snapshot pixels or native pixels without snapshot_id. Duration in seconds.
        Snapshot coordinates allow changing pixels. strict_snapshot adds screen and path pixel checks."""
        if strict_snapshot and not snapshot_id:
            raise ValueError("strict_snapshot requires snapshot_id")
        return await act(device_id, "swipe", observe, quality, wait_ms, fx=x1, fy=y1,
                         tx=x2, ty=y2, duration=duration, snapshot_id=snapshot_id,
                         strict_snapshot=strict_snapshot)

    @server.tool()
    async def input_text(text: str, clear: bool = False,
                         device_id: str | None = None,
                         method: Literal["auto", "ime", "clipboard"] = "auto",
                         observe: Observe = "none", quality: Quality = "standard",
                         wait_ms: Wait = 500) -> CallToolResult:
        """Insert at focus or replace with clear=True. Auto uses IME on opted-in targets,
        otherwise clipboard. Clipboard temporarily overwrites the clip. Accepted is
        unverified. Never retry uncertain edits or automatically switch methods."""
        try:
            if len(text) > 16384:
                raise Error("invalid_length", 422)
            return await act(device_id, "input_text", observe, quality, wait_ms,
                             text=text, clear=clear, method=method)
        except Error as exc:
            code = str(exc)
            if code.startswith("worker "):
                code = "unknown"
            data = {"ok": False, "code": code, "retry": False}
            return CallToolResult(isError=True, structuredContent=data,
                                  content=[TextContent(type="text", text=code)])

    @server.tool()
    async def key(key: Annotated[str, Field(pattern=r"^[a-z0-9_]{1,48}$")] | Pixel,
                  device_id: str | None = None, observe: Observe = "none",
                  quality: Quality = "standard", wait_ms: Wait = 500) -> CallToolResult:
        """Press an Android key by name (home, back, enter) or number."""
        return await act(device_id, "key", observe, quality, wait_ms, key=key)

    @server.tool()
    async def open_app(package: Package, device_id: str | None = None, observe: Observe = "none",
                       quality: Quality = "standard", wait_ms: Wait = 500) -> CallToolResult:
        """Launch an installed Android package."""
        return await act(device_id, "open_app", observe, quality, wait_ms, package=package)

    return server
