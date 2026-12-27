"""One bounded observation cache per device worker, never shared across transports."""

import base64
import io
import secrets
import time
from collections import OrderedDict
from dataclasses import dataclass

from PIL import Image, ImageChops, ImageDraw

from . import apps, ui

from .vision import annotate, center, controls, intersect, propose

PROFILES = {"low": (768, 70), "standard": (1280, 80), "high": (1920, 90), "original": (None, None)}
TTL = 120
CAPACITY = 4


class InvalidView(Exception):
    pass


def check_point(point, size):
    if not all(type(p) is int and 0 <= p < limit for p, limit in zip(point, size)):
        raise InvalidView("pixel outside image")
    return point


def changed(a, b, local=False):
    if a.size != b.size:
        return True
    if not local:
        size = tuple(max(1, round(n * 400 / max(a.size))) for n in a.size)
        a, b = a.resize(size), b.resize(size)
    channels = ImageChops.difference(a, b).split()
    diff = ImageChops.lighter(ImageChops.lighter(*channels[:2]), channels[2])
    return sum(diff.histogram()[24:]) > diff.width * diff.height * (.035 if local else .018)


def display_state(device):
    info = device.info
    return info["displayRotation"], info["currentPackageName"]


def capture(device):
    state = display_state(device)
    frame = device.screenshot().convert("RGB")
    if display_state(device) != state:
        raise InvalidView("screen changed during capture")
    if frame.width * frame.height > 16_777_216:
        raise InvalidView("frame too large")
    return frame, state


@dataclass(frozen=True)
class View:
    frame: Image.Image
    state: tuple
    expires: float
    region: tuple
    size: tuple
    labels: tuple
    boxes: tuple | None
    masks: tuple = ()

    def point(self, point):
        x, y = check_point(point, self.size)
        l, t, r, b = self.region
        w, h = self.size
        return (l + (2*x+1)*(r-l)//(2*w), t + (2*y+1)*(b-t)//(2*h))

    def crop(self, region):
        if isinstance(region, str):
            for label, box, _ in self.labels:
                if label == region:
                    return box
            raise InvalidView("unknown region")
        x, y, right, bottom = region
        check_point((x, y), self.size)
        check_point((right-1, bottom-1), self.size)
        if x >= right or y >= bottom:
            raise InvalidView("empty region")
        l, t, r, b = self.region
        w, h = self.size
        return (l+x*(r-l)//w, t+y*(b-t)//h,
                l+((right*(r-l)+w-1)//w), t+((bottom*(b-t)+h-1)//h))


class Snapshots:
    def __init__(self):
        self.catalog = apps.Catalog()
        self.views = OrderedDict()
        self.revision = None

    def get(self, sid):
        view = self.views.get(sid)
        if view is None or view.expires <= time.monotonic():
            self.views.pop(sid, None)
            raise InvalidView("unknown or expired snapshot")
        return view

    def screenshot(self, device, quality="standard", annotate_view=False, region=None,
                   snapshot_id=None, wait_ms=None, include_ui=False):
        if snapshot_id is not None:
            parent = self.get(snapshot_id)
            frame, state, expires, boxes = parent.frame, parent.state, parent.expires, parent.boxes
        else:
            if wait_ms is not None:
                time.sleep(wait_ms / 1000)
            frame, state = capture(device)
            expires, boxes = time.monotonic()+TTL, None
            parent = View(frame, state, expires, (0, 0, *frame.size), frame.size, (), None)
        box = parent.region if region is None else parent.crop(region)
        masks = set(parent.masks)
        details = None
        if include_ui:
            if snapshot_id is not None:
                self.validate(device, parent, [])
            tree = ui.hierarchy(device)
            details = ui.summary(device, tree, box)
            if details["package"] != state[1] or display_state(device) != state:
                raise InvalidView("foreground changed during inspection")
            for n in tree.iter():
                if n.get("password") == "true":
                    l, t, r, b = ui.bounds(n)
                    if l >= r or t >= b:
                        raise InvalidView("cannot mask password")
                    masks.add((l, t, r, b))
        # Apply inherited masks before both resampling and contour detection.
        safe = frame
        if masks:
            safe = frame.copy()
            draw = ImageDraw.Draw(safe)
            for mask in masks:
                draw.rectangle(mask, fill="black")
        output = safe.crop(box)
        limit, level = PROFILES[quality]
        if limit:
            if region is not None and box != (0, 0, *frame.size):
                scale = min(4, limit/max(output.size))
                output = output.resize(tuple(max(1, round(n*scale)) for n in output.size),
                                       Image.Resampling.LANCZOS)
            else:
                output.thumbnail((limit, limit), Image.Resampling.LANCZOS)
        labels = ()
        if annotate_view:
            if boxes is None:
                if snapshot_id is not None and not include_ui:
                    self.validate(device, parent, [])
                try:
                    boxes = controls(tree if include_ui else device.dump_hierarchy(), frame.size)
                except Exception:
                    boxes = ()
            proposals = propose(safe, box, (bounds for bounds, _ in boxes))
            labels = tuple(annotate(output, box, proposals,
                                    full_frame=box == (0, 0, *frame.size)))
        buffer = io.BytesIO()
        if level:
            output.save(buffer, "JPEG", quality=level)
        else:
            output.save(buffer, "PNG")
        if expires <= time.monotonic():
            raise InvalidView("snapshot expired")
        sid = secrets.token_hex(12)
        self.views[sid] = View(frame, state, expires, box, output.size, labels, boxes, tuple(masks))
        while len(self.views) > CAPACITY or sum(
                v.frame.width*v.frame.height for v in self.views.values()) > 32_000_000:
            self.views.popitem(last=False)
        meta = {"snapshot_id": sid, "size": output.size, "source": box}
        if details is not None:
            meta["ui"] = details
        if labels:
            meta["labels"] = {label: pixels for label, _, pixels in labels}
        return {"meta": meta, "mime": "image/jpeg" if level else "image/png",
                "data": base64.b64encode(buffer.getvalue()).decode()}

    def validate(self, device, view, points, target=None, *, strict=True, kind=None):
        current, state = capture(device)
        if state != view.state or current.size != view.frame.size or (strict and changed(view.frame, current)):
            raise InvalidView("screen changed")
        if kind == "T":
            try:
                now = dict(controls(device.dump_hierarchy(), current.size))
            except Exception:
                raise InvalidView("cannot verify control") from None
            matches = [(box, sig) for box, sig in view.boxes if intersect(view.region, box) == target]
            if len(matches) != 1 or now.get(matches[0][0]) != matches[0][1]:
                raise InvalidView("control changed")
        pixels = strict or kind == "V"
        if pixels and target and changed(view.frame.crop(target), current.crop(target), local=True):
            raise InvalidView("target changed")
        for x, y in points if pixels else ():
            box = (max(0, x-28), max(0, y-28), min(current.width, x+29), min(current.height, y+29))
            if changed(view.frame.crop(box), current.crop(box), local=True):
                raise InvalidView("touch area changed")
        if (tuple(device.window_size()) != current.size or display_state(device) != view.state
                or view.expires <= time.monotonic()):
            raise InvalidView("expired snapshot or display changed")

    def resolve(self, device, points, snapshot_id=None, target_id=None, strict_snapshot=False):
        if snapshot_id is None:
            if target_id is not None or strict_snapshot:
                raise InvalidView("target or strict mode requires snapshot")
            size = device.window_size()
            return [check_point(p, size) for p in points]
        view = self.get(snapshot_id)
        box = None
        if target_id is not None:
            box = next((b for label, b, _ in view.labels if label == target_id and label[0] != "R"), None)
            if box is None or points:
                raise InvalidView("unknown or ambiguous target")
            resolved = [center(box)]
        else:
            resolved = [view.point(p) for p in points]
        checks = resolved.copy()
        if len(resolved) == 2:
            (x, y), (tx, ty) = resolved
            checks.extend((x+(tx-x)*i//4, y+(ty-y)*i//4) for i in (1, 2, 3))
        self.validate(device, view, checks, box, strict=strict_snapshot,
                      kind=target_id[0] if target_id else None)
        return resolved
