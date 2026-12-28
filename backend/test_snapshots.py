import asyncio
import base64
import io
from contextlib import asynccontextmanager
from types import SimpleNamespace
from unittest.mock import Mock

import httpx
import pytest
from mcp import ClientSession
from mcp.client.streamable_http import streamable_http_client
from mcp.server.fastmcp.exceptions import ToolError
from PIL import Image, ImageDraw

from droidbox import execution, mcp, snapshots, vision, worker
from droidbox.core import Core
from droidbox.snapshots import InvalidView, Snapshots

XML = """<hierarchy>
<node clickable="true" bounds="[80,90][240,190]"/>
<node clickable="true" bounds="[81,92][241,189]"/>
<node clickable="true" enabled="false" bounds="[400,450][550,650]"/>
</hierarchy>"""


class Device:
    def __init__(self, size=(600, 800)):
        self.frame = Image.new("RGB", size, "white")
        self.info = {"displayRotation": 0, "currentPackageName": "settings"}
        self.jsonrpc = Mock()
        self.jsonrpc.click.return_value = self.jsonrpc.swipe.return_value = True

    def window_size(self):
        return self.frame.size

    def screenshot(self):
        return self.frame

    def dump_hierarchy(self):
        return XML

    def app_current(self):
        return {"package": "settings", "activity": ".Test"}


class Local:
    def __init__(self, device):
        self.device = device
        self.cache = Snapshots()
        self.log = []
        self.pause = None

    async def call(self, method, args):
        self.log.append(method)
        if self.pause is not None and method == "screenshot":
            await self.pause.wait()
        try:
            return worker.request(self.device, self.cache, method, args)
        except worker.Rejected as e:
            raise execution.Error(str(e)) from None

    async def close(self):
        pass


@pytest.fixture
async def rig(monkeypatch):
    monkeypatch.delenv("DROIDBOX_LEGACY_TOOLS", raising=False)
    dev = Device()
    local = Local(dev)
    core = Core(configured="fake:5555", factory=lambda _: local)
    core.online["fake:5555"] = ("device", "42", "fake:5555")
    core.refresh()
    yield core, local, mcp.build(core)
    await core.close()


@asynccontextmanager
async def sdk(api):
    app = api.streamable_http_app()
    async with app.router.lifespan_context(app), httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app), base_url="http://test"
    ) as http:
        async with streamable_http_client("http://test/mcp", http_client=http) as (rx, tx, _):
            async with ClientSession(rx, tx) as session:
                await session.initialize()
                yield session


@pytest.mark.parametrize("legacy", [False, True])
async def test_sdk_strict_arguments_before_dispatch(rig, monkeypatch, legacy):
    core, local, api = rig
    if legacy:
        monkeypatch.setenv("DROIDBOX_LEGACY_TOOLS", "1")
        api = mcp.build(core)
    async with sdk(api) as client:
        tools = (await client.list_tools()).tools
        assert len(tools) == (16 if legacy else 12)
        for tool in tools:
            assert tool.inputSchema["additionalProperties"] is False
            rejected = await client.call_tool(tool.name, {"deviceId": "wrong"})
            assert rejected.isError and "Unknown argument" in rejected.content[0].text
        for typo in ("snapshotId", "deviceId"):
            result = await client.call_tool("click", {"x": 1, "y": 2, typo: "wrong"})
            assert result.isError
        assert not local.log
        assert not (await client.call_tool("click", {"x": 1, "y": 2})).isError
        local.device.jsonrpc.click.assert_called_once_with(1, 2)


@pytest.mark.parametrize("stage", ["screenshot", "window_size"])
@pytest.mark.parametrize("field,value", [("displayRotation", 2), ("currentPackageName", "other")])
async def test_sdk_identity_race_with_identical_pixels(rig, monkeypatch, stage, field, value):
    _, local, api = rig
    device = local.device
    original = getattr(device, stage)

    def change_state():
        result = original()
        device.info[field] = value
        return result

    async with sdk(api) as client:
        shot = await client.call_tool("screenshot", {"annotate": True})
        sid = shot.structuredContent["snapshot_id"]
        monkeypatch.setattr(device, stage, change_state)
        for op, args in [("click", {"target_id": "T01"}), ("click", {"x": 1, "y": 2}),
                         ("swipe", {"x1": 1, "y1": 2, "x2": 5, "y2": 8})]:
            device.info[field] = 0 if field == "displayRotation" else "settings"
            result = await client.call_tool(op, dict(args, snapshot_id=sid))
            assert result.isError and "changed" in result.content[0].text
        device.jsonrpc.click.assert_not_called()
        device.jsonrpc.swipe.assert_not_called()


async def test_surface_and_compatibility(rig, monkeypatch):
    core, local, api = rig
    tools = {t.name: t.inputSchema for t in await api.list_tools()}
    assert len(tools) == 12
    assert tools["screenshot"]["properties"]["quality"]["default"] == "standard"
    assert tools["click"]["properties"]["wait_ms"]["default"] == 500
    for name in ("click", "swipe"):
        assert tools[name]["properties"]["strict_snapshot"]["default"] is False
        assert tools[name]["properties"]["strict_snapshot"]["type"] == "boolean"
    assert "observe" in tools["input_text"]["properties"]
    assert worker.execute(local.device, "device_info", {})["width"] == 600
    monkeypatch.setenv("DROIDBOX_LEGACY_TOOLS", "1")
    compat = mcp.build(core)
    assert {t.name for t in await compat.list_tools()} == set(tools) | {
        "window_size", "xpath_click", "open_app", "xpath_find"}
    await compat.call_tool("xpath_click", {"xpath": "//node[1]"})
    await api.call_tool("click", {"xpath": "//node[1]"})
    assert local.device.jsonrpc.click.call_count == 2


async def test_selectors_waits_and_redaction(rig):
    _, local, api = rig
    d = local.device
    d.dump_hierarchy = lambda: """<hierarchy>
        <node password="true" focused="true" bounds="[0,0][100,100]" text="private" content-desc="private"/>
        <node text="Go" class="Button" resource-id="id/go" content-desc="Run" bounds="[100,100][200,200]"/>
        <node text="Go" bounds="[200,200][300,300]"/>
        </hierarchy>"""
    d.adb_device = Mock()
    d.adb_device.shell2.return_value.output = "mInputShown=true"
    async with sdk(api) as c:
        match = {"text_contains": "G", "description": "Run", "resource_id": "id/go", "class_name": "Button"}
        result = await c.call_tool("find", {"selector": match})
        assert result.structuredContent["result"][0]["text"] == "Go"
        for args in [{"selector": {"text": "Go"}}, {"xpath": "//node"},
                     {"selector": {"index": 0}}, {"selector": {"text": "Go", "typo": 1}},
                     {"selector": match, "x": 0, "y": 0}]:
            assert (await c.call_tool("click", args)).isError
        d.jsonrpc.click.assert_not_called()
        for args in [{"condition": "visible", "selector": match},
                     {"condition": "focused", "xpath": "//node[1]"},
                     {"condition": "gone", "selector": {"text": "missing"}},
                     {"condition": "foreground", "package": "settings"},
                     {"condition": "leave", "package": "other"}]:
            assert not (await c.call_tool("wait_for", dict(args, timeout=0))).isError
        assert (await c.call_tool("wait_for", {"condition": "gone", "selector": match, "timeout": 0})).isError
        assert (await c.call_tool("wait_for", {"condition": "visible", "selector": match, "timeout": 31})).isError
        for args in [{}, {"compact": True}]:
            result = await c.call_tool("ui_tree", args)
            assert not result.isError and "private" not in str(result)
        assert result.structuredContent["keyboard"] and result.structuredContent["focus"]
        shot = await c.call_tool("click", {"selector": {"text": "Go", "index": 1},
                                          "observe": "screenshot", "include_ui": True,
                                          "quality": "original", "wait_ms": 0})
        d.jsonrpc.click.assert_called_once_with(250, 250)
        assert shot.structuredContent["ui"]["activity"] == ".Test"
        assert "private" not in str(shot.structuredContent)
        img = Image.open(io.BytesIO(base64.b64decode(shot.content[0].data)))
        assert img.getpixel((50, 50)) == (0, 0, 0)


async def test_explicit_gestures_and_bounded_scrolling(rig, monkeypatch):
    _, local, api = rig
    d = local.device
    d.jsonrpc.drag.return_value = d.jsonrpc.openQuickSettings.return_value = True
    await api.call_tool("click", dict(x=4, y=5, gesture="long"))
    d.jsonrpc.click.assert_called_once_with(4, 5, 800)
    await api.call_tool("click", dict(x=1, y=2, gesture="double"))
    assert d.jsonrpc.click.call_count == 3
    await api.call_tool("swipe", dict(direction="left", distance=200, drag=True))
    d.jsonrpc.drag.assert_called_once_with(400, 400, 200, 400, 100)
    with pytest.raises(ToolError):
        await api.call_tool("swipe", dict(direction="up", x1=5))
    with pytest.raises(ToolError):
        await api.call_tool("swipe", dict(direction="up", distance=800))
    d.jsonrpc.swipe.assert_not_called()
    result = await api.call_tool("swipe", dict(direction="up", scroll_to={"text": "missing"}))
    assert result.structuredContent == dict(ok=True, found=False, swipes=1)
    assert d.jsonrpc.swipe.call_count == 1
    await api.call_tool("key", {"key": "quick_settings"})
    d.jsonrpc.openQuickSettings.assert_called_once()


async def test_app_contract_and_invalidation(rig):
    _, local, api = rig
    local.cache.catalog = Mock()
    local.cache.catalog.run.return_value = {"ok": True}
    async with sdk(api) as c:
        for args in [dict(action="open", query="Zhihu"), dict(action="install", name="知乎"),
                     dict(action="open", package="a;id"), dict(action="restart", package="com.a", name="A")]:
            assert (await c.call_tool("app", args)).isError
        assert local.log == []
        shot = await c.call_tool("screenshot", {})
        assert not (await c.call_tool("app", dict(action="open", name="知乎"))).isError
        assert shot.structuredContent["snapshot_id"] not in local.cache.views


@pytest.mark.parametrize("args", [
    {}, {"x": 1}, {"x": 1, "y": 0, "xpath": "//*"}, {"viewport": "test"},
    {"target_id": "T01"}, {"xpath": "//*", "snapshot_id": "fake"},
    {"x": 600, "y": 0}, {"x": .5, "y": .2}, {"x": 0, "y": -1},
    {"x": True, "y": 1}, {"x": 0, "y": 0, "wait_ms": 5001},
])
async def test_invalid_click_never_dispatches(rig, args):
    _, local, api = rig
    with pytest.raises(ToolError):
        await api.call_tool("click", args)
    local.device.jsonrpc.click.assert_not_called()


@pytest.mark.parametrize("quality,edge,format_", [
    ("low", 768, "JPEG"), ("standard", 1280, "JPEG"), ("high", 1920, "JPEG"), ("original", 2400, "PNG")
])
def test_quality(quality, edge, format_):
    d = Device((1200, 2400))
    shot = Snapshots().screenshot(d, quality)
    image = Image.open(io.BytesIO(base64.b64decode(shot["data"])))
    assert image.size == (edge//2, edge) and image.format == format_
    assert "labels" not in shot["meta"]


async def test_clients_zoom_and_swipe_mapping(rig):
    _, local, api = rig
    local.device.frame = Image.new("RGB", (1280, 2560), "white")
    first = await api.call_tool("screenshot", {})
    assert len(first.content) == 1 and first.content[0].type == "image"
    assert "data" not in first.structuredContent
    sid = first.structuredContent["snapshot_id"]
    b = (await api.call_tool("screenshot", {"quality": "low"})).structuredContent
    assert sid != b["snapshot_id"]
    zoom = (await api.call_tool("screenshot", {
        "snapshot_id": sid, "region": [100, 200, 200, 400],
    })).structuredContent
    assert tuple(zoom["source"]) == (200, 400, 400, 800)
    assert tuple(zoom["size"]) == (640, 1280)
    with pytest.raises(ToolError):
        await api.call_tool("click", {"snapshot_id": b["snapshot_id"], "x": 384, "y": 7})
    await api.call_tool("swipe", dict(snapshot_id=zoom["snapshot_id"], x1=0, y1=0, x2=639, y2=1279))
    local.device.jsonrpc.swipe.assert_called_once_with(200, 400, 399, 799, 100)
    with pytest.raises(ToolError):
        await api.call_tool("click", {"snapshot_id": sid, "x": 0, "y": 0})


@pytest.mark.parametrize("raw", ["", None, "<hierarchy/>", "<hierarchy><node/></hierarchy>"])
def test_gone_requires_usable_capture(raw):
    from droidbox import ui
    d = Device()
    d.dump_hierarchy = lambda: raw
    with pytest.raises(ui.UIError):
        ui.wait_for(d, "gone", 1, selector={"text": "missing"})


@pytest.mark.parametrize("condition", ["visible", "gone", "focused", "foreground", "leave"])
def test_wait_rejects_late_success(monkeypatch, condition):
    from droidbox import ui
    d = Device()
    times = iter([0, 0, 1.1])
    monkeypatch.setattr(ui, "time", SimpleNamespace(monotonic=lambda: next(times)))
    d.dump_hierarchy = lambda: '<node bounds="[0,0][99,99]" text="Go" focused="true"/>'
    if condition in ("foreground", "leave"):
        query = {"package": "settings" if condition == "foreground" else "other"}
    else:
        query = {"selector": {"text": "missing" if condition == "gone" else "Go"}}
    with pytest.raises(ui.UIError, match="timeout"):
        ui.wait_for(d, condition, 1, **query)


def test_include_ui_uses_one_metadata_probe(monkeypatch):
    d = Device()
    d.adb_device = Mock()
    d.adb_device.shell2.return_value = SimpleNamespace(
        returncode=0, output="activity dump\n__DROIDBOX_IME__\nmInputShown=true")
    parse = Mock(return_value={"package": "settings", "activity": ".Test", "pid": 100})
    monkeypatch.setattr("uiautomator2._parse_foreground_app", parse)
    d.app_current = Mock(side_effect=AssertionError("redundant app probe"))
    meta = Snapshots().screenshot(d, include_ui=True)["meta"]["ui"]
    assert meta["keyboard"] and meta["activity"] == ".Test" and "pid" not in meta
    parse.assert_called_once_with("activity dump")
    d.adb_device.shell2.assert_called_once()


def test_password_mask_survives_nested_crops_without_ui():
    d, cache = Device(), Snapshots()
    d.adb_device = Mock()
    d.adb_device.shell2.return_value.output = ""
    d.dump_hierarchy = lambda: '<node password="true" bounds="[120,140][200,200]"/>'
    root = cache.screenshot(d, include_ui=True)
    first = cache.screenshot(d, "original", region=[100, 100, 350, 350],
                             snapshot_id=root["meta"]["snapshot_id"])
    nested = cache.screenshot(d, "original", region=[25, 45, 85, 85],
                              snapshot_id=first["meta"]["snapshot_id"])
    def decode(shot):
        return Image.open(io.BytesIO(base64.b64decode(shot["data"])))
    assert decode(first).getpixel((0, 0)) == (255, 255, 255)
    assert decode(first).getpixel((50, 60)) == (0, 0, 0)
    assert decode(nested).getbbox() is None


def test_status_labels_move_only_on_full_frame():
    d = Device((720, 1280))
    d.dump_hierarchy = lambda: '<node clickable="true" bounds="[10,8][74,40]"/>'
    cache = Snapshots()
    full = cache.screenshot(d, "original", True)
    sid = full["meta"]["snapshot_id"]
    crop = cache.screenshot(d, "original", True, [0, 0, 720, 150], sid)
    assert full["meta"]["labels"] == crop["meta"]["labels"]
    assert cache.resolve(d, [], sid, "T01") == [(42, 24)]
    for shot, y in [(full, 51), (crop, 8)]:
        image = Image.open(io.BytesIO(base64.b64decode(shot["data"])))
        assert image.getpixel((13, y+1)) != (255, 255, 255)
        if shot is full:
            assert image.crop((12, 10, 72, 38)).getextrema() == ((255, 255),) * 3


def test_labels_overlap_blending_and_fallback():
    cache, d = Snapshots(), Device()
    ImageDraw.Draw(d.frame).rectangle((320, 450, 540, 570), outline="black", width=6)
    shot = cache.screenshot(d, annotate_view=True)["meta"]
    assert set(shot["labels"]) == {"T01", "V02"}
    sid = shot["snapshot_id"]
    # The smaller, more specific UI control wins over its overlapping parent.
    assert cache.resolve(d, [], sid, "T01") == [(161, 140)]
    assert cache.screenshot(d, region="T01", snapshot_id=sid)["meta"]["source"] == (81, 92, 241, 189)
    assert d.frame.getpixel((80, 90)) == (255, 255, 255)
    d.frame = Image.new("RGB", (600, 800))
    d.dump_hierarchy = lambda: "<empty/>"
    blank = cache.screenshot(d, annotate_view=True)["meta"]
    assert len(blank["labels"]) == 9
    with pytest.raises(InvalidView):
        cache.resolve(d, [], blank["snapshot_id"], "R01")
    dense = [(20*i, 20, 20*i+15, 50) for i in range(29)]
    assert all(k == "R" for k, _ in vision.propose(d.frame, (0, 0, 600, 800), dense))


@pytest.mark.parametrize("reason", ["rotation", "local", "global", "package", "size", "expired"])
def test_stale_snapshot(reason, monkeypatch):
    d, cache = Device(), Snapshots()
    sid = cache.screenshot(d)["meta"]["snapshot_id"]
    if reason == "rotation":
        d.info["displayRotation"] = 2
    if reason == "local":
        ImageDraw.Draw(d.frame).rectangle((91, 91, 109, 109), fill="black")
    if reason == "global":
        ImageDraw.Draw(d.frame).rectangle((200, 200, 590, 790), fill="black")
    if reason == "size":
        d.frame = d.frame.rotate(90, expand=True)
    if reason == "package":
        d.info["currentPackageName"] = "other"
    if reason == "expired":
        deadline = cache.views[sid].expires
        monkeypatch.setattr(snapshots, "time", SimpleNamespace(monotonic=lambda: deadline))
    with pytest.raises(InvalidView):
        cache.resolve(d, [(100, 100)], sid, strict_snapshot=reason in ("local", "global"))


async def test_eviction_takeover_and_rebind(rig):
    core, local, api = rig
    lane = core.resolve(None)
    ids = [(await api.call_tool("screenshot", {})).structuredContent["snapshot_id"] for _ in range(5)]
    assert len(local.cache.views) == 4 and ids[0] not in local.cache.views
    lease = await lane.takeover()
    lane.lease(lease["token"], release=True)
    with pytest.raises(ToolError):
        await api.call_tool("click", dict(x=3, y=3, snapshot_id=ids[-1]))
    current = (await api.call_tool("screenshot", {})).structuredContent
    lane.bind("fake:5555", True, "99")
    with pytest.raises(ToolError):
        await api.call_tool("click", dict(x=3, y=3, snapshot_id=current["snapshot_id"]))
    local.device.jsonrpc.click.assert_not_called()


async def test_observation_timeout_is_not_action_failure(rig, monkeypatch):
    _, local, api = rig
    local.pause = asyncio.Event()
    monkeypatch.setitem(execution.TIMEOUTS, "screenshot", .04)
    action = asyncio.create_task(api.call_tool("click", dict(x=3, y=5, observe="annotated", wait_ms=0)))
    await asyncio.sleep(.01)
    following = asyncio.create_task(api.call_tool("click", dict(x=10, y=10)))
    result = await action
    assert result.structuredContent == dict(ok=True, action_completed=True,
                                             observation_error="timeout", retry=False)
    await following
    assert local.log == ["click", "screenshot", "click"]
    assert local.device.jsonrpc.click.call_count == 2


async def test_observation_worker_failure(rig, monkeypatch):
    _, local, api = rig
    monkeypatch.setattr(local.device, "screenshot", Mock(side_effect=ConnectionError))
    r = await api.call_tool("click", dict(x=3, y=5, observe="screenshot", wait_ms=0))
    assert r.structuredContent["action_completed"] and not r.structuredContent["retry"]
    assert r.structuredContent["observation_error"] == "unavailable"
    local.device.jsonrpc.click.assert_called_once_with(3, 5)


async def test_snapshot_target_strictly_scoped(rig):
    _, local, api = rig
    r = await api.call_tool("screenshot", {"annotate": True})
    sid = r.structuredContent["snapshot_id"]
    with pytest.raises(ToolError):
        await api.call_tool("click", {"target_id": "T99", "snapshot_id": sid})
    await api.call_tool("click", {"target_id": "T01", "snapshot_id": sid})
    local.device.jsonrpc.click.assert_called_once_with(161, 140)


@pytest.mark.parametrize("observe,delay,expected", [
    ("none", 2000, []), ("annotated", None, [.5]), ("screenshot", 0, [0]),
    ("screenshot", 5000, [5]), ("annotated", 125, [.125]),
])
async def test_single_observation(rig, monkeypatch, observe, delay, expected):
    _, local, api = rig
    waits = []
    clock = SimpleNamespace(sleep=waits.append, monotonic=lambda: 1.)
    monkeypatch.setattr(snapshots, "time", clock)
    local.device.screenshot = Mock(return_value=local.device.frame)
    args = {"x": 1, "y": 2, "observe": observe}
    if delay is not None:
        args["wait_ms"] = delay
    r = await api.call_tool("click", args)
    assert waits == expected and local.device.screenshot.call_count == len(expected)
    assert "settled" not in r.structuredContent
    if observe == "none":
        return
    assert r.structuredContent["action_completed"]
    assert r.content[0].mimeType == "image/jpeg"
    if observe == "annotated":
        assert "T01" in r.structuredContent["labels"]


@pytest.mark.parametrize("op,args", [
    ("click", dict(x=12, y=20)), ("swipe", dict(x1=10, y1=15, x2=200, y2=100)),
])
async def test_video_coordinates(rig, op, args):
    _, local, api = rig
    with pytest.raises(ToolError):
        await api.call_tool(op, dict(args, strict_snapshot=True))
    assert not local.log
    sid = (await api.call_tool("screenshot", {})).structuredContent["snapshot_id"]
    local.device.frame = Image.new("RGB", (600, 800), "black")
    with pytest.raises(ToolError, match="screen changed"):
        await api.call_tool(op, dict(args, snapshot_id=sid, strict_snapshot=True))
    await api.call_tool(op, dict(args, snapshot_id=sid))
    assert getattr(local.device.jsonrpc, op).call_count == 1


def test_ui_identity_independent_of_animation():
    d, cache = Device(), Snapshots()
    xml = '<node clickable="true" resource-id="play" bounds="[20,30][140,90]"><node text="Play"/></node>'
    d.dump_hierarchy = lambda: xml
    sid = cache.screenshot(d, annotate_view=True)["meta"]["snapshot_id"]
    d.frame = Image.new("RGB", d.frame.size, "black")
    assert cache.resolve(d, [], sid, "T01") == [(80, 60)]
    with pytest.raises(InvalidView):
        cache.resolve(d, [], sid, "T01", strict_snapshot=True)
    for new in (xml.replace("Play", "Delete"), xml.replace("play", "delete"),
                xml.replace("20,30", "21,30"), "<empty/>", "bad xml"):
        d.dump_hierarchy = lambda: new
        with pytest.raises(InvalidView):
            cache.resolve(d, [], sid, "T01")


def test_visual_target_local_change_only():
    d, cache = Device(), Snapshots()
    d.dump_hierarchy = lambda: "<empty/>"
    draw = ImageDraw.Draw(d.frame)
    draw.rectangle((50, 60, 180, 130), outline="black", width=5)
    sid = cache.screenshot(d, annotate_view=True)["meta"]["snapshot_id"]
    draw.rectangle((0, 350, 599, 799), fill="black")
    assert cache.resolve(d, [], sid, "V01")
    draw.rectangle((60, 70, 170, 120), fill="black")
    with pytest.raises(InvalidView):
        cache.resolve(d, [], sid, "V01")


async def test_label_selector_center_and_ui_tree_dedup(rig):
    import json
    _, local, api = rig
    d = local.device
    d.dump_hierarchy = lambda: """<hierarchy>
        <node content-desc="安装" clickable="true" bounds="[100,200][300,280]"/>
        <node text="打开应用" clickable="true" bounds="[100,300][300,380]"/>
        <node text="" content-desc="" hint="搜索笔记" clickable="true" bounds="[48,400][1032,500]"/>
        <node password="true" text="secret" hint="搜索密码" bounds="[48,520][1032,600]"/>
        </hierarchy>"""
    d.adb_device = Mock()
    d.adb_device.shell2.return_value.output = "mInputShown=false"
    async with sdk(api) as c:
        # label & label_contains match content-desc, text, and hint (but never redacted password hints)
        by_desc = await c.call_tool("find", {"selector": {"label": "安装"}})
        assert len(by_desc.structuredContent["result"]) == 1
        node = by_desc.structuredContent["result"][0]
        assert node["description"] == "安装" and node["center"] == [200, 240]
        by_text = await c.call_tool("find", {"selector": {"label_contains": "打开"}})
        assert len(by_text.structuredContent["result"]) == 1
        assert by_text.structuredContent["result"][0]["center"] == [200, 340]
        by_hint = await c.call_tool("find", {"selector": {"label_contains": "搜索"}})
        assert len(by_hint.structuredContent["result"]) == 1
        assert by_hint.structuredContent["result"][0]["hint"] == "搜索笔记"
        assert by_hint.structuredContent["result"][0]["center"] == [540, 450]
        by_hint_exact = await c.call_tool("find", {"selector": {"label": "搜索笔记"}})
        assert len(by_hint_exact.structuredContent["result"]) == 1
        by_desc_sub = await c.call_tool("find", {"selector": {"description_contains": "装"}})
        assert len(by_desc_sub.structuredContent["result"]) == 1

        # ui_tree(compact=True) returns the full target array in both content[0].text and structuredContent
        compact = await c.call_tool("ui_tree", {"compact": True})
        assert len(compact.structuredContent["targets"]) == 4
        assert compact.structuredContent["targets"][0]["center"] == [200, 240]
        assert compact.structuredContent["targets"][2]["hint"] == "搜索笔记"
        assert "搜索密码" not in str(compact)
        parsed_text = json.loads(compact.content[0].text)
        assert isinstance(parsed_text["targets"], list) and len(parsed_text["targets"]) == 4
        assert parsed_text["targets"][0]["center"] == [200, 240]
        assert "搜索笔记" in compact.content[0].text  # ensure_ascii=False saves Chinese tokens

        # ui_tree(compact=False) omits duplicated structuredContent
        raw = await c.call_tool("ui_tree", {"compact": False})
        assert "<hierarchy>" in raw.content[0].text
        assert raw.structuredContent is None

        # screenshot(include_ui=True) returns image + JSON text block so content-only MCP clients see ui tree
        shot_ui = await c.call_tool("screenshot", {"include_ui": True, "quality": "tiny"})
        assert len(shot_ui.content) == 2
        assert shot_ui.content[0].type == "image" and shot_ui.content[1].type == "text"
        assert "搜索笔记" in shot_ui.content[1].text


async def test_grid_norm1000_batch_and_wait_stable(rig, monkeypatch):
    _, local, api = rig
    d = local.device
    # Grid overlay + tiny quality
    grid_shot = await api.call_tool("screenshot", {"grid": True, "quality": "tiny"})
    assert not grid_shot.isError
    assert grid_shot.structuredContent["coord_grid"] == "norm1000"
    assert list(grid_shot.structuredContent["native_size"]) == [600, 800]
    assert len(grid_shot.content) == 2 and grid_shot.content[0].type == "image"
    img = Image.open(io.BytesIO(base64.b64decode(grid_shot.content[0].data)))
    assert max(img.size) == 512

    # norm1000 click maps (500, 500) -> center of 600x800
    await api.call_tool("click", {"x": 500, "y": 500, "coord_space": "norm1000"})
    d.jsonrpc.click.assert_called_once_with(300, 400)

    # norm1000 swipe maps accurately
    await api.call_tool("swipe", {"x1": 250, "y1": 500, "x2": 750, "y2": 500, "coord_space": "norm1000"})
    d.jsonrpc.swipe.assert_called_once_with(150, 400, 449, 400, 100)

    # batch executes tap + sleep + norm1000 tap + observe="grid" with wait_stable=True
    waits = []
    clock = SimpleNamespace(sleep=waits.append, monotonic=lambda: 1.0)
    monkeypatch.setattr(snapshots, "time", clock)
    res = await api.call_tool("batch", {
        "steps": [
            {"action": "tap", "x": 100, "y": 200},
            {"action": "sleep", "ms": 10},
            {"action": "tap", "x": 1000, "y": 1000, "coord_space": "norm1000"},
        ],
        "observe": "grid", "quality": "tiny", "wait_ms": 1000, "wait_stable": True,
    })
    assert not res.isError
    assert res.structuredContent["ok"] is True and res.structuredContent["completed"] == 3
    assert res.structuredContent["stable"] is True
    assert d.jsonrpc.click.call_args_list[-2].args == (100, 200)
    assert d.jsonrpc.click.call_args_list[-1].args == (599, 799)

    # batch stops on first failed step without replaying earlier steps
    d.jsonrpc.click.reset_mock()
    d.jsonrpc.click.side_effect = [True, False]
    partial = await api.call_tool("batch", {
        "steps": [
            {"action": "tap", "x": 10, "y": 10},
            {"action": "tap", "x": 20, "y": 20},
            {"action": "tap", "x": 30, "y": 30},
        ],
    })
    assert partial.structuredContent["ok"] is False
    assert partial.structuredContent["completed"] == 1
    assert partial.structuredContent["failed_step"] == 1
    assert partial.structuredContent["retry"] is False
    assert d.jsonrpc.click.call_count == 2

    # Failed batch with wait_stable=True skips stability polling and captures one quick diagnostic frame
    d.jsonrpc.click.reset_mock()
    d.jsonrpc.click.side_effect = [True, False]
    shot_calls = 0
    orig_shot = d.screenshot
    def counted_shot():
        nonlocal shot_calls
        shot_calls += 1
        return orig_shot()
    d.screenshot = counted_shot
    waits.clear()
    partial_obs = await api.call_tool("batch", {
        "steps": [
            {"action": "tap", "x": 10, "y": 10},
            {"action": "tap", "x": 20, "y": 20},
        ],
        "observe": "screenshot", "quality": "tiny", "wait_ms": 4000, "wait_stable": True,
    })
    assert partial_obs.structuredContent["ok"] is False
    assert shot_calls == 1 and waits == [0.3] and "stable" not in partial_obs.structuredContent


async def test_harness_presets_and_agy_inline_budget(rig, monkeypatch):
    import random
    core, local, _ = rig
    # 1) agy preset defaults quality to tiny and caps noisy grid screenshots <= 9500 B
    monkeypatch.setenv("DROIDBOX_HARNESS", "agy")
    agy_api = mcp.build(core)
    tools = {t.name: t.inputSchema for t in await agy_api.list_tools()}
    assert tools["screenshot"]["properties"]["quality"]["default"] == "tiny"
    assert tools["batch"]["properties"]["quality"]["default"] == "tiny"

    # Create a complex noisy 1080x2400 frame simulating a colorful game screen + grid overlay
    rng = random.Random(42)
    noisy = Image.new("RGB", (1080, 2400))
    draw = ImageDraw.Draw(noisy)
    for y in range(0, 2400, 24):
        for x in range(0, 1080, 24):
            draw.rectangle((x, y, x + 22, y + 22), fill=(rng.randrange(256), rng.randrange(256), rng.randrange(256)))
    local.device.frame = noisy

    shot = await agy_api.call_tool("screenshot", {"grid": True})
    assert not shot.isError
    raw_bytes = base64.b64decode(shot.content[0].data)
    assert len(raw_bytes) <= 9500
    # Snapshot coordinate mapping stays accurate even after adaptive downscaling
    sid = shot.structuredContent["snapshot_id"]
    w, h = shot.structuredContent["size"]
    await agy_api.call_tool("click", {"snapshot_id": sid, "x": w // 2, "y": h // 2})
    cx, cy = local.device.jsonrpc.click.call_args.args
    assert abs(cx - 540) <= 6 and abs(cy - 1200) <= 10

    # Explicit quality="high" still overrides the harness default and skips the tiny cap
    hi = await agy_api.call_tool("screenshot", {"quality": "high"})
    assert max(hi.structuredContent["size"]) == 1920

    # 2) compact and hd presets switch default quality accordingly
    monkeypatch.setenv("DROIDBOX_HARNESS", "compact")
    assert {t.name: t.inputSchema for t in await mcp.build(core).list_tools()}["screenshot"]["properties"]["quality"]["default"] == "low"
    monkeypatch.setenv("DROIDBOX_HARNESS", "hd")
    assert {t.name: t.inputSchema for t in await mcp.build(core).list_tools()}["screenshot"]["properties"]["quality"]["default"] == "high"


async def test_observation_transient_retry_never_replays_action(rig, monkeypatch):
    _, local, api = rig
    monkeypatch.setattr(execution, "OBSERVATION_RETRY_DELAY", 0.01)
    attempts = 0
    original = local.device.screenshot

    def flaky_screenshot():
        nonlocal attempts
        attempts += 1
        if attempts == 1:
            raise InvalidView("screen changed during capture")
        return original()

    monkeypatch.setattr(local.device, "screenshot", flaky_screenshot)
    r = await api.call_tool("click", dict(x=3, y=5, observe="screenshot", wait_ms=0))
    assert not r.isError
    assert r.structuredContent["action_completed"] is True
    assert "observation_error" not in r.structuredContent
    assert r.structuredContent["snapshot_id"]
    assert attempts == 2
    local.device.jsonrpc.click.assert_called_once_with(3, 5)
