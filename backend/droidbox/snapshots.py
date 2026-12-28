"""One bounded observation cache per device worker, never shared across transports."""

import base64
import io
import os
import secrets
import time
from collections import OrderedDict
from dataclasses import dataclass

from PIL import Image, ImageChops, ImageDraw

from . import apps, ui

from .vision import annotate, center, controls, draw_grid, intersect, propose

PROFILES = {"tiny": (512, 50), "low": (768, 70), "standard": (1280, 80), "high": (1920, 90), "original": (None, None)}
HARNESS_PRESETS = {
    "standard": {"name": "standard", "default_quality": "standard", "max_bytes": None, "subtle_grid": False},
    "compact": {"name": "compact", "default_quality": "low", "max_bytes": None, "subtle_grid": False},
    "hd": {"name": "hd", "default_quality": "high", "max_bytes": None, "subtle_grid": False},
    "agy": {"name": "agy", "default_quality": "tiny", "max_bytes": 9500, "subtle_grid": True},
}
TTL = 120
CAPACITY = 4
ANNOTATE_TREE_TIMEOUT = 1.5
REMOTE_STABLE_MAX_MS = 3000


def harness_preset(env=None):
    source = os.environ if env is None else env
    name = (source.get("DROIDBOX_HARNESS") or "standard").strip().lower()
    preset = dict(HARNESS_PRESETS.get(name, HARNESS_PRESETS["standard"]))
    raw_limit = (source.get("DROIDBOX_MAX_IMAGE_BYTES") or "").strip()
    if raw_limit.isdigit() and 2048 <= int(raw_limit) <= 1_000_000:
        preset["max_bytes"] = int(raw_limit)
    return preset


def _encode_jpeg_budget(image, level, max_bytes=None):
    """Encode JPEG, adaptively stepping down quality (and size if needed) to fit max_bytes."""
    def encode(img, q):
        buf = io.BytesIO()
        img.save(buf, "JPEG", quality=q, optimize=True)
        return buf.getvalue()

    data = encode(image, level)
    if not max_bytes or len(data) <= max_bytes:
        return image, data

    cur = image
    for q in (q for q in (42, 34, 26, 20) if q < level):
        data = encode(cur, q)
        if len(data) <= max_bytes:
            return cur, data

    for scale in (0.8, 0.65, 0.5):
        resized = image.resize(
            (max(64, round(image.width * scale)), max(64, round(image.height * scale))),
            Image.Resampling.LANCZOS,
        )
        for q in (32, 24, 18):
            data = encode(resized, q)
            if len(data) <= max_bytes:
                return resized, data
        cur = resized
    return cur, data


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
                   snapshot_id=None, wait_ms=None, include_ui=False, grid=False, wait_stable=False):
        stable = None
        waited_ms = None
        if snapshot_id is not None:
            parent = self.get(snapshot_id)
            frame, state, expires, boxes = parent.frame, parent.state, parent.expires, parent.boxes
        else:
            if wait_stable:
                remote = getattr(device, "remote", False) is True
                budget_ms = 1500 if wait_ms is None else wait_ms
                if remote:
                    budget_ms = min(budget_ms, REMOTE_STABLE_MAX_MS)
                start = time.monotonic()
                deadline = start + budget_ms / 1000
                initial = min(budget_ms, 250)
                if initial > 0:
                    time.sleep(initial / 1000)
                frame, state = capture(device)
                stable = False
                max_probes = 2 if remote else 3
                min_remaining = 0.6 if remote else 0.05
                for _ in range(max_probes):
                    remaining = deadline - time.monotonic()
                    if remaining <= min_remaining:
                        break
                    time.sleep(min(0.3, remaining - min_remaining if remote else remaining))
                    if time.monotonic() >= deadline:
                        break
                    next_frame, next_state = capture(device)
                    same = next_state == state and not changed(frame, next_frame, local=False)
                    frame, state = next_frame, next_state
                    if same:
                        stable = True
                        break
                waited_ms = int((time.monotonic() - start) * 1000)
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
                    if include_ui:
                        source = tree
                    elif getattr(device, "remote", False) is True:
                        source = device.dump_hierarchy(timeout=ANNOTATE_TREE_TIMEOUT)
                    else:
                        source = device.dump_hierarchy()
                    boxes = controls(source, frame.size)
                except Exception:
                    boxes = ()
            proposals = propose(safe, box, (bounds for bounds, _ in boxes))
            labels = tuple(annotate(output, box, proposals,
                                    full_frame=box == (0, 0, *frame.size)))
        preset = harness_preset()
        if grid:
            draw_grid(output, box, frame.size, subtle=preset["subtle_grid"])
        if level:
            byte_cap = preset["max_bytes"] if quality == "tiny" or os.getenv("DROIDBOX_MAX_IMAGE_BYTES") else None
            output, raw_bytes = _encode_jpeg_budget(output, level, byte_cap)
        else:
            buffer = io.BytesIO()
            output.save(buffer, "PNG")
            raw_bytes = buffer.getvalue()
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
        if grid:
            meta["coord_grid"] = "norm1000"
            meta["native_size"] = frame.size
        if stable is not None:
            meta["stable"] = stable
            meta["waited_ms"] = waited_ms
        return {"meta": meta, "mime": "image/jpeg" if level else "image/png",
                "data": base64.b64encode(raw_bytes).decode()}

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
