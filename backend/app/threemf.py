"""Reading Bambu / Orca project 3MFs: palette, plates, filaments actually used, footprint."""
from __future__ import annotations

import json
import re
import zipfile
import xml.etree.ElementTree as ET
from dataclasses import dataclass, field
from pathlib import Path

from . import paint
from .colour import norm_hex

IDENT = [1.0, 0, 0, 0, 1.0, 0, 0, 0, 1.0, 0, 0, 0]
_PAINT_RE = re.compile(rb'(?:paint_color|slic3rpe:mmu_segmentation)="([0-9A-Fa-f]+)"')
_VERTEX_RE = re.compile(rb'<vertex x="([^"]+)" y="([^"]+)" z="([^"]+)"')

# Creator settings carried into the U1 process profile (decision: keep the creator's settings).
CREATOR_KEYS_EXACT = {
    "enable_support", "wall_loops", "top_shell_layers", "bottom_shell_layers", "top_shell_thickness",
    "bottom_shell_thickness", "sparse_infill_density", "sparse_infill_pattern", "print_sequence",
    "brim_type", "brim_width", "brim_object_gap", "ironing_type", "only_one_wall_top",
}
CREATOR_PREFIXES = ("support_", "tree_support_")
CREATOR_EXCLUDE = {"support_filament", "support_interface_filament"}


class NotAProject(Exception):
    """The file is not a 3MF project we can read."""


def affine(t: list[float], x: float, y: float, z: float) -> tuple[float, float, float]:
    """3MF transforms are 3x4, row-vector convention: p' = p * M + T."""
    return (x * t[0] + y * t[3] + z * t[6] + t[9],
            x * t[1] + y * t[4] + z * t[7] + t[10],
            x * t[2] + y * t[5] + z * t[8] + t[11])


@dataclass
class Analysis:
    name: str
    plates: int
    filaments_used: list[int]
    palette: list[dict]                    # [{index, colour, type}]
    size_mm: list[float]                   # plate footprint x, y and height z
    source_printer: str | None
    creator_layer_height: float | None
    creator_settings: dict[str, str] = field(default_factory=dict)
    printable_area_centre: tuple[float, float] = (128.0, 128.0)
    has_plate_image: bool = False
    plate_details: list[dict] = field(default_factory=list)   # one per non-empty plate, in plate order

    def used_palette(self) -> list[dict]:
        return [p for p in self.palette if p["index"] in self.filaments_used]

    def to_api(self) -> dict:
        return {
            "plates": self.plates,
            "size_mm": [round(v, 1) for v in self.size_mm],
            "source_printer": self.source_printer,
            "creator_layer_height": self.creator_layer_height,
            "filaments": self.used_palette(),
            "creator_settings": self.creator_settings,
            "plate_list": [self.plate_api(p) for p in self.plate_details],
        }

    def plate_api(self, p: dict) -> dict:
        cols = {x["index"]: x["colour"] for x in self.palette}
        return {"plate": p["plate"], "objects": p["names"], "instances": p["instances"],
                "filaments": p["filaments"], "colours": [cols.get(f, "#808080") for f in p["filaments"]],
                "size_mm": [round(v, 1) for v in p["size_mm"]]}


def _object_files(model_xml: str) -> dict[str, list[tuple[str, list[float]]]]:
    """object id -> [(mesh path, component transform)]."""
    out: dict[str, list[tuple[str, list[float]]]] = {}
    for m in re.finditer(r'<object id="(\d+)"[^>]*>(.*?)</object>', model_xml, re.S):
        comps = []
        for c in re.finditer(r"<component [^>]*/>", m.group(2)):
            pm = re.search(r'p:path="/?([^"]+)"', c.group(0))
            if not pm:
                continue
            tm = re.search(r'transform="([^"]+)"', c.group(0))
            comps.append((pm.group(1), list(map(float, tm.group(1).split())) if tm else IDENT))
        if not comps and "<mesh" in m.group(2):
            comps.append(("3D/3dmodel.model#" + m.group(1), IDENT))
        out[m.group(1)] = comps
    return out


def build_items(model_xml: str) -> list[tuple[str, list[float]]]:
    return [(oid, list(map(float, tr.split())))
            for oid, tr in re.findall(r'<item objectid="(\d+)"[^>]*transform="([^"]+)"', model_xml)]


def footprint(z: zipfile.ZipFile, model_xml: str | None = None,
              only: set[str] | None = None) -> tuple[float, float, float, float, float, float]:
    """(xmin, xmax, ymin, ymax, zmin, zmax) of every build item (or only those objects), after all transforms."""
    model_xml = model_xml or z.read("3D/3dmodel.model").decode("utf-8", "replace")
    objs = _object_files(model_xml)
    cache: dict[str, list[tuple[float, float, float]]] = {}
    xs: list[float] = []
    ys: list[float] = []
    zs: list[float] = []
    for oid, it in build_items(model_xml):
        if only is not None and oid not in only:
            continue
        for path, ct in objs.get(oid, []):
            if path not in cache:
                data = z.read(path.split("#")[0])
                cache[path] = [(float(a), float(b), float(c)) for a, b, c in _VERTEX_RE.findall(data)]
            for v in cache[path]:
                x, y, zz = affine(it, *affine(ct, *v))
                xs.append(x)
                ys.append(y)
                zs.append(zz)
    if not xs:
        return (0, 0, 0, 0, 0, 0)
    return min(xs), max(xs), min(ys), max(ys), min(zs), max(zs)


PLATE_META_IGNORE = {"plater_id", "plater_name", "locked", "thumbnail_file", "thumbnail_no_light_file", "top_file",
                     "pick_file", "gcode_file", "pattern_bbox_file", "filament_map_mode", "filament_maps",
                     "filament_volume_maps", "pattern_file"}


def plate_entries(model_settings: str) -> list[dict]:
    """[{plate, objects: [object ids], instances, settings}] for every plate, in file order."""
    root = ET.fromstring(model_settings)
    out = []
    for i, p in enumerate(root.findall("plate"), start=1):
        meta = {m.get("key"): m.get("value") for m in p.findall("metadata")}
        objs = []
        for mi in p.findall("model_instance"):
            for md in mi.findall("metadata"):
                if md.get("key") == "object_id":
                    objs.append(md.get("value"))
        pid = meta.get("plater_id")
        out.append({"plate": int(pid) if pid and pid.isdigit() else i, "objects": objs, "instances": len(objs),
                    "settings": {k: v for k, v in meta.items() if k not in PLATE_META_IGNORE and v not in (None, "")}})
    return out


def _plates(model_settings: str) -> list[list[str]]:
    return [p["objects"] for p in plate_entries(model_settings)]


def _object_names(model_settings: str) -> dict[str, str]:
    root = ET.fromstring(model_settings)
    out = {}
    for o in root.findall("object"):
        for md in o.findall("metadata"):
            if md.get("key") == "name":
                out[o.get("id")] = md.get("value")
                break
    return out


def _object_extruders(model_settings: str) -> dict[str, set[int]]:
    root = ET.fromstring(model_settings)
    out: dict[str, set[int]] = {}
    for o in root.findall("object"):
        fils: set[int] = set()
        for md in o.iter("metadata"):
            if md.get("key") == "extruder" and (md.get("value") or "").isdigit() and int(md.get("value")) > 0:
                fils.add(int(md.get("value")))
        out[o.get("id")] = fils or {1}
    return out


def _creator_settings(proj: dict) -> dict[str, str]:
    out = {}
    for k, v in proj.items():
        if k in CREATOR_EXCLUDE:
            continue
        if k in CREATOR_KEYS_EXACT or k.startswith(CREATOR_PREFIXES):
            if isinstance(v, (str, int, float)):
                out[k] = str(v)
            elif isinstance(v, list) and len(v) == 1 and isinstance(v[0], str):
                out[k] = v[0]
    return out


def analyse(path: Path, fallback_name: str = "model") -> Analysis:
    try:
        z = zipfile.ZipFile(path)
        names = set(z.namelist())
    except zipfile.BadZipFile as e:
        raise NotAProject("This file isn't a 3MF (not a ZIP archive).") from e
    if "3D/3dmodel.model" not in names:
        raise NotAProject("This file isn't a 3MF model (no 3D/3dmodel.model).")
    if "Metadata/project_settings.config" not in names:
        raise NotAProject("This 3MF has no project settings. Download the 3MF from MakerWorld, not an STL export.")

    proj = json.loads(z.read("Metadata/project_settings.config"))
    model_xml = z.read("3D/3dmodel.model").decode("utf-8", "replace")
    ms = z.read("Metadata/model_settings.config").decode("utf-8", "replace") if "Metadata/model_settings.config" in names else ""

    colours = proj.get("filament_colour") or ["#FFFFFF"]
    types = proj.get("filament_type") or ["PLA"] * len(colours)
    palette = [{"index": i + 1, "colour": norm_hex(c), "type": (types[i] if i < len(types) else "PLA")}
               for i, c in enumerate(colours)]

    plates = _plates(ms) if ms else [[oid for oid, _ in build_items(model_xml)]]
    plates_nonempty = [p for p in plates if p] or plates
    obj_ext = _object_extruders(ms) if ms else {}
    objs = _object_files(model_xml)

    paint_by_file: dict[str, set[int]] = {}
    fully_painted: set[str] = set()
    for n in names:
        if not (n.startswith("3D/") and n.endswith(".model")):
            continue
        data = z.read(n)
        found = _PAINT_RE.findall(data)
        if not found:
            continue
        st: set[int] = set()
        for f in found:
            st |= paint.states(f.decode())
        paint_by_file[n] = st - {0}
        tris = data.count(b"<triangle ")
        if tris and len(found) == tris and 0 not in st:
            fully_painted.add(n)

    def used_for(oids: list[str]) -> list[int]:
        used: set[int] = set()
        for oid in oids:
            files = [p.split("#")[0] for p, _ in objs.get(oid, [])]
            if not files or not all(f in fully_painted for f in files):
                used |= obj_ext.get(oid, {1})
            for f in files:
                used |= paint_by_file.get(f, set())
        return sorted({u for u in used if 1 <= u <= len(palette)} or {1})

    obj_names = _object_names(ms) if ms else {}
    entries = [e for e in (plate_entries(ms) if ms else []) if e["objects"]]
    if not entries:
        entries = [{"plate": 1, "objects": [oid for oid, _ in build_items(model_xml)], "instances": len(build_items(model_xml)),
                    "settings": {}}]
    details = []
    if len(entries) > 1:
        for e in entries:
            fx0, fx1, fy0, fy1, fz0, fz1 = footprint(z, model_xml, only=set(e["objects"]))
            details.append({**e, "names": [obj_names.get(o, f"object {o}") for o in e["objects"]],
                            "filaments": used_for(e["objects"]), "size_mm": [fx1 - fx0, fy1 - fy0, fz1 - fz0]})
    used = set(used_for(entries[0]["objects"]))

    x0, x1, y0, y1, z0, z1 = footprint(z, model_xml)
    area = proj.get("printable_area") or ["0x0", "256x256"]
    try:
        pts = [tuple(map(float, p.split("x"))) for p in area]
        centre = ((min(p[0] for p in pts) + max(p[0] for p in pts)) / 2,
                  (min(p[1] for p in pts) + max(p[1] for p in pts)) / 2)
    except ValueError:
        centre = (128.0, 128.0)

    lh = proj.get("layer_height")
    try:
        lh = float(lh) if lh is not None else None
    except (TypeError, ValueError):
        lh = None

    name = fallback_name
    t = re.search(r'<metadata name="Title">([^<]*)</metadata>', model_xml)
    if t and t.group(1).strip():
        name = t.group(1).strip()

    return Analysis(
        name=name,
        plates=len(plates_nonempty),
        filaments_used=sorted(used),
        palette=palette,
        size_mm=[x1 - x0, y1 - y0, z1 - z0],
        source_printer=proj.get("printer_model") or proj.get("printer_settings_id"),
        creator_layer_height=lh,
        creator_settings=_creator_settings(proj),
        printable_area_centre=centre,
        has_plate_image="Metadata/plate_1.png" in z.namelist(),
        plate_details=details,
    )
