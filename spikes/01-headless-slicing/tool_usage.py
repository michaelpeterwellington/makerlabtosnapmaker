#!/usr/bin/env python3
"""Count extrusion moves per (object, tool) in a Klipper G-code file, using
EXCLUDE_OBJECT_START/END markers and T<n> tool changes. Proves which toolhead
printed which object (or painted region of an object)."""
import collections, re, sys
tool, obj = None, None
counts = collections.Counter()
for line in open(sys.argv[1], encoding="utf-8", errors="replace"):
    if re.match(r"^T\d+\s*$", line):
        tool = line.strip()
    elif line.startswith("EXCLUDE_OBJECT_START"):
        obj = line.split("NAME=")[1].strip()
    elif line.startswith("EXCLUDE_OBJECT_END"):
        obj = None
    elif obj and line.startswith("G1") and " E" in line and not re.search(r" E-", line):
        counts[(obj, tool)] += 1
for (o, t), n in sorted(counts.items()):
    print(f"{o:45s} {t}: {n} extrusion moves")
