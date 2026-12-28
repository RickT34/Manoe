"""Exercise the source launcher without starting Compose or reading host interfaces."""

from pathlib import Path
import runpy
import sys
from unittest.mock import Mock

import pytest


@pytest.fixture
def launcher():
    return runpy.run_path(str(Path(__file__).resolve().parents[1] / "droidbox"))


def test_safe_selection_and_ambiguity(launcher, monkeypatch):
    monkeypatch.setattr(Path, "exists", lambda _: True)
    def nic(name, ip):
        return {"ifname": name, "link_type": "ether", "operstate": "UP",
                "addr_info": [{"family": "inet", "scope": "global", "local": ip}]}
    rows = [nic("docker0", "172.17.0.1"), nic("tun0", "10.0.1.1"), nic("wlan0", "192.168.0.3")]
    assert launcher["candidates"](rows) == ["192.168.0.3"]
    monkeypatch.setitem(launcher["choose_ip"].__globals__, "candidates", lambda rows: ["10.1.1.2", "10.1.1.3"])
    monkeypatch.setattr(launcher["subprocess"], "check_output", lambda _: "[]")
    with pytest.raises(SystemExit, match="--ip"):
        launcher["choose_ip"]()


def test_explicit_options_and_adb_preserved(launcher):
    options = launcher["options"]
    env = {"DROIDBOX_AGENT_BIND": "192.168.1.4", "DROIDBOX_AGENT_ORIGIN": "https://example.org",
           "DROIDBOX_MCP_GATEWAY": "172.19.0.1", "DROIDBOX_NO_ADB": "0"}
    assert options(env, None, False) == {k: v for k, v in env.items() if k != "DROIDBOX_NO_ADB"}
    assert "DROIDBOX_NO_ADB" not in options({"ADB_ADDRESSES": "test:5555"}, "10.1.1.1", False)
    assert "DROIDBOX_NO_ADB" not in options({}, "10.1.1.1", True)
    assert options({}, "10.1.1.1", False)["DROIDBOX_NO_ADB"] == "1"
    for ip in ["0.0.0.0", "127.0.0.1", "1.1.1.1", "10.0.1.1:8000", "bad"]:
        with pytest.raises(SystemExit):
            options({}, ip, False)


def test_dry_run_does_not_start_services(launcher, monkeypatch, capsys):
    state = launcher["main"].__globals__
    monkeypatch.setattr(sys, "argv", ["droidbox", "up", "--ip", "10.1.2.3", "--dry-run"])
    monkeypatch.chdir(Path.cwd())
    monkeypatch.setitem(state, "settings", lambda: {"MCP_PORT": "8123"})
    socket = {"CORE_API_SOCKET": "/run/droidbox/core.sock"}
    services = {
        "core": {"environment": dict(socket, DROIDBOX_AGENT_ORIGIN="https://10.1.2.3:8123"),
                 "ports": [{"target": 8000, "host_ip": "10.1.2.3"}]},
        "web": {"environment": socket, "ports": [{"target": 8080, "host_ip": "127.0.0.1", "published": "8181"}]},
    }
    monkeypatch.setitem(state, "config", lambda *args: services)
    start = Mock()
    monkeypatch.setattr(launcher["subprocess"], "run", start)
    launcher["main"]()
    out = capsys.readouterr().out
    assert "https://10.1.2.3:8123" in out and "127.0.0.1:8181" in out
    services["web"]["ports"][0]["host_ip"] = "0.0.0.0"
    with pytest.raises(SystemExit):
        launcher["main"]()
    start.assert_not_called()
