#!/usr/bin/env python3
"""Extract the first mesh in a 3MF object file to a binary STL (for timing tests).
usage: model_to_stl.py in.3mf "3D/Objects/x.model" out.stl"""
import re, struct, sys, zipfile
src, member, dst = sys.argv[1:4]
xml = zipfile.ZipFile(src).read(member).decode()
v = [tuple(map(float, m)) for m in re.findall(r'<vertex x="([^"]+)" y="([^"]+)" z="([^"]+)"', xml)]
t = [tuple(map(int, m)) for m in re.findall(r'<triangle v1="(\d+)" v2="(\d+)" v3="(\d+)"', xml)]
with open(dst, "wb") as f:
    f.write(b"\0" * 80 + struct.pack("<I", len(t)))
    for a, b, c in t:
        f.write(struct.pack("<12fH", 0, 0, 0, *v[a], *v[b], *v[c], 0))
print(len(v), "vertices", len(t), "triangles")
