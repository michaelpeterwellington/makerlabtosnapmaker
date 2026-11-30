#!/usr/bin/env python3
"""Fallback preview when a 3MF's Metadata/plate_N.png is missing or blank (seen in files
from MakerWorld's Parametric Model Maker). Draws a top-down view of every build item,
faces coloured by painted filament (or the object's filament), lower faces first, with
simple shading. Not pretty, but recognisable on the U1 screen and in the app.
usage: render_preview.py model.3mf out.png [size]"""
import io, json, re, sys, zipfile
from PIL import Image, ImageDraw

def first_state(s):
    """Filament state of the first leaf in a TriangleSelector string (good enough for a preview)."""
    for c in reversed(s):
        n = int(c, 16)
        if n & 0b11:
            continue  # split node, descend
        st = n >> 2
        return st if st != 3 else None
    return 0

def affine(t, p):
    x, y, z = p
    return (x*t[0]+y*t[3]+z*t[6]+t[9], x*t[1]+y*t[4]+z*t[7]+t[10], x*t[2]+y*t[5]+z*t[8]+t[11])

def is_blank(png):
    im = Image.open(io.BytesIO(png)).convert("RGB")
    return len(im.getcolors(1 << 16) or [0, 0]) <= 2

def render(path, out, size=512):
    z = zipfile.ZipFile(path)
    proj = json.loads(z.read("Metadata/project_settings.config"))
    colours = [c[:7] for c in proj.get("filament_colour", ["#808080"])]
    ms = z.read("Metadata/model_settings.config").decode() if "Metadata/model_settings.config" in z.namelist() else ""
    obj_ext = {m.group(1): int(m.group(2)) for m in re.finditer(r'<object id="(\d+)">\s*<metadata key="name"[^>]*/>\s*<metadata key="extruder" value="(\d+)"', ms)}
    model = z.read("3D/3dmodel.model").decode()
    ident = [1,0,0,0,1,0,0,0,1,0,0,0]
    tris = []
    for oid, itr in re.findall(r'<item objectid="(\d+)"[^>]*transform="([^"]+)"', model):
        it = list(map(float, itr.split()))
        obj = re.search(rf'<object id="{oid}"[^>]*>(.*?)</object>', model, re.S).group(1)
        base = obj_ext.get(oid, 1)
        for comp in re.finditer(r'<component [^>]*/>', obj):
            cp = re.search(r'p:path="/?([^"]+)"', comp.group(0)).group(1)
            ct = re.search(r'transform="([^"]+)"', comp.group(0))
            ct = list(map(float, ct.group(1).split())) if ct else ident
            sub = z.read(cp).decode()
            v = [affine(it, affine(ct, tuple(map(float, m)))) for m in re.findall(r'<vertex x="([^"]+)" y="([^"]+)" z="([^"]+)"', sub)]
            for m in re.finditer(r'<triangle v1="(\d+)" v2="(\d+)" v3="(\d+)"([^>]*)/>', sub):
                a, b, c = (v[int(m.group(i))] for i in (1, 2, 3))
                pc = re.search(r'paint_color="([0-9A-Fa-f]+)"', m.group(4))
                st = first_state(pc.group(1)) if pc else 0
                fil = st if st else base
                nz = ((b[0]-a[0])*(c[1]-a[1]) - (b[1]-a[1])*(c[0]-a[0]))
                if nz <= 0:
                    continue  # facing down or edge-on from above
                tris.append((max(a[2], b[2], c[2]), (a, b, c), fil))
    xs = [p[0] for _, t, _ in tris for p in t]; ys = [p[1] for _, t, _ in tris for p in t]
    x0, x1, y0, y1 = min(xs), max(xs), min(ys), max(ys)
    sc = (size * 0.9) / max(x1 - x0, y1 - y0)
    ox, oy = (size - (x1 - x0) * sc) / 2, (size - (y1 - y0) * sc) / 2
    zmax = max(t[0] for t in tris) or 1
    im = Image.new("RGBA", (size, size), (0, 0, 0, 0)); d = ImageDraw.Draw(im)
    for zt, (a, b, c), fil in sorted(tris, key=lambda t: t[0]):
        col = colours[(fil - 1) % len(colours)].lstrip("#")
        r, g, bl = (int(col[i:i+2], 16) for i in (0, 2, 4))
        k = 0.7 + 0.3 * (zt / zmax)
        pts = [(ox + (p[0] - x0) * sc, size - (oy + (p[1] - y0) * sc)) for p in (a, b, c)]
        d.polygon(pts, fill=(int(r*k), int(g*k), int(bl*k), 255))
    im.save(out)
    print(f"rendered {len(tris)} upward faces -> {out}")

if __name__ == "__main__":
    render(sys.argv[1], sys.argv[2], int(sys.argv[3]) if len(sys.argv) > 3 else 512)
