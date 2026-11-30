#!/usr/bin/env python3
"""Analyse a Bambu/Orca project 3MF: printer, filament palette, plates, and which
filaments each plate *actually uses* (object/part extruder assignments + colour
painting). This is the "analyse" half of conversion and drives colour matching and
the stop-and-ask rules. Independent implementation (no code copied from bl2u1).

Paint format (TriangleSelector serialisation used by PrusaSlicer/Bambu/Orca for
`paint_color` / `mmu_segmentation`): a hex string read from the END; each node is a
nibble: low 2 bits = number of split sides (0 = leaf). Leaf state = nibble >> 2; if
that is 3 the next nibble + 3 is the state. Split nodes have (sides + 1) children.
State 0 = unpainted (object's own filament), state n = filament n (1-based).

usage: inspect_3mf.py file.3mf  -> JSON report on stdout"""
import json, re, sys, zipfile
import xml.etree.ElementTree as ET

def paint_states(s: str) -> set:
    nibbles = [int(c, 16) for c in reversed(s.strip())]
    pos, states = 0, set()
    def node():
        nonlocal pos
        code = nibbles[pos]; pos += 1
        sides = code & 0b11
        if sides:
            for _ in range(sides + 1):
                node()
        else:
            st = code >> 2
            if st == 3:
                st = nibbles[pos] + 3; pos += 1
            states.add(st)
    while pos < len(nibbles):
        node()
    return states

def main(path):
    z = zipfile.ZipFile(path)
    names = set(z.namelist())
    proj = json.loads(z.read("Metadata/project_settings.config")) if "Metadata/project_settings.config" in names else {}
    report = {
        "file": path,
        "has_project_settings": bool(proj),
        "printer_model": proj.get("printer_model"),
        "printer_settings_id": proj.get("printer_settings_id"),
        "print_settings_id": proj.get("print_settings_id"),
        "layer_height": proj.get("layer_height"),
        "nozzle_diameter": proj.get("nozzle_diameter"),
        "palette": [{"id": i + 1, "colour": c, "type": t}
                    for i, (c, t) in enumerate(zip(proj.get("filament_colour", []), proj.get("filament_type", [])))],
        "cached_plate_gcode": sorted(n for n in names if re.match(r"Metadata/plate_\d+\.gcode$", n)),
        "plate_images": sorted(n for n in names if re.match(r"Metadata/plate_\d+\.png$", n)),
    }
    # object -> filaments from extruder metadata (object default + parts)
    obj_fil, obj_name = {}, {}
    if "Metadata/model_settings.config" in names:
        root = ET.fromstring(z.read("Metadata/model_settings.config"))
        for o in root.findall("object"):
            oid = o.get("id"); fils = set()
            for md in o.iter("metadata"):
                if md.get("key") == "extruder" and md.get("value", "0").isdigit() and int(md.get("value")) > 0:
                    fils.add(int(md.get("value")))
                if md.get("key") == "name" and oid not in obj_name:
                    obj_name[oid] = md.get("value")
            obj_fil[oid] = fils or {1}
        plates = []
        for p in root.findall("plate"):
            pid = next((m.get("value") for m in p.findall("metadata") if m.get("key") == "plater_id"), "?")
            objs = [next((m.get("value") for m in mi.findall("metadata") if m.get("key") == "object_id"), None)
                    for mi in p.findall("model_instance")]
            plates.append({"plate": int(pid) if pid.isdigit() else pid, "objects": objs})
    else:
        plates = []
    # paint states per mesh file; map 3D/Objects/*.model -> object ids via 3dmodel.model components
    paint_by_file, fully_painted = {}, set()
    for n in names:
        if n.startswith("3D/") and n.endswith(".model"):
            data = z.read(n)
            states = set()
            tris = len(re.findall(rb"<triangle ", data))
            painted_attrs = re.findall(rb'(?:paint_color|slic3rpe:mmu_segmentation)="([0-9A-Fa-f]+)"', data)
            for m in painted_attrs:
                states |= paint_states(m.decode())
            if states - {0}:
                paint_by_file[n] = sorted(states - {0})
                # every triangle painted and no unpainted leaf -> object's own filament never prints
                if tris and len(painted_attrs) == tris and 0 not in states:
                    fully_painted.add(n)
    report["painted_meshes"] = paint_by_file
    report["fully_painted_meshes"] = sorted(fully_painted)
    model = z.read("3D/3dmodel.model").decode("utf-8", "replace") if "3D/3dmodel.model" in names else ""
    obj_files = {}
    for m in re.finditer(r'<object id="(\d+)"[^>]*>(.*?)</object>', model, re.S):
        files = re.findall(r'p:path="/?([^"]+)"', m.group(2))
        obj_files[m.group(1)] = files
    for pl in plates:
        used = set()
        for oid in pl["objects"]:
            files = obj_files.get(oid, [])
            if not files or not all(f in fully_painted for f in files):
                used |= obj_fil.get(oid, {1})
            for f in files:
                used |= set(paint_by_file.get(f, []))
        pl["filaments_used"] = sorted(used)
        pl["object_names"] = [obj_name.get(o) for o in pl["objects"]]
        pl["needs_more_than_4"] = len(used) > 4
    report["plates"] = plates
    if any(paint_by_file) and not any(obj_files.values()):
        report["note"] = "paint found but could not map meshes to objects; union across all meshes"
        report["all_paint_states"] = sorted(set().union(*map(set, paint_by_file.values())))
    print(json.dumps(report, indent=2))

if __name__ == "__main__":
    main(sys.argv[1])
