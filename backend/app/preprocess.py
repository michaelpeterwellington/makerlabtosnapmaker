"""Rewrite a Bambu/MakerWorld project so the Snapmaker Orca CLI slices it for the U1.

After this, filament k of the project prints on physical toolhead k-1 (always 4 filaments), so
the printer's map_table is the identity. See spikes/02-conversion for how each step was proved.
"""
from __future__ import annotations

import json
import re
import zipfile
from pathlib import Path

from . import paint
from .threemf import _object_files, affine, build_items

FEATURE_KEYS = ["wall_filament", "sparse_infill_filament", "solid_infill_filament",
                "support_filament", "support_interface_filament"]
STRIP = re.compile(r"^Metadata/(plate_\d+\.gcode(\.md5)?|_rels/.*|process_settings_\d+\.config|"
                   r"filament_settings_\d+\.config|plate_\d+\.json)$")
N_TOOLS = 4


def _fit_items(model_xml: str, z: zipfile.ZipFile, scale: float, src_centre: tuple[float, float]) -> str:
    """Scale build items about the plate's centre and re-centre on the SOURCE bed centre.

    When the bed size changes, the CLI itself shifts plates by (new centre - old centre), so
    centring on the source bed's centre lands the model in the middle of the U1 bed.
    """
    objs = _object_files(model_xml)
    xs, ys = [], []
    vcache: dict[str, list] = {}
    for oid, it in build_items(model_xml):
        for path, ct in objs.get(oid, []):
            if path not in vcache:
                data = z.read(path.split("#")[0]).decode("utf-8", "replace")
                vcache[path] = [tuple(map(float, v)) for v in
                                re.findall(r'<vertex x="([^"]+)" y="([^"]+)" z="([^"]+)"', data)]
            for v in vcache[path]:
                x, y, _ = affine(it, *affine(ct, *v))
                xs.append(x)
                ys.append(y)
    if not xs:
        return model_xml
    cx, cy = (min(xs) + max(xs)) / 2, (min(ys) + max(ys)) / 2

    def fix(mo: re.Match) -> str:
        t = list(map(float, mo.group(2).split()))
        for i in range(9):
            t[i] *= scale
        t[9] = (t[9] - cx) * scale + src_centre[0]
        t[10] = (t[10] - cy) * scale + src_centre[1]
        t[11] *= scale
        return mo.group(0).replace(mo.group(2), " ".join(f"{v:.6g}" for v in t))

    return re.sub(r'<item objectid="(\d+)"[^>]*transform="([^"]+)"', fix, model_xml)


def preprocess(src: Path, dst: Path, mapping: dict[int, int], head_colours: list[str],
               filament_preset_names: list[str], scale: float = 1.0,
               src_centre: tuple[float, float] = (128.0, 128.0)) -> list[str]:
    """mapping: project filament index (1-based) -> physical toolhead (0-based).

    Returns a human-readable report of what was changed (for the job log).
    """
    report: list[str] = []
    zin = zipfile.ZipFile(src)
    proj = json.loads(zin.read("Metadata/project_settings.config"))
    n_old = len(proj.get("filament_colour") or [1])
    fmap = {old: t + 1 for old, t in mapping.items()}          # old index -> new index (1..4)
    for old in range(1, n_old + 1):
        fmap.setdefault(old, 1)                                    # unused filaments -> T0 (never printed)
    first_old_for_new = {}
    for old, new in sorted(fmap.items()):
        if old in mapping:
            first_old_for_new.setdefault(new, old)
    report.append(f"filament map (project -> toolhead): {', '.join(f'{o}->T{n - 1}' for o, n in sorted(fmap.items()) if o in mapping)}")

    for k, v in list(proj.items()):
        if isinstance(v, list) and len(v) == n_old and k != "different_settings_to_system":
            proj[k] = [v[first_old_for_new.get(i, 1) - 1] for i in range(1, N_TOOLS + 1)]
    proj["filament_colour"] = list(head_colours[:N_TOOLS])
    proj["filament_multi_colors"] = list(head_colours[:N_TOOLS])
    proj["filament_colour_mode"] = ["0"] * N_TOOLS
    proj["filament_settings_id"] = list(filament_preset_names[:N_TOOLS])
    cat = proj.get("filament_adhesiveness_category") or []
    proj["filament_adhesiveness_category"] = (list(cat) + ["100"] * N_TOOLS)[:N_TOOLS]
    for k in FEATURE_KEYS:
        v = str(proj.get(k, "1"))
        proj[k] = str(fmap.get(int(v), 1)) if v.isdigit() and int(v) > 0 else "1"
    proj.pop("upward_compatible_machine", None)
    dsts = proj.get("different_settings_to_system") or []
    proj["different_settings_to_system"] = (list(dsts) + [""] * (N_TOOLS + 2))[: N_TOOLS + 2]
    report.append("fixed feature-filament keys of 0, padded per-filament arrays to 4, dropped upward_compatible_machine")

    identity = all(fmap.get(i) == i for i in range(1, n_old + 1))
    stripped = []
    with zipfile.ZipFile(dst, "w", zipfile.ZIP_DEFLATED) as zout:
        for it in zin.infolist():
            name = it.filename
            if STRIP.match(name):
                stripped.append(name)
                continue
            data = zin.read(name)
            if name == "Metadata/project_settings.config":
                data = json.dumps(proj, indent=4).encode()
            elif name == "Metadata/model_settings.config":
                txt = data.decode("utf-8", "replace")

                def md(mo: re.Match) -> str:
                    key, val = mo.group(1), mo.group(2)
                    if key == "extruder" and val.isdigit() and int(val) > 0:
                        val = str(fmap.get(int(val), 1))
                    elif key in FEATURE_KEYS and val.isdigit():
                        val = str(fmap.get(int(val), 1)) if int(val) > 0 else "1"
                    return f'<metadata key="{key}" value="{val}"/>'

                txt = re.sub(r'<metadata key="([^"]+)" value="([^"]*)"/>', md, txt)
                txt = re.sub(r'(key="filament_maps" value=")[^"]*', lambda mo: mo.group(1) + " ".join(["1"] * N_TOOLS), txt)
                data = txt.encode()
            elif name == "3D/3dmodel.model" and abs(scale - 1.0) > 1e-6:
                data = _fit_items(data.decode("utf-8", "replace"), zin, scale, src_centre).encode()
                report.append(f"scaled to {scale * 100:.1f}% and centred")
            if name.startswith("3D/") and name.endswith(".model") and not identity:
                data = re.sub(rb'(paint_color|slic3rpe:mmu_segmentation)="([0-9A-Fa-f]+)"',
                              lambda mo: mo.group(1) + b'="' + paint.remap(mo.group(2).decode(), fmap).encode() + b'"',
                              data)
            zout.writestr(it, data)
    if stripped:
        report.append(f"stripped cached Bambu files: {', '.join(stripped)}")
    return report


def _component_paths(model: str) -> set[str]:
    """Archive names of the mesh files a 3dmodel.model references (component p:path), without '/'."""
    return {m.lstrip("/") for m in re.findall(r'<component [^>]*?p:path="([^"]+)"', model)}


def select_plates(src: Path, dst: Path, plates: list[int], src_centre: tuple[float, float]) -> tuple[int, list[str]]:
    """Keep only the objects on `plates`, as a single plate 1. Returns (expected part count, report).

    One plate: its parts are moved to the middle of the source bed (the CLI then shifts the plate to
    the middle of the U1 bed). Several plates: positions are left as they are; the slicer must
    re-arrange them (`--arrange 1`), otherwise parts outside the bed are silently skipped.
    """
    zin = zipfile.ZipFile(src)
    ms = zin.read("Metadata/model_settings.config").decode("utf-8", "replace")
    blocks = re.findall(r"<plate>.*?</plate>", ms, re.S)

    def pid(block: str, i: int) -> int:
        m = re.search(r'key="plater_id" value="(\d+)"', block)
        return int(m.group(1)) if m else i

    chosen = [b for i, b in enumerate(blocks, start=1) if pid(b, i) in plates]
    if not chosen:
        raise ValueError(f"plates {plates} not found")
    insts = re.findall(r"<model_instance>.*?</model_instance>", "".join(chosen), re.S)
    keep = set(re.findall(r'key="object_id" value="(\d+)"', "".join(insts)))
    first = chosen[0]
    merged = re.sub(r"<model_instance>.*?</model_instance>\s*", "", first, flags=re.S)
    merged = re.sub(r'(key="plater_id" value=")\d+', r"\g<1>1", merged)
    merged = re.sub(r'\s*<metadata key="(thumbnail_file|thumbnail_no_light_file|top_file|pick_file|gcode_file|pattern_bbox_file)" value="[^"]*"/>', "", merged)
    merged = merged.replace("</plate>", "".join(insts) + "</plate>")
    for b in blocks:
        ms = ms.replace(b, "", 1)
    ms = re.sub(r'<object id="(\d+)">.*?</object>\s*', lambda m: m.group(0) if m.group(1) in keep else "", ms, flags=re.S)
    ms = re.sub(r'<assemble_item object_id="(\d+)"[^>]*/>\s*', lambda m: m.group(0) if m.group(1) in keep else "", ms)
    ms = ms.replace("<assemble>", merged + "\n  <assemble>", 1) if "<assemble>" in ms else ms.replace("</config>", merged + "\n</config>")

    model = zin.read("3D/3dmodel.model").decode("utf-8", "replace")
    orig_paths = _component_paths(model)
    build_ids = set(re.findall(r'<item objectid="(\d+)"', model))
    model = re.sub(r'<item objectid="(\d+)"[^>]*/>\s*', lambda m: m.group(0) if m.group(1) in keep else "", model)
    model = re.sub(r'<object id="(\d+)"[^>]*>.*?</object>\s*',
                   lambda m: "" if (m.group(1) in build_ids and m.group(1) not in keep) else m.group(0), model, flags=re.S)
    # Mesh files only the dropped objects used: leave them out (big projects carry hundreds of MB of
    # meshes for other plates, which made every later step slow and the slicer load them for nothing).
    unused = orig_paths - _component_paths(model)
    single = len(chosen) == 1
    report = [f"selected plate(s) {plates} ({len(insts)} parts)" + ("" if single else ", to be arranged on one bed")
              + (f", left out {len(unused)} unused mesh file(s)" if unused else "")]
    if single:
        model = _fit_items(model, zin, 1.0, src_centre)
    src_png = f"Metadata/plate_{pid(first, 1)}.png"

    with zipfile.ZipFile(dst, "w", zipfile.ZIP_DEFLATED) as zout:
        for it in zin.infolist():
            n = it.filename
            if re.match(r"^Metadata/(plate|plate_no_light|top|pick)_\d+(_small)?\.png$", n) or n in unused:
                continue
            data = zin.read(n)
            if n == "3D/_rels/3dmodel.model.rels" and unused:
                data = re.sub(rb'\s*<Relationship [^>]*Target="/?([^"]+)"[^>]*/>',
                              lambda m: b"" if m.group(1).decode() in unused else m.group(0), data)
            elif n == "Metadata/model_settings.config":
                data = ms.encode()
            elif n == "3D/3dmodel.model":
                data = model.encode()
            elif n == "Metadata/cut_information.xml":
                data = re.sub(rb'<object id="(\d+)">.*?</object>\s*',
                              lambda m: m.group(0) if m.group(1).decode() in keep else b"", data, flags=re.S)
            zout.writestr(it, data)
        if single and src_png in zin.namelist():
            zout.writestr("Metadata/plate_1.png", zin.read(src_png))
    return len(insts), report


def count_parts(gcode: Path) -> int | None:
    """Parts the slicer actually printed (EXCLUDE_OBJECT_DEFINE lines); None if the G-code has no labels."""
    n = 0
    with gcode.open("r", encoding="utf-8", errors="replace") as fh:
        for i, line in enumerate(fh):
            if line.startswith("EXCLUDE_OBJECT_DEFINE"):
                n += 1
            elif n and not line.startswith(("EXCLUDE_OBJECT_DEFINE", ";", "\n")) and i > 400:
                break
    return n or None
