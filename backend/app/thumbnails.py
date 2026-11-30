"""Previews: the CLI can't render thumbnails headless, so we build them ourselves.

Source: the 3MF's own Metadata/plate_1.png. If that is missing or blank (files from MakerWorld's
Parametric Model Maker), draw a top-down view from the mesh, faces coloured by filament.
"""
from __future__ import annotations

import base64
import io
import re
import zipfile
from pathlib import Path

from PIL import Image, ImageDraw

from .threemf import IDENT, _object_files, affine, build_items

SIZES = [(48, 48), (300, 300)]


def is_blank(png: bytes) -> bool:
    try:
        im = Image.open(io.BytesIO(png)).convert("RGB")
    except Exception:
        return True
    colours = im.getcolors(1 << 16)
    return colours is not None and len(colours) <= 2


def _first_state(s: str) -> int:
    for c in reversed(s):
        n = int(c, 16)
        if n & 0b11:
            continue
        st = n >> 2
        return st if st != 3 else 0
    return 0


def render_top(z: zipfile.ZipFile, colours: list[str], size: int = 300, max_faces: int = 400_000) -> Image.Image:
    model = z.read("3D/3dmodel.model").decode("utf-8", "replace")
    ms = z.read("Metadata/model_settings.config").decode("utf-8", "replace") if "Metadata/model_settings.config" in z.namelist() else ""
    obj_ext = {m.group(1): int(m.group(2)) for m in re.finditer(
        r'<object id="(\d+)">\s*<metadata key="name"[^>]*/>\s*<metadata key="extruder" value="(\d+)"', ms)}
    objs = _object_files(model)
    tris = []
    for oid, it in build_items(model):
        base = obj_ext.get(oid, 1)
        for path, ct in objs.get(oid, []):
            sub = z.read(path.split("#")[0]).decode("utf-8", "replace")
            v = [affine(it, *affine(ct, *map(float, m))) for m in
                 re.findall(r'<vertex x="([^"]+)" y="([^"]+)" z="([^"]+)"', sub)]
            for m in re.finditer(r'<triangle v1="(\d+)" v2="(\d+)" v3="(\d+)"([^>]*)/>', sub):
                a, b, c = v[int(m.group(1))], v[int(m.group(2))], v[int(m.group(3))]
                if (b[0] - a[0]) * (c[1] - a[1]) - (b[1] - a[1]) * (c[0] - a[0]) <= 0:
                    continue
                pc = re.search(r'paint_color="([0-9A-Fa-f]+)"', m.group(4))
                st = _first_state(pc.group(1)) if pc else 0
                tris.append((max(a[2], b[2], c[2]), a, b, c, st or base))
                if len(tris) >= max_faces:
                    break
    im = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    if not tris:
        return im
    xs = [p[0] for t in tris for p in t[1:4]]
    ys = [p[1] for t in tris for p in t[1:4]]
    x0, x1, y0, y1 = min(xs), max(xs), min(ys), max(ys)
    sc = size * 0.9 / max(x1 - x0, y1 - y0, 1e-6)
    ox, oy = (size - (x1 - x0) * sc) / 2, (size - (y1 - y0) * sc) / 2
    zmax = max(t[0] for t in tris) or 1
    d = ImageDraw.Draw(im)
    for zt, a, b, c, fil in sorted(tris, key=lambda t: t[0]):
        col = colours[(fil - 1) % len(colours)].lstrip("#") if colours else "808080"
        r, g, bl = (int(col[i:i + 2], 16) for i in (0, 2, 4))
        k = 0.7 + 0.3 * (zt / zmax)
        d.polygon([(ox + (p[0] - x0) * sc, size - (oy + (p[1] - y0) * sc)) for p in (a, b, c)],
                  fill=(int(r * k), int(g * k), int(bl * k), 255))
    return im


def make_preview(src_3mf: Path, render_from: Path, colours: list[str]) -> Image.Image:
    """300x300 RGBA preview. Uses the plate image unless it's missing or blank."""
    z = zipfile.ZipFile(src_3mf)
    png = z.read("Metadata/plate_1.png") if "Metadata/plate_1.png" in z.namelist() else None
    if png and not is_blank(png):
        img = Image.open(io.BytesIO(png)).convert("RGBA")
        # Bambu plate images show the whole plate with the model small in the middle: crop to the
        # model (non-transparent pixels) plus a margin so the preview is readable at 48 px.
        bbox = img.getchannel("A").point(lambda a: 255 if a > 8 else 0).getbbox()
        if bbox and bbox != (0, 0, img.width, img.height):
            x0, y0, x1, y1 = bbox
            m = int(max(x1 - x0, y1 - y0) * 0.08)
            img = img.crop((max(0, x0 - m), max(0, y0 - m), min(img.width, x1 + m), min(img.height, y1 + m)))
            if max(img.size) < 300:
                s = 300 / max(img.size)
                img = img.resize((max(1, round(img.width * s)), max(1, round(img.height * s))), Image.LANCZOS)
    else:
        img = render_top(zipfile.ZipFile(render_from), colours)
    img.thumbnail((300, 300))
    canvas = Image.new("RGBA", (300, 300), (0, 0, 0, 0))
    canvas.paste(img, ((300 - img.width) // 2, (300 - img.height) // 2))
    return canvas


def collage(paths: list[Path], size: int = 300) -> Image.Image:
    """Previews of several plates side by side (for a combined print, whose final arrangement the
    CLI decides), in a grid that fills a size x size square."""
    imgs = [Image.open(p).convert("RGBA") for p in paths] or [Image.new("RGBA", (size, size), (0, 0, 0, 0))]
    cols = 1 if len(imgs) == 1 else 2 if len(imgs) <= 4 else 3
    rows = -(-len(imgs) // cols)
    cell = size // max(cols, rows)
    canvas = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    ox, oy = (size - cols * cell) // 2, (size - rows * cell) // 2
    for i, im in enumerate(imgs):
        im = im.copy()
        im.thumbnail((cell - 6, cell - 6))
        r, c = divmod(i, cols)
        canvas.paste(im, (ox + c * cell + (cell - im.width) // 2, oy + r * cell + (cell - im.height) // 2), im)
    return canvas


def _block(png: bytes, w: int, h: int) -> str:
    b64 = base64.b64encode(png).decode()
    lines = [f"; thumbnail begin {w}x{h} {len(b64)}"] + ["; " + b64[i:i + 78] for i in range(0, len(b64), 78)]
    return "\n".join(lines) + "\n; thumbnail end\n;\n"


def inject(gcode: Path, preview: Image.Image) -> None:
    """Insert PNG thumbnail blocks after '; HEADER_BLOCK_END' (streamed; G-code can be 40 MB)."""
    blocks = []
    for w, h in SIZES:
        im = preview.copy()
        im.thumbnail((w, h))
        canvas = Image.new("RGBA", (w, h), (0, 0, 0, 0))
        canvas.paste(im, ((w - im.width) // 2, (h - im.height) // 2))
        buf = io.BytesIO()
        canvas.save(buf, "PNG", optimize=True)
        blocks.append(_block(buf.getvalue(), w, h))
    thumbs = "\n; THUMBNAIL_BLOCK_START\n" + "".join(blocks) + "; THUMBNAIL_BLOCK_END\n"
    tmp = gcode.with_suffix(".tmp")
    done = False
    with gcode.open("r", encoding="utf-8", errors="replace") as src, tmp.open("w", encoding="utf-8") as dst:
        for line in src:
            dst.write(line)
            if not done and line.startswith("; HEADER_BLOCK_END"):
                dst.write(thumbs)
                done = True
    if not done:
        content = tmp.read_text(encoding="utf-8")
        tmp.write_text(thumbs + content, encoding="utf-8")
    tmp.replace(gcode)
