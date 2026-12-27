import base64
import stat
from types import SimpleNamespace
from unittest.mock import Mock

import adbutils
import pytest
import uiautomator2 as u2
from PIL import Image

from droidbox.worker import DOWNLOAD, FILE_LIMIT, Rejected, connect, execute, files


def test_pinned_transport_single_rpc(monkeypatch):
    # Do not initialize any Android services or request a real ADB connection.
    client = Mock()
    monkeypatch.setattr(adbutils, "adb", client)

    def init(self, dev):
        self._dev = dev
        self._device_server_port = 9008

    monkeypatch.setattr(u2.Device, "__init__", init)
    rpc = Mock(side_effect=u2.core.HTTPError("lost response"))
    monkeypatch.setattr(u2.core, "_jsonrpc_call", rpc)
    device = connect("987")
    adb_device = device.adb_device
    adb_device.open_transport()
    client.make_connection.return_value.send_command.assert_called_once_with("host:transport-id:987")
    assert adb_device.sync._device is adb_device
    with pytest.raises(ConnectionError):
        device._reconnect_device(force=True)
    with pytest.raises(ConnectionError):
        adb_device.adb_output("shell")
    with pytest.raises(ValueError):
        connect("0")
    with pytest.raises(u2.core.HTTPError):
        device.jsonrpc_call("click", [1, 2])
    rpc.assert_called_once_with(adb_device, 9008, "click", [1, 2], 10, False)


def test_actions():
    d = Mock()
    d.window_size.return_value = (720, 1280)
    d.screenshot.return_value = Image.new("RGB", (2, 1))
    assert execute(d, "probe", {}) == {"width": 720, "height": 1280}
    d.info = {"displayRotation": 0, "currentPackageName": "test"}
    shot = execute(d, "screenshot", {"quality": "original"})
    assert base64.b64decode(shot["data"]).startswith(b"\x89PNG")
    node = Mock(attrib={"text": "Settings"}, bounds=(10, 20, 40, 60))
    d.jsonrpc.click.return_value = True
    d.app_wait.return_value = 123
    d.dump_hierarchy.return_value = '<node text="Settings" bounds="[10,20][40,60]"/>'
    assert execute(d, "xpath_find", {"xpath": "//*"})[0]["text"] == "Settings"
    execute(d, "xpath_click", {"xpath": "//*"})
    d.jsonrpc.click.assert_called_once_with(25, 40)
    execute(d, "open_app", {"package": "com.android.settings"})
    d.app_start.assert_called_once_with("com.android.settings")
    d.app_wait.assert_called_once_with("com.android.settings", timeout=10, front=True)
    with pytest.raises(Rejected):
        execute(d, "shell", {})


@pytest.mark.parametrize("method,args", [
    ("click", {"x": 4, "y": 5}),
    ("xpath_click", {"xpath": "//*"}),
    ("swipe", {"fx": 1, "fy": 2, "tx": 3, "ty": 4, "duration": 0.5}),
    ("open_app", {"package": "com.example"}),
])
def test_rejected_action_never_replayed(method, args):
    d = Mock()
    d.dump_hierarchy.return_value = '<node bounds="[0,0][8,10]"/>'
    d.jsonrpc.click.return_value = d.jsonrpc.swipe.return_value = False
    d.window_size.return_value = (720, 1280)
    d.app_wait.return_value = 0
    with pytest.raises(Rejected):
        execute(d, method, args)
    if method == "open_app":
        d.app_start.assert_called_once_with("com.example")
    elif method == "swipe":
        d.jsonrpc.swipe.assert_called_once_with(1, 2, 3, 4, 100)
    else:
        d.jsonrpc.click.assert_called_once_with(4, 5)


def test_files_confined():
    sync = Mock()
    root = SimpleNamespace(mode=stat.S_IFDIR)
    file = SimpleNamespace(mode=stat.S_IFREG, path="photo.png", size=1)
    link = SimpleNamespace(mode=stat.S_IFLNK, path="link")
    sync.stat.return_value = root
    sync.iter_directory.return_value = [file, link]
    assert files(sync, "files", {}) == [{"name": "photo.png", "size": 1}]
    for name in ("../abc", "x/y", "/etc", "a\\b", "..", ".secret", "nul\x00"):
        with pytest.raises(Rejected):
            files(sync, "download", {"name": name})
    sync.stat.side_effect = [root, link, root, file, root, file]
    with pytest.raises(Rejected):
        files(sync, "download", {"name": "link"})
    sync.iter_content.return_value = [b"a"]
    assert files(sync, "download", {"name": "photo.png"}) == "YQ=="
    sync.iter_content.assert_called_once_with(DOWNLOAD + "/photo.png")
    with pytest.raises(Rejected):
        files(sync, "upload", {"name": "photo.png", "data": "YQ=="})
    sync.push.assert_not_called()
    file.size = FILE_LIMIT + 1
    sync.stat.side_effect = [root, file, root, SimpleNamespace(mode=0)]
    with pytest.raises(Rejected):
        files(sync, "download", {"name": "photo.png"})
    files(sync, "upload", {"name": "new.txt", "data": "YQ=="})
    sync.push.assert_called_once_with(b"a", DOWNLOAD + "/new.txt", mode=0o600, check=True)
