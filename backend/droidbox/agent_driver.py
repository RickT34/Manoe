"""Small synchronous adapter for the existing hierarchy and snapshot engine."""

import asyncio
import base64
import io
import time

from PIL import Image

from . import apps, ui, worker
from .execution import Error, budget
from .snapshots import Snapshots

UNSUPPORTED = "unsupported_agent_capability"
KEYS = {"home", "back", "recent", "notifications", "quick_settings"}
BLOCKED = {"com.android.permissioncontroller", "com.google.android.permissioncontroller",
           "com.android.packageinstaller", "com.google.android.packageinstaller"}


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
        except (worker.Rejected, apps.AppError, ui.UIError):
            raise Error("agent_request_rejected", 422) from None

    def rpc(self, op, **args):
        if self.aborted or self.session.closed or time.monotonic() >= self.deadline:
            raise Error("agent_offline", 503)
        future = asyncio.run_coroutine_threadsafe(
            self.session.command(op, args, self.deadline, self), self.loop)
        return future.result(timeout=max(.01, self.deadline-time.monotonic()))

    @property
    def info(self):
        if self.sample is not None:
            return self.sample
        data = self.rpc("info")
        w, h = data["width"], data["height"]
        if (not all(type(n) is int and 0 < n <= 16384 for n in (w, h, data["sdk"]))
                or type(data["rotation"]) is not int or data["rotation"] not in range(4)
                or type(data["screenOn"]) is not bool
                or type(data.get("canOpen", False)) is not bool
                or not all(isinstance(data[k], str) and len(data[k]) <= 512
                           for k in ("package", "model", "activity"))):
            raise Error("bad_agent_info", 422)
        if self.expected is not None and any(data[k] != v for k, v in self.expected.items()):
            raise Error("display_changed", 409)
        package = data["package"] if data["screenOn"] else ""
        state = dict(width=w, height=h, displayRotation=data["rotation"],
                    currentPackageName=package, model=data["model"], sdkInt=data["sdk"],
                    current_app={"package": package, "activity": data["activity"] if package else ""},
                    foregroundProtected=not package,
                    canOpenFromDashboard=bool(not package and data["screenOn"] and data.get("canOpen")),
                    screenOn=data["screenOn"])
        if self.expected is not None:
            self.sample = state
        return state

    def app_current(self):
        return self.info["current_app"]

    def window_size(self):
        info = self.info
        return info["width"], info["height"]

    def dump_hierarchy(self):
        self.sample = None
        xml = self.rpc("tree")["xml"]
        if not isinstance(xml, str) or len(xml) > 2_000_000:
            raise Error("bad_agent_tree", 422)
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
        data = base64.b64decode(self.rpc("screenshot")["png"], validate=True)
        with Image.open(io.BytesIO(data), formats=["PNG"]) as img:
            if img.width * img.height > 16_777_216:
                raise Error("image_too_large", 413)
            if img.size != size:
                raise Error("image_size_mismatch", 422)
            return img.convert("RGB")

    def mutate(self, op, **args):
        if op not in self.session.metadata["capabilities"]:
            raise Error(UNSUPPORTED, 422)
        if self.recheck:
            self.sample = None
        state = self.info
        foreground = state["current_app"]
        dashboard_open = op == "open" and state["canOpenFromDashboard"]
        if (not state["screenOn"] or (not foreground["package"] and not dashboard_open)
                or foreground["package"] in BLOCKED or "permission" in foreground["activity"].lower()):
            raise Error("protected_screen", 403)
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
            return self.app_current()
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
        if not apps.PACKAGE.fullmatch(package) or package in BLOCKED:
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
        if method not in {"click", "xpath_click", "swipe", "input_text", "screenshot"}:
            return self._execute(method, args)
        if method == "screenshot" and args.get("wait_ms") is not None:
            time.sleep(args["wait_ms"] / 1000)
            args = dict(args, wait_ms=None)
        # Pin the initial display for this operation only. Never reuse a sample
        # across captures, gestures, observations or independent client calls.
        state = self.info
        if state["foregroundProtected"]:
            raise Error("protected_screen", 403)
        self.expected = dict(package=state["currentPackageName"], width=state["width"],
                             height=state["height"], rotation=state["displayRotation"])
        self.sample = self.initial = state
        self.tree_target = method in {"click", "xpath_click"} and bool(args.get("xpath") or args.get("selector"))
        self.recheck = method == "input_text" or args.get("snapshot_id") is not None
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
        if (method not in {"window_size", "screenshot", "ui_tree", "find", "wait_for", "xpath_find",
                           "click", "xpath_click", "swipe"} or args.get("drag")):
            raise Error(UNSUPPORTED, 422)
        return worker.request(self, self.views, method, args)
