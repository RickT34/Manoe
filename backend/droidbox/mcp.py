import base64
from typing import Annotated

from mcp.server.fastmcp import FastMCP, Image
from pydantic import Field

Pixel = Annotated[int, Field(ge=0, le=65535)]
XPath = Annotated[str, Field(min_length=1, max_length=4096)]
Package = Annotated[str, Field(pattern=r"^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$", max_length=255)]


def build(core):
    server = FastMCP(
        "DroidBox", host="0.0.0.0", port=8000, streamable_http_path="/mcp",
        stateless_http=True, json_response=True,
        instructions="Use device_list ids. Omit device_id only with one enabled device. "
                     "Do not retry uncertain actions automatically.",
    )

    async def run(device_id, method, **args):
        return await core.resolve(device_id).call(method, args)

    @server.tool()
    async def device_list() -> list[dict]:
        """List devices with stable ids, availability and manual control state."""
        return core.listing()

    @server.tool()
    async def device_info(device_id: str | None = None) -> dict:
        """Get Android device and display information."""
        return await run(device_id, "device_info")

    @server.tool()
    async def window_size(device_id: str | None = None) -> dict:
        """Read display width and height in pixels."""
        return await run(device_id, "window_size")

    @server.tool()
    async def ui_tree(device_id: str | None = None) -> str:
        """Return the current UI hierarchy as XML."""
        return await run(device_id, "ui_tree")

    @server.tool()
    async def screenshot(device_id: str | None = None) -> Image:
        """Capture the screen as a PNG image."""
        data = await run(device_id, "screenshot")
        return Image(data=base64.b64decode(data), format="png")

    @server.tool()
    async def xpath_find(xpath: XPath, device_id: str | None = None) -> list[dict]:
        """Return attributes for up to 100 matching UI nodes."""
        return await run(device_id, "xpath_find", xpath=xpath)

    @server.tool()
    async def xpath_click(xpath: XPath, device_id: str | None = None) -> dict:
        """Tap the first matching node once."""
        return await run(device_id, "xpath_click", xpath=xpath)

    @server.tool()
    async def click(x: Pixel, y: Pixel, device_id: str | None = None) -> dict:
        """Tap screen coordinates in pixels."""
        return await run(device_id, "click", x=x, y=y)

    @server.tool()
    async def swipe(x1: Pixel, y1: Pixel, x2: Pixel, y2: Pixel,
                    duration: Annotated[float, Field(gt=0, le=10)] = 0.5,
                    device_id: str | None = None) -> dict:
        """Swipe between pixel coordinates over duration seconds."""
        return await run(device_id, "swipe", fx=x1, fy=y1, tx=x2, ty=y2, duration=duration)

    @server.tool()
    async def input_text(text: Annotated[str, Field(max_length=16384)], clear: bool = False,
                         device_id: str | None = None) -> dict:
        """Paste text into the focused field, optionally clearing it first."""
        return await run(device_id, "input_text", text=text, clear=clear)

    @server.tool()
    async def key(key: Annotated[str, Field(pattern=r"^[a-z0-9_]{1,48}$")] | Pixel,
                  device_id: str | None = None) -> dict:
        """Press an Android key by name (home, back, enter) or number."""
        return await run(device_id, "key", key=key)

    @server.tool()
    async def open_app(package: Package, device_id: str | None = None) -> dict:
        """Launch an installed Android package."""
        return await run(device_id, "open_app", package=package)

    return server
