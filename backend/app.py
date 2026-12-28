import asyncio
import logging
import os
import signal
from contextlib import nullcontext
from pathlib import Path

import uvicorn

from droidbox import http, mcp as tools
from droidbox.core import Core
from droidbox.public import listen_port, origin as configured_origin, port
from droidbox.router import router

# Imports (including test clients) never initiate ADB discovery.
def production():
    os.umask(0o077)
    directory = Path(os.getenv("DROIDBOX_DATA", "/data"))
    origin = configured_origin(os.environ)
    port(os.environ)
    directory.mkdir(parents=True, exist_ok=True)
    pinned = bool(os.getenv("DROIDBOX_AGENT_ORIGIN"))
    cert = key = None
    if os.getenv("DROIDBOX_NO_ADB", "0") not in ("0", "1"):
        raise ValueError("DROIDBOX_NO_ADB must be 0 or 1")
    if pinned:
        from droidbox.agent_cli import certificates
        cert, key = certificates(directory, origin)
    core = Core(directory / "devices.sqlite3", os.getenv("ADB_ADDRESSES", ""),
                ime_targets=os.getenv("DROIDBOX_IME_TARGETS", ""),
                adb_enabled=os.getenv("DROIDBOX_NO_ADB") != "1", agents=bool(origin))
    app = tools.build(core).streamable_http_app()
    tls = {}
    if origin:
        from droidbox.agent_http import gateway, secure
        core.agents.store.record_identity(origin, cert, key)
        tls = dict(limit_concurrency=96)
        if pinned:
            tls.update(ssl_certfile=str(cert), ssl_keyfile=str(key))
        legacy_local = pinned and not os.getenv("DROIDBOX_AGENT_MODE")
        app.add_middleware(secure, hub=core.agents, pinned=pinned, public=None if legacy_local else origin,
                           allowed=gateway(os.getenv("DROIDBOX_MCP_GATEWAY")) if legacy_local else None)
    web_port = int(os.getenv("DROIDBOX_WEB_PORT", "8080"))
    app.add_middleware(router, origin=origin, web=os.getenv("DROIDBOX_WEB_PROXY") == "1", port=web_port)
    return core, app, tls


if __name__ != "__main__":
    core = Core()
    management = http.build(core)
    mcp = tools.build(core)
    transport = mcp.streamable_http_app()


class Server(uvicorn.Server):
    def capture_signals(self):
        return nullcontext()


async def main():
    runtime, app, tls = production()
    private = "127.0.0.1"
    host = os.getenv("DROIDBOX_AGENT_LISTEN", private)
    socket_path = os.getenv("CORE_API_SOCKET")
    api_token = os.getenv("CORE_API_TOKEN")
    if socket_path and api_token:
        raise ValueError("Use CORE_API_SOCKET or CORE_API_TOKEN, not both")
    if (socket_path or api_token) and not tls:
        raise ValueError("CORE_API_SOCKET/CORE_API_TOKEN requires Agent mode")
    if api_token and (len(api_token) < 32 or not api_token.isascii()):
        raise ValueError("CORE_API_TOKEN must be at least 32 ASCII characters")
    api_port = int(os.getenv("CORE_API_PORT", "9000"))
    management = {"uds": socket_path} if socket_path else {"host": private, "port": api_port}
    listen = listen_port(os.environ)
    pairing = (configured_origin(os.environ), *(Path(tls[k]) if k in tls else None
               for k in ("ssl_certfile", "ssl_keyfile"))) if (socket_path or api_token) else None
    servers = [Server(uvicorn.Config(service, access_log=False,
                                     proxy_headers=False, timeout_graceful_shutdown=5, **options))
               for service, options in ((http.build(runtime, pairing=pairing, internal_token=api_token), management),
                                        (app, dict(host=host, port=listen, **tls)))]
    stop = asyncio.Event()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            loop.add_signal_handler(sig, stop.set)
        except (NotImplementedError, RuntimeError):
            signal.signal(sig, lambda *_args: loop.call_soon_threadsafe(stop.set))
    listeners = [asyncio.create_task(server.serve()) for server in servers]
    monitor = asyncio.create_task(runtime.monitor())
    try:
        await asyncio.wait([*listeners, monitor, asyncio.create_task(stop.wait())],
                           return_when=asyncio.FIRST_COMPLETED)
        if monitor.done():
            monitor.result()
    finally:
        monitor.cancel()
        for server in servers:
            server.should_exit = True
        await asyncio.gather(monitor, *listeners, return_exceptions=True)
        await runtime.close()


if __name__ == "__main__":
    # Protocol diagnostics can include validation errors with unredacted input.
    logging.getLogger("mcp").setLevel(logging.CRITICAL)
    logging.getLogger("httpx").setLevel(logging.WARNING)
    logging.getLogger("websockets").setLevel(logging.WARNING)
    logging.getLogger("droidbox").setLevel(logging.INFO)
    asyncio.run(main())
