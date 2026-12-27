"""Bounded read-only DroidBox soak. No connections without --run."""
import argparse
import asyncio
from collections import Counter, defaultdict
from contextlib import AsyncExitStack
import json
import logging
import math
import os
from pathlib import Path
import re
import subprocess
from time import monotonic

import httpx
from mcp import ClientSession
from mcp.client.streamable_http import streamable_http_client

BAD = "invalid-redroid-soak-id"
MIX = ("info", "compact", "image", "current", "foreground", "image_ui",
       "info", "current", "compact", "image", "invalid", "current")


class Stop(Exception):
    pass


def verify_target(data, uid, serial):
    rows = data.get("result")
    if not isinstance(rows, list) or len(rows) != 1 or not isinstance(rows[0], dict):
        raise Stop("not_singleton")
    r = rows[0]
    if (r.get("serial") != serial or r.get("aliases") != [serial] or r.get("id") != uid
            or r.get("online") is not True or r.get("enabled") is not True or r.get("adb") != "device"
            or r.get("takeover") is not False or r.get("restore_pending") is not False):
        raise Stop("identity_or_availability")
    transport = r.get("transport_id")
    if not isinstance(transport, str) or not re.fullmatch(r"[1-9][0-9]*", transport):
        raise Stop("invalid_transport")
    return transport


def listener(port):
    try:
        output = subprocess.check_output(
            ["ss", "-Hlnpt", f"sport = :{port}"], text=True, timeout=2,
            stderr=subprocess.DEVNULL)
        pid, = set(re.findall(r'pid=(\d+)', output))
        p = Path("/proc") / pid
        if p.joinpath("comm").read_text().strip().startswith(("python", "uvicorn")):
            return p, p.joinpath("stat").read_text().split()[21]
    except (OSError, ValueError, IndexError, subprocess.SubprocessError):
        pass


def sample(root, samples):
    if not root:
        return
    p, birth = root
    try:
        if (p / "stat").read_text().split()[21] != birth:
            return
        rss = int(re.search(r"VmRSS:\s+(\d+)", (p / "status").read_text())[1])
        fds = len(list((p / "fd").iterdir()))
        children = {n for task in (p / "task").iterdir()
                    for n in (task / "children").read_text().split()}
        samples.append((rss, fds, len(children)))
    except (OSError, TypeError, IndexError, ValueError):
        pass


def latency(times):
    values = sorted(times)
    return {f"p{n}_ms": round(values[math.ceil(len(values)*n/100)-1], 1)
            if values else None for n in (50, 95)}


class Runner:
    def __init__(self, uid, redroid_port):
        self.uid = uid
        self.serial = f"127.0.0.1:{redroid_port}"
        self.package = None
        self.transport = self.product = None
        self.times = defaultdict(list)
        self.errors = Counter()
        self.samples = []
        self.started = monotonic()
        self.bursts = 0

    async def call(self, session, key):
        await self._request(session, "gate")
        if key == "gate":
            return
        if key not in ("info", "recovery"):
            await self._request(session, "product")
            # A transport can change while device_info is in flight.
            await self._request(session, "gate")
        await self._request(session, key)

    async def _request(self, session, key):
        start = monotonic()
        requests = {
            "gate": ("device_list", {}),
            "product": ("device_info", {}),
            "info": ("device_info", {}),
            "invalid": ("device_info", {}),
            "recovery": ("device_info", {}),
            "current": ("app", {"action": "current"}),
            "foreground": ("wait_for", {"condition": "foreground",
                                        "package": self.package, "timeout": 0}),
            "compact": ("ui_tree", {"compact": True}),
            "image": ("screenshot", {"include_ui": False}),
            "image_ui": ("screenshot", {"include_ui": True}),
        }
        tool, args = requests[key]
        if key != "gate":
            args["device_id"] = BAD if key == "invalid" else self.uid
        try:
            async with asyncio.timeout(10):
                result = await session.call_tool(tool, args)
            data = result.structuredContent or {}
            if not data and not result.isError and len(result.content) == 1 and result.content[0].type == "text":
                data = json.loads(result.content[0].text)
            if key == "invalid":
                if not result.isError or not any("unknown device" in getattr(c, "text", "").lower()
                                                for c in result.content):
                    raise Stop("bad_rejection")
            elif result.isError:
                raise ValueError
            elif key == "gate":
                transport = verify_target(data, self.uid, self.serial)
                if self.transport is not None and transport != self.transport:
                    raise Stop("transport_changed")
                self.transport = transport
            elif key in ("product", "info", "recovery"):
                product = data.get("productName")
                if not isinstance(product, str) or not re.fullmatch(r"redroid(?:_[a-z0-9_]+)?", product):
                    raise Stop("not_redroid")
                if self.product is not None and self.product != product:
                    raise Stop("product_changed")
                self.product = product
                self.package = data["current_app"]["package"]
                if not self.package or not data["width"] or not data["height"]:
                    raise ValueError
            elif key == "current":
                if not data.get("package"):
                    raise ValueError
                self.package = data["package"]
            elif key == "foreground" and data.get("ok") is not True:
                raise ValueError
            elif key == "compact" and not isinstance(data.get("targets"), list):
                raise ValueError
            elif key.startswith("image"):
                if not data.get("snapshot_id") or not any(
                        c.type == "image" and c.data for c in result.content):
                    raise ValueError
                if key == "image_ui" and not isinstance(data.get("ui", {}).get("targets"), list):
                    raise ValueError
        except Stop:
            self.errors[key + ".rejected"] += 1
            raise
        except Exception as exc:
            kind = "timeout" if isinstance(exc, (TimeoutError, httpx.TimeoutException)) else "unexpected"
            self.errors[key + "." + kind] += 1
            if key in ("gate", "product", "info", "invalid", "recovery") or sum(self.errors.values()) >= 8:
                raise Stop("call_failed")
            return
        self.times[key].append(1000 * (monotonic() - start))

    async def exercise(self, sessions, seconds, rate, root):
        sample(root, self.samples)
        for s in sessions:
            await self.call(s, "info")
        self.times.clear()
        self.started = monotonic()
        deadline = self.started + seconds
        due = self.started
        i = 0
        while due < deadline:
            await asyncio.sleep(max(0, due - monotonic()))
            if monotonic() >= deadline:
                break
            key = MIX[i % len(MIX)]
            s = sessions[i % len(sessions)]
            count = 1
            if i and i % len(MIX) == 0:
                sample(root, self.samples)
                async with asyncio.TaskGroup() as group:
                    for client, op in zip(sessions, ("current", "compact", "image")):
                        group.create_task(self.call(client, op))
                self.bursts += 1
                count = 3
            else:
                await self.call(s, key)
                if key == "invalid":
                    await self.call(s, "recovery")
                    count += 1
            due = max(due + count/rate, monotonic())
            i += 1
        await asyncio.sleep(max(0, deadline-monotonic()))
        await self.call(sessions[0], "gate")
        sample(root, self.samples)

    async def run(self, port, seconds, rate):
        root = listener(port)
        url = f"http://127.0.0.1:{port}/mcp"
        async with AsyncExitStack() as stack:
            sessions = []
            for _ in range(3):
                client = await stack.enter_async_context(httpx.AsyncClient(
                    timeout=10, trust_env=False, follow_redirects=False))
                rx, tx, _ = await stack.enter_async_context(
                    streamable_http_client(url, http_client=client))
                s = await stack.enter_async_context(ClientSession(rx, tx))
                hello = await s.initialize()
                if hello.serverInfo.name != "DroidBox":
                    raise Stop("wrong_server")
                sessions.append(s)
            await self.exercise(sessions, seconds, rate, root)

    def report(self, status):
        good = [v for k, times in self.times.items()
                if k not in ("invalid", "gate", "product") for v in times]
        resources = {name: dict(first=v[0], peak=max(v), last=v[-1])
                     for name, v in zip(("rss_kib", "fds", "children"), zip(*self.samples))}
        return dict(status=status, elapsed_s=round(monotonic()-self.started, 2),
                    successes=len(good), expected_rejections=len(self.times.get("invalid", [])),
                    unexpected_errors=sum(self.errors.values()), errors=dict(self.errors),
                    timeouts=sum(n for k, n in self.errors.items() if k.endswith(".timeout")),
                    bursts=self.bursts, samples=len(self.samples), process=resources or None,
                    operations={k: dict(count=len(v), **latency(v)) for k, v in self.times.items()},
                    **latency(good))


async def measure(args):
    runner = Runner(args.device_id, args.redroid_port)
    try:
        async with asyncio.timeout(args.seconds + 45):
            await runner.run(args.mcp_port, args.seconds, args.rate)
        status = "failed" if runner.errors else "ok"
    except (Exception, asyncio.CancelledError) as exc:
        while isinstance(exc, BaseExceptionGroup):
            exc = exc.exceptions[0]
        # Only local reason codes can enter the report. Never print SDK payloads.
        if isinstance(exc, Stop):
            status = str(exc)
        else:
            status = "aborted"
            timeout = isinstance(exc, (TimeoutError, httpx.TimeoutException))
            runner.errors["session.timeout" if timeout else "session.failure"] += 1
    return dict(runner.report(status), requested_s=args.seconds, rate=args.rate, sessions=3)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--run", action="store_true", required=True)
    parser.add_argument("--device-id", required=True, help="Exact ID from device_list")
    parser.add_argument("--mcp-port", type=int, required=True)
    parser.add_argument("--redroid-port", type=int, required=True)
    parser.add_argument("--seconds", type=int, required=True, help="20 to 86400")
    parser.add_argument("--rate", type=float, default=1.5, help="Workload calls/s excluding checks, 1 to 2")
    parser.add_argument("--output", type=Path, required=True, help="New file outside the checkout")
    args = parser.parse_args(argv)
    if not re.fullmatch("[0-9a-f]{32}", args.device_id):
        parser.error("expected a DroidBox device ID")
    if args.mcp_port == args.redroid_port or not all(
            1 <= port <= 65535 for port in (args.mcp_port, args.redroid_port)):
        parser.error("choose two distinct valid loopback ports")
    if not 20 <= args.seconds <= 86400 or not 1 <= args.rate <= 2:
        parser.error("seconds 20..86400, rate 1..2")
    path = args.output
    if not path.is_absolute() or path.resolve().is_relative_to(Path(__file__).resolve().parents[1]):
        parser.error("use an absolute output path outside this repository")
    try:
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    except OSError:
        parser.error("cannot create a new report file")
    with os.fdopen(fd, "w", encoding="utf-8") as out:
        report = asyncio.run(measure(args))
        json.dump(report, out, allow_nan=False, indent=2)
        out.write("\n")
    return int(report["status"] != "ok")


if __name__ == "__main__":
    logging.disable(logging.CRITICAL)
    raise SystemExit(main())
