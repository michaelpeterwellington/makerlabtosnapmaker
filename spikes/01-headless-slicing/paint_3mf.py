#!/usr/bin/env python3
"""Synthetic test fixture: add whole-triangle colour painting (the `paint_color`
attribute that Bambu Studio / Orca write for MMU painting) to every object mesh in a
3MF. Triangles whose centroid X is above the mesh's mid X get filament 2; the rest
keep the object's base filament.

Encoding (PrusaSlicer/Bambu TriangleSelector, leaf triangle, no subdivision):
state 1 -> "4", state 2 -> "8", state 3+ -> "0C" + ... ; we only need state 2.

usage: paint_3mf.py in.3mf out.3mf
"""
import re, sys, zipfile

def paint(model_xml: str) -> str:
    verts = [tuple(map(float, m)) for m in re.findall(
        r'<vertex x="([^"]+)" y="([^"]+)" z="([^"]+)"', model_xml)]
    if not verts:
        return model_xml
    xs = [v[0] for v in verts]
    mid = (min(xs) + max(xs)) / 2
    def sub(m):
        tag = m.group(0)
        v1, v2, v3 = (int(x) for x in re.findall(r'v[123]="(\d+)"', tag))
        cx = (verts[v1][0] + verts[v2][0] + verts[v3][0]) / 3
        if cx > mid and "paint_color" not in tag:
            tag = tag.replace("/>", ' paint_color="8"/>')
        return tag
    return re.sub(r"<triangle [^>]*/>", sub, model_xml)

def main(src, dst):
    with zipfile.ZipFile(src) as zin, zipfile.ZipFile(dst, "w", zipfile.ZIP_DEFLATED) as zout:
        for item in zin.infolist():
            data = zin.read(item.filename)
            if item.filename.startswith("3D/Objects/") and item.filename.endswith(".model"):
                txt = paint(data.decode("utf-8"))
                print(item.filename, "painted triangles:", txt.count('paint_color="8"'))
                data = txt.encode("utf-8")
            zout.writestr(item, data)

if __name__ == "__main__":
    main(*sys.argv[1:3])
