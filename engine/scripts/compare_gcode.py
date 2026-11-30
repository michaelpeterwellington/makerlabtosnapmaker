#!/usr/bin/env python3
"""Compare two G-code files from the same slicer version: desktop CLI vs phone engine.

Bit-identical output is not expected: the phone build uses LLVM libc++ and Bionic libm, the Linux
desktop build libstdc++ and glibc, so equal-key sort orders, hash-map iteration and the last bits
of sin/atan2 differ, and path planning makes slightly different choices (desktop Orca on macOS vs
Linux differs the same way). What must match is everything that makes it the same print:

  1. the slicer settings block at the end of the file (every "; key = value")
  2. start and end G-code (everything before the first and after the last layer change)
  3. per layer: Z height, which tools print, which feature types, tool-change sequence
  4. per layer and per tool: extruded filament within TOL_LAYER; whole print within TOL_TOTAL

Exit code 0 when all checks pass, 1 otherwise.

  compare_gcode.py desktop.gcode phone.gcode
"""
from __future__ import annotations

import re
import sys
from dataclasses import dataclass, field

TOL_TOTAL = 0.01   # 1 % of total filament per tool
TOL_LAYER = 0.05   # 5 % of a layer's filament per tool, or FLOOR_MM, whichever is larger
FLOOR_MM = 5.0     # ~0.015 g: a region printed just before vs after a tool change
VOLATILE = re.compile(r"(\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}:\d{2})|( at \d{2}:\d{2}:\d{2})|(/data/[^\s;]*)|(/tmp/[^\s;]*)")
CONFIG_IGNORE = {"filament_settings_id", "print_settings_id", "printer_settings_id"}


@dataclass
class Layer:
    z: str = ""
    tools: list = field(default_factory=list)      # tool-change sequence within the layer
    types: set = field(default_factory=set)
    extr: dict = field(default_factory=dict)        # tool -> mm


@dataclass
class GFile:
    start: list = field(default_factory=list)
    end: list = field(default_factory=list)
    layers: list = field(default_factory=list)
    config: dict = field(default_factory=dict)
    totals: dict = field(default_factory=dict)
    time: str | None = None
    changes: int = 0


def load(path: str) -> GFile:
    g = GFile()
    in_thumb = in_config = False
    tool, e_abs, cur = 0, False, None
    with open(path, encoding="utf-8", errors="replace") as fh:
        for raw in fh:
            line = raw.rstrip("\n").rstrip()
            if line.startswith("; THUMBNAIL_BLOCK_START") or line.startswith("; thumbnail begin"):
                in_thumb = True
            if in_thumb:
                if line.startswith("; THUMBNAIL_BLOCK_END") or line.startswith("; thumbnail end"):
                    in_thumb = False
                continue
            if not line or line == ";" or line.startswith("; THUMBNAIL_BLOCK"):
                continue   # blank lines and the bare ';' separators the backend's thumbnail injection adds
            if line.startswith("; CONFIG_BLOCK_START"):
                in_config = True; continue
            if line.startswith("; CONFIG_BLOCK_END"):
                in_config = False; continue
            if in_config:
                k, _, v = line[2:].partition(" = ")
                if k not in CONFIG_IGNORE:
                    g.config[k] = VOLATILE.sub("<v>", v)
                continue
            if "estimated printing time (normal mode)" in line:
                g.time = line.split("=", 1)[-1].strip()
            if line.startswith(";LAYER_CHANGE"):
                cur = Layer(); g.layers.append(cur); g.end = []
                continue
            if cur is not None and line.startswith(";Z:"):
                cur.z = line[3:]
            if cur is not None and line.startswith(";TYPE:"):
                cur.types.add(line[6:])
            m = re.match(r"^T(\d+)\b", line)
            if m:
                tool = int(m.group(1)); g.changes += 1
                if cur is not None:
                    cur.tools.append(tool)
            if line.startswith("M82"):
                e_abs = True
            elif line.startswith("M83"):
                e_abs = False
            m = re.match(r"^G[0123]\b.*\bE(-?[\d.]+)", line)
            if m and not e_abs:
                e = float(m.group(1))
                g.totals[tool] = g.totals.get(tool, 0.0) + e
                if cur is not None:
                    cur.extr[tool] = cur.extr.get(tool, 0.0) + e
            norm = VOLATILE.sub("<v>", line)
            if cur is None:
                if not line.startswith("M73"):
                    g.start.append(norm)
            elif not line.startswith("M73") and not line.startswith(";"):
                g.end.append(norm)
    # "end" collected motion after the last layer change: keep only the part after the last
    # extrusion-free stretch is too fuzzy; compare the final 60 non-comment lines instead.
    g.end = g.end[-60:]
    return g


def main() -> int:
    a, b = load(sys.argv[1]), load(sys.argv[2])
    ok = True

    def check(cond: bool, msg: str) -> None:
        nonlocal ok
        print(f"   {'ok  ' if cond else 'FAIL'} {msg}")
        ok &= cond

    cfg_diff = sorted(k for k in set(a.config) | set(b.config) if a.config.get(k) != b.config.get(k))
    check(not cfg_diff, f"settings block identical ({len(a.config)} keys)" +
          (f"; differ: {', '.join(cfg_diff[:8])}" if cfg_diff else ""))
    sd = next((i for i, (x, y) in enumerate(zip(a.start, b.start)) if x != y), None)
    check(sd is None and len(a.start) == len(b.start),
          f"start sequence identical ({len(a.start)} lines)" +
          (f"; first diff: {a.start[sd]!r} vs {b.start[sd]!r}" if sd is not None else ""))
    check(a.end == b.end, "end sequence identical (last 60 commands)")
    check(len(a.layers) == len(b.layers), f"layer count {len(a.layers)} vs {len(b.layers)}")
    bad_struct, bad_extr, worst = [], [], 0.0
    for i, (la, lb) in enumerate(zip(a.layers, b.layers)):
        if la.z != lb.z or la.tools != lb.tools or la.types != lb.types or set(la.extr) != set(lb.extr):
            bad_struct.append(i)
        for t in set(la.extr) | set(lb.extr):
            x, y = la.extr.get(t, 0.0), lb.extr.get(t, 0.0)
            dev = abs(x - y)
            if dev > max(FLOOR_MM, TOL_LAYER * max(abs(x), abs(y))):
                bad_extr.append(i)
            if max(abs(x), abs(y)) > 2.0:
                worst = max(worst, dev / max(abs(x), abs(y)))
    check(not bad_struct, "every layer: same Z, tool sequence, feature types" +
          (f"; differs on layers {bad_struct[:10]}" if bad_struct else ""))
    check(not bad_extr, f"every layer: filament per tool within {TOL_LAYER:.0%} (worst {worst:.2%})" +
          (f"; outside on layers {sorted(set(bad_extr))[:10]}" if bad_extr else ""))
    check(a.changes == b.changes, f"tool changes {a.changes} vs {b.changes}")
    for t in sorted(set(a.totals) | set(b.totals)):
        x, y = a.totals.get(t, 0.0), b.totals.get(t, 0.0)
        check(abs(x - y) <= TOL_TOTAL * max(abs(x), abs(y), 1.0),
              f"T{t} filament {x:.1f} mm vs {y:.1f} mm ({(y - x) / max(abs(x), 1.0):+.2%})")
    print(f"   info estimated time {a.time} vs {b.time}")
    print(f"   {'EQUIVALENT' if ok else 'NOT EQUIVALENT'}")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
