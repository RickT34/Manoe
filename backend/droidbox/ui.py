"""Sanitized hierarchy shared by queries, gestures, waits and observations."""

import re
import time

from lxml import etree
from pydantic import BaseModel, ConfigDict, Field, model_validator

from .apps import current
from .vision import center

FIELDS = {"text": "text", "description": "content-desc", "resource_id": "resource-id", "class_name": "class"}
FLAGS = ("clickable", "long-clickable", "checkable", "checked", "selected", "scrollable", "focused", "password")


class UIError(Exception):
    pass


class Selector(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True, str_min_length=1, str_max_length=512)
    text: str | None = None
    text_contains: str | None = None
    description: str | None = None
    description_contains: str | None = None
    label: str | None = None
    label_contains: str | None = None
    resource_id: str | None = None
    class_name: str | None = None
    index: int | None = Field(None, ge=0, le=65535)

    @model_validator(mode="after")
    def validate_filters(self):
        if not any(getattr(self, k) for k in (
                *FIELDS, "text_contains", "description_contains", "label", "label_contains")):
            raise ValueError("selector needs a filter")
        return self


def hierarchy(device):
    raw = device.dump_hierarchy()
    if not raw or "<!DOCTYPE" in raw:
        raise UIError("invalid hierarchy")
    try:
        tree = etree.fromstring(raw.encode(), etree.XMLParser(resolve_entities=False, no_network=True))
    except etree.XMLSyntaxError:
        raise UIError("invalid hierarchy") from None
    if getattr(device, "remote", False) is True:
        device.verify_tree(tree)
    for field in tree.iter():
        if field.get("password") == "true":
            for child in field.iter():
                child.text = None
                for key in ("text", "content-desc", "hint", "hintText", "description", "value"):
                    child.attrib.pop(key, None)
    return tree


def bounds(node):
    coords = tuple(map(int, re.findall(r"-?\d+", node.get("bounds", ""))))
    return coords if len(coords) == 4 else (0, 0, 0, 0)


def visible(n):
    l, t, r, b = bounds(n)
    return n.get("visible-to-user") != "false" and r > max(l, 0) and b > max(t, 0)


def compact(n):
    box = bounds(n)
    item = {k: n.get(v)[:160] for k, v in FIELDS.items() if n.get(v)}
    hint = n.get("hint") or n.get("hintText")
    if hint:
        item["hint"] = hint[:160]
    item["bounds"] = box
    item["center"] = center(box)
    flags = [k for k in FLAGS if n.get(k) == "true"]
    if n.get("enabled") == "false":
        flags.append("disabled")
    if flags:
        item["flags"] = flags
    return item


def foreground_and_keyboard(device):
    if getattr(device, "remote", False) is True:
        return current(device), None
    from uiautomator2 import _parse_foreground_app

    result = device.adb_device.shell2(
        "dumpsys activity activities && echo __DROIDBOX_IME__ && dumpsys input_method", timeout=6)
    activities, marker, ime = result.output.partition("\n__DROIDBOX_IME__\n")
    app = _parse_foreground_app(activities) if marker and not result.returncode else None
    if not marker or result.returncode:
        ime = device.adb_device.shell2(["dumpsys", "input_method"], timeout=3).output
    # Preserve the SDK window-focus fallback on nonstandard Android builds.
    foreground = {k: app.get(k) for k in ("package", "activity")} if app else current(device)
    shown = re.search(r"\b(?:mInputShown|inputShown)=(true|false)", ime)
    return foreground, shown[1] == "true" if shown else None


def summary(device, tree, region=None):
    app, keyboard = foreground_and_keyboard(device)
    nodes = [n for n in tree.iter() if visible(n)]
    focused = next((n for n in nodes if n.get("focused") == "true"), None)
    targets = []
    for n in nodes:
        if region:
            x, y = center(bounds(n))
            if not (region[0] <= x < region[2] and region[1] <= y < region[3]):
                continue
        if any(n.get(k) for k in ("text", "content-desc", "hint", "hintText", "resource-id")) or any(
                n.get(f) == "true" for f in FLAGS):
            targets.append(compact(n))
    return {**app, "keyboard": keyboard,
            "dialog": any("dialog" in n.get("class", "").lower() or
                          n.get("resource-id", "").endswith("/alertTitle") for n in nodes),
            "focus": compact(focused) if focused is not None else None,
            "targets": targets[:80], "truncated": len(targets) > 80}


def _matches_selector(n, selector):
    if not all(n.get(attr) == selector[key] for key, attr in FIELDS.items()
               if selector.get(key) is not None):
        return False
    text = n.get("text") or ""
    desc = n.get("content-desc") or ""
    hint = n.get("hint") or n.get("hintText") or ""
    if selector.get("text_contains") is not None and selector["text_contains"] not in text:
        return False
    if selector.get("description_contains") is not None and selector["description_contains"] not in desc:
        return False
    if selector.get("label") is not None and selector["label"] not in (text, desc, hint):
        return False
    if selector.get("label_contains") is not None and not any(
            selector["label_contains"] in value for value in (text, desc, hint)):
        return False
    return True


def match(tree, selector=None, xpath=None):
    if (selector is None) == (xpath is None):
        raise UIError("choose one selector or XPath")
    if xpath is not None:
        try:
            nodes = tree.xpath(xpath, smart_strings=False)
        except etree.XPathError:
            raise UIError("invalid XPath") from None
        if not isinstance(nodes, list) or any(not isinstance(n, etree._Element) for n in nodes):
            raise UIError("XPath must return elements")
        return [n for n in nodes if visible(n)]
    nodes = [n for n in tree.iter() if visible(n) and _matches_selector(n, selector)]
    index = selector.get("index")
    return nodes if index is None else nodes[index:index+1]


def single(tree, **query):
    found = match(tree, **query)
    if len(found) != 1:
        raise UIError("expected one visible target; specify selector.index or indexed XPath")
    if found[0].get("enabled") == "false":
        raise UIError("target disabled")
    return center(bounds(found[0]))


def wait_for(device, condition, timeout, package=None, **query):
    deadline = time.monotonic() + timeout
    while True:
        if timeout and time.monotonic() >= deadline:
            raise UIError("wait timeout")
        if package:
            active = current(device)["package"]
            ok = bool(active) and (active == package) == (condition == "foreground")
        else:
            tree = hierarchy(device)
            if not any(visible(node) for node in tree.iter("node")):
                raise UIError("hierarchy unavailable")
            nodes = match(tree, **query)
            ok = {"visible": bool(nodes), "gone": not nodes,
                  "focused": any(n.get("focused") == "true" for n in nodes)}[condition]
        remaining = deadline - time.monotonic()
        if ok and (timeout == 0 or remaining > 0):
            return {"ok": True, "condition": condition}
        if remaining <= 0:
            raise UIError("wait timeout")
        time.sleep(min(.25, remaining))
