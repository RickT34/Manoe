"""Propose targets in native pixels, then draw in returned image pixels."""
import hashlib
import re
from xml.etree import ElementTree

from PIL import Image, ImageDraw, ImageFilter, ImageFont

LIMIT = 24


def center(box):
    x, y, r, b = box
    return ((x + r) // 2, (y + b) // 2)


def intersect(a, b):
    return max(a[0], b[0]), max(a[1], b[1]), min(a[2], b[2]), min(a[3], b[3])


def area(box):
    return max(0, box[2] - box[0]) * max(0, box[3] - box[1])


def controls(xml, size):
    root = ElementTree.fromstring(xml) if isinstance(xml, (str, bytes)) else xml
    boxes = {}
    for node in root.iter():
        if node.get("enabled") == "false" or node.get("visible-to-user") == "false":
            continue
        if not any(node.get(k) == "true" for k in ("clickable", "checkable", "long-clickable")):
            continue
        coords = tuple(map(int, re.findall(r"-?\d+", node.get("bounds", ""))))
        if len(coords) != 4:
            continue
        box = intersect(coords, (0, 0, *size))
        if area(box) and area(box) <= size[0] * size[1] * .65:
            # Rows often carry their identity in child labels. Ignore transient
            # focus, drawing order and animated child geometry.
            keys = ("package", "class", "resource-id", "text", "content-desc",
                    "clickable", "checkable", "long-clickable", "checked", "selected")
            identity = [tuple(child.get(k) for k in keys) for child in node.iter()]
            signature = hashlib.sha256(repr(identity).encode()).digest()
            boxes.setdefault(box, []).append(signature)
    return tuple((b, tuple(boxes[b])) for b in sorted(boxes, key=lambda b: (area(b), b))[:1024])


def contours(image):
    """Connected, slightly dilated edges on a bounded grayscale thumbnail."""
    reduced = image.convert("L")
    reduced.thumbnail((480, 480), Image.Resampling.BILINEAR)
    w, h = reduced.size
    if min(w, h) < 10:
        return
    edges = reduced.filter(ImageFilter.FIND_EDGES).point(lambda x: 255 if x > 70 else 0)
    ImageDraw.Draw(edges).rectangle((0, 0, w-1, h-1), outline=0, width=2)
    data = bytearray(edges.filter(ImageFilter.MaxFilter(3)).tobytes())
    for i, value in enumerate(data):
        if not value:
            continue
        data[i] = 0
        stack = [i]
        left = right = i % w
        top = bottom = i // w
        while stack:
            p = stack.pop()
            x, y = p % w, p // w
            left, right, bottom = min(left, x), max(right, x), max(bottom, y)
            for j in (p-1, p+1, p-w, p+w):
                if data[j]:
                    data[j] = 0
                    stack.append(j)
        bw, bh = right-left+1, bottom-top+1
        if min(bw, bh) < max(7, min(w, h)*.025) or not .25 <= bw/bh <= 9:
            continue
        if bw*bh > w*h*.3:
            continue
        yield (left*image.width//w, top*image.height//h,
               (right+1)*image.width//w, (bottom+1)*image.height//h)


def propose(image, region, boxes):
    x, y, r, b = region
    picks = []

    def add(kind, box):
        clipped = intersect(region, box)
        if area(clipped) < max(64, .8 * area(box)):
            return
        if min(clipped[2]-clipped[0], clipped[3]-clipped[1]) < 8:
            return
        for _, other in picks:
            overlap = area(intersect(other, clipped))
            if overlap > .65 * min(area(clipped), area(other)):
                return
        picks.append((kind, clipped))

    for box in boxes:
        add("T", box)
        if len(picks) > LIMIT:
            break
    if len(picks) <= LIMIT:
        for l, t, right, bottom in contours(image.crop(region)):
            add("V", (x+l, y+t, x+right, y+bottom))
            if len(picks) > LIMIT:
                break
    if not picks or len(picks) > LIMIT:
        cols, rows = min(3, r-x), min(3, b-y)
        return [("R", (x+(r-x)*i//cols, y+(b-y)*j//rows,
                       x+(r-x)*(i+1)//cols, y+(b-y)*(j+1)//rows))
                for j in range(rows) for i in range(cols)]
    return sorted(picks, key=lambda p: (center(p[1])[1], center(p[1])[0]))


def annotate(image, region, proposals, *, full_frame=False):
    x, y, r, b = region
    w, h = image.size
    safe_top = round(h * .04) if full_frame else 0
    draw = ImageDraw.Draw(image)
    font = ImageFont.load_default(size=max(11, min(26, max(w, h)//75)))
    palette = {"T": "#00e5bd", "V": "#ffd35c", "R": "#80bfff"}
    labels, used = [], []
    for index, (kind, native) in enumerate(proposals, 1):
        label = f"{kind}{index:02}"
        l, t, right, bottom = native
        box = ((l-x)*w//(r-x), (t-y)*h//(b-y),
               ((right-x)*w-1)//(r-x), ((bottom-y)*h-1)//(b-y))
        l, t, right, bottom = box
        if right < l or bottom < t:
            continue
        _, _, tw, th = draw.textbbox((0, 0), label, font=font)
        tw, th = tw+6, th+5
        for a, c in [(l, t), (right-tw, t), (l, bottom-th), (l, t-th), (right-tw, bottom-th)]:
            a, c = max(0, min(a, w-tw)), max(0, min(max(c, safe_top), h-th))
            tag = (a, c, a+tw, c+th)
            if not any(area(intersect(tag, prev)) for prev in used):
                break
        else:
            continue
        draw.rectangle(box, outline=palette[kind], width=2)
        used.append(tag)
        labels.append((label, native, box))
    for (label, _, _), tag in zip(labels, used):
        draw.rectangle(tag, fill=palette[label[0]])
        draw.text((tag[0]+3, tag[1]+1), label, font=font, fill="#071823")
    return labels


def draw_grid(image, region, full_size, *, subtle=False):
    """Draw a lightweight 0-1000 normalized coordinate grid (~2-5ms, no UI tree)."""
    x0, y0, x1, y1 = region
    fw, fh = full_size
    w, h = image.size
    if w < 32 or h < 32 or x1 <= x0 or y1 <= y0 or fw <= 0 or fh <= 0:
        return
    overlay = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    draw = ImageDraw.Draw(overlay)
    font = ImageFont.load_default(size=max(9, min(18, max(w, h) // (95 if subtle else 85))))
    line_color = (0, 200, 170, 72) if subtle else (0, 229, 189, 130)
    bg_color = (7, 24, 35, 160) if subtle else (7, 24, 35, 195)
    fg_color = (0, 229, 189, 230) if subtle else (0, 229, 189, 255)
    for step in range(100, 1000, 100):
        nx = round(step * (fw - 1) / 1000)
        if x0 < nx < x1:
            px = (nx - x0) * w // (x1 - x0)
            if subtle:
                for py0 in range(0, h, 16):
                    draw.line([(px, py0), (px, min(h - 1, py0 + 6))], fill=line_color, width=1)
            else:
                draw.line([(px, 0), (px, h - 1)], fill=line_color, width=1)
            label = str(step)
            _, _, tw, th = draw.textbbox((0, 0), label, font=font)
            lx = max(0, min(w - tw - 4, px - tw // 2 - 2))
            draw.rectangle((lx, 2, lx + tw + 4, th + 5), fill=bg_color)
            draw.text((lx + 2, 2), label, font=font, fill=fg_color)
        ny = round(step * (fh - 1) / 1000)
        if y0 < ny < y1:
            py = (ny - y0) * h // (y1 - y0)
            if subtle:
                for px0 in range(0, w, 16):
                    draw.line([(px0, py), (min(w - 1, px0 + 6), py)], fill=line_color, width=1)
            else:
                draw.line([(0, py), (w - 1, py)], fill=line_color, width=1)
            label = str(step)
            _, _, tw, th = draw.textbbox((0, 0), label, font=font)
            ly = max(0, min(h - th - 4, py - th // 2 - 2))
            draw.rectangle((2, ly, tw + 6, ly + th + 4), fill=bg_color)
            draw.text((4, ly + 1), label, font=font, fill=fg_color)
    composited = Image.alpha_composite(image.convert("RGBA"), overlay).convert("RGB")
    image.paste(composited)
