import json
import os
from typing import Annotated, Literal

from mcp.server.fastmcp import FastMCP
from mcp.server.fastmcp.exceptions import ToolError
from mcp.types import CallToolResult, ImageContent, TextContent
from pydantic import BaseModel, ConfigDict, Field, StrictBool, model_validator

from .execution import Error
from .snapshots import harness_preset
from .ui import Selector

Pixel = Annotated[int, Field(strict=True, ge=0, le=65535)]
Quality = Literal["tiny", "low", "standard", "high", "original"]
Observe = Literal["none", "screenshot", "annotated", "grid"]
CoordSpace = Literal["native", "norm1000"]
Wait = Annotated[int, Field(strict=True, ge=0, le=5000)]
Region = Annotated[list[Pixel], Field(min_length=4, max_length=4)]
XPath = Annotated[str, Field(min_length=1, max_length=4096)]
Package = Annotated[str, Field(pattern=r"^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)*$", max_length=255)]
Name = Annotated[str, Field(min_length=1, max_length=256)]


class BatchStep(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    action: Literal["tap", "swipe", "sleep", "key"]
    x: Pixel | None = None
    y: Pixel | None = None
    x1: Pixel | None = None
    y1: Pixel | None = None
    x2: Pixel | None = None
    y2: Pixel | None = None
    duration_ms: Annotated[int, Field(strict=True, ge=1, le=5000)] | None = None
    ms: Annotated[int, Field(strict=True, ge=0, le=5000)] | None = None
    key: Annotated[str, Field(pattern=r"^[a-z0-9_]{1,48}$")] | Pixel | None = None
    coord_space: CoordSpace = "native"

    @model_validator(mode="after")
    def validate_step(self):
        if self.action == "tap":
            if self.x is None or self.y is None or any(
                    v is not None for v in (self.x1, self.y1, self.x2, self.y2, self.ms, self.key)):
                raise ValueError("tap step requires x and y")
            if self.coord_space == "norm1000" and not (self.x <= 1000 and self.y <= 1000):
                raise ValueError("norm1000 coordinates must be 0..1000")
        elif self.action == "swipe":
            if any(v is None for v in (self.x1, self.y1, self.x2, self.y2)) or any(
                    v is not None for v in (self.x, self.y, self.ms, self.key)):
                raise ValueError("swipe step requires x1, y1, x2, y2")
            if self.coord_space == "norm1000" and any(v > 1000 for v in (self.x1, self.y1, self.x2, self.y2)):
                raise ValueError("norm1000 coordinates must be 0..1000")
        elif self.action == "sleep":
            if self.ms is None or any(
                    v is not None for v in (self.x, self.y, self.x1, self.y1, self.x2, self.y2, self.duration_ms, self.key)):
                raise ValueError("sleep step requires ms only")
        elif self.action == "key":
            if self.key is None or any(
                    v is not None for v in (self.x, self.y, self.x1, self.y1, self.x2, self.y2, self.duration_ms, self.ms)):
                raise ValueError("key step requires key only")
        return self


def selection(selector, xpath):
    if (selector is None) == (xpath is None):
        raise ValueError("choose exactly one of selector or xpath")
    return {"selector": selector.model_dump(exclude_none=True)} if selector else {"xpath": xpath}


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
    preset = harness_preset()
    default_quality: Quality = preset["default_quality"]
    server = StrictFastMCP(
        "DroidBox", host="0.0.0.0", port=8000, streamable_http_path="/mcp",
        stateless_http=True, json_response=True,
        instructions=("Always specify device_id from device_list. " if core.agents else
                      "Use device_list ids. Omit device_id only with one enabled device. ")
                     + f"Harness preset: {preset['name']} (default quality={default_quality}). "
                     + "Do not retry uncertain actions automatically.",
    )

    async def run(device_id, operation, **args):
        return await core.resolve(device_id).call(operation, args)

    def response(data, frame=None):
        if frame is not None:
            data.update(frame["meta"])
            content = [ImageContent(type="image", mimeType=frame["mime"], data=frame["data"])]
            if any(k in data for k in ("ui", "labels", "coord_grid", "stable")):
                content.append(TextContent(
                    type="text", text=json.dumps(data, separators=(",", ":"), ensure_ascii=False)))
        else:
            content = [TextContent(type="text", text=json.dumps(data, separators=(",", ":"), ensure_ascii=False))]
        return CallToolResult(structuredContent=data, content=content)

    async def act(device_id, operation, observe, quality, wait_ms, include_ui=False, wait_stable=False, **args):
        if (include_ui or wait_stable) and observe == "none":
            raise ValueError("include_ui and wait_stable require observation")
        observation = None if observe == "none" else {
            "annotate_view": observe == "annotated", "grid": observe == "grid",
            "quality": quality, "wait_ms": wait_ms,
            "include_ui": include_ui, "wait_stable": wait_stable}
        result = await core.resolve(device_id).call(operation, args, observation=observation)
        return response(result, result.pop("frame", None))

    @server.tool()
    async def device_list() -> list[dict]:
        """List devices with stable ids, availability and manual control state."""
        return core.listing()

    @server.tool()
    async def device_info(device_id: str | None = None) -> dict:
        """Get current_app, width and height in native pixels and Android information."""
        return await run(device_id, "device_info")

    async def window_size(device_id: str | None = None) -> dict:
        """Read display width and height in pixels."""
        return await run(device_id, "window_size")

    @server.tool()
    async def ui_tree(device_id: str | None = None, compact: StrictBool = False) -> CallToolResult:
        """Redacted XML or compact targets in native pixels (with bounds and center) plus app, focus, dialog and keyboard cues."""
        data = await run(device_id, "ui_tree", compact=compact)
        if compact:
            return response(data)
        return CallToolResult(content=[TextContent(type="text", text=data)])

    @server.tool()
    async def screenshot(device_id: str | None = None, quality: Quality = default_quality,
                         annotate: bool = False, region: Region | str | None = None,
                         snapshot_id: str | None = None, include_ui: StrictBool = False,
                         grid: StrictBool = False) -> CallToolResult:
        """Native image + snapshot_id. Zoom by parent label or [left,top,right,bottom)
        in parent pixels (native if no parent). T=UI, V=visual, R=zoom only.
        grid=true overlays a fast 0-1000 normalized coordinate ruler without UI tree.
        Optional ui.targets use native bounds. JPEG long edge 512/768/1280/1920 or original PNG."""
        frame = await run(device_id, "screenshot", quality=quality, annotate_view=annotate,
                          region=region, snapshot_id=snapshot_id, include_ui=include_ui, grid=grid)
        return response({}, frame)

    async def xpath_find(xpath: XPath, device_id: str | None = None) -> list[dict]:
        """Return attributes for up to 100 matching UI nodes."""
        return await run(device_id, "xpath_find", xpath=xpath)

    async def xpath_click(xpath: XPath, device_id: str | None = None, observe: Observe = "none",
                          quality: Quality = default_quality, wait_ms: Wait = 500) -> CallToolResult:
        """Tap a unique visible XPath match."""
        return await act(device_id, "xpath_click", observe, quality, wait_ms, xpath=xpath)

    @server.tool()
    async def find(selector: Selector | None = None, xpath: XPath | None = None,
                   device_id: str | None = None) -> list[dict]:
        """Return up to 100 visible nodes matching all filters (label/label_contains match text, content-desc or hint) or XML XPath. Index is zero-based."""
        return await run(device_id, "find", **selection(selector, xpath))

    @server.tool()
    async def wait_for(condition: Literal["visible", "gone", "focused", "foreground", "leave"],
                       selector: Selector | None = None, xpath: XPath | None = None,
                       package: Package | None = None,
                       timeout: Annotated[float, Field(ge=0, le=30)] = 5,
                       device_id: str | None = None) -> dict:
        """Poll reads only, timeout in seconds. Foreground/leave require package, others selector or XPath."""
        if condition in ("foreground", "leave"):
            if not package or selector or xpath:
                raise ValueError("expected package only")
            query = {"package": package}
        else:
            if package:
                raise ValueError("unexpected package")
            query = selection(selector, xpath)
        return await run(device_id, "wait_for", condition=condition, timeout=timeout, **query)

    @server.tool()
    async def app(action: Literal["list", "current", "running", "info", "open", "stop", "restart", "install"],
                  query: Name | None = None, name: Name | None = None, package: Package | None = None,
                  device_id: str | None = None, observe: Observe = "none",
                  quality: Quality = default_quality, wait_ms: Wait = 500,
                  include_ui: StrictBool = False, wait_stable: StrictBool = False) -> CallToolResult:
        """Filter list/running with query. Info/open/stop/restart require exact package or unique
        localized name. Install accepts only an operator-approved package. Current takes no filter."""
        if action in ("list", "running", "current"):
            if name or package or (query and action == "current") or observe != "none" or include_ui or wait_stable:
                raise ValueError("unexpected app filter or observation")
        elif query or bool(name) == bool(package) or (action == "install" and not package):
            raise ValueError("expected one exact app target")
        return await act(device_id, "app", observe, quality, wait_ms, include_ui, wait_stable,
                         action=action, query=query, name=name, package=package)

    @server.tool()
    async def click(x: Pixel | None = None, y: Pixel | None = None, device_id: str | None = None,
                    xpath: XPath | None = None, target_id: str | None = None,
                    snapshot_id: str | None = None, observe: Observe = "none",
                    quality: Quality = default_quality, wait_ms: Wait = 500,
                    strict_snapshot: StrictBool = False, selector: Selector | None = None,
                    gesture: Literal["tap", "long", "double"] = "tap",
                    hold_ms: Annotated[int, Field(strict=True, ge=500, le=5000)] = 800,
                    include_ui: StrictBool = False, coord_space: CoordSpace = "native",
                    wait_stable: StrictBool = False) -> CallToolResult:
        """Tap a unique selector or XPath, snapshot_id + target_id, or x,y coordinates
        (snapshot pixels with snapshot_id, 0-1000 normalized with coord_space='norm1000',
        native pixels otherwise). Snapshot coordinates allow changing pixels. T checks control
        identity and bounds, V checks local pixels. strict_snapshot adds global and local checks."""
        if strict_snapshot and not snapshot_id:
            raise ValueError("strict_snapshot requires snapshot_id")
        if coord_space == "norm1000" and (snapshot_id is not None or xpath is not None or selector is not None or target_id is not None):
            raise ValueError("norm1000 requires x,y without snapshot_id, target_id, selector or xpath")
        if xpath is not None or selector is not None:
            if any(v is not None for v in (x, y, target_id, snapshot_id)):
                raise ValueError("ambiguous target")
            target = selection(selector, xpath)
        elif target_id is None and x is not None and y is not None:
            if coord_space == "norm1000" and (x > 1000 or y > 1000):
                raise ValueError("norm1000 coordinates must be 0..1000")
            target = dict(x=x, y=y, snapshot_id=snapshot_id, strict_snapshot=strict_snapshot, coord_space=coord_space)
        elif x is None and y is None and target_id and snapshot_id:
            target = dict(target_id=target_id, snapshot_id=snapshot_id, strict_snapshot=strict_snapshot)
        else:
            raise ValueError("choose exactly one complete click mode")
        return await act(device_id, "click", observe, quality, wait_ms, include_ui, wait_stable,
                         gesture=gesture, hold_ms=hold_ms, **target)

    @server.tool()
    async def swipe(x1: Pixel | None = None, y1: Pixel | None = None,
                    x2: Pixel | None = None, y2: Pixel | None = None,
                    duration: Annotated[float, Field(gt=0, le=10)] = 0.5,
                    device_id: str | None = None, snapshot_id: str | None = None,
                    observe: Observe = "none", quality: Quality = default_quality,
                    wait_ms: Wait = 500, strict_snapshot: StrictBool = False,
                    direction: Literal["up", "down", "left", "right"] | None = None,
                    distance: Annotated[int, Field(strict=True, ge=1, le=65535)] | None = None,
                    drag: StrictBool = False, scroll_to: Selector | None = None,
                    max_swipes: Annotated[int, Field(strict=True, ge=1, le=8)] = 4,
                    include_ui: StrictBool = False, coord_space: CoordSpace = "native",
                    wait_stable: StrictBool = False) -> CallToolResult:
        """Swipe or drag between native/norm1000/snapshot coordinates, or by finger direction and
        native pixel distance. Direction + scroll_to stops at a visible match without tapping it."""
        if strict_snapshot and not snapshot_id:
            raise ValueError("strict_snapshot requires snapshot_id")
        if coord_space == "norm1000" and (direction is not None or snapshot_id is not None):
            raise ValueError("norm1000 requires four coordinates without direction or snapshot_id")
        coords = (x1, y1, x2, y2)
        if direction:
            if any(v is not None for v in coords) or snapshot_id is not None or (scroll_to and drag):
                raise ValueError("invalid directional gesture")
            target = dict(direction=direction, distance=distance, max_swipes=max_swipes,
                          scroll_to=scroll_to.model_dump(exclude_none=True) if scroll_to else None)
        else:
            if None in coords or distance or scroll_to:
                raise ValueError("expected four coordinates or direction")
            if coord_space == "norm1000" and any(v > 1000 for v in coords):
                raise ValueError("norm1000 coordinates must be 0..1000")
            target = dict(fx=x1, fy=y1, tx=x2, ty=y2, snapshot_id=snapshot_id,
                          strict_snapshot=strict_snapshot, coord_space=coord_space)
        return await act(device_id, "swipe", observe, quality, wait_ms, include_ui, wait_stable,
                         duration=duration, drag=drag, **target)

    @server.tool()
    async def input_text(text: str, clear: bool = False,
                         device_id: str | None = None,
                         method: Literal["auto", "ime", "clipboard"] = "auto",
                         observe: Observe = "none", quality: Quality = default_quality,
                         wait_ms: Wait = 500, include_ui: StrictBool = False,
                         wait_stable: StrictBool = False,
                         editor_action: Literal["none", "search", "done", "next", "go", "send", "enter"] = "none"
                         ) -> CallToolResult:
        """Insert at focus or replace with clear=True. Auto uses IME on opted-in targets,
        otherwise clipboard (or accessibility ACTION_SET_TEXT on Agent). Clipboard temporarily
        overwrites the clip. Accepted is unverified. Explicit editor actions require verified
        IME input and matching editor support. Never retry uncertain edits automatically."""
        try:
            if len(text) > 16384:
                raise Error("invalid_length", 422)
            return await act(device_id, "input_text", observe, quality, wait_ms, include_ui, wait_stable,
                             text=text, clear=clear, method=method, editor_action=editor_action)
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
                  quality: Quality = default_quality, wait_ms: Wait = 500,
                  include_ui: StrictBool = False, wait_stable: StrictBool = False) -> CallToolResult:
        """Press a named or numeric Android key, or open notifications / quick_settings."""
        return await act(device_id, "key", observe, quality, wait_ms, include_ui, wait_stable, key=key)

    @server.tool()
    async def batch(steps: Annotated[list[BatchStep], Field(min_length=1, max_length=20)],
                    device_id: str | None = None, observe: Observe = "none",
                    quality: Quality = default_quality, wait_ms: Wait = 500,
                    include_ui: StrictBool = False, wait_stable: StrictBool = False) -> CallToolResult:
        """Run a short sequence of tap/swipe/sleep/key actions in one round trip, with optional
        final observation. Stops on first error without replaying completed steps."""
        dumped = [s.model_dump(exclude_none=True) for s in steps]
        if sum(s.get("ms", 0) for s in dumped) > 15000:
            raise ValueError("total batch sleep exceeds 15000ms")
        return await act(device_id, "batch", observe, quality, wait_ms, include_ui, wait_stable, steps=dumped)

    async def open_app(package: Package, device_id: str | None = None, observe: Observe = "none",
                       quality: Quality = default_quality, wait_ms: Wait = 500) -> CallToolResult:
        """Launch an installed Android package."""
        return await act(device_id, "open_app", observe, quality, wait_ms, package=package)

    if legacy:
        for tool in (open_app, xpath_find, window_size, xpath_click):
            server.tool()(tool)
    return server
