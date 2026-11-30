import io
import json
import os
import sys
import tempfile
import zipfile
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

os.environ.setdefault("BRIDGE_SECRET", "test-secret")
os.environ.setdefault("SLICER_MODE", "fake")
os.environ.setdefault("DATA_DIR", tempfile.mkdtemp(prefix="u1bridge-test-"))


def cube(size=(20.0, 20.0, 20.0)):
    sx, sy, sz = size
    v = [(x, y, z) for z in (0, sz) for y in (0, sy) for x in (0, sx)]
    # 12 triangles, outward-facing (top face = indices 4..7)
    t = [(0, 2, 1), (1, 2, 3), (4, 5, 6), (5, 7, 6), (0, 1, 4), (1, 5, 4),
         (2, 6, 3), (3, 6, 7), (0, 4, 2), (2, 4, 6), (1, 3, 5), (3, 7, 5)]
    return v, t


def make_3mf(path: Path, *, colours=("#FFFFFF", "#C12E1F"), types=None, objects=None, plates=None,
             printable=("0x0", "256x0", "256x256", "0x256"), layer_height="0.2", plate_png=True,
             blank_png=False, extra_settings=None) -> Path:
    """Build a small Bambu-style project 3MF.

    objects: list of dicts {size, extruder, paint: {triangle_index: paint_string}, offset: (x, y)}
    plates: list of lists of object ids (1-based positions in `objects`); default one plate with all.
    """
    types = list(types or ["PLA"] * len(colours))
    objects = objects or [{"size": (20, 20, 20), "extruder": 1}]
    plates = plates or [list(range(1, len(objects) + 1))]
    z = zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED)
    z.writestr("[Content_Types].xml", "<Types/>")
    res, build = [], []
    for i, o in enumerate(objects, start=1):
        v, t = cube(o.get("size", (20, 20, 20)))
        paints = o.get("paint", {})
        tri_xml = "".join(
            f'<triangle v1="{a}" v2="{b}" v3="{c}"' + (f' paint_color="{paints[k]}"' if k in paints else "") + "/>"
            for k, (a, b, c) in enumerate(t))
        vert_xml = "".join(f'<vertex x="{x}" y="{y}" z="{zz}"/>' for x, y, zz in v)
        z.writestr(f"3D/Objects/object_{i}.model",
                   f'<?xml version="1.0"?><model unit="millimeter"><resources><object id="{i}" type="model"><mesh>'
                   f"<vertices>{vert_xml}</vertices><triangles>{tri_xml}</triangles></mesh></object></resources></model>")
        ox, oy = o.get("offset", (128 - o.get("size", (20, 20, 20))[0] / 2, 128 - o.get("size", (20, 20, 20))[1] / 2))
        oid = 100 + i
        res.append(f'<object id="{oid}" type="model"><components><component p:path="/3D/Objects/object_{i}.model" '
                   f'objectid="{i}" transform="1 0 0 0 1 0 0 0 1 {ox} {oy} 0"/></components></object>')
        build.append(f'<item objectid="{oid}" transform="1 0 0 0 1 0 0 0 1 0 0 0" printable="1"/>')
    z.writestr("3D/3dmodel.model",
               '<?xml version="1.0"?><model unit="millimeter" xmlns:p="http://schemas.microsoft.com/3dmanufacturing/production/2015/06">'
               '<metadata name="Title">Test model</metadata>'
               f"<resources>{''.join(res)}</resources><build>{''.join(build)}</build></model>")
    n = len(colours)
    proj = {
        "printer_model": "Bambu Lab P1S", "printer_settings_id": "Bambu Lab P1S 0.4 nozzle",
        "print_settings_id": "0.20mm Standard @BBL X1C", "layer_height": layer_height,
        "filament_colour": list(colours), "filament_type": types,
        "filament_settings_id": [f"Bambu PLA Basic @BBL X1C"] * n, "nozzle_temperature": ["220"] * n,
        "filament_adhesiveness_category": ["100"] * n,
        "printable_area": list(printable), "wall_filament": "0", "sparse_infill_filament": "0",
        "solid_infill_filament": "0", "enable_support": "1", "support_type": "tree(auto)",
        "sparse_infill_density": "10%", "support_filament": "0", "upward_compatible_machine": ["Bambu Lab X1"],
        "different_settings_to_system": ["", "", ""],
    }
    proj.update(extra_settings or {})
    z.writestr("Metadata/project_settings.config", json.dumps(proj))
    obj_xml = "".join(f'<object id="{100 + i}"><metadata key="name" value="obj{i}"/>'
                      f'<metadata key="extruder" value="{o.get("extruder", 1)}"/><part id="{i}" subtype="normal_part">'
                      f'<metadata key="name" value="obj{i}"/></part></object>' for i, o in enumerate(objects, start=1))
    plate_xml = ""
    for pi, objs in enumerate(plates, start=1):
        inst = "".join(f'<model_instance><metadata key="object_id" value="{100 + o}"/>'
                       f'<metadata key="instance_id" value="0"/></model_instance>' for o in objs)
        plate_xml += (f'<plate><metadata key="plater_id" value="{pi}"/><metadata key="filament_maps" value="{" ".join(["1"] * n)}"/>'
                      f"{inst}</plate>")
    z.writestr("Metadata/model_settings.config", f'<?xml version="1.0"?><config>{obj_xml}{plate_xml}</config>')
    z.writestr("Metadata/plate_1.gcode", "; cached bambu gcode")
    if plate_png:
        from PIL import Image
        im = Image.new("RGB", (64, 64), (255, 255, 255))
        if not blank_png:
            for x in range(16, 48):
                for y in range(16, 48):
                    im.putpixel((x, y), (200, 40, 30))
        buf = io.BytesIO()
        im.save(buf, "PNG")
        z.writestr("Metadata/plate_1.png", buf.getvalue())
    z.close()
    return path


def printer_state(heads):
    """heads: list of (vendor, type, sub, 'RRGGBB', exist, nozzle)."""
    return {
        "print_task_config": {
            "filament_vendor": [h[0] for h in heads],
            "filament_type": [h[1] for h in heads],
            "filament_sub_type": [h[2] for h in heads],
            "filament_color_rgba": [h[3] + "FF" for h in heads],
            "filament_exist": [h[4] for h in heads],
        },
        "extruders": [{"nozzle_diameter": h[5] if len(h) > 5 else 0.4, "nozzle_volume_type": "standard"} for h in heads],
    }


DEFAULT_HEADS = [("Snapmaker", "PLA", "Basic", "F2F2EE", True), ("Snapmaker", "PLA", "Matte", "C3322A", True),
                 ("Snapmaker", "PLA", "Basic", "1C1C1C", True), ("Generic", "PLA", "NONE", "2E5F35", True)]


@pytest.fixture
def tmp3mf(tmp_path):
    def _make(**kw):
        return make_3mf(tmp_path / f"m{len(list(tmp_path.iterdir()))}.3mf", **kw)
    return _make


PROFILES = Path(os.environ.get("TEST_PROFILES_DIR", "/nonexistent"))   # set to a copy of resources/profiles/Snapmaker
