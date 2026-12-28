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


def test_macos_and_windows_ip_parsing(launcher):
    macos = """
lo0: flags=8049<UP,LOOPBACK,RUNNING> mtu 16384
\tinet 127.0.0.1 netmask 0xff000000
en0: flags=8863<UP,BROADCAST,SMART,RUNNING> mtu 1500
\tinet 192.168.50.12 netmask 0xffffff00 broadcast 192.168.50.255
\tstatus: active
en1: flags=8863<UP> mtu 1500
\tinet 10.0.0.9 netmask 0xffffff00
\tstatus: inactive
utun3: flags=8051<UP,POINTOPOINT,RUNNING> mtu 1380
\tinet 10.8.0.2 --> 10.8.0.1 netmask 0xffffffff
\tstatus: active
"""
    assert launcher["macos_candidates"](macos) == ["192.168.50.12"]

    win = """
Windows IP Configuration

Ethernet adapter vEthernet (WSL):
   IPv4 Address. . . . . . . . . . . : 172.25.16.1

Wireless LAN adapter Wi-Fi:
   IPv4 Address. . . . . . . . . . . : 192.168.1.44
   Subnet Mask . . . . . . . . . . . : 255.255.255.0

Ethernet adapter VMware Network Adapter VMnet8:
   IPv4 Address. . . . . . . . . . . : 192.168.99.1
"""
    assert launcher["windows_candidates"](win) == ["192.168.1.44"]


def test_read_dotenv_and_env_precedence(launcher, tmp_path, monkeypatch):
    env_file = tmp_path / ".env"
    env_file.write_text('# comment\nDROIDBOX_PORT="18000"\nDROIDBOX_HARNESS=agy\n', encoding="utf-8")
    monkeypatch.delenv("DROIDBOX_PORT", raising=False)
    monkeypatch.setenv("DROIDBOX_HARNESS", "hd")
    loaded = launcher["read_dotenv"](env_file)
    assert loaded["DROIDBOX_PORT"] == "18000"
    assert loaded["DROIDBOX_HARNESS"] == "hd"


def test_native_dry_run_and_doctor_json(launcher, monkeypatch, capsys):
    monkeypatch.setattr(sys, "argv", ["droidbox", "up", "--mode", "native", "--ip", "10.1.2.3",
                                      "--port", "18099", "--harness", "agy", "--dry-run"])
    launcher["main"]()
    out = capsys.readouterr().out
    assert "Dry run up native http://10.1.2.3:18099" in out
    assert "MCP http://10.1.2.3:18099/mcp" in out

    monkeypatch.setattr(sys, "argv", ["droidbox", "doctor", "--json"])
    launcher["main"]()
    report = json.loads(capsys.readouterr().out)
    assert report["python"]["ok"] is True
    assert "recommended_mode" in report and "recommended_command" in report
    assert "lan_ips" in report and "apk" in report


def test_options_port_override_and_adb_flag(launcher):
    opts = launcher["options"]({}, "10.1.2.3", False, "agy", port_override="18088", adb=True)
    assert opts["DROIDBOX_PORT"] == "18088"
    assert opts["DROIDBOX_NO_ADB"] == "0"
    assert opts["DROIDBOX_HARNESS"] == "agy"
