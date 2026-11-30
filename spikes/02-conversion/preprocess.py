#!/usr/bin/env python3
"""Minimal Bambu -> U1 pre-processing so the Snapmaker Orca CLI can slice a MakerWorld
3MF directly with --load-settings/--load-filaments. Independent implementation.

What it does (each item is a CLI trap found in the spike or in the fork's source):
  * feature-filament keys (wall/sparse_infill/solid_infill/support/support_interface
    _filament) of 0 ("follow object") -> 1. Fork validator rejects 0.
    (Global and per-object in model_settings.config.)
  * optional filament remap {old_index: new_index} applied to object/part `extruder`
    metadata, feature-filament keys and painted facets (paint_color), and the palette
    arrays reordered/trimmed to the new count. New indices are 1..4 = toolhead T0..T3.
  * filament_colour/type arrays and per-filament arrays trimmed/padded to N filaments;
    filament_adhesiveness_category padded (fork issue #1124: missing entries drop
    tool changes).
  * drop upward_compatible_machine (CLI exit -16 when machine changes),
    ensure different_settings_to_system exists, strip cached Bambu slice outputs.
usage: preprocess.py in.3mf out.3mf [--map 1:1,3:2] [--colours "#hex,#hex"]"""
import argparse, json, re, zipfile

FEATURE_KEYS = ["wall_filament", "sparse_infill_filament", "solid_infill_filament",
                "support_filament", "support_interface_filament"]
STRIP = re.compile(r"^Metadata/(plate_\d+\.gcode(\.md5)?|_rels/.*|process_settings_\d+\.config|filament_settings_\d+\.config)$")

def remap_paint(s, m):
    """Rewrite leaf states in a TriangleSelector hex string using mapping m (state->state)."""
    nib = [int(c, 16) for c in reversed(s)]
    out, pos = [], 0
    def emit_state(st):
        if st < 3:
            out.append(st << 2)
        else:
            out.append(0b1100); out.append(st - 3)
    def node():
        nonlocal pos
        code = nib[pos]; pos += 1
        sides = code & 0b11
        if sides:
            out.append(code)
            for _ in range(sides + 1):
                node()
        else:
            st = code >> 2
            if st == 3:
                st = nib[pos] + 3; pos += 1
            emit_state(m.get(st, st) if st else 0)
    while pos < len(nib):
        node()
    return "".join("%X" % n for n in reversed(out))

def _affine(t, x, y, z):
    """3MF transforms are 3x4, row-vector convention: p' = p * M + T."""
    return (x * t[0] + y * t[3] + z * t[6] + t[9],
            x * t[1] + y * t[4] + z * t[7] + t[10],
            x * t[2] + y * t[5] + z * t[8] + t[11])

def fit_items(model_xml, zin, bed, src_centre, margin=5.0):
    """Scale (uniformly, only down) and centre build items so the whole plate fits the bed.
    Applies component and build-item transforms. Single-plate only (all items on plate 1).
    Items are centred on the SOURCE bed centre: when the bed size changes the CLI itself
    shifts plates by (new centre - old centre) ("shrink_to_new_bed"), landing them centred."""
    ident = [1, 0, 0, 0, 1, 0, 0, 0, 1, 0, 0, 0]
    obj_pts = {}
    for m in re.finditer(r'<object id="(\d+)"[^>]*>(.*?)</object>', model_xml, re.S):
        pts = []
        for comp in re.finditer(r'<component [^>]*/>', m.group(2)):
            path = re.search(r'p:path="/?([^"]+)"', comp.group(0)).group(1)
            tr = re.search(r'transform="([^"]+)"', comp.group(0))
            ct = list(map(float, tr.group(1).split())) if tr else ident
            sub = zin.read(path).decode()
            for vx, vy, vz in re.findall(r'<vertex x="([^"]+)" y="([^"]+)" z="([^"]+)"', sub):
                pts.append(_affine(ct, float(vx), float(vy), float(vz)))
        if pts:
            obj_pts[m.group(1)] = pts
    xs, ys = [], []
    for oid, tr in re.findall(r'<item objectid="(\d+)"[^>]*transform="([^"]+)"', model_xml):
        t = list(map(float, tr.split()))
        for x, y, z in obj_pts.get(oid, []):
            X, Y, _ = _affine(t, x, y, z); xs.append(X); ys.append(Y)
    X0, X1, Y0, Y1 = min(xs), max(xs), min(ys), max(ys)
    w, h = X1 - X0, Y1 - Y0
    s = min(1.0, (bed - 2 * margin) / max(w, h))
    cx, cy = (X0 + X1) / 2, (Y0 + Y1) / 2
    print(f"fit: plate footprint {w:.1f} x {h:.1f} mm -> scale {s:.3f} ({w*s:.1f} x {h*s:.1f} mm)")
    def fix(mo):
        t = list(map(float, mo.group(2).split()))
        for i in range(9):
            t[i] *= s
        # new = (old - centre) * s + bed centre, applied to the item's translation
        t[9] = (t[9] - cx) * s + src_centre[0]
        t[10] = (t[10] - cy) * s + src_centre[1]
        t[11] *= s
        return mo.group(0).replace(mo.group(2), " ".join(f"{v:.6g}" for v in t))
    return re.sub(r'<item objectid="(\d+)"[^>]*transform="([^"]+)"', fix, model_xml)

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("src"); ap.add_argument("dst")
    ap.add_argument("--map", default="", help="old:new filament index pairs, 1-based")
    ap.add_argument("--colours", default="", help="comma list of #RRGGBB for the NEW filament slots")
    ap.add_argument("--fit", type=float, default=0, help="bed size in mm (e.g. 270): scale down uniformly if needed and centre every build item; margin 5 mm")
    a = ap.parse_args()
    fmap = {int(x): int(y) for x, y in (p.split(":") for p in a.map.split(",") if p)}
    zin = zipfile.ZipFile(a.src)
    proj = json.loads(zin.read("Metadata/project_settings.config"))
    n_old = len(proj["filament_colour"])
    if not fmap:
        fmap = {i: i for i in range(1, n_old + 1)}
    n_new = max(fmap.values())
    inv = {}  # new -> first old (to pick per-filament values)
    for o, nw in sorted(fmap.items()):
        inv.setdefault(nw, o)
    # per-filament arrays: any list whose length == n_old is treated as per-filament
    for k, v in list(proj.items()):
        if isinstance(v, list) and len(v) == n_old and k != "different_settings_to_system":
            proj[k] = [v[inv[i] - 1] if i in inv else v[0] for i in range(1, n_new + 1)]
    if a.colours:
        proj["filament_colour"] = a.colours.split(",")
    cat = proj.get("filament_adhesiveness_category", [])
    proj["filament_adhesiveness_category"] = (cat + ["100"] * n_new)[:n_new] if cat else ["100"] * n_new
    for k in FEATURE_KEYS:
        v = str(proj.get(k, "1"))
        proj[k] = str(fmap.get(int(v), 1)) if v.isdigit() and int(v) > 0 else "1"
    proj.pop("upward_compatible_machine", None)
    dsts = proj.get("different_settings_to_system") or []
    proj["different_settings_to_system"] = (dsts + [""] * (n_new + 2))[: n_new + 2]
    proj["filament_settings_id"] = proj.get("filament_settings_id", [])[:n_new]

    with zipfile.ZipFile(a.dst, "w", zipfile.ZIP_DEFLATED) as zout:
        for it in zin.infolist():
            name = it.filename
            if STRIP.match(name):
                continue
            data = zin.read(name)
            if name == "Metadata/project_settings.config":
                data = json.dumps(proj, indent=4).encode()
            elif name == "Metadata/model_settings.config":
                txt = data.decode()
                def md(mo):
                    key, val = mo.group(1), mo.group(2)
                    if key == "extruder" and val.isdigit() and int(val) > 0:
                        val = str(fmap.get(int(val), 1))
                    elif key in FEATURE_KEYS and val.isdigit():
                        val = str(fmap.get(int(val), 1)) if int(val) > 0 else "1"
                    return f'<metadata key="{key}" value="{val}"/>'
                txt = re.sub(r'<metadata key="([^"]+)" value="([^"]*)"/>', md, txt)
                txt = re.sub(r'(key="filament_maps" value=")[^"]*', lambda mo: mo.group(1) + " ".join(["1"] * n_new), txt)
                data = txt.encode()
            elif name == "3D/3dmodel.model" and a.fit:
                pts = [tuple(map(float, q.split("x"))) for q in proj.get("printable_area", ["0x0", f"{a.fit}x{a.fit}"])]
                src_centre = ((min(x for x, _ in pts) + max(x for x, _ in pts)) / 2, (min(y for _, y in pts) + max(y for _, y in pts)) / 2)
                data = fit_items(data.decode(), zin, a.fit, src_centre).encode()
            elif name.startswith("3D/") and name.endswith(".model") and fmap != {i: i for i in range(1, n_old + 1)}:
                data = re.sub(rb'paint_color="([0-9A-Fa-f]+)"',
                              lambda mo: b'paint_color="' + remap_paint(mo.group(1).decode(), fmap).encode() + b'"', data)
            zout.writestr(it, data)
    print(f"filaments {n_old} -> {n_new}, map {fmap}")

if __name__ == "__main__":
    main()
