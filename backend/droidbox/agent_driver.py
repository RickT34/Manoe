"""Small synchronous adapter for the existing hierarchy and snapshot engine."""

import asyncio
import base64
import io
import time

from PIL import Image

from . import apps, ui, worker
from .agent import AGENT_ERRORS, SAFE_DETAIL
from .execution import Error, budget
from .snapshots import Snapshots

UNSUPPORTED = "unsupported_agent_capability"
KEYS = {"home", "back", "recent", "notifications", "quick_settings"}
BLOCKED = {"com.android.permissioncontroller", "com.google.android.permissioncontroller",
           "com.android.packageinstaller", "com.google.android.packageinstaller"}
POLICIES = {"strict", "balanced", "lab"}
PUBLIC_REJECTIONS = {
    "invalid hierarchy": "invalid_hierarchy",
    "choose one selector or XPath": "invalid_selector",
    "invalid XPath": "invalid_xpath",
    "XPath must return elements": "invalid_xpath",
    "expected one visible target; specify selector.index or indexed XPath": "ambiguous_or_missing_target",
    "target disabled": "target_disabled",
    "wait timeout": "wait_timeout",
    "hierarchy unavailable": "hierarchy_unavailable",
    "pixel outside image": "pixel_outside_image",
    "screen changed during capture": "screen_changed_during_capture",
    "frame too large": "frame_too_large",
    "unknown region": "unknown_region",
    "empty region": "empty_region",
    "unknown or expired snapshot": "unknown_or_expired_snapshot",
    "foreground changed during inspection": "foreground_changed_during_inspection",
    "cannot mask password": "cannot_mask_password",
    "snapshot expired": "snapshot_expired",
    "screen changed": "screen_changed",
    "cannot verify control": "cannot_verify_control",
    "control changed": "control_changed",
    "target changed": "target_changed",
    "touch area changed": "touch_area_changed",
    "expired snapshot or display changed": "expired_snapshot_or_display_changed",
    "target or strict mode requires snapshot": "invalid_snapshot_target",
    "unknown or ambiguous target": "unknown_or_ambiguous_target",
    "distance outside display": "distance_outside_display",
    "swipe rejected": "swipe_rejected",
    "screen changed during scroll": "screen_changed_during_scroll",
    "scroll rejected": "scroll_rejected",
    "click rejected": "click_rejected",
    "second tap rejected": "second_tap_rejected",
    "key rejected": "key_rejected",
    "launch not confirmed": "launch_not_confirmed",
    "unknown operation": "unknown_operation",
}


def _protected_error(state):
    if not state["screenOn"]:
        return Error("screen_locked", 403)
    reason = state.get("protectedReason") or "protected_screen"
    detail = state.get("protectedDetail")
    return Error(f"{reason} ({detail})" if detail else reason, 403)


class AgentDriver:
    remote = True
    def __init__(self, session):
        self.session = session
        self.loop = asyncio.get_running_loop()
        self.views = Snapshots()
        self.jsonrpc = self
        self.expected = None
        self.aborted = False
        self.sample = None
        self.tree_target = False
        self.recheck = False

    async def close(self):
        self.aborted = True
        self.session.abandon(self)

    async def call(self, method, args):
        self.deadline = time.monotonic() + budget(method, args, True)
        try:
            return await asyncio.to_thread(self.execute, method, args)
        except (asyncio.CancelledError, TimeoutError):
            # A cancelled to_thread may still run. Retire this adapter and fence
            # any RPC it schedules after its lane has moved on.
            await self.close()
            raise
        except (worker.Rejected, apps.AppError, ui.UIError) as exc:
            raise Error(PUBLIC_REJECTIONS.get(str(exc), "agent_request_rejected"), 422) from None

    def rpc(self, op, *, timeout=None, **args):
        now = time.monotonic()
        if self.aborted or self.session.closed or now >= self.deadline:
            raise Error("agent_offline", 503)
        call_deadline = self.deadline if timeout is None else min(self.deadline, now + timeout)
        future = asyncio.run_coroutine_threadsafe(
            self.session.command(op, args, call_deadline, self), self.loop)
        return future.result(timeout=max(.01, call_deadline - now))

    def _parse_info(self, data, *, check_expected=True):
        w, h = data["width"], data["height"]
        if (not all(type(n) is int and 0 < n <= 16384 for n in (w, h, data["sdk"]))
                or type(data["rotation"]) is not int or data["rotation"] not in range(4)
                or type(data["screenOn"]) is not bool
                or type(data.get("canOpen", False)) is not bool
                or not all(isinstance(data[k], str) and len(data[k]) <= 512
                           for k in ("package", "model", "activity"))):
            raise Error("bad_agent_info", 422)
        if check_expected and self.expected is not None and any(data[k] != v for k, v in self.expected.items()):
            raise Error("display_changed", 409)
        package = data["package"] if data["screenOn"] else ""
        reason = data.get("protectedReason")
        if not isinstance(reason, str) or reason not in AGENT_ERRORS:
            reason = None if package else ("screen_locked" if not data["screenOn"] else "protected_screen")
        detail = data.get("protectedDetail")
        if not isinstance(detail, str) or not SAFE_DETAIL.fullmatch(detail):
            detail = None
        policy = data.get("policy")
        if policy not in POLICIES:
            policy = None
        state = dict(width=w, height=h, displayRotation=data["rotation"],
                    currentPackageName=package, model=data["model"], sdkInt=data["sdk"],
                    current_app={"package": package, "activity": data["activity"] if package else ""},
                    foregroundProtected=not package,
                    canOpenFromDashboard=bool(not package and data["screenOn"] and data.get("canOpen")),
                    screenOn=data["screenOn"])
        if not package and reason:
            state["protectedReason"] = reason
            if detail:
                state["protectedDetail"] = detail
        if policy:
            state["securityPolicy"] = policy
        return state

    @property
    def info(self):
        if self.sample is not None:
            return self.sample
        state = self._parse_info(self.rpc("info"))
        if self.expected is not None:
            self.sample = state
        return state

    def app_current(self):
        return self.info["current_app"]

    def window_size(self):
        info = self.info
        return info["width"], info["height"]

    def dump_hierarchy(self, *, timeout=None):
        self.sample = None
        reply = self.rpc("tree", timeout=timeout) if timeout is not None else self.rpc("tree")
        xml = reply["xml"]
        if not isinstance(xml, str) or len(xml) > 2_000_000:
            raise Error("bad_agent_tree", 422)
        embedded = reply.get("info")
        if isinstance(embedded, dict):
            state = self._parse_info(embedded)
            if hasattr(self.session, "tree_includes_info"):
                self.session.tree_includes_info = True
            if self.tree_target and self.expected is None:
                if state["foregroundProtected"]:
                    raise _protected_error(state)
                self.expected = dict(package=state["currentPackageName"], width=state["width"],
                                     height=state["height"], rotation=state["displayRotation"])
                self.initial = state
            self.sample = state
        elif self.tree_target and self.expected is None:
            if hasattr(self.session, "tree_includes_info"):
                self.session.tree_includes_info = False
            state = self.info
            if state["foregroundProtected"]:
                raise _protected_error(state)
            self.expected = dict(package=state["currentPackageName"], width=state["width"],
                                 height=state["height"], rotation=state["displayRotation"])
            self.sample = self.initial = state
        return xml

    def verify_tree(self, tree):
        if self.expected is None:
            return
        rotation = tree.get("rotation")
        packages = {node.get("package") for node in tree.iter("node")}
        if ((rotation is not None and rotation != str(self.expected["rotation"]))
                or packages - {None, self.expected["package"]}):
            raise Error("display_changed", 409)
        # Android verifies the window during tree export and checks the full
        # expected geometry again at gesture dispatch. Older XML needs info.
        if self.tree_target and rotation is not None and packages == {self.expected["package"]}:
            self.sample = self.initial

    def screenshot(self):
        size = self.window_size()
        self.sample = None
        reply = self.rpc("screenshot")
        data = base64.b64decode(reply["png"], validate=True)
        with Image.open(io.BytesIO(data), formats=["PNG"]) as img:
            if img.width * img.height > 16_777_216:
                raise Error("image_too_large", 413)
            if img.size != size:
                raise Error("image_size_mismatch", 422)
            image = img.convert("RGB")
        embedded = reply.get("info")
        if isinstance(embedded, dict):
            self.sample = self._parse_info(embedded)
        return image

    def mutate(self, op, **args):
        if op not in self.session.metadata["capabilities"]:
            raise Error(UNSUPPORTED, 422)
        if self.recheck:
            self.sample = None
        state = self.info
        foreground = state["current_app"]
        policy = state.get("securityPolicy")
        dashboard_open = op == "open" and state["canOpenFromDashboard"]
        escape_key = op == "key" and state["screenOn"] and (
            args.get("key") == "home"
            or (args.get("key") == "back" and policy in {"balanced", "lab"})
        )
        blocked_fg = policy != "lab" and (
            foreground["package"] in BLOCKED or "permission" in foreground["activity"].lower()
        )
        if not state["screenOn"]:
            raise Error("screen_locked", 403)
        if not escape_key and ((not foreground["package"] and not dashboard_open) or blocked_fg):
            if blocked_fg:
                raise Error(f"protected_package (package={foreground['package']})", 403)
            raise _protected_error(state)
        if op in {"tap", "swipe", "input"}:
            if self.expected is None:
                raise Error("missing_expected_display", 409)
            args["expected"] = self.expected
        self.views.views.clear()
        self.sample = None
        self.tree_target = False
        if self.rpc(op, **args).get("ok") is not True:
            raise Error("agent_rejected", 422)
        return True

    def click(self, x, y, duration=80):
        return self.mutate("tap", x=x, y=y, duration_ms=duration)

    def swipe(self, x1, y1, x2, y2, steps):
        return self.mutate("swipe", x1=x1, y1=y1, x2=x2, y2=y2, duration_ms=steps*5)

    def application(self, action, name=None, query=None, package=None):
        if action == "current":
            state = self.info
            result = dict(state["current_app"], foregroundProtected=state["foregroundProtected"])
            if state["foregroundProtected"]:
                result["protectedReason"] = state.get("protectedReason", "protected_screen")
                if state.get("protectedDetail"):
                    result["protectedDetail"] = state["protectedDetail"]
            return result
        if action not in {"open", "list", "info"}:
            raise Error(UNSUPPORTED, 422)
        if name or action != "open":
            rows = self.rpc("apps")["apps"]
            if not isinstance(rows, list) or len(rows) > 2048:
                raise Error("bad_catalog", 422)
            catalog = []
            for item in rows:
                p, label = item["package"], item["name"]
                if not apps.PACKAGE.fullmatch(p) or not isinstance(label, str) or len(label) > 256:
                    raise Error("bad_catalog", 422)
                catalog.append({"package": p, "labels": [label]})
            if action == "list":
                needle = (query or "").casefold()
                matches = [r for r in catalog if any(needle in s.casefold() for s in
                           [r["package"], *r["labels"]])]
                return {"apps": matches[:200], "total": len(matches)}
            matches = [r for r in catalog if (name in r["labels"] if name else r["package"] == package)]
            if len(matches) != 1:
                raise Error("ambiguous_or_missing_app", 422)
            if action == "info":
                return matches[0]
            package = matches[0]["package"]
        if not apps.PACKAGE.fullmatch(package) or (package in BLOCKED and self.info.get("securityPolicy") != "lab"):
            raise Error("invalid_package", 422)
        return {"ok": self.mutate("open", package=package), "package": package}

    def execute(self, method, args):
        required = {"screenshot": "screenshot", "click": "tap", "xpath_click": "tap",
                    "swipe": "swipe", "key": "key", "input_text": "input", "open_app": "open",
                    "find": "tree", "xpath_find": "tree", "ui_tree": "tree"}.get(method)
        caps = self.session.metadata["capabilities"]
        if required and required not in caps:
            raise Error(UNSUPPORTED, 422)
        if (args.get("include_ui") or args.get("annotate_view")) and "tree" not in caps:
            raise Error(UNSUPPORTED, 422)
        if method not in {"click", "xpath_click", "swipe", "input_text", "screenshot", "batch"}:
            try:
                return self._execute(method, args)
            finally:
                self.sample = None
        if method == "screenshot" and args.get("wait_ms") is not None and not args.get("wait_stable"):
            time.sleep(args["wait_ms"] / 1000)
            args = dict(args, wait_ms=None)
        self.tree_target = method in {"click", "xpath_click"} and bool(args.get("xpath") or args.get("selector"))
        self.recheck = method == "input_text" or args.get("snapshot_id") is not None
        # Pin the initial display for this operation only. Never reuse a sample
        # across captures, gestures, observations or independent client calls.
        # When the Agent embeds verified display info in tree responses, a selector
        # or XPath click skips the separate leading info RPC (tree -> tap).
        if not (self.tree_target and getattr(self.session, "tree_includes_info", False)):
            state = self.info
            if state["foregroundProtected"]:
                raise _protected_error(state)
            self.expected = dict(package=state["currentPackageName"], width=state["width"],
                                 height=state["height"], rotation=state["displayRotation"])
            self.sample = self.initial = state
        try:
            return self._execute(method, args)
        finally:
            self.expected = None
            self.sample = self.initial = None
            self.tree_target = self.recheck = False

    def _execute(self, method, args):
        if method == "device_info":
            return self.info
        if method == "app":
            return self.application(**args)
        if method == "open_app":
            return self.application("open", **args)
        if method == "key":
            if args["key"] not in KEYS:
                raise Error(UNSUPPORTED, 422)
            return {"ok": self.mutate("key", **args)}
        if method == "input_text":
            if args.get("method") != "auto" or args.get("editor_action") != "none":
                raise Error(UNSUPPORTED, 422)
            return {"ok": self.mutate("input", text=args["text"], clear=args["clear"]),
                    "status": "accepted", "method": "agent"}
        if method == "batch":
            return self._batch(args["steps"])
        if (method not in {"window_size", "screenshot", "ui_tree", "find", "wait_for", "xpath_find",
                           "click", "xpath_click", "swipe"} or args.get("drag")):
            raise Error(UNSUPPORTED, 422)
        return worker.request(self, self.views, method, args)

    def _batch(self, steps):
        caps = self.session.metadata["capabilities"]
        for step in steps:
            action = step["action"]
            if action == "tap" and "tap" not in caps:
                raise Error(UNSUPPORTED, 422)
            if action == "swipe" and "swipe" not in caps:
                raise Error(UNSUPPORTED, 422)
            if action == "key":
                if "key" not in caps or step["key"] not in KEYS:
                    raise Error(UNSUPPORTED, 422)
        w, h = self.expected["width"], self.expected["height"]
        def to_px(x, y, space):
            if space == "norm1000":
                if not (0 <= x <= 1000 and 0 <= y <= 1000):
                    raise Error("pixel_outside_image", 422)
                return (min(w - 1, round(x * (w - 1) / 1000)), min(h - 1, round(y * (h - 1) / 1000)))
            if not (0 <= x < w and 0 <= y < h):
                raise Error("pixel_outside_image", 422)
            return (x, y)
        completed = 0
        for idx, step in enumerate(steps):
            action = step["action"]
            space = step.get("coord_space", "native")
            try:
                if action == "sleep":
                    time.sleep(step["ms"] / 1000)
                elif action == "tap":
                    px, py = to_px(step["x"], step["y"], space)
                    self.sample = self.initial
                    self.mutate("tap", x=px, y=py, duration_ms=step.get("duration_ms", 80))
                elif action == "swipe":
                    x1, y1 = to_px(step["x1"], step["y1"], space)
                    x2, y2 = to_px(step["x2"], step["y2"], space)
                    self.sample = self.initial
                    self.mutate("swipe", x1=x1, y1=y1, x2=x2, y2=y2, duration_ms=step.get("duration_ms", 300))
                elif action == "key":
                    self.sample = self.initial
                    self.mutate("key", key=step["key"])
                completed += 1
            except Error as exc:
                if completed == 0:
                    raise
                return {"ok": False, "completed": completed, "total": len(steps),
                        "failed_step": idx, "error": str(exc), "retry": False}
        return {"ok": True, "completed": completed, "total": len(steps)}
