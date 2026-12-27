"""Offline tests only. No MCP server or device required."""
import json
from pathlib import Path
from types import SimpleNamespace

import pytest

import redroid_soak as soak

UID = "a" * 32
SERIAL = "127.0.0.1:15555"
ROW = dict(id=UID, serial=SERIAL, aliases=[SERIAL], online=True, enabled=True,
           adb="device", takeover=False, restore_pending=False)


@pytest.mark.parametrize("rows", [
    [], [ROW, ROW], [dict(ROW, id="other")], [dict(ROW, serial="usb")],
    [dict(ROW, aliases=[SERIAL, "usb"])], [dict(ROW, online=False)],
    [dict(ROW, takeover=True)], [dict(ROW, restore_pending=True)],
])
def test_fail_closed(rows):
    with pytest.raises(soak.Stop):
        soak.verify_target({"result": rows}, UID, SERIAL)


class Session:
    def __init__(self, product="redroid_arm64"):
        self.product = product
        self.calls = []

    async def call_tool(self, tool, args):
        self.calls.append((tool, args))
        if args.get("device_id") == soak.BAD:
            return SimpleNamespace(isError=True, structuredContent=None,
                                   content=[SimpleNamespace(text="unknown device")])
        data = {
            "device_list": {"result": [ROW]},
            "device_info": dict(productName=self.product, width=10, height=10,
                                current_app={"package": "private.app"}),
            "app": {"package": "private.app"},
            "ui_tree": {"targets": ["private text"]},
            "wait_for": {"ok": True},
            "screenshot": {"snapshot_id": "private", "ui": {"targets": []}},
        }[tool]
        if tool == "device_info":
            text = SimpleNamespace(type="text", text=json.dumps(data))
            return SimpleNamespace(isError=False, structuredContent=None, content=[text])
        return SimpleNamespace(isError=False, structuredContent=data,
                               content=[SimpleNamespace(type="image", data="private image")])


async def test_reject_other_product_before_workload():
    session = Session("other")
    with pytest.raises(soak.Stop, match="not_redroid"):
        await soak.Runner(UID, 15555).exercise([session], 20, 1, None)
    assert session.calls == [("device_list", {}), ("device_info", {"device_id": UID})]


async def test_only_reads_with_pinned_id_and_sanitized_report(monkeypatch):
    sessions = [Session() for _ in range(3)]
    runner = soak.Runner(UID, 15555)
    ticks = iter(range(1000))
    monkeypatch.setattr(soak, "monotonic", lambda: next(ticks))
    await runner.exercise(sessions, 90, 1.5, None)
    allowed = {"app", "screenshot", "device_info", "ui_tree", "wait_for"}
    for session in sessions:
        for i, (tool, args) in enumerate(session.calls):
            if tool == "device_list":
                assert not args
                continue
            assert tool in allowed
            if args["device_id"] == soak.BAD:
                assert tool == "device_info"
                assert session.calls[i+1] == ("device_info", {"device_id": UID})
            else:
                assert args["device_id"] == UID
            if tool == "app":
                assert args["action"] == "current"
    report = runner.report("ok")
    assert report["bursts"] and report["expected_rejections"] and not report["errors"]
    assert all(key in report["operations"] for key in soak.MIX)
    assert all(token not in json.dumps(report) for token in ("private", UID, SERIAL))


def test_opt_in_and_exclusive_external_output(tmp_path, monkeypatch):
    async def offline(*_):
        raise RuntimeError("private content")

    monkeypatch.setattr(soak.Runner, "run", offline)
    path = tmp_path / "report.json"
    args = ["--device-id", UID, "--redroid-port", "15555", "--mcp-port", "18001",
            "--seconds", "7200", "--output"]
    for invalid in (args + [str(path)], ["--run", *args, str(Path(__file__).resolve())],
                    ["--run", *args, str(path), "--seconds", "86401"]):
        with pytest.raises(SystemExit):
            soak.main(invalid)
    assert not path.exists()
    assert soak.main(["--run", *args, str(path)]) == 1
    assert json.loads(path.read_text())["status"] == "aborted"
    assert "private" not in path.read_text()
    with pytest.raises(SystemExit):
        soak.main(["--run", *args, str(path)])
