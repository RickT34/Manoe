import base64
import hmac
import json
import re

from starlette.applications import Starlette
from starlette.middleware.base import BaseHTTPMiddleware
from starlette.responses import JSONResponse, Response
from starlette.routing import Route

from .execution import Error
from .worker import FILE_LIMIT, filename_ok


async def body(request, limit):
    data = bytearray()
    async for chunk in request.stream():
        if len(data) + len(chunk) > limit:
            raise Error("request too large", 413)
        data.extend(chunk)
    return data


async def fields(request):
    try:
        payload = json.loads(await body(request, 4096))
        if isinstance(payload, dict):
            return payload
    except (ValueError, RecursionError):
        pass
    raise Error("expected JSON object", 422)


def pairing_routes(core, pairing):
    hub = core.agents
    if not hub or not pairing:
        return []
    from .agent_cli import TLSIdentityError

    def reply(data, status=200):
        return JSONResponse(data, status_code=status, headers={"Cache-Control": "no-store"})

    async def options(request):
        return reply({"adb": core.adb is not None, "agent": True})

    async def manage(request):
        uid = request.path_params.get("uid")
        if uid and not re.fullmatch("[0-9a-f]{32}", uid):
            return reply({}, 404)
        if request.method == "POST":
            try:
                data = hub.store.web_pair(*pairing, previous=uid)
            except TLSIdentityError:
                return reply({"error": "tls_identity_invalid"}, 503)
            if data:
                return reply(data, 201)
        elif request.method == "DELETE" and hub.store.cancel(uid):
            return reply({"status": "cancelled"})
        # A concurrent redemption wins over a later refresh or cancellation.
        data = hub.store.status(uid)
        return reply(data or {}, 200 if data else 404)

    async def revoke(request):
        uid = request.path_params["uid"]
        if not re.fullmatch("agent_[0-9a-f]{32}", uid) or not hub.store.revoke(uid):
            return reply({}, 404)
        if uid in hub.sessions:
            hub.sessions[uid].stop()
        return reply({"ok": True})

    async def mcp_keys(request):
        if request.method == "GET":
            return reply({"keys": hub.store.list_mcp_keys()})
        data = await fields(request)
        if data.keys() - {"name", "ttl_seconds"} or "name" not in data:
            raise Error("invalid_key_request", 422)
        try:
            created = hub.store.create_mcp_key(data["name"], data.get("ttl_seconds"))
        except ValueError as exc:
            msg = str(exc)
            raise Error(msg, 429 if msg == "too many keys" else 422) from None
        return reply(created, 201)

    async def revoke_mcp_key(request):
        uid = request.path_params["uid"]
        if not re.fullmatch("mcp_[0-9a-f]{32}", uid) or not hub.store.revoke_mcp_key(uid):
            return reply({}, 404)
        return reply({"ok": True})

    return [
        Route("/pairing/options", options),
        Route("/pairing", manage, methods=["POST"]),
        Route("/pairing/{uid}", manage, methods=["GET", "DELETE"]),
        Route("/pairing/{uid}/refresh", manage, methods=["POST"]),
        Route("/pairing/devices/{uid}", revoke, methods=["DELETE"]),
        Route("/mcp-keys", mcp_keys, methods=["GET", "POST"]),
        Route("/mcp-keys/{uid}", revoke_mcp_key, methods=["DELETE"]),
    ]


def build(core, *, pairing=None, internal_token=None):
    async def failure(request, exc):
        if isinstance(exc, Error):
            return JSONResponse({"error": str(exc)}, status_code=exc.status)
        return JSONResponse({"error": "adb unavailable"}, status_code=503)

    async def health(request):
        return JSONResponse({"status": "ok"})

    async def devices(request):
        return JSONResponse(core.listing())

    async def targets(request):
        target = (await fields(request)).get("address")
        if not isinstance(target, str):
            raise Error("address required", 422)
        if request.method == "POST":
            return JSONResponse(core.add(target), status_code=201)
        await core.remove(target)
        return JSONResponse({"ok": True})

    async def edit(request):
        data = await fields(request)
        if not data or data.keys() - {"name", "enabled"}:
            raise Error("expected name or enabled", 422)
        if "name" in data:
            name = data["name"]
            if not isinstance(name, str) or not 1 <= len(name.strip()) <= 80 or not name.isprintable():
                raise Error("invalid name", 422)
            data["name"] = name.strip()
        if "enabled" in data and not isinstance(data["enabled"], bool):
            raise Error("expected boolean enabled", 422)
        return JSONResponse(core.edit(request.path_params["id"], **data))

    async def reconnect(request):
        await core.reconnect(request.path_params["id"])
        return JSONResponse({"ok": True}, status_code=202)

    async def takeover(request):
        lane = core.resolve(request.path_params["id"])
        return JSONResponse(await lane.takeover(), headers={"Cache-Control": "no-store"})

    async def recover_ime(request):
        transport = (await fields(request)).get("transport_id")
        lane = core.resolve(request.path_params["id"])
        return JSONResponse(await lane.recover_ime(transport))

    async def lease(request):
        lane = core.resolve(request.path_params["id"])
        token = (await fields(request)).get("token")
        if not isinstance(token, str) or not token.isascii():
            raise Error("token required", 422)
        result = lane.lease(token, release=request.url.path.endswith("/release"))
        return JSONResponse(result, headers={"Cache-Control": "no-store"})

    async def transfer(request):
        lane = core.resolve(request.path_params["id"])
        name = request.path_params.get("name")
        if name is None:
            return JSONResponse(await lane.call("files", {}))
        if not filename_ok(name):
            raise Error("invalid filename", 422)
        if request.method == "PUT":
            encoded = base64.b64encode(await body(request, FILE_LIMIT)).decode()
            return JSONResponse(await lane.call("upload", {"name": name, "data": encoded}))
        result = await lane.call("download", {"name": name})
        return Response(base64.b64decode(result), media_type="application/octet-stream",
                        headers={"Content-Disposition": "attachment", "Cache-Control": "no-store"})

    prefix = "/devices/{id}"
    app = Starlette(exception_handlers={Error: failure, OSError: failure}, routes=[
        *pairing_routes(core, pairing),
        Route("/health", health),
        Route("/device_list", devices),
        Route("/devices", devices),
        Route("/tcp", targets, methods=["POST", "DELETE"]),
        Route(prefix, edit, methods=["PATCH"]),
        Route(prefix + "/reconnect", reconnect, methods=["POST"]),
        Route(prefix + "/takeover", takeover, methods=["POST"]),
        Route(prefix + "/recover-ime", recover_ime, methods=["POST"]),
        Route(prefix + "/renew", lease, methods=["POST"]),
        Route(prefix + "/release", lease, methods=["POST"]),
        Route(prefix + "/files", transfer),
        Route(prefix + "/files/{name}", transfer, methods=["GET", "PUT"]),
    ])
    if internal_token is not None:
        class InternalAuthMiddleware(BaseHTTPMiddleware):
            async def dispatch(self, request, call_next):
                if request.url.path == "/health" and request.method == "GET":
                    return await call_next(request)
                supplied = request.headers.get("x-droidbox-internal-token", "")
                if not hmac.compare_digest(supplied, internal_token):
                    return JSONResponse({"error": "unauthorized"}, status_code=401,
                                        headers={"Cache-Control": "no-store"})
                return await call_next(request)
        app.add_middleware(InternalAuthMiddleware)
    return app
