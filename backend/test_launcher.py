"""Exercise the source launcher without starting Compose or reading host interfaces."""

from pathlib import Path
import json
import runpy
import subprocess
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
    env = {"DROIDBOX_AGENT_BIND": "192.168.1.4", "DROIDBOX_AGENT_ORIGIN": "https://example.org:8000",
           "DROIDBOX_MCP_GATEWAY": "172.19.0.1", "DROIDBOX_NO_ADB": "0"}
    legacy = options(env, None, False)
    assert legacy["DROIDBOX_AGENT_ORIGIN"] == "https://example.org:8000"
    assert legacy["DROIDBOX_PORT"] == "8000"
    with pytest.raises(SystemExit, match="DROIDBOX_PORT=8000"):
        options(dict(env, DROIDBOX_PORT="8080"), None, False)
    assert "DROIDBOX_NO_ADB" not in legacy
    assert "DROIDBOX_NO_ADB" not in options({"ADB_ADDRESSES": "test:5555"}, "10.1.1.1", False)
    assert "DROIDBOX_NO_ADB" not in options({}, "10.1.1.1", True)
    assert options({}, "10.1.1.1", False)["DROIDBOX_NO_ADB"] == "1"
    assert options({}, "10.1.1.1", False, "agy")["DROIDBOX_HARNESS"] == "agy"
    assert options({"DROIDBOX_HARNESS": "hd"}, "10.1.1.1", False)["DROIDBOX_HARNESS"] == "hd"
    for ip in ["0.0.0.0", "127.0.0.1", "1.1.1.1", "10.0.1.1:8000", "bad"]:
        with pytest.raises(SystemExit):
            options({}, ip, False)


def test_iproute_requires_link_metadata(launcher, monkeypatch):
    monkeypatch.setattr(Path, "exists", lambda _: True)
    def output(cmd):
        assert "-4" not in cmd
        return json.dumps([{"ifname": "eth0", "operstate": "UP", "link_type": "ether",
                            "addr_info": [{"family": "inet6", "scope": "global", "local": "fd00::1"},
                                          {"family": "inet", "scope": "global", "local": "10.0.0.4"}]}])
    monkeypatch.setattr(launcher["subprocess"], "check_output", output)
    assert launcher["choose_ip"]() == "10.0.0.4"


@pytest.mark.parametrize("code", [0, 78, 1])
def test_preflight_before_up(launcher, monkeypatch, code):
    run = Mock(side_effect=[None, subprocess.CompletedProcess(["check-tls"], code), None])
    monkeypatch.setattr(launcher["subprocess"], "run", run)
    if code == 78:
        with pytest.raises(SystemExit, match="TLS.*SAN"):
            launcher["launch"](["docker", "compose"], {}, False)
    elif code:
        with pytest.raises(subprocess.CalledProcessError):
            launcher["launch"](["docker", "compose"], {}, False)
    else:
        launcher["launch"](["docker", "compose"], {}, False)
    commands = [call.args[0] for call in run.call_args_list]
    assert "build" in commands[0] and commands[1][-1] == "check-tls"
    assert "--no-deps" in commands[1] and "--service-ports" not in commands[1]
    assert len(commands) == (2 if code else 3)
    if not code:
        assert "up" in commands[-1] and "--wait" in commands[-1]


def test_dry_run_does_not_start_services(launcher, monkeypatch, capsys):
    state = launcher["main"].__globals__
    monkeypatch.setattr(sys, "argv", ["droidbox", "up", "--ip", "10.1.2.3", "--dry-run"])
    monkeypatch.chdir(Path.cwd())
    monkeypatch.setitem(state, "settings", lambda: {"MCP_PORT": "8123"})
    socket = {"CORE_API_SOCKET": "/run/droidbox/core.sock"}
    services = {
        "core": {"environment": dict(socket, DROIDBOX_AGENT_MODE="1", DROIDBOX_AGENT_BIND="10.1.2.3",
                                     DROIDBOX_PORT="8123"),
                 "ports": [{"target": 8000, "host_ip": "10.1.2.3", "published": "8123"}]},
        "web": {"environment": dict(socket, HOST="127.0.0.1"), "network_mode": "service:core"},
    }
    monkeypatch.setitem(state, "config", lambda *args: services)
    start = Mock()
    monkeypatch.setattr(launcher["subprocess"], "run", start)
    launcher["main"]()
    out = capsys.readouterr().out
    assert "http://10.1.2.3:8123/ui/" in out and "http://10.1.2.3:8123/mcp" in out
    services["web"]["ports"] = [{"host_ip": "0.0.0.0"}]
    with pytest.raises(SystemExit):
        launcher["main"]()
    start.assert_not_called()
