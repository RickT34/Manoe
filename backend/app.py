from mcp.server.fastmcp import FastMCP
from starlette.applications import Starlette
from starlette.responses import JSONResponse
from starlette.routing import Route


mcp = FastMCP(
    "DroidBox", host="0.0.0.0", port=8000, streamable_http_path="/mcp",
    stateless_http=True, json_response=True,
)


@mcp.tool()
def device_list() -> list[dict[str, str]]:
    """List available Android devices."""
    return []


async def health(request):
    return JSONResponse({"status": "ok"})


async def devices(request):
    return JSONResponse(device_list())


management = Starlette(routes=[Route("/health", health), Route("/device_list", devices)])
transport = mcp.streamable_http_app()
