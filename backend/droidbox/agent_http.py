"""Exact, non-redirecting Agent v1 routes on the TLS MCP server."""

import asyncio
import ipaddress
import json
from pathlib import Path
import re
import sys

from starlette.requests import Request
from starlette.responses import JSONResponse

from .agent import OPS, SAFE_DETAIL
from .execution import Error
from .http import body

PREFIX = "/agent/v1/"
FIELDS = {"pair": {"code", "name"}, "session": {"model", "width", "height", "sdk", "capabilities"},
          "poll": {"session_id"}, "stop": {"session_id"}, "revoke": set(),
          "result": {"session_id", "id", "result"}}


def require(ok):
    if not ok:
        raise Error("invalid_request", 422)


def bearer(request):
    values = request.headers.getlist("authorization")
    if len(values) != 1 or not re.fullmatch("Bearer [A-Za-z0-9_-]{43}", values[0]):
        raise Error("unauthorized", 401)
    return values[0][7:]


def valid_text(value):
    return isinstance(value, str) and 0 < len(value.strip()) <= len(value) <= 80 and value.isprintable()


def unique(pairs):
    result = dict(pairs)
    require(len(result) == len(pairs))
    return result


async def handle(hub, request, op):
    if request.method != "POST" or op not in FIELDS or request.scope["query_string"]:
        raise Error("not_found", 404)
    if request.headers.get("content-type", "").split(";")[0].strip().lower() != "application/json":
        raise Error("expected_json", 415)
    uid = None if op == "pair" else hub.authenticate(bearer(request))
    try:
        async with asyncio.timeout(20 if op == "result" else 8):
            data = json.loads(await body(request, 12 << 20 if op == "result" else 4096),
                              object_pairs_hook=unique)
    except (ValueError, RecursionError, TimeoutError):
        raise Error("invalid_request", 422) from None
    require(isinstance(data, dict))
    require(data.keys() == FIELDS[op] or op == "result" and data.keys() in (
        {"session_id", "id", "error"}, {"session_id", "id", "error", "detail"}))
    if op == "pair":
        require(valid_text(data["name"]) and valid_text(data["code"]))
        result = hub.store.redeem(data["code"], data["name"].strip())
        if not result:
            raise Error("invalid_pairing", 401)
        return result
    if hub.authenticate(bearer(request)) != uid:
        raise Error("unauthorized", 401)
    if op == "revoke":
        hub.store.revoke(uid)
        hub.sweep()
        return {}
    if op == "session":
        caps = data["capabilities"]
        require(valid_text(data["model"]) and isinstance(caps, list)
                and all(isinstance(cap, str) and cap in OPS for cap in caps)
                and "info" in caps and len(caps) == len(set(caps)))
        require(all(type(data[k]) is int and 1 <= data[k] <= 16384 for k in ("sdk", "width", "height")))
        return {"session_id": hub.start(uid, data)}
    require(valid_text(data["session_id"]))
    session = hub.resolve(uid, data["session_id"])
    if op == "stop":
        session.stop()
    elif op == "poll":
        return await session.poll(request)
    else:
        require(isinstance(data.get("result"), dict) or (
            isinstance(data.get("error"), str) and re.fullmatch("[a-z_]{1,64}", data["error"])
            and ("detail" not in data or isinstance(data["detail"], str) and bool(SAFE_DETAIL.fullmatch(data["detail"])))))
        session.result(data)
    return {}


def gateway(value):
    if not value:
        return None
    if value == "auto":
        try:
            rows = Path("/proc/net/route").read_text().splitlines()[1:]
            candidates = {fields[2] for row in rows if (fields := row.split())
                          and fields[1] == fields[7] == "00000000" and int(fields[3], 16) & 3 == 3}
            raw, = candidates
            value = int(raw, 16).to_bytes(4, sys.byteorder)
        except (OSError, ValueError, IndexError, OverflowError):
            return None
    address = ipaddress.ip_address(value)
    if address.is_unspecified or address.is_multicast or address.is_loopback:
        return None
    return address


def operator_peer(req, allowed):
    hosts = req.headers.getlist("host")
    if len(hosts) != 1 or not re.fullmatch(
            r"(localhost|127\.0\.0\.1|\[::1\])(:[0-9]{1,5})?", hosts[0], re.I):
        return False
    try:
        peer = ipaddress.ip_address(req.client.host) if req.client else None
    except ValueError:
        return False
    return peer is not None and (peer.is_loopback or peer == allowed)


def secure(app, hub, allowed=None, public=None, pinned=True):
    async def serve(scope, receive, send):
        if scope["type"] != "http":
            return await app(scope, receive, send)
        req = Request(scope, receive)
        path = scope["path"]
        try:
            if pinned and scope["scheme"] != "https":
                raise Error("https_required", 403)
            if public:
                hosts = req.headers.getlist("host")
                if len(hosts) != 1 or hosts[0].lower() != public.split("://", 1)[1].lower():
                    raise Error("not_found", 404)
                if "origin" in req.headers and req.headers.getlist("origin") != [public]:
                    raise Error("forbidden", 403)
            if path == "/mcp":
                if not public and not operator_peer(req, allowed):
                    raise Error("not_found", 404)
                token = bearer(req)
                if not hub.store.allows_mcp(token):
                    raise Error("unauthorized", 401)
                if req.method == "POST":
                    length = req.headers.get("content-length", "")
                    if not re.fullmatch("[0-9]{1,8}", length) or int(length) > 1 << 20:
                        raise Error("invalid_length", 413)
                return await app(scope, receive, send)
            if not path.startswith(PREFIX):
                raise Error("not_found", 404)
            data = await handle(hub, req, path[len(PREFIX):])
            response = JSONResponse(data, headers={"Cache-Control": "no-store"})
        except Error as exc:
            response = JSONResponse({"error": str(exc)}, status_code=exc.status)
        await response(scope, receive, send)
    return serve
