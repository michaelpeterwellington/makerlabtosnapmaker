#!/usr/bin/env python3
"""Insert PrusaSlicer-style PNG thumbnail blocks into G-code, built from the plate
image a Bambu/Orca 3MF already carries (Metadata/plate_<n>.png). The headless CLI
cannot render thumbnails itself (no GL context), and the U1's Moonraker only parses
'; thumbnail begin WxH LEN' blocks. Sizes match the U1 machine profile.
usage: inject_thumbnails.py model.3mf plate_no in.gcode out.gcode"""
import base64, io, sys, zipfile
from PIL import Image

SIZES = [(48, 48), (300, 300)]

def block(png_bytes, w, h):
    b64 = base64.b64encode(png_bytes).decode()
    lines = [f"; thumbnail begin {w}x{h} {len(b64)}"]
    lines += ["; " + b64[i:i + 78] for i in range(0, len(b64), 78)]
    lines.append("; thumbnail end")
    return "\n".join(lines) + "\n;\n"

def main(src3mf, plate, gin, gout):
    img = Image.open(io.BytesIO(zipfile.ZipFile(src3mf).read(f"Metadata/plate_{plate}.png"))).convert("RGBA")
    out = []
    for w, h in SIZES:
        im = img.copy(); im.thumbnail((w, h))
        canvas = Image.new("RGBA", (w, h), (0, 0, 0, 0)); canvas.paste(im, ((w - im.width) // 2, (h - im.height) // 2))
        buf = io.BytesIO(); canvas.save(buf, "PNG", optimize=True)
        out.append(block(buf.getvalue(), w, h))
    thumbs = "\n; THUMBNAIL_BLOCK_START\n" + "".join(out) + "; THUMBNAIL_BLOCK_END\n"
    g = open(gin, encoding="utf-8").read()
    marker = "; HEADER_BLOCK_END\n"
    g = g.replace(marker, marker + thumbs, 1) if marker in g else thumbs + g
    open(gout, "w", encoding="utf-8").write(g)
    print("injected", [s for s in SIZES])

if __name__ == "__main__":
    main(*sys.argv[1:5])
