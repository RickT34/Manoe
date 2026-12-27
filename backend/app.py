import asyncio
import logging
import os
import signal
from contextlib import nullcontext

import uvicorn

from droidbox import http, mcp as tools
from droidbox.core import Core

# Imports (including test clients) never initiate ADB discovery.
core = Core("/data/devices.sqlite3", os.getenv("ADB_ADDRESSES", ""),
            ime_targets=os.getenv("DROIDBOX_IME_TARGETS", "")) if __name__ == "__main__" else Core()
management = http.build(core)
mcp = tools.build(core)
transport = mcp.streamable_http_app()


class Server(uvicorn.Server):
    def capture_signals(self):
        return nullcontext()


async def main():
    servers = [Server(uvicorn.Config(app, host="0.0.0.0", port=port, access_log=False,
                                     timeout_graceful_shutdown=5))
               for app, port in ((management, 9000), (transport, 8000))]
    stop = asyncio.Event()
    for sig in (signal.SIGINT, signal.SIGTERM):
        asyncio.get_running_loop().add_signal_handler(sig, stop.set)
    listeners = [asyncio.create_task(server.serve()) for server in servers]
    monitor = asyncio.create_task(core.monitor())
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
        await core.close()


if __name__ == "__main__":
    # Protocol diagnostics can include validation errors with unredacted input.
    logging.getLogger("mcp").setLevel(logging.CRITICAL)
    logging.getLogger("droidbox").setLevel(logging.INFO)
    asyncio.run(main())
