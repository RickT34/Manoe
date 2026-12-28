"""Consent-scoped, non-replayable Agent command delivery."""

import asyncio
import json
import re
import secrets
import time
from dataclasses import dataclass
from time import time as wall_time

from .agent_cli import Credentials, digest
from .execution import Error, Lane

IDLE = 20
POLL = 12
OPS = {"info", "tree", "screenshot", "apps", "input", "tap", "swipe", "key", "open"}
READS = {"info", "tree", "screenshot", "apps"}
# Android checks its own deadline even after POST /result returns.
READ_GRACE = 5
AGENT_ERRORS = {
    "unsupported", "permission_denied", "protected_screen", "no_focus",
    "invalid_args", "not_ready", "timeout", "unknown",
    "screen_locked", "no_focused_app_window", "window_overlap",
    "sensitive_title", "sensitive_field", "protected_package",
    "secure_surface", "window_mismatch", "display_changed",
}
PROTECTED_ERRORS = {
    "protected_screen", "screen_locked", "no_focused_app_window",
    "window_overlap", "sensitive_title", "sensitive_field",
    "protected_package", "secure_surface", "window_mismatch",
}
SAFE_DETAIL = re.compile(r"[a-zA-Z0-9_.,=:/ -]{1,128}")


@dataclass
class Command:
    job: dict
    future: asyncio.Future
    deadline: float
    owner: object
    delivered: bool = False


class AgentSession(Lane):
    remote = True

    def __init__(self, hub, device_id, metadata):
        from .agent_driver import AgentDriver
        super().__init__(device_id, lambda _: AgentDriver(self))
        self.hub = hub
        self.sid = secrets.token_urlsafe(32)
        self.metadata = metadata
        self.deadline = time.monotonic() + IDLE
        self.notice = asyncio.Event()
        self.pending = None
        self.polling = False
        self.late = {}
        self.closed = False
        self.tree_includes_info = False
        self.last_seen = int(wall_time())
        self.saved = 0

    def seen(self, *, flush=False):
        if not flush:
            self.last_seen = int(wall_time())
        if flush or self.last_seen - self.saved >= 15:
            with self.hub.db:
                self.hub.db.execute("""INSERT OR REPLACE INTO agent_history
                    SELECT id, ?, ? FROM agent_devices WHERE id=?""",
                    (self.last_seen, json.dumps(self.metadata), self.id))
            self.saved = self.last_seen

    def check(self):
        if (self.closed or time.monotonic() >= self.deadline or not self.hub.enabled(self.id)):
            self.stop()
            raise Error("agent_offline", 503)

    def stop(self):
        if self.closed:
            return
        self.closed = True
        self.seen(flush=True)
        self.invalidate("agent_offline")
        self.notice.set()
        self.late.clear()
        if self.pending:
            self.pending.future.cancel()
            self.pending = None
        if self.hub.sessions.get(self.id) is self:
            self.hub.sessions.pop(self.id)

    async def takeover(self):
        raise Error("unsupported_agent_capability", 422)

    async def recover_ime(self, transport):
        raise Error("unsupported_agent_capability", 422)

    def abandon(self, owner):
        cmd = self.pending
        if not cmd or cmd.owner is not owner:
            return
        self.pending = None
        self.notice.clear()
        cmd.future.cancel()
        if cmd.delivered:
            if cmd.job["op"] not in READS:
                self.stop()
                return
            # Retain only the ID. Never let an old command complete a successor.
            if len(self.late) >= 32:
                self.late.pop(next(iter(self.late)))
            self.late[cmd.job["id"]] = cmd.deadline + READ_GRACE + IDLE

    async def command(self, op, args, deadline, owner=None):
        self.check()
        if owner is not None and owner.aborted:
            raise Error("agent_cancelled", 409)
        if op not in OPS or op not in self.metadata["capabilities"]:
            raise Error("unsupported_agent_capability", 422)
        if self.pending or deadline <= time.monotonic():
            raise Error("agent_unavailable", 503)
        job = dict(id=secrets.token_hex(16), op=op, args=args)
        future = asyncio.get_running_loop().create_future()
        self.pending = cmd = Command(job, future, deadline, owner)
        self.notice.set()
        try:
            async with asyncio.timeout(max(0, deadline-time.monotonic())):
                return await future
        except (TimeoutError, asyncio.CancelledError) as exc:
            if self.pending is cmd:
                self.abandon(owner)
            if isinstance(exc, asyncio.CancelledError) and asyncio.current_task().cancelling():
                raise
            if cmd.delivered and op not in READS:
                raise Error("agent_disconnected_outcome_unknown", 503) from None
            raise Error("agent_offline" if self.closed else "agent_timeout",
                        503 if self.closed else 504) from None

    async def poll(self, request):
        self.check()
        if self.polling or (self.pending and self.pending.delivered):
            raise Error("already_polling_or_inflight")
        self.polling = True
        self.seen()
        started = time.monotonic()
        self.deadline = started + IDLE
        end = started + POLL
        try:
            while not self.notice.is_set():
                if await request.is_disconnected():
                    self.stop()
                    raise Error("disconnected")
                if time.monotonic() >= end:
                    return {}
                try:
                    await asyncio.wait_for(self.notice.wait(), min(.25, end-time.monotonic()))
                except TimeoutError:
                    pass
            if self.closed:
                raise Error("stale_session")
            self.check()
            cmd = self.pending
            if not cmd:
                return {}
            now = time.monotonic()
            remaining = int((cmd.deadline - now) * 1000)
            if remaining <= 0 or cmd.future.done():
                self.abandon(cmd.owner)
                return {}
            cmd.delivered = True
            self.deadline = cmd.deadline
            if cmd.job["op"] in READS:
                remaining = min(45000, remaining + READ_GRACE * 1000)
                self.deadline = max(now + IDLE, cmd.deadline + READ_GRACE + IDLE)
            return dict(cmd.job, timeout_ms=remaining, poll_wait_ms=max(0, int((now - started) * 1000)))
        except asyncio.CancelledError:
            self.stop()
            raise
        finally:
            self.polling = False

    def result(self, body):
        self.check()
        now = time.monotonic()
        uid = body["id"]
        if not isinstance(uid, str):
            raise Error("stale_command")
        if self.late.pop(uid, 0) > now:
            if not self.pending or not self.pending.delivered:
                self.deadline = now + IDLE
            self.seen()
            return
        cmd = self.pending
        if not cmd or not cmd.delivered or uid != cmd.job["id"]:
            raise Error("stale_command")
        future = cmd.future
        self.pending = None
        self.deadline = now + IDLE
        self.notice.clear()
        if future.done() or now >= cmd.deadline:
            future.cancel()
            if cmd.job["op"] not in READS:
                self.stop()
                raise Error("expired")
            self.seen()
            return
        if "error" in body:
            # Never relay arbitrary device-supplied text to MCP.
            code = body["error"]
            if code not in AGENT_ERRORS:
                code = "agent_operation_failed"
            detail = body.get("detail")
            if code != "agent_operation_failed" and isinstance(detail, str) and SAFE_DETAIL.fullmatch(detail):
                msg = f"{code} ({detail})"
            else:
                msg = code
            future.set_exception(Error(msg, 403 if code in PROTECTED_ERRORS else 422))
        else:
            future.set_result(body["result"])
        self.seen()


class Hub:
    def __init__(self, db):
        self.store = Credentials(db)
        self.db = db
        self.sessions = {}
        self.next_cleanup = 0

    def enabled(self, uid):
        return bool(self.db.execute("SELECT 1 FROM agent_devices WHERE id=? AND enabled", (uid,)).fetchone())

    def authenticate(self, token):
        row = self.db.execute("SELECT id FROM agent_devices WHERE token=?", (digest(token),)).fetchone()
        if not row:
            raise Error("unauthorized", 401)
        return row[0]

    def start(self, uid, metadata):
        self.sweep()
        if not self.enabled(uid):
            raise Error("disabled", 403)
        if uid in self.sessions:
            raise Error("session_active")
        if len(self.sessions) >= 32:
            raise Error("capacity", 429)
        self.sessions[uid] = session = AgentSession(self, uid, metadata)
        session.seen(flush=True)
        return session.sid

    def sweep(self):
        if time.monotonic() >= self.next_cleanup:
            with self.db:
                self.store.cleanup(wall_time())
            self.next_cleanup = time.monotonic() + 60
        for session in list(self.sessions.values()):
            if time.monotonic() >= session.deadline or not self.enabled(session.id):
                session.stop()

    def resolve(self, uid, sid=None):
        session = self.sessions.get(uid)
        if not session or (sid is not None and session.sid != sid):
            raise Error("stale_session" if sid else "agent_offline", 409 if sid else 503)
        session.check()
        return session

    def edit(self, uid, name=None, enabled=None):
        with self.db:
            updated = self.db.execute("""
                UPDATE agent_devices SET name=coalesce(?,name),enabled=coalesce(?,enabled)
                WHERE id=?""", (name, enabled, uid))
            if not updated.rowcount:
                raise Error("unknown device", 404)
        if enabled is False and uid in self.sessions:
            self.sessions[uid].stop()
        return next(row for row in self.listing() if row["id"] == uid)

    def listing(self):
        self.sweep()
        result = []
        for uid, name, enabled, seen, metadata in self.db.execute("""
                SELECT id,name,enabled,last_seen,metadata FROM agent_devices
                LEFT JOIN agent_history USING(id)"""):
            session = self.sessions.get(uid)
            meta = session.metadata if session else json.loads(metadata or "{}")
            caps = set(meta.get("capabilities", ()))
            tool_caps = {
                "input_methods": ["auto"] if "input" in caps else [],
                "input_modes": ["a11y_set_text"] if "input" in caps else [],
                "app_actions": (["current"] if "info" in caps else [])
                    + (["list", "info"] if "apps" in caps else [])
                    + (["open"] if "open" in caps else []),
                "keys": ["back", "home", "notifications", "quick_settings", "recent"] if "key" in caps else [],
                "drag": False,
                "batch": bool({"tap", "swipe", "key"} & caps),
                "grid_overlay": "screenshot" in caps,
                "wait_stable": "screenshot" in caps,
            }
            result.append(dict(id=uid, name=name, enabled=bool(enabled), driver="agent",
                               online=bool(session), serial=None, transport_id=None, aliases=[],
                               removable=[], busy=bool(session and session.active), takeover=False,
                               last_seen=session.last_seen if session else seen,
                               tool_capabilities=tool_caps,
                               **meta))
        return result
