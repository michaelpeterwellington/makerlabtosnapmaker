"""Turning the printer state the app forwards (raw Moonraker objects) into toolheads."""
from __future__ import annotations

import re
from dataclasses import dataclass

from .colour import norm_hex


@dataclass(frozen=True)
class Head:
    index: int                 # physical toolhead 0..3
    present: bool
    vendor: str
    type: str                  # main type as the printer reports it, e.g. PLA, PETG
    sub_type: str              # e.g. Basic, Matte, HF; "" when none
    colour: str                # #RRGGBB
    nozzle: float
    material: str              # normalised for matching, e.g. PLA, PETG, PLA-CF

    def label(self) -> str:
        parts = [self.vendor if self.vendor and self.vendor != "Generic" else "", self.type, self.sub_type]
        return " ".join(p for p in parts if p) or "empty"


def norm_material(t: str | None, sub: str | None = None) -> str:
    """Normalise filament type names from Bambu projects and the U1 to comparable materials.

    'PLA', 'PLA Basic', 'PLA+' -> PLA; 'PETG-HF', 'PETG HF' -> PETG; 'PLA-CF' stays PLA-CF;
    Bambu 'PLA-S' / 'Support For PLA' -> SUPPORT-PLA.
    """
    s = (t or "PLA").upper().replace("_", "-").strip()
    sub_u = (sub or "").upper()
    if "SUPPORT" in s or s in ("PLA-S", "S-PLA") or sub_u == "SUPPORT":
        return "SUPPORT-" + ("PETG" if "PETG" in s else "PLA")
    s = re.sub(r"\s+", "-", s)
    s = s.replace("PLA+", "PLA")
    fibre = ""
    for f in ("-CF", "-GF"):
        if f in s or (sub_u and f[1:] in sub_u):
            fibre = f
    base = re.split(r"[-\s]", s)[0]
    if base.startswith("PETG") or base.startswith("PCTG"):
        base = base[:4]
    if base.startswith("TPU") or base.startswith("TPE") or base.startswith("PEBA"):
        base = "TPU"
    return base + fibre


def _arr(d: dict, key: str, n: int, default):
    v = d.get(key)
    if not isinstance(v, list):
        return [default] * n
    return (v + [default] * n)[:n]


def parse_printer(state: dict) -> list[Head]:
    ptc = state.get("print_task_config") or {}
    ex = state.get("extruders") or []
    vendors = _arr(ptc, "filament_vendor", 4, "NONE")
    types = _arr(ptc, "filament_type", 4, "NONE")
    subs = _arr(ptc, "filament_sub_type", 4, "NONE")
    rgba = _arr(ptc, "filament_color_rgba", 4, None)
    legacy = _arr(ptc, "filament_color", 4, None)
    exist = ptc.get("filament_exist")
    heads = []
    for i in range(4):
        t = str(types[i] or "NONE")
        present = (bool(exist[i]) if isinstance(exist, list) and i < len(exist) else t != "NONE") and t != "NONE"
        if rgba[i]:
            colour = norm_hex(str(rgba[i])[:6])
        elif isinstance(legacy[i], int):
            colour = "#%06X" % (legacy[i] & 0xFFFFFF)
        else:
            colour = "#FFFFFF"
        sub = str(subs[i] or "")
        sub = "" if sub.upper() == "NONE" else sub
        vendor = str(vendors[i] or "")
        vendor = "" if vendor.upper() == "NONE" else vendor
        e = ex[i] if i < len(ex) and isinstance(ex[i], dict) else {}
        try:
            nozzle = float(e.get("nozzle_diameter", 0.4))
        except (TypeError, ValueError):
            nozzle = 0.4
        heads.append(Head(i, present, vendor, t if present else "", sub if present else "",
                          colour, nozzle, norm_material(t, sub) if present else ""))
    return heads


def snapshot(heads: list[Head], used: list[int]) -> list[dict]:
    return [{"toolhead": h.index, "type": h.type, "colour": h.colour} for h in heads if h.index in used]
