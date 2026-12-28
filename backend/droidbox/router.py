"""Only Web traffic crosses the loopback hop. MCP/SSE stays on its original ASGI app."""
import asyncio
import re
from urllib.parse import urlsplit

import httpx
from starlette.datastructures import Headers
from starlette.responses import JSONResponse, RedirectResponse
from starlette.websockets import WebSocket, WebSocketDisconnect
from websockets.asyncio.client import connect
from websockets.exceptions import WebSocketException

STREAM = re.compile(r"/ui/stream/[a-f0-9]{32}/(?:view|control)")
FORWARD = ("host", "origin", "authorization", "x-droidbox", "sec-fetch-site", "content-type", "content-length")
RESPONSE = ("cache-control", "content-type", "content-disposition", "content-security-policy",
            "www-authenticate", "cross-origin-resource-policy", "x-content-type-options")
LOOPBACK = re.compile(r"(?:localhost|127\.0\.0\.1|\[::1\])(?::[0-9]{1,5})?", re.I)


def canonical(scope):
    path = scope["path"]
    raw = scope.get("raw_path", path.encode())
    if b"\\" in raw or re.search(rb"%(?:2f|5c|2e|25|00)", raw, re.I):
        return False
    if any(s in (".", "..") for s in path.split("/")) or "//" in path:
        return False
    # Only a filename may require percent encoding.
    return raw == path.encode() or bool(re.fullmatch(
        rb"/ui/api/devices/[0-9a-f]{32}/files/[^/]+", raw))


async def http_proxy(scope, receive, send, target, headers):
    async def chunks():
        size = 0
        while True:
            event = await receive()
            if event["type"] == "http.disconnect":
                raise ConnectionError
            size += len(event["body"])
            if size > 8 << 20:
                raise OverflowError
            yield event["body"]
            if not event.get("more_body"):
                return

    method = scope["method"]
    path = scope["raw_path"].decode("ascii")
    if scope["query_string"]:
        path += "?" + scope["query_string"].decode("ascii")
    started = False
    try:
        async with httpx.AsyncClient(trust_env=False, timeout=45, follow_redirects=False) as client:
            async with client.stream(method, target+path, headers=headers,
                                     content=chunks() if method != "GET" else None) as response:
                outgoing = [(k.encode(), response.headers[k].encode("latin1"))
                            for k in RESPONSE if k in response.headers]
                await send({"type": "http.response.start", "status": response.status_code,
                            "headers": outgoing})
                started = True
                async for chunk in response.aiter_bytes():
                    await send({"type": "http.response.body", "body": chunk, "more_body": True})
                await send({"type": "http.response.body", "body": b""})
    except (httpx.HTTPError, OSError, OverflowError) as exc:
        if started:
            raise RuntimeError("Web response interrupted") from None
        await JSONResponse({}, 413 if isinstance(exc, OverflowError) else 503)(scope, receive, send)


async def websocket_proxy(scope, receive, send, port, headers):
    socket = WebSocket(scope, receive, send)
    host = headers.pop("host")
    try:
        async with connect(f"ws://{host}{scope['path']}", host="127.0.0.1", port=port,
                           proxy=None, additional_headers=headers, compression=None,
                           open_timeout=6, close_timeout=2, max_size=8 << 20, max_queue=4) as upstream:
            await socket.accept()

            async def to_web():
                while True:
                    event = await socket.receive()
                    if event["type"] == "websocket.disconnect":
                        return
                    await upstream.send(event["text"] if event.get("text") is not None else event["bytes"])

            async def to_browser():
                async for frame in upstream:
                    if isinstance(frame, bytes):
                        await socket.send_bytes(frame)
                    else:
                        await socket.send_text(frame)

            tasks = [asyncio.create_task(fn()) for fn in (to_web, to_browser)]
            try:
                await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
            finally:
                for task in tasks:
                    task.cancel()
                await asyncio.gather(*tasks, return_exceptions=True)
            if socket.client_state.name != "DISCONNECTED":
                await socket.close(upstream.close_code if upstream.close_code in (1000, 4000) else 1011,
                                   upstream.close_reason or "")
    except (OSError, WebSocketException, WebSocketDisconnect, TimeoutError):
        if socket.client_state.name != "DISCONNECTED":
            await socket.close(1008)


def router(app, origin=None, web=False, port=8080):
    authority = urlsplit(origin).netloc.lower() if origin else None

    async def serve(scope, receive, send):
        if scope["type"] not in ("http", "websocket"):
            return await app(scope, receive, send)
        headers = Headers(scope=scope)
        path = scope["path"]
        ws = scope["type"] == "websocket"

        async def deny():
            if ws:
                return await send({"type": "websocket.close", "code": 1008})
            return await JSONResponse({}, 404)(scope, receive, send)

        if not canonical(scope) or any(len(headers.getlist(k)) > 1 for k in FORWARD):
            return await deny()
        if path != "/ui" and not path.startswith("/ui/"):
            if ws or (path != "/mcp" and not path.startswith("/agent/v1/")):
                return await deny()
            return await app(scope, receive, send)
        host = headers.get("host", "").lower()
        if not web or not (host == authority if authority else LOOPBACK.fullmatch(host)):
            return await deny()
        if not ws and path == "/ui" and scope["method"] in ("GET", "HEAD"):
            query = scope["query_string"].decode("ascii")
            return await RedirectResponse("/ui/" + ("?" + query if query else ""), 308)(scope, receive, send)
        forward = {k: headers[k] for k in FORWARD if k in headers}
        if not forward.get("authorization", "").startswith("Basic "):
            forward.pop("authorization", None)
        if ws:
            if not STREAM.fullmatch(path) or scope["query_string"]:
                return await deny()
            return await websocket_proxy(scope, receive, send, port, forward)
        if (scope["method"] not in ("GET", "POST", "PATCH", "PUT", "DELETE")
                or (path not in ("/ui/", "/ui/app.js", "/ui/app.css") and not path.startswith("/ui/api/"))):
            return await deny()
        if scope["method"] == "GET":
            forward.pop("content-length", None)
        await http_proxy(scope, receive, send, f"http://127.0.0.1:{port}", forward)

    return serve
