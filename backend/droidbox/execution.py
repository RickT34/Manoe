"""One FIFO and one disposable worker per logical device, owned by one event loop."""

import asyncio
import json
import logging
import os
import secrets
import socket
import subprocess
import sys
import time
from collections import deque

from .ime import InputError, Session

log = logging.getLogger("droidbox")
QUEUE_SECONDS = 5
MAX_WAITERS = 32
LEASE_SECONDS = 30
TIMEOUTS = {"screenshot": 10, "ui_tree": 10, "probe": 10, "xpath_find": 15, "xpath_click": 15,
            "find": 15, "wait_for": 35, "app": 45}
AGENT_SCREENSHOT_SECONDS = 25
OBSERVATION_RETRY_DELAY = 0.4
RETRYABLE_OBSERVATION_ERRORS = {
    "not_ready", "display_changed", "screen_changed_during_capture",
    "screen changed during capture", "foreground_changed_during_inspection",
    "foreground changed during inspection", "no_focused_app_window",
    "window_mismatch", "window_overlap", "protected_screen",
    "secure_surface", "agent_request_rejected",
}


def _retryable_observation_error(exc):
    return str(exc).split(" (", 1)[0] in RETRYABLE_OBSERVATION_ERRORS


def budget(method, args, remote):
    if method == "batch":
        extra = sum((s.get("ms") or s.get("duration_ms") or 0) for s in args.get("steps", [])) / 1000
        return min(45, 20 + extra)
    if remote and method == "screenshot":
        return AGENT_SCREENSHOT_SECONDS + (args.get("wait_ms") or 0) / 1000
    return TIMEOUTS.get(method, 30)


class Error(Exception):
    def __init__(self, message, status=409):
        super().__init__(message)
        self.status = status


class Worker:
    def __init__(self, transport_id):
        if sys.platform == "win32":
            listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            listener.bind(("127.0.0.1", 0))
            listener.listen(1)
            listener.settimeout(5)
            port = listener.getsockname()[1]
            token = secrets.token_hex(32)
            env = {**os.environ, "DROIDBOX_WORKER_TOKEN": token}
            self.process = subprocess.Popen(
                [sys.executable, "-m", "droidbox.worker", transport_id, f"tcp:{port}"],
                env=env, stdin=subprocess.DEVNULL,
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            )
            try:
                conn, _ = listener.accept()
                conn.settimeout(5)
                auth = b""
                while not auth.endswith(b"\n") and len(auth) < 128:
                    chunk = conn.recv(128)
                    if not chunk:
                        break
                    auth += chunk
                if auth.decode("ascii", "ignore").strip() != token:
                    conn.close()
                    raise ConnectionError("worker handshake failed")
                conn.setblocking(False)
                self.sock = conn
            except Exception:
                self.process.kill()
                raise
            finally:
                listener.close()
            return
        self.sock, child = socket.socketpair()
        self.sock.setblocking(False)
        with child:
            self.process = subprocess.Popen(
                [sys.executable, "-m", "droidbox.worker", transport_id, str(child.fileno())],
                pass_fds=(child.fileno(),), stdin=subprocess.DEVNULL,
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            )

    async def call(self, method, args):
        loop = asyncio.get_running_loop()
        await loop.sock_sendall(self.sock, json.dumps([method, args]).encode() + b"\n")
        data = bytearray()
        while not data.endswith(b"\n"):
            chunk = await loop.sock_recv(self.sock, 65536)
            if not chunk or len(data) + len(chunk) > 32 << 20:
                raise ConnectionError
            data.extend(chunk)
        response = json.loads(data)
        if "error" in response:
            raise Error(response["error"], 422)
        return response["result"]

    async def close(self):
        self.sock.close()
        self.process.kill()
        await asyncio.to_thread(self.process.wait)


class Lane:
    remote = False
    def __init__(self, device_id, factory=Worker, adb=None):
        self.id = device_id
        self.factory = factory
        self.adb = adb
        self.ime_allowed = False
        self.pending_ime = None
        self.pending_clip = None
        self.restoring = None
        self.worker = None
        self.inflight = None
        self.reaping = None
        self.active = False
        self.waiters = deque()
        self.epoch = 0
        self.serial = None
        self.transport_id = None
        self.enabled = True
        self.claiming = False
        self.token = None
        self.lease_epoch = None
        self.expires = 0
        self.heartbeat = None
        self.rpc = "unknown"
        self.failures = 0
        self.next_probe = 0

    @property
    def leased(self):
        return self.token is not None and self.expires > time.monotonic()

    def check(self):
        if not self.enabled:
            raise Error("device disabled")
        if not self.serial or not self.transport_id:
            raise Error("device offline", 503)
        if self.claiming or self.leased:
            raise Error("manual control", 423)

    def invalidate(self, reason):
        self.epoch += 1
        for waiter in self.waiters:
            if not waiter.done():
                waiter.set_result(reason)
        self.waiters.clear()

    def bind(self, serial, enabled, transport_id=None, force=False):
        if force or (serial, enabled, transport_id) != (self.serial, self.enabled, self.transport_id):
            self.invalidate("device changed")
            self.serial, self.enabled = serial, enabled
            self.transport_id = transport_id
            self.rpc, self.heartbeat = "unknown", None
            self.failures = self.next_probe = 0
            self.recycle()

    def recycle(self):
        if self.inflight is not None:
            self.inflight.cancel()
        if self.worker:
            self.reaping = asyncio.create_task(self.worker.close())
            self.worker = None

    async def exchange(self, method, args):
        # Closing a socket alone may leave an asyncio reader waiting until timeout.
        task = self.inflight = asyncio.create_task(self.worker.call(method, args))
        try:
            return await task
        except asyncio.CancelledError:
            if asyncio.current_task().cancelling():
                raise
            raise Error("device changed, outcome unknown") from None
        finally:
            self.inflight = None

    async def reaped(self):
        if self.reaping:
            await asyncio.shield(self.reaping)
            self.reaping = None

    async def restore(self):
        if self.pending_ime is None and self.pending_clip is None:
            return
        if self.restoring is None or self.restoring.done():
            self.restoring = asyncio.create_task(self._restore())
        if not await asyncio.shield(self.restoring):
            raise Error("restore_pending", 503)

    async def _restore(self):
        try:
            await self.reaped()
            async with asyncio.timeout(8):
                if self.pending_clip:
                    await self.restore_clip()
                if self.pending_ime:
                    await self.pending_ime.restore()
            self.pending_ime = None
            return True
        except Exception:
            log.warning("device=%s operation=ime_restore status=pending", self.id)
            return False

    async def restore_clip(self):
        transport, previous, text = self.pending_clip
        if self.transport_id != transport:
            # Never carry either clip across a transport change.
            self.pending_clip = None
            raise Error("clipboard_transport_lost")
        if not self.worker:
            self.worker = self.factory(transport)
        try:
            await self.exchange("clipboard_restore", {"previous": previous, "text": text})
        except BaseException:
            self.recycle()
            raise
        self.pending_clip = None

    def wake(self):
        if not self.active and self.waiters and not self.waiters[0].done():
            self.waiters[0].set_result(None)

    async def recover_ime(self, transport):
        self.check()
        if (not self.pending_ime or self.active or self.waiters or transport != self.transport_id
                or self.restoring and not self.restoring.done()):
            raise Error("recovery unavailable")
        self.active = True
        epoch = self.epoch
        try:
            try:
                async with asyncio.timeout(8):
                    verified = await self.pending_ime.recovered(transport)
            except (OSError, InputError):
                verified = False
            if not verified or epoch != self.epoch:
                raise Error("recovery not verified")
            self.pending_ime = None
            return {"ok": True}
        finally:
            self.leave()

    async def enter(self):
        loop = asyncio.get_running_loop()
        deadline = loop.time() + QUEUE_SECONDS
        epoch = self.epoch
        if self.active or self.waiters:
            if len(self.waiters) >= MAX_WAITERS:
                raise Error("queue full", 429)
            future = loop.create_future()
            self.waiters.append(future)
            try:
                async with asyncio.timeout_at(deadline):
                    reason = await future
                if reason or epoch != self.epoch:
                    raise Error(reason or "device changed")
            except TimeoutError:
                raise Error("queue timeout", 429) from None
            finally:
                if future in self.waiters:
                    self.waiters.remove(future)
                # A granted waiter can still be cancelled before it resumes.
                loop.call_soon(self.wake)
        self.active = True
        try:
            # Worker disposal uses the remainder of the same admission budget.
            async with asyncio.timeout_at(deadline):
                await self.reaped()
                await self.restore()
            if loop.time() >= deadline:
                raise TimeoutError
            if epoch != self.epoch:
                raise Error("device changed")
        except TimeoutError:
            self.leave()
            raise Error("queue timeout", 429) from None
        except BaseException:
            self.leave()
            raise

    def leave(self):
        self.active = False
        self.wake()

    async def takeover(self):
        self.check()
        self.claiming = True
        self.invalidate("manual control")
        try:
            await self.enter()
            try:
                self.token = secrets.token_urlsafe(32)
                self.lease_epoch = self.epoch
                return self.extend()
            finally:
                self.leave()
        finally:
            self.claiming = False

    def extend(self):
        self.expires = time.monotonic() + LEASE_SECONDS
        return {"token": self.token, "ttl": LEASE_SECONDS, "serial": self.serial,
                "transport_id": self.transport_id}

    def lease(self, token, release=False):
        if not self.leased or not secrets.compare_digest(self.token, token):
            raise Error("invalid or expired lease")
        if release:
            self.token = None
            return {"ok": True}
        if not self.enabled or self.lease_epoch != self.epoch:
            raise Error("lease transport unavailable")
        return self.extend()

    async def probe(self):
        if not self.active and not self.waiters and time.monotonic() >= self.next_probe:
            await self.call("probe", {})

    async def call(self, method, args, *, observation=None):
        self.check()
        await self.enter()
        revision = self.epoch
        restore_attempted = False
        start = time.monotonic()
        status = "cancelled"
        try:
            self.check()
            if method in {"screenshot", "click", "swipe"}:
                args = dict(args, _revision=revision)
            async with asyncio.timeout(budget(method, args, self.remote)):
                if method == "input_text" and not self.remote:
                    backend = args.get("method", "auto")
                    action = args.get("editor_action", "none")
                    if action != "none" and (not self.ime_allowed or backend == "clipboard" or not args["text"]):
                        raise Error("editor_action_requires_ime_and_text", 422)
                    if backend == "ime" and not self.ime_allowed:
                        raise Error("ime_disabled", 422)
                    if self.ime_allowed and backend != "clipboard":
                        epoch = self.epoch
                        self.pending_ime = Session(self.adb, self.transport_id)
                        self.pending_ime.check_binding = lambda: self.epoch == epoch
                        args = await self.pending_ime.prepare(args["text"], args["clear"])
                        if epoch != self.epoch:
                            raise Error("device changed")
                        self.check()
                        args["method"] = "ime"
                        args["editor_action"] = action
                    else:
                        args = {**args, "method": "clipboard"}
                if not self.worker:
                    self.worker = self.factory(self.transport_id)
                if not self.remote and method == "input_text" and args["method"] == "clipboard" and args["text"]:
                    transport = self.transport_id
                    previous = await self.exchange("clipboard_snapshot", {})
                    self.check()
                    if transport != self.transport_id or not self.worker:
                        raise Error("device changed")
                    args["previous"] = previous
                    if previous != args["text"]:
                        self.pending_clip = (transport, previous, args["text"])
                result = await self.exchange(method, args)
            if observation is not None:
                result = dict(result, action_completed=True)
                obs = dict(observation)
                if method == "batch" and result.get("ok") is False:
                    # Batch already aborted midway; grab one quick diagnostic frame instead of stability polling.
                    obs["wait_stable"] = False
                    obs["wait_ms"] = min(obs.get("wait_ms") or 0, 300)
                try:
                    restore_attempted = True
                    await self.restore()
                    self.check()
                    if revision != self.epoch or self.worker is None:
                        raise Error("device changed")
                    timeout = budget("screenshot", obs, self.remote)
                    if not self.remote:
                        timeout += obs["wait_ms"] / 1000
                    obs_deadline = time.monotonic() + timeout
                    async with asyncio.timeout(timeout):
                        frame = None
                        for attempt in range(2):
                            obs_args = dict(obs, _revision=revision)
                            if attempt > 0:
                                obs_args["wait_ms"] = 0
                                obs_args["wait_stable"] = False
                            try:
                                frame = await self.exchange("screenshot", obs_args)
                                break
                            except Error as exc:
                                if attempt > 0 or not _retryable_observation_error(exc):
                                    raise
                                remaining = obs_deadline - time.monotonic()
                                delay = min(OBSERVATION_RETRY_DELAY, max(0.0, remaining - 0.5))
                                if delay <= 0:
                                    raise
                                await asyncio.sleep(delay)
                                self.check()
                                if revision != self.epoch or self.worker is None:
                                    raise Error("device changed")
                    if not frame.get("data") or not frame["meta"].get("snapshot_id") or not frame["mime"]:
                        raise Error("invalid observation")
                    if revision != self.epoch:
                        raise Error("device changed")
                    result["frame"] = frame
                except Exception as exc:
                    if not isinstance(exc, Error):
                        self.recycle()
                    result.update(observation_error="timeout" if isinstance(exc, TimeoutError) else "unavailable",
                                  retry=False)
                    if isinstance(exc, Error):
                        result["observation_detail"] = str(exc)
                    if self.pending_ime or self.pending_clip:
                        result["restore_pending"] = True
                status = "ok"
                return result
            if self.worker is None:
                raise Error("device changed")
            if method in ("probe", "device_info"):
                self.heartbeat, self.rpc = time.time(), "ok"
                self.failures = 0
            if not self.failures:
                self.next_probe = time.monotonic() + 30
            status = "ok"
            return result
        except InputError as exc:
            status = "rejected"
            raise Error(str(exc), 422) from None
        except Error:
            status = "rejected"
            raise
        except asyncio.CancelledError:
            self.recycle()
            raise
        except Exception as exc:
            self.recycle()
            status = "timeout" if isinstance(exc, TimeoutError) else "failed"
            self.rpc = status
            self.failures = min(6, self.failures + 1)
            self.next_probe = time.monotonic() + 2**self.failures
            raise Error(f"worker {status}, outcome unknown", 504 if status == "timeout" else 502) from None
        finally:
            try:
                if not restore_attempted:
                    await self.restore()
            finally:
                self.leave()
                log.info("device=%s operation=%s status=%s elapsed_ms=%d",
                         self.id, method, status, (time.monotonic() - start) * 1000)
