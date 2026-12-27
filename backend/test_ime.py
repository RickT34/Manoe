"""No ADB or Android runtime is used in these tests."""

import asyncio
import base64
import hashlib
import re
import shlex
from types import SimpleNamespace
from unittest.mock import Mock

import pytest

from droidbox import execution, ime, mcp, worker
from droidbox.core import Core
from droidbox.execution import Error, Lane

OLD = "test.keyboard/.Normal"
OTHER = "user.choice/.Keyboard"
TOKEN = "ab" * 16
FOCUS = ("curEditorInfo:\n  inputType=0x20001 imeOptions=0x0\n"
         "  packageName=sample autofillId=1073741824 fieldId=123\n  mCursorSelStart=0 mCursorSelEnd=0")
TEXT = "中文🙂\n'$(id)\"; & | \x60command\x60"
ARGS = {"text": TEXT, "clear": False}


class Android:
    def __init__(self):
        self.current = OLD
        self.enabled = {OLD}
        self.version = None
        self.digest = hashlib.sha256(b"test apk").hexdigest()
        self.calls = []
        self.mutations = []
        self.reply = "Result: Bundle[{code=verified}]"
        self.focus = FOCUS
        self.started = asyncio.Event()
        self.paused = asyncio.Event()
        self.paused.set()
        self.restoring = asyncio.Event()
        self.allow_restore = asyncio.Event()
        self.allow_restore.set()
        self.die = False
        self.android_id = "abcdef1234567890"

    async def run(self, *argv):
        assert argv[0] == "-t" and argv[1] in ("23", "24")
        self.calls.append(argv)
        if argv[2] == "install":
            assert argv[3:6] == ("-R", "--user", "10")
            assert self.version is None
            self.version = 2
            return "Success"
        assert argv[2] == "shell"
        cmd = argv[3:]
        if len(cmd) == 1 and ime._SEPARATOR in cmd[0]:
            return "\n__DROIDBOX_NEXT__\n".join(
                self.probe(tuple(shlex.split(part))) for part in cmd[0].split(ime._SEPARATOR))
        if cmd[0] == "ime":
            assert cmd[2:4] == ("--user", "10")
            if cmd[1] == "enable":
                self.enabled.add(cmd[-1])
            if cmd[1] == "disable":
                self.enabled.remove(cmd[-1])
            if cmd[1] == "set":
                if cmd[-1] == OLD:
                    self.restoring.set()
                    await self.allow_restore.wait()
                self.current = cmd[-1]
            return ""
        return self.probe(cmd)

    def probe(self, cmd):
        if cmd == ("am", "get-current-user"):
            return "10"
        if cmd == ("dumpsys", "input_method"):
            return FOCUS
        if cmd[:2] == ("pm", "list"):
            return f"package:{ime.PACKAGE} versionCode:{self.version}" if self.version else ""
        if cmd[:2] == ("pm", "path"):
            return "package:/data/app/test/base.apk"
        if cmd[0] == "sha256sum":
            return self.digest + "  /data/app/test/base.apk"
        if cmd[0] == "settings":
            if cmd[-1] == "android_id":
                return self.android_id
            return self.current if cmd[-1] == "default_input_method" else ":".join(self.enabled)
        assert cmd == tuple(ime.provider("10", "ready"))
        return f"Result: Bundle[{{focus={TOKEN}, code=ready}}]"

    def shell2(self, cmd, timeout):
        if cmd == ime._FOCUS:
            out = "10\n__DROIDBOX_NEXT__\n" + self.focus
        else:
            assert cmd[:2] == ["content", "call"]
            self.mutations.append(cmd)
            out = self.reply
        return SimpleNamespace(returncode=0, output=out)

    async def call(self, method, args):
        if method == "clipboard_snapshot":
            return "old"
        if method == "clipboard_restore":
            return True
        assert method == "input_text"
        self.started.set()
        self.last_method = args["method"]
        if self.last_method == "clipboard":
            return {"ok": True, "status": "verified", "method": "clipboard"}
        try:
            result = worker.execute(SimpleNamespace(adb_device=self), method, args)
        except worker.Rejected as exc:
            raise Error(str(exc), 422) from None
        await self.paused.wait()
        if self.die:
            raise ConnectionError(TEXT)
        return result

    async def close(self):
        pass


@pytest.fixture
def rig(tmp_path, monkeypatch):
    apk = tmp_path / "test.apk"
    apk.write_bytes(b"test apk")
    monkeypatch.setattr(execution, "Session", lambda adb, tid: ime.Session(adb, tid, apk))
    android = Android()
    lane = Lane("test", lambda tid: android, android)
    lane.bind("redroid:5555", True, "23")
    lane.ime_allowed = True
    return lane, android


@pytest.mark.parametrize("action,text,clear", [
    ("insert", TEXT, False), ("replace", TEXT, True), ("clear", "", True)
])
async def test_unicode_and_no_shell_interpolation(rig, action, text, clear, caplog):
    lane, device = rig
    result = await lane.call("input_text", dict(text=text, clear=clear))
    assert result == {"ok": True, "method": "ime", "status": "verified"}
    cmd, = device.mutations
    assert cmd[:8] == ime.provider("10", action)
    assert re.fullmatch("request_id:s:[a-f0-9]{32}", cmd[9])
    assert cmd[11] == "focus:s:" + TOKEN
    if text:
        encoded = cmd[13].removeprefix("payload:s:")
        assert re.fullmatch("[A-Za-z0-9_-]+", encoded)
        assert base64.urlsafe_b64decode(encoded + "==").decode() == TEXT
    else:
        assert len(cmd) == 12
    assert device.current == OLD and device.enabled == {OLD}
    assert TEXT not in caplog.text and TEXT not in str(device.calls)


@pytest.mark.parametrize("reply", ["garbage", "Bundle[{code=verified,code=accepted}]",
                                   "Bundle[{code=unknown}]", "Bundle[{code=duplicate}]"])
async def test_ambiguous_never_replays_or_falls_back(rig, reply):
    lane, device = rig
    device.reply = reply
    with pytest.raises(Error, match="unknown|duplicate"):
        await lane.call("input_text", ARGS)
    assert len(device.mutations) == 1 and device.last_method == "ime"
    assert device.current == OLD


async def test_focus_changed_and_version_guards(rig):
    lane, device = rig
    device.version = 1
    with pytest.raises(Error, match="incompatible_version"):
        await lane.call("input_text", ARGS)
    device.version = 2
    device.focus = FOCUS.replace("123", "999")
    with pytest.raises(Error, match="stale_focus"):
        await lane.call("input_text", ARGS)
    device.digest = "invalid"
    with pytest.raises(Error, match="untrusted_apk"):
        await lane.call("input_text", ARGS)
    assert not device.mutations and device.current == OLD
    assert all(c[2] != "install" for c in device.calls)


async def test_dont_override_user_change_or_preexisting_enable(rig):
    lane, device = rig
    device.enabled.update({OTHER, ime.COMPONENT})
    device.paused.clear()
    task = asyncio.create_task(lane.call("input_text", ARGS))
    await asyncio.wait_for(device.started.wait(), 1)
    device.current = OTHER
    device.paused.set()
    await task
    assert device.current == OTHER and ime.COMPONENT in device.enabled


@pytest.mark.parametrize("failure", ["timeout", "crash", "cancel"])
async def test_restore_before_takeover_after_failure(rig, failure, monkeypatch):
    lane, device = rig
    device.paused.clear()
    device.allow_restore.clear()
    if failure == "timeout":
        monkeypatch.setitem(execution.TIMEOUTS, "input_text", .06)
    task = asyncio.create_task(lane.call("input_text", ARGS))
    await asyncio.wait_for(device.started.wait(), 1)
    claim = asyncio.create_task(lane.takeover())
    if failure == "cancel":
        task.cancel()
    if failure == "crash":
        device.die = True
        device.paused.set()
    await asyncio.wait_for(device.restoring.wait(), 1)
    assert not claim.done() and device.current == ime.COMPONENT
    device.allow_restore.set()
    with pytest.raises(asyncio.CancelledError if failure == "cancel" else Error):
        await task
    assert (await claim)["transport_id"] == "23"
    assert device.current == OLD and device.enabled == {OLD}
    assert len(device.mutations) == 1


async def test_restore_failure_blocks_lease(rig):
    lane, device = rig
    device.paused.clear()
    task = asyncio.create_task(lane.call("input_text", ARGS))
    await asyncio.wait_for(device.started.wait(), 1)
    device.enabled.remove(OLD)
    device.paused.set()
    with pytest.raises(Error, match="restore_pending"):
        await task
    with pytest.raises(Error, match="restore_pending"):
        await lane.takeover()
    assert not lane.leased
    device.enabled.add(OLD)
    await lane.takeover()
    assert device.current == OLD


async def test_routes_only_by_exact_opt_in_and_safe_mcp_errors(rig):
    _, android = rig
    core = Core(configured="redroid:5555", adb=android, factory=lambda tid: android,
                ime_targets="redroid:55550")
    core.online["redroid:5555"] = ("device", "23", "redroid:5555")
    core.refresh()
    tool = mcp.build(core)
    result = await tool.call_tool("input_text", {"text": TEXT, "method": "ime"})
    assert result.isError and result.structuredContent["code"] == "ime_disabled"
    assert TEXT not in str(result)
    default = await tool.call_tool("input_text", {"text": TEXT})
    assert default.structuredContent["method"] == "clipboard"
    core.ime_targets.add("redroid:5555")
    core.refresh()
    forced = await tool.call_tool("input_text", {"text": TEXT, "method": "clipboard"})
    assert forced.structuredContent["method"] == "clipboard" and not android.calls
    auto = await tool.call_tool("input_text", {"text": TEXT})
    assert auto.structuredContent["method"] == "ime"
    await core.close()


def test_limits_and_validation():
    assert len(ime.edit_args("🙂" * 2048, False)["payload"]) == 10923
    for invalid in ["🙂" * 2049, "\ud800", ""]:
        with pytest.raises(ime.InputError):
            ime.edit_args(invalid, False)
    for invalid in ["0", "1;echo", "1\n", "-5"]:
        with pytest.raises(ime.InputError):
            ime.Session(None, invalid)


async def test_warm_ime_round_trips_and_remote_verification(rig):
    lane, device = rig
    device.version = 2
    await lane.call("input_text", ARGS)
    # Baseline: 23 parent invocations. No mutations share a batch.
    assert len(device.calls) <= 17
    assert [a[4] for a in device.calls if a[3] == "ime"] == ["enable", "set", "set", "disable"]
    device.digest = "unexpected"
    with pytest.raises(Error, match="untrusted_apk"):
        await lane.call("input_text", ARGS)
    assert len(device.mutations) == 1
    assert sum(a[3] == "sha256sum" for a in device.calls) == 2


def test_digest_cache_replacement_and_partial_probe(tmp_path):
    local = tmp_path / "local.apk"
    local.write_bytes(b"alpha")
    original = ime.apk_digest(local)
    hits = ime._digest.cache_info().hits
    assert ime.apk_digest(local) == original
    assert ime._digest.cache_info().hits == hits + 1
    replacement = tmp_path / "other.apk"
    replacement.write_bytes(b"bravo")
    replacement.replace(local)
    assert ime.apk_digest(local) != original
    for bad in ("", "only one", "one\n__DROIDBOX_NEXT__\n", "one\n__DROIDBOX_NEXT__\ntwo\n__DROIDBOX_NEXT__\nthree"):
        with pytest.raises(ime.InputError, match="invalid_probe"):
            ime.split_probe(bad, 2)


@pytest.mark.parametrize("action", ["search", "done", "next", "go", "send", "enter"])
async def test_explicit_editor_action_only_once(rig, action):
    lane, device = rig
    device.reply = "Result: Bundle[{code=action_accepted}]"
    result = await lane.call("input_text", dict(ARGS, editor_action=action))
    assert result["editor_action"] == action
    cmd, = device.mutations
    assert cmd[-2:] == ["--extra", "editor_action:s:" + action]
    assert device.current == OLD
    with pytest.raises(Error):
        await lane.call("input_text", dict(ARGS, editor_action=action, method="clipboard"))
    assert len(device.mutations) == 1


async def test_unknown_editor_action_outcome_never_repeated(rig):
    lane, device = rig
    device.reply = "Result: Bundle[{code=accepted}]"
    with pytest.raises(Error, match="unknown"):
        await lane.call("input_text", dict(ARGS, editor_action="send"))
    assert len(device.mutations) == 1 and device.current == OLD


@pytest.mark.parametrize("failure", ["timeout", "cancel", "crash", "external"])
async def test_parent_owns_clipboard_restore(failure, monkeypatch, caplog):
    shared = SimpleNamespace(clipboard="previous")
    started = asyncio.Event()
    writes = []

    class Worker:
        def __init__(self, transport):
            assert transport == "23"

        async def call(self, method, args):
            if method != "input_text":
                return worker.execute(shared, method, args)
            writes.append(method)
            shared.clipboard = args["text"]
            started.set()
            if failure == "external":
                shared.clipboard = "another app"
            if failure in ("cancel", "timeout"):
                await asyncio.sleep(5)
            raise ConnectionError(TEXT)

        async def close(self):
            pass

    lane = Lane("target", Worker)
    lane.bind("test", True, "23")
    monkeypatch.setitem(execution.TIMEOUTS, "input_text", .05)
    task = asyncio.create_task(lane.call("input_text", ARGS))
    await asyncio.wait_for(started.wait(), 1)
    if failure == "cancel":
        task.cancel()
    with pytest.raises(asyncio.CancelledError if failure == "cancel" else Error):
        await task
    await lane.takeover()
    assert shared.clipboard == ("another app" if failure == "external" else "previous")
    assert writes == ["input_text"] and lane.pending_clip is None
    assert TEXT not in caplog.text and "previous" not in caplog.text


@pytest.mark.parametrize("after,changed", [("x", False), ("axc", True), ("axc", False)])
def test_clipboard_selection_and_focus(after, changed, monkeypatch):
    d = Mock()
    d.clipboard = "old"
    d.jsonrpc.getText.side_effect = ["a🙂c", "a🙂c"] + [after] * 5
    focus = FOCUS.replace("SelStart=0", "SelStart=1").replace("SelEnd=0", "SelEnd=3")
    pastes = []

    def shell(cmd, timeout):
        if cmd[0] == "input":
            pastes.append(cmd)
        data = focus.replace("1073741824", "1234") if pastes and changed else focus
        return SimpleNamespace(returncode=0, output=data)

    d.adb_device.shell2.side_effect = shell
    monkeypatch.setattr(worker.time, "sleep", lambda seconds: None)
    if after == "axc" and not changed:
        assert worker.clipboard_input(d, "x", False, "old")["status"] == "verified"
    else:
        with pytest.raises(ime.InputError, match="unknown"):
            worker.clipboard_input(d, "x", False, "old")
    assert pastes == [["input", "keyevent", "KEYCODE_PASTE"]]


def test_ambiguous_clipboard_target():
    d = Mock()
    d.adb_device.shell2.return_value = SimpleNamespace(
        returncode=0, output=FOCUS.replace("autofillId=1073741824 ", ""))
    with pytest.raises(ime.InputError, match="ambiguous_editor"):
        worker.clipboard_input(d, TEXT, False, "old")
    assert d.adb_device.shell2.call_count == 1


async def test_read_only_recovery_requires_matching_identity_and_state(rig):
    lane, device = rig
    pending = ime.Session(device, "23")
    pending.original_enabled = {OLD}
    pending.previous = OLD
    pending.user = "10"
    pending.identity = await pending.identify()
    lane.pending_ime = pending
    lane.bind("redroid:5555", True, "24")
    device.android_id = "0123456789abcdef"
    with pytest.raises(Error):
        await lane.recover_ime("24")
    device.android_id = "abcdef1234567890"
    device.enabled.add(ime.COMPONENT)
    with pytest.raises(Error):
        await lane.recover_ime("24")
    device.enabled.remove(ime.COMPONENT)
    device.current = OTHER
    with pytest.raises(Error):
        await lane.recover_ime("24")
    device.current = OLD
    assert await lane.recover_ime("24") == {"ok": True}
    assert lane.pending_ime is None and all(cmd[3] != "ime" for cmd in device.calls)
    await lane.takeover()


async def test_rebind_during_enable_aborts_before_dispatch(rig, monkeypatch):
    lane, device = rig
    run = device.run

    async def switch(*cmd):
        reply = await run(*cmd)
        if "enable" in cmd:
            lane.bind("redroid:5555", True, "24")
        return reply

    monkeypatch.setattr(device, "run", switch)
    with pytest.raises(Error, match="device_changed"):
        await lane.call("input_text", ARGS)
    assert not device.mutations and device.enabled == {OLD}
    assert all(cmd[1] == "23" for cmd in device.calls)


async def test_preference_change_during_restore(rig, monkeypatch):
    lane, device = rig
    device.enabled.add(OTHER)
    run = device.run

    async def switch(*cmd):
        reply = await run(*cmd)
        if device.mutations and "enabled_input_methods" in cmd[-1]:
            device.current = OTHER
        return reply

    monkeypatch.setattr(device, "run", switch)
    await lane.call("input_text", ARGS)
    assert device.current == OTHER
    assert device.enabled == {OLD, OTHER}


def test_unverified_paste_restores_without_replay(monkeypatch):
    d = Mock()
    d.clipboard = "original"
    d.jsonrpc.getText.return_value = "unchanged"
    d.adb_device.shell2.return_value = SimpleNamespace(returncode=0, output=FOCUS)
    monkeypatch.setattr(worker.time, "sleep", lambda seconds: None)
    with pytest.raises(worker.Rejected, match="unknown"):
        worker.execute(d, "input_text", dict(ARGS, previous="original"))
    worker.execute(d, "clipboard_restore", dict(text=TEXT, previous="original"))
    assert d.clipboard == "original"
    assert sum(c.args[0][0] == "input" for c in d.adb_device.shell2.call_args_list) == 1


async def test_concurrent_edits_serialized_with_fresh_requests(rig):
    lane, device = rig
    device.paused.clear()
    first = asyncio.create_task(lane.call("input_text", ARGS))
    await asyncio.wait_for(device.started.wait(), 1)
    second = asyncio.create_task(lane.call("input_text", ARGS))
    await asyncio.sleep(0)
    assert len(device.mutations) == 1
    device.paused.set()
    await asyncio.gather(first, second)
    assert len({cmd[9] for cmd in device.mutations}) == 2
    assert device.current == OLD and device.enabled == {OLD}
