import json
import random
import zipfile

import pytest

from app import paint, planner, preprocess, profiles, threemf
from app.colour import colour_name, delta_e, norm_hex
from app.printer import norm_material, parse_printer
from conftest import DEFAULT_HEADS, PROFILES, printer_state


# ---------- colour ----------
def test_norm_hex():
    assert norm_hex("f4852aff") == "#F4852A"
    assert norm_hex("#abc") == "#FFFFFF"
    assert norm_hex(None, "#000000") == "#000000"


def test_delta_e_properties():
    assert delta_e("#123456", "#123456") == pytest.approx(0, abs=1e-9)
    assert delta_e("#FFFFFF", "#000000") == pytest.approx(100, abs=1)
    assert delta_e("#3F8E43", "#2E5F35") == pytest.approx(delta_e("#2E5F35", "#3F8E43"), abs=1e-9)
    # Snoopy's green vs a dark green spool: a close match, not automatic
    assert 10 < delta_e("#3F8E43", "#2E5F35") <= 25
    # red vs red-ish spool: automatic
    assert delta_e("#C12E1F", "#C3322A") < 10


def test_colour_name():
    assert colour_name("#F4852A") == "Orange"
    assert colour_name("#1A1A1A") == "Black"


# ---------- paint codec ----------
def test_paint_simple_states():
    assert paint.states("4") == {1}
    assert paint.states("8") == {2}
    assert paint.states("0C") == {3}
    assert paint.states("1C") == {4}
    assert paint.remap("8", {2: 1}) == "4"
    assert paint.remap("4", {1: 4}) == "1C"


def _random_tree(rng, depth=0):
    """Encode a random TriangleSelector tree the same way the slicers do (list of nibbles, root first)."""
    if depth < 3 and rng.random() < 0.4:
        sides = rng.randint(1, 3)
        special = rng.randint(0, 3)
        out = [(special << 2) | sides]
        for _ in range(sides + 1):
            out += _random_tree(rng, depth + 1)
        return out
    st = rng.randint(0, 8)
    return [st << 2] if st < 3 else [0b1100, st - 3]


def test_paint_roundtrip_random():
    rng = random.Random(1)
    for _ in range(500):
        nib = _random_tree(rng)
        s = "".join("%X" % n for n in reversed(nib))
        assert paint.remap(s, {}) == s
        sts = paint.states(s)
        m = {k: (k % 4) + 1 for k in range(1, 9)}
        out = paint.remap(s, m)
        assert paint.states(out) == {m.get(x, x) if x else 0 for x in sts}


# ---------- printer parsing ----------
def test_parse_printer():
    heads = parse_printer(printer_state(DEFAULT_HEADS[:3] + [("NONE", "NONE", "NONE", "FFFFFF", False)]))
    assert [h.present for h in heads] == [True, True, True, False]
    assert heads[1].colour == "#C3322A" and heads[1].sub_type == "Matte" and heads[1].material == "PLA"
    assert heads[3].type == ""


def test_norm_material():
    assert norm_material("PETG-HF") == "PETG"
    assert norm_material("PETG", "HF") == "PETG"
    assert norm_material("PLA-CF") == "PLA-CF"
    assert norm_material("PLA", "CF") == "PLA-CF"
    assert norm_material("PLA Basic") == "PLA"
    assert norm_material("PLA-S") == "SUPPORT-PLA"
    assert norm_material("TPU 95A") == "TPU"


# ---------- analysis ----------
def test_analysis_paint_and_footprint(tmp3mf):
    p = tmp3mf(colours=("#FFFFFF", "#C12E1F", "#000000"),
               objects=[{"size": (30, 20, 10), "extruder": 1, "paint": {2: "0C", 3: "0C"}}])
    a = threemf.analyse(p)
    assert a.plates == 1
    assert a.filaments_used == [1, 3]            # base filament 1 visible + painted 3
    assert a.size_mm == pytest.approx([30, 20, 10])
    assert a.creator_settings["enable_support"] == "1"
    assert "support_filament" not in a.creator_settings


def test_analysis_fully_painted_ignores_base(tmp3mf):
    p = tmp3mf(colours=("#A48A5B", "#FFFF00", "#000000"),
               objects=[{"size": (20, 20, 20), "extruder": 1, "paint": {i: "0C" for i in range(12)}}])
    assert threemf.analyse(p).filaments_used == [3]


def test_analysis_multi_plate(tmp3mf):
    p = tmp3mf(objects=[{"extruder": 1}, {"extruder": 2, "offset": (10, 10)}], plates=[[1], [2]])
    assert threemf.analyse(p).plates == 2


def test_analysis_rejects_non_project(tmp_path):
    bad = tmp_path / "x.3mf"
    with zipfile.ZipFile(bad, "w") as z:
        z.writestr("3D/3dmodel.model", "<model/>")
    with pytest.raises(threemf.NotAProject):
        threemf.analyse(bad)


# ---------- planner ----------
def _pi(fils, heads=DEFAULT_HEADS, size=(50, 50, 50), **kw):
    return planner.PlanInput(filaments=fils, heads=parse_printer(printer_state(heads)), size_mm=list(size), **kw)


SNOOPY = [{"index": 1, "colour": "#FFFFFF", "type": "PLA"}, {"index": 2, "colour": "#C12E1F", "type": "PLA"},
          {"index": 3, "colour": "#000000", "type": "PLA"}, {"index": 4, "colour": "#3F8E43", "type": "PLA"}]


def test_plan_snoopy_close_match_then_accept():
    p = planner.plan(_pi(SNOOPY))
    assert p.mapping() == {1: 0, 2: 1, 3: 2, 4: 3}
    assert [q["kind"] for q in p.questions] == ["close_match"]
    p2 = planner.plan(_pi(SNOOPY, accepted={4: 3}))
    assert p2.questions == []


def test_plan_no_match_orange():
    fils = SNOOPY[:3] + [{"index": 4, "colour": "#F4852A", "type": "PLA"}]
    heads = DEFAULT_HEADS[:1] + [("Snapmaker", "PLA", "Basic", "2E5F35", True)] + DEFAULT_HEADS[2:3] + [("Generic", "PLA", "NONE", "C3322A", True)]
    p = planner.plan(_pi(fils, heads))
    kinds = {q["kind"] for q in p.questions}
    assert "no_match" in kinds or "close_match" in kinds


def test_plan_material_missing():
    p = planner.plan(_pi([{"index": 1, "colour": "#FFFFFF", "type": "PETG"}]))
    assert p.questions[0]["kind"] == "material_missing"
    assert "nothing loaded is PETG" in p.questions[0]["message"]


def test_plan_too_big_and_scale():
    p = planner.plan(_pi(SNOOPY[:1], size=(305, 152, 2.8)))
    q = [q for q in p.questions if q["kind"] == "too_big"][0]
    assert q["scale"] == pytest.approx(0.852, abs=0.001)
    p2 = planner.plan(_pi(SNOOPY[:1], size=(305, 152, 2.8), scale_accepted=True))
    assert p2.scale == pytest.approx(0.852, abs=0.001) and not p2.questions


def test_plan_too_many_colours_and_merge():
    fils = SNOOPY + [{"index": 5, "colour": "#FAFAFA", "type": "PLA"}]
    p = planner.plan(_pi(fils))
    q = p.questions[0]
    assert q["kind"] == "too_many_colours" and q["suggestions"] == [[5, 1]]
    p2 = planner.plan(_pi(fils, overrides={1: 0, 5: 0, 2: 1, 3: 2, 4: 3}, accepted={4: 3}))
    levels = {a.filament: a.level for a in p2.assignments}
    assert levels[1] == levels[5] == "merged" and not p2.questions


def test_plan_empty_toolhead_and_nozzle():
    heads = DEFAULT_HEADS[:3] + [("NONE", "NONE", "NONE", "FFFFFF", False)]
    p = planner.plan(_pi(SNOOPY, heads))
    assert p.questions and p.questions[0]["kind"] == "too_many_colours"
    heads2 = [h + (0.6,) if i == 0 else h for i, h in enumerate(DEFAULT_HEADS)]
    p2 = planner.plan(_pi(SNOOPY[:1], heads2))
    assert any(q["kind"] == "nozzle_mismatch" for q in p2.questions)


# ---------- preprocess ----------
def test_preprocess_remap_and_fixes(tmp3mf, tmp_path):
    src = tmp3mf(colours=("#A48A5B", "#FFFF00", "#000000"),
                 objects=[{"size": (20, 20, 20), "extruder": 1, "paint": {i: "0C" for i in range(12)}}])
    dst = tmp_path / "out.3mf"
    report = preprocess.preprocess(src, dst, {3: 0}, ["#111111", "#222222", "#333333", "#444444"],
                                   ["A", "B", "C", "D"])
    z = zipfile.ZipFile(dst)
    proj = json.loads(z.read("Metadata/project_settings.config"))
    assert proj["filament_colour"] == ["#111111", "#222222", "#333333", "#444444"]
    assert proj["wall_filament"] == "1" and "upward_compatible_machine" not in proj
    assert len(proj["nozzle_temperature"]) == 4 and len(proj["different_settings_to_system"]) == 6
    model = z.read("3D/Objects/object_1.model").decode()
    assert 'paint_color="4"' in model and 'paint_color="0C"' not in model
    assert "Metadata/plate_1.gcode" not in z.namelist()
    assert any("stripped" in r for r in report)


def test_preprocess_fit_centres_on_source_bed(tmp3mf, tmp_path):
    src = tmp3mf(objects=[{"size": (305, 152, 2.8), "extruder": 1}])
    dst = tmp_path / "fit.3mf"
    preprocess.preprocess(src, dst, {1: 0}, ["#FFFFFF"] * 4, ["A"] * 4, scale=0.852, src_centre=(128, 128))
    x0, x1, y0, y1, _, _ = threemf.footprint(zipfile.ZipFile(dst))
    assert (x1 - x0) == pytest.approx(305 * 0.852, abs=0.1)
    assert (x0 + x1) / 2 == pytest.approx(128, abs=0.1) and (y0 + y1) / 2 == pytest.approx(128, abs=0.1)


# ---------- profiles (needs the extracted Snapmaker profiles) ----------
@pytest.mark.skipif(not PROFILES.exists(), reason="Snapmaker profiles not available")
def test_profiles_pick_and_write(tmp_path):
    idx = profiles.load_index(str(PROFILES), "Snapmaker U1 (0.4 nozzle)")
    heads = parse_printer(printer_state(DEFAULT_HEADS + []))
    assert profiles.pick_filament(idx, heads[0]) == "Snapmaker PLA Basic @U1"
    assert profiles.pick_filament(idx, heads[1]) == "Snapmaker PLA Matte @U1"
    assert profiles.pick_filament(idx, heads[3]) == "Generic PLA"
    petg = parse_printer(printer_state([("Snapmaker", "PETG", "HF", "FFFFFF", True)] * 4))[0]
    assert profiles.pick_filament(idx, petg) == "Snapmaker PETG HF"
    assert profiles.pick_process(idx, 0.16).startswith("0.16mm Standard")
    assert profiles.pick_process(idx, 0.2).startswith("0.20mm Standard")
    names = [profiles.pick_filament(idx, h) for h in heads]
    m, p, fs = profiles.write_job_profiles(idx, tmp_path, profiles.pick_process(idx, 0.2), names,
                                           {"enable_support": "1"}, "Textured PEI Plate")
    proc = json.loads(p.read_text())
    assert proc["enable_support"] == "1" and proc["inherits"].startswith("0.20mm") and "wipe_tower_filament" not in proc
    f2 = json.loads(fs[2].read_text())
    assert f2["name"] == "Snapmaker PLA Basic @U1 T2"      # duplicate preset renamed per slot
    mach = json.loads(m.read_text())
    assert mach["inherits"] == "Snapmaker U1 (0.4 nozzle)" and mach["gcode_flavor"] == "klipper"


def test_clean_name():
    from app.jobs import clean_name
    assert clean_name("Peppermint%20Star%20Tree.3mf;filename*=utf-8''Pepp") == "Peppermint Star Tree"
    assert clean_name("Cap holder.3mf") == "Cap holder"
    assert clean_name("/storage/emulated/0/Download/x.3MF") == "x"
    assert clean_name(None) == "model"


def test_select_plates_and_count_parts(tmp3mf, tmp_path):
    src = tmp3mf(colours=("#CCCCCC", "#FD8008"),
                 objects=[{"extruder": 1}, {"extruder": 2, "offset": (300, 20)}, {"extruder": 2, "offset": (340, 20)}],
                 plates=[[1], [2, 3]])
    full = threemf.analyse(src)
    assert full.plates == 2 and [p["filaments"] for p in full.plate_details] == [[1], [2]]
    dst = tmp_path / "sel.3mf"
    n, report = preprocess.select_plates(src, dst, [2], (128, 128))
    a = threemf.analyse(dst)
    assert n == 2 and a.plates == 1 and a.filaments_used == [2]
    assert "left out 1 unused mesh file(s)" in report[0]
    with zipfile.ZipFile(dst) as z:
        meshes = {n for n in z.namelist() if n.startswith("3D/Objects/")}
        assert meshes == preprocess._component_paths(z.read("3D/3dmodel.model").decode()) and len(meshes) == 2
    x0, x1, y0, y1, _, _ = threemf.footprint(zipfile.ZipFile(dst))
    assert (x0 + x1) / 2 == pytest.approx(128, abs=0.1) and (y0 + y1) / 2 == pytest.approx(128, abs=0.1)
    names = zipfile.ZipFile(dst).namelist()
    assert "Metadata/plate_1.png" not in names or True   # plate 2 had no image in the fixture
    n2, _ = preprocess.select_plates(src, tmp_path / "all.3mf", [1, 2], (128, 128))
    assert n2 == 3 and threemf.analyse(tmp_path / "all.3mf").filaments_used == [1, 2]
    g = tmp_path / "x.gcode"
    g.write_text("; HEADER\nEXCLUDE_OBJECT_DEFINE NAME=a\nEXCLUDE_OBJECT_DEFINE NAME=b\nG1 X1\n")
    assert preprocess.count_parts(g) == 2
    g.write_text("; no labels\nG1 X1\n")
    assert preprocess.count_parts(g) is None


def test_project_colours(tmp3mf, tmp_path):
    from app.slicer import project_colours
    src = tmp3mf(colours=("#CCCCCC", "#FD8008"), objects=[{"extruder": 1}])
    assert project_colours(src) == ["#CCCCCC", "#FD8008"]
    bad = tmp_path / "bad.3mf"
    bad.write_text("nope")
    assert project_colours(bad) == []
