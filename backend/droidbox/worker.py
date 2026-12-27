"""The worker owns the device connection. Unexpected errors end the process."""

import base64
import io
import json
import re
import socket
import stat
import sys
import time

from .ime import InputError, dispatch, editor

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


def clipboard_input(device, text, clear):
    """Paste once, restoring the old text clip only if our clip is still current."""
    def focused():
        result = device.adb_device.shell2(["dumpsys", "input_method"], timeout=4)
        if result.returncode:
            raise InputError("no_editor")
        return editor(result.output)

    target = focused()
    previous = device.clipboard if text else ""
    if previous is None:
        raise InputError("clipboard_unreadable")
    from uiautomator2._selector import Selector
    selector = Selector(focused=True, packageName=target[0])

    def read():
        try:
            return device.jsonrpc.getText(selector)
        except Exception:
            return None

    before = read()
    if not text and not clear:
        raise InputError("invalid_length")
    try:
        if text:
            device.clipboard = text
            if device.clipboard != text:
                raise InputError("clipboard_write_failed")
        if focused() != target:
            raise InputError("stale_focus")
        if clear:
            if device.jsonrpc.clearInputText() is False or focused() != target:
                raise InputError("unknown")
        if text:
            result = device.adb_device.shell2(["input", "keyevent", "KEYCODE_PASTE"], timeout=5)
            if result.returncode:
                raise InputError("unknown")
        for _ in range(5):
            time.sleep(.1)
            after = read()
            if isinstance(after, str) and isinstance(before, str) and before != after and (
                    after == text if clear else text in after and text not in before):
                if focused() != target:
                    raise InputError("unknown")
                return {"ok": True, "method": "clipboard", "status": "verified"}
        raise InputError("unknown")
    finally:
        if text:
            try:
                if device.clipboard == text:
                    device.clipboard = previous
            except Exception:
                raise InputError("clipboard_restore_failed") from None


def execute(device, method, args):
    if method in {"files", "upload", "download"}:
        return files(device.adb_device.sync, method, args)
    if method == "device_info":
        return device.info
    if method in {"probe", "window_size"}:
        width, height = device.window_size()
        if method == "probe" and not device.info:
            raise ConnectionError
        return {"width": width, "height": height}
    if method == "screenshot":
        out = io.BytesIO()
        device.screenshot().save(out, format="PNG")
        return base64.b64encode(out.getvalue()).decode()
    if method == "ui_tree":
        return device.dump_hierarchy()
    if method in {"xpath_find", "xpath_click"}:
        matches = device.xpath(args["xpath"]).all()
        if method == "xpath_find":
            return [m.attrib for m in matches[:100]]
        if not matches:
            raise Rejected("no clickable match")
        left, top, right, bottom = matches[0].bounds
        if right <= left or bottom <= top:
            raise Rejected("no clickable match")
        if device.jsonrpc.click((left + right) // 2, (top + bottom) // 2) is not True:
            raise Rejected("click rejected")
    elif method == "click":
        if device.jsonrpc.click(args["x"], args["y"]) is not True:
            raise Rejected("click rejected")
    elif method == "swipe":
        steps = max(2, int(args["duration"] * 200))
        if device.jsonrpc.swipe(args["fx"], args["fy"], args["tx"], args["ty"], steps) is not True:
            raise Rejected("swipe rejected")
    elif method == "input_text":
        try:
            if args.get("method") == "ime":
                return dispatch(device, args)
            return clipboard_input(device, args["text"], args["clear"])
        except InputError as exc:
            raise Rejected(str(exc)) from None
        except Exception:
            raise Rejected("unknown") from None
    elif method == "key":
        if device.press(args["key"]) is False:
            raise Rejected("key rejected")
    elif method == "open_app":
        device.app_start(args["package"])
        if not device.app_wait(args["package"], timeout=10, front=True):
            raise Rejected("launch not confirmed")
    else:
        raise Rejected("unknown operation")
    return {"ok": True}


def serve(channel, device):
    with channel.makefile("rb") as requests:
        for line in requests:
            method, args = json.loads(line)
            try:
                reply = {"result": execute(device, method, args)}
            except Rejected as exc:
                reply = {"error": str(exc)}
            channel.sendall(json.dumps(reply).encode() + b"\n")


if __name__ == "__main__":
    with socket.socket(fileno=int(sys.argv[2])) as sock:
        serve(sock, connect(sys.argv[1]))
