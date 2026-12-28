"""From backend/ run uv run python test_agent_rpc.py > /tmp/droidbox-rpc-bench.json.

BEFORE was recorded by running trace() against 30acc91 with these same fixtures.
"""
import asyncio
import base64
import io
import json
from types import SimpleNamespace

from PIL import Image

from droidbox.agent import OPS
from droidbox.agent_driver import AgentDriver

BEFORE = {"XPath": 5, "Tap": 4, "Swipe": 5, "Screenshot": 5, "Screenshot + UI": 8}


def trace():
    frame = io.BytesIO()
    Image.new("RGB", (160, 180), "white").save(frame, "PNG")
    replies = {
        "info": dict(width=160, height=180, model="mock", sdk=34, package="test.app",
                     activity=".Main", rotation=0, screenOn=True),
        "tree": {"xml": '<hierarchy rotation="0"><node package="test.app" clickable="true" '
                        'text="Go" bounds="[10,10][60,40]"/></hierarchy>'},
        "screenshot": {"png": base64.b64encode(frame.getvalue()).decode()},
    }
    driver = AgentDriver(SimpleNamespace(metadata={"capabilities": OPS}))
    calls = []

    def rpc(op, **args):
        calls.append(op)
        return replies.get(op, {"ok": True})

    driver.rpc = rpc
    traces = {}
    for name, method, args in [
        ("XPath", "click", dict(xpath='//*[@text="Go"]')),
        ("Tap", "click", dict(x=20, y=20)),
        ("Swipe", "swipe", dict(direction="up", duration=.3)),
        ("Screenshot", "screenshot", {}),
        ("Screenshot + UI", "screenshot", dict(include_ui=True)),
    ]:
        calls.clear()
        driver.execute(method, args)
        traces[name] = calls.copy()
    return traces


async def test_rpc_sequences():
    assert trace() == {
        "XPath": ["info", "tree", "tap"],
        "Tap": ["info", "tap"],
        "Swipe": ["info", "swipe"],
        "Screenshot": ["info", "screenshot", "info"],
        "Screenshot + UI": ["info", "screenshot", "info", "tree", "info"],
    }


async def main():
    print(json.dumps([dict(name=name, before=BEFORE[name], after=len(calls), better="lower")
                      for name, calls in trace().items()]))


if __name__ == "__main__":
    asyncio.run(main())
