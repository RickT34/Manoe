"""The worker owns the device connection. Unexpected errors end the process."""

import base64
import json
import os
import re
import socket
import stat
import sys
import time
from lxml import etree

from . import apps, ui
from .ime import InputError, dispatch, editor
from .snapshots import InvalidView, Snapshots, check_point

DOWNLOAD = "/storage/emulated/0/Download"
FILE_LIMIT = 8 << 20


class Rejected(Exception):
    pass


def filename_ok(name):
    return bool(re.fullmatch(r"[\w-][\w .()-]{0,127}", name)) and not name.endswith((" ", "."))


def files(sync, method, args):
    if not stat.S_ISDIR(sync.stat(DOWNLOAD).mode):
        raise Rejected("Download unavailable")
    if method == "files":
        return [{"name": f.path, "size": f.size} for f in sync.iter_directory(DOWNLOAD)
                if stat.S_ISREG(f.mode) and filename_ok(f.path)]
    if not filename_ok(args["name"]):
        raise Rejected("invalid filename")
    path = DOWNLOAD + "/" + args["name"]
    info = sync.stat(path)
    if method == "upload":
        data = base64.b64decode(args["data"], validate=True)
        if info.mode or len(data) > FILE_LIMIT:
            raise Rejected("file exists or too large")
        return {"size": sync.push(data, path, mode=0o600, check=True)}
    if not stat.S_ISREG(info.mode) or info.size > FILE_LIMIT:
        raise Rejected("file missing or too large")
    content = bytearray()
    for chunk in sync.iter_content(path):
        content.extend(chunk)
        if len(content) > FILE_LIMIT:
            raise Rejected("file too large")
    return base64.b64encode(content).decode()


def connect(transport_id):
    import adbutils
    import uiautomator2 as u2
    from uiautomator2.core import _jsonrpc_call

    class SingleCallDevice(u2.Device):
        def _reconnect_device(self, force=False):
            # The SDK reconnects by serial, which can now belong to another device.
            raise ConnectionError("transport lost")

        # The SDK's default reconnect retries the same RPC, including taps.
        def jsonrpc_call(self, method, params=None, timeout=10):
            return _jsonrpc_call(self.adb_device, self._device_server_port,
                                 method, params, timeout, False)

    class PinnedDevice(adbutils.AdbDevice):
        def adb_output(self, *args, **kwargs):
            raise ConnectionError("unbound adb subprocess disabled")

    if not re.fullmatch(r"[1-9][0-9]{0,19}", transport_id) or int(transport_id) >= 2**64:
        raise ValueError("invalid transport")
    return SingleCallDevice(PinnedDevice(adbutils.adb, transport_id=int(transport_id)))


def expected_edit(before, text, start, end):
    # Android reports selection offsets in UTF-16 code units.
    raw = before.encode("utf-16-le")
    left, right = sorted((start * 2, end * 2))
    if left < 0 or right > len(raw):
        raise InputError("unknown_selection")
    try:
        return raw[:left].decode("utf-16-le") + text + raw[right:].decode("utf-16-le")
    except UnicodeError:
        raise InputError("unknown_selection") from None


def clipboard_input(device, text, clear, previous):
    from uiautomator2._selector import Selector

    def snapshot():
        result = device.adb_device.shell2(["dumpsys", "input_method"], timeout=4)
        if result.returncode:
            raise InputError("no_editor")
        dump = result.output
        target = editor(dump)
        if not target[3] or target[3] in ("null", "-1"):
            raise InputError("ambiguous_editor")
        selector = Selector(focused=True, packageName=target[0])
        value = device.jsonrpc.getText(selector)
        selection = re.findall(r"\bmCursorSelStart=(-?\d+)\s+mCursorSelEnd=(-?\d+)", dump)
        if len(selection) != 1 or not isinstance(value, str):
            raise InputError("unknown_selection")
        if value and ("hintText=" + value) in dump:
            value = None
        return target, value, tuple(map(int, selection[0]))

    target, before, selection = snapshot()
    if not clear and (before is None or not text):
        raise InputError("unknown_selection")
    expected = text if clear else expected_edit(before, text, *selection)
    if text:
        if device.clipboard != previous:
            raise InputError("clipboard_changed")
        device.clipboard = text
        if device.clipboard != text:
            raise InputError("clipboard_write_failed")
    if snapshot() != (target, before, selection):
        raise InputError("stale_focus")
    if clear:
        if device.jsonrpc.clearInputText() is False:
            raise InputError("unknown")
        for _ in range(5):
            time.sleep(.1)
            current, value, span = snapshot()
            if current != target:
                raise InputError("unknown")
            if not value and span == (0, 0):
                break
        else:
            raise InputError("unknown")
    if text:
        if device.clipboard != text:
            raise InputError("unknown")
        result = device.adb_device.shell2(["input", "keyevent", "KEYCODE_PASTE"], timeout=5)
        if result.returncode:
            raise InputError("unknown")
    for _ in range(5):
        time.sleep(.1)
        current, after, _ = snapshot()
        if current != target:
            raise InputError("unknown")
        if before != after and after == expected:
            return {"ok": True, "method": "clipboard", "status": "verified"}
    raise InputError("unknown")


def normalize_point(point, size, coord_space="native"):
    x, y = point
    if coord_space == "norm1000":
        if not all(type(p) is int and 0 <= p <= 1000 for p in (x, y)):
            raise Rejected("pixel outside image")
        w, h = size
        return (min(w - 1, round(x * (w - 1) / 1000)), min(h - 1, round(y * (h - 1) / 1000)))
    return check_point((x, y), size)


def gesture(device, args, views):
    direction = args.get("direction")
    target = args.get("scroll_to")
    coord_space = args.get("coord_space", "native")
    if direction:
        w, h = device.window_size()
        vertical = direction in ("up", "down")
        axis = h if vertical else w
        distance = args.get("distance") or max(1, axis * 3 // 5)
        if distance >= axis:
            raise Rejected("distance outside display")
        a = (axis - distance) // 2
        b = a + distance
        if direction in ("up", "left"):
            a, b = b, a
        points = [(w//2, a), (w//2, b)] if vertical else [(a, h//2), (b, h//2)]
    else:
        points = [(args["fx"], args["fy"]), (args["tx"], args["ty"])]
        if coord_space == "norm1000":
            if args.get("snapshot_id") is not None:
                raise Rejected("norm1000 cannot combine with snapshot_id")
            size = device.window_size()
            points = [normalize_point(p, size, "norm1000") for p in points]
    first, last = views.resolve(device, points, args.get("snapshot_id"),
                                strict_snapshot=args.get("strict_snapshot", False))
    steps = max(2, int(args["duration"] * 200))
    dispatch_gesture = device.jsonrpc.drag if args.get("drag") else device.jsonrpc.swipe
    if not target:
        if dispatch_gesture(*first, *last, steps) is not True:
            raise Rejected("swipe rejected")
        return {"ok": True}
    state = device.info
    previous = None
    for count in range(args["max_swipes"] + 1):
        tree = ui.hierarchy(device)
        found = ui.match(tree, selector=target)
        if found:
            return {"ok": True, "found": True, "swipes": count, "target": ui.compact(found[0])}
        signature = [(n.get("resource-id"), n.get("bounds"), n.get("text")) for n in tree.iter()]
        if count == args["max_swipes"] or signature == previous:
            return {"ok": True, "found": False, "swipes": count}
        now = device.info
        if any(state[k] != now[k] for k in ("currentPackageName", "displayRotation")):
            raise Rejected("screen changed during scroll")
        if dispatch_gesture(*first, *last, steps) is not True:
            raise Rejected("scroll rejected")
        previous = signature
        time.sleep(.35)


def execute(device, method, args, views=None):
    if views is None:
        views = Snapshots()
    if method == "clipboard_snapshot":
        clip = device.clipboard
        if not isinstance(clip, str):
            raise Rejected("clipboard_unreadable")
        return clip
    if method == "clipboard_restore":
        current = device.clipboard
        if current == args["text"]:
            device.clipboard = args["previous"]
            if device.clipboard == current:
                raise Rejected("clipboard_restore_failed")
        return True
    if method in {"files", "upload", "download"}:
        return files(device.adb_device.sync, method, args)
    if method == "device_info":
        info = device.info
        width, height = device.window_size()
        return dict(info, width=width, height=height, current_app=apps.current(device))
    if method == "app":
        return views.catalog.run(device, **args)
    if method in {"probe", "window_size"}:
        width, height = device.window_size()
        if method == "probe" and not device.info:
            raise ConnectionError
        return {"width": width, "height": height}
    if method == "screenshot":
        return views.screenshot(device, **args)
    if method == "ui_tree":
        tree = ui.hierarchy(device)
        if args.get("compact"):
            return ui.summary(device, tree)
        return etree.tostring(tree, encoding="unicode")
    if method == "wait_for":
        return ui.wait_for(device, **args)
    if method in {"find", "xpath_find"}:
        matches = ui.match(ui.hierarchy(device), **args)
        if method == "xpath_find":
            return [dict(n.attrib) for n in matches[:100]]
        return [ui.compact(n) for n in matches[:100]]
    if method in {"click", "xpath_click"}:
        if args.get("xpath") or args.get("selector"):
            point = ui.single(ui.hierarchy(device), selector=args.get("selector"), xpath=args.get("xpath"))
            check_point(point, device.window_size())
        elif args.get("coord_space") == "norm1000":
            if args.get("snapshot_id") is not None:
                raise Rejected("norm1000 cannot combine with snapshot_id")
            point = normalize_point((args["x"], args["y"]), device.window_size(), "norm1000")
        else:
            points = [(args["x"], args["y"])] if "x" in args else []
            point, = views.resolve(device, points, args.get("snapshot_id"), args.get("target_id"),
                                   strict_snapshot=args.get("strict_snapshot", False))
        mode = args.get("gesture", "tap")
        params = (*point, args["hold_ms"]) if mode == "long" else point
        if device.jsonrpc.click(*params) is not True:
            raise Rejected("click rejected")
        if mode == "double":
            time.sleep(.08)
            if device.jsonrpc.click(*point) is not True:
                raise Rejected("second tap rejected")
    elif method == "batch":
        size = device.window_size()
        steps = args["steps"]
        completed = 0
        for idx, step in enumerate(steps):
            action = step["action"]
            space = step.get("coord_space", "native")
            try:
                if action == "sleep":
                    time.sleep(step["ms"] / 1000)
                elif action == "tap":
                    px, py = normalize_point((step["x"], step["y"]), size, space)
                    dur = step.get("duration_ms", 80)
                    ok = device.jsonrpc.click(px, py, dur) if dur >= 500 else device.jsonrpc.click(px, py)
                    if ok is not True:
                        raise Rejected("click rejected")
                elif action == "swipe":
                    x1, y1 = normalize_point((step["x1"], step["y1"]), size, space)
                    x2, y2 = normalize_point((step["x2"], step["y2"]), size, space)
                    steps_n = max(2, int(step.get("duration_ms", 300) / 5))
                    if device.jsonrpc.swipe(x1, y1, x2, y2, steps_n) is not True:
                        raise Rejected("swipe rejected")
                elif action == "key":
                    key = step["key"]
                    if key in ("notifications", "notification"):
                        ok = device.jsonrpc.openNotification()
                    elif key == "quick_settings":
                        ok = device.jsonrpc.openQuickSettings()
                    else:
                        ok = device.press(key)
                    if ok is not True:
                        raise Rejected("key rejected")
                completed += 1
            except (Rejected, InvalidView) as exc:
                if completed == 0:
                    raise
                return {"ok": False, "completed": completed, "total": len(steps),
                        "failed_step": idx, "error": str(exc), "retry": False}
        return {"ok": True, "completed": completed, "total": len(steps)}
    elif method == "swipe":
        return gesture(device, args, views)
    elif method == "input_text":
        try:
            if args.get("method") == "ime":
                return dispatch(device, args)
            return clipboard_input(device, args["text"], args["clear"], args.get("previous"))
        except InputError as exc:
            raise Rejected(str(exc)) from None
        except Exception:
            raise Rejected("unknown") from None
    elif method == "key":
        key = args["key"]
        if key in ("notifications", "notification"):
            ok = device.jsonrpc.openNotification()
        elif key == "quick_settings":
            ok = device.jsonrpc.openQuickSettings()
        else:
            ok = device.press(key)
        if ok is not True:
            raise Rejected("key rejected")
    elif method == "open_app":
        device.app_start(args["package"])
        if not device.app_wait(args["package"], timeout=10, front=True):
            raise Rejected("launch not confirmed")
    else:
        raise Rejected("unknown operation")
    return {"ok": True}


def request(device, views, method, args):
    revision = args.pop("_revision", views.revision)
    if revision != views.revision:
        views.views.clear()
        views.revision = revision
    mutate = (method in ("click", "xpath_click", "swipe", "input_text", "key", "open_app", "upload", "batch")
              or method == "app" and args["action"] in ("open", "stop", "restart", "install"))
    try:
        result = execute(device, method, args, views)
    except InvalidView as exc:
        # Rejected before dispatch. Other clients may still have valid views.
        raise Rejected(str(exc)) from None
    except (Rejected, apps.AppError, ui.UIError) as exc:
        if mutate:
            views.views.clear()
        raise Rejected(str(exc)) from None
    if mutate:
        views.views.clear()
    return result


def serve(channel, device):
    views = Snapshots()
    with channel.makefile("rb") as requests:
        for line in requests:
            method, args = json.loads(line)
            try:
                reply = {"result": request(device, views, method, args)}
            except Rejected as exc:
                reply = {"error": str(exc)}
            channel.sendall(json.dumps(reply).encode() + b"\n")


if __name__ == "__main__":
    endpoint = sys.argv[2]
    if endpoint.startswith("tcp:"):
        token = os.environ.pop("DROIDBOX_WORKER_TOKEN", "")
        with socket.create_connection(("127.0.0.1", int(endpoint[4:])), timeout=5) as sock:
            sock.sendall((token + "\n").encode("ascii"))
            serve(sock, connect(sys.argv[1]))
    else:
        with socket.socket(fileno=int(endpoint)) as sock:
            serve(sock, connect(sys.argv[1]))
