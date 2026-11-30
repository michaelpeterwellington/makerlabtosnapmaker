#!/usr/bin/env python3
"""Set filament_colour (and the other per-filament colour arrays) in a 3MF's
Metadata/project_settings.config. The CLI derives the project's filament count from
filament_colour, so this array must have one entry per toolhead in use.
usage: set_colours.py in.3mf out.3mf "#RRGGBB" ["#RRGGBB" ...]"""
import json, sys, zipfile
src, dst, colours = sys.argv[1], sys.argv[2], sys.argv[3:]
with zipfile.ZipFile(src) as zin, zipfile.ZipFile(dst, "w", zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        data = zin.read(item.filename)
        if item.filename == "Metadata/project_settings.config":
            cfg = json.loads(data)
            cfg["filament_colour"] = colours
            cfg["filament_multi_colors"] = colours
            cfg["filament_colour_mode"] = ["0"] * len(colours)
            data = json.dumps(cfg, indent=4).encode()
        zout.writestr(item, data)
