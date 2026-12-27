"""The worker owns the device connection. Unexpected errors end the process."""

import base64
import io
import json
import re
import socket
import stat
import sys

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
        # Avoid Device.send_keys' automatic second attempt via the IME.
        if args["clear"]:
            device.jsonrpc.clearInputText()
        from uiautomator2 import _Device
        _Device.send_keys(device, args["text"])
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
