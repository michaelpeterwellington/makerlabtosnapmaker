import json
import time

import pytest
from fastapi.testclient import TestClient

from conftest import DEFAULT_HEADS, make_3mf, printer_state

AUTH = {"Authorization": "Bearer test-secret"}


@pytest.fixture(scope="module")
def client():
    from app.main import app
    with TestClient(app) as c:
        yield c


def wait(client, jid, states, timeout=10):
    t0 = time.time()
    while time.time() - t0 < timeout:
        j = client.get(f"/v1/jobs/{jid}", headers=AUTH).json()
        if j["state"] in states:
            return j
        time.sleep(0.05)
    raise AssertionError(f"job stuck in {j['state']}")


def post(client, path, heads=DEFAULT_HEADS, name="Snoopy.3mf"):
    with open(path, "rb") as fh:
        return client.post("/v1/jobs", headers=AUTH, files={"file": (name, fh, "model/3mf")},
                           data={"printer": json.dumps(printer_state(heads)), "options": json.dumps({"keep_creator_settings": True})})


def test_health_and_auth(client, tmp_path):
    assert client.get("/v1/health").json()["ok"] is True
    assert client.get("/v1/jobs").status_code == 401
    assert client.get("/v1/jobs", headers={"Authorization": "Bearer wrong"}).status_code == 401
    r = client.post("/v1/jobs", headers=AUTH, files={"file": ("x.3mf", b"not a zip", "model/3mf")}, data={"printer": "{}"})
    assert r.status_code == 400


def test_full_flow_close_match(client, tmp_path):
    p = make_3mf(tmp_path / "snoopy.3mf", colours=("#FFFFFF", "#C12E1F", "#000000", "#3F8E43"),
                 objects=[{"size": (34, 55, 80), "extruder": 1, "paint": {0: "8", 1: "0C", 2: "1C"}}])
    r = post(client, p)
    assert r.status_code == 202
    jid = r.json()["id"]
    j = wait(client, jid, {"needs_input", "queued", "slicing", "sliced", "failed"})
    assert j["state"] == "needs_input", j
    assert [q["kind"] for q in j["questions"]] == ["close_match"]
    assert j["plan"]["toolheads_snapshot"][0] == {"toolhead": 0, "type": "PLA", "colour": "#F2F2EE"}
    assert client.get(f"/v1/jobs/{jid}/gcode", headers=AUTH).status_code == 409
    j = client.post(f"/v1/jobs/{jid}/answers", headers=AUTH, json={"accept": [4]}).json()
    assert j["state"] in ("queued", "slicing", "sliced")
    j = wait(client, jid, {"sliced", "failed"})
    assert j["state"] == "sliced", j
    res = j["result"]
    assert res["toolheads_used"] == [0, 1, 2, 3]
    assert res["start_options"]["map_table"] == [[0, 0], [1, 1], [2, 2], [3, 3]]
    g = client.get(f"/v1/jobs/{jid}/gcode", headers=AUTH)
    assert g.status_code == 200 and "; thumbnail begin 300x300" in g.text and "; thumbnail begin 48x48" in g.text
    assert client.get(f"/v1/jobs/{jid}/thumbnail.png", headers=AUTH).content[:4] == b"\x89PNG"
    log = client.get(f"/v1/jobs/{jid}/log", headers=AUTH).text
    assert "filament map" in log and "sliced" in log
    assert client.post(f"/v1/jobs/{jid}/answers", headers=AUTH, json={}).status_code == 409


def test_auto_slices_when_everything_matches(client, tmp_path):
    p = make_3mf(tmp_path / "plain.3mf", colours=("#000000",), objects=[{"extruder": 1}])
    jid = post(client, p, name="Cap holder.3mf").json()["id"]
    j = wait(client, jid, {"sliced", "failed", "needs_input"})
    assert j["state"] == "sliced" and j["plan"]["assignments"][0]["toolhead"] == 2
    assert j["result"]["toolheads_used"] == [2]


def _skadis_like(tmp_path, name="mp.3mf"):
    # plate 1: grey part, plate 2: orange parts, plate 3: grey part -> groups [[1, 3], [2]]
    return make_3mf(tmp_path / name, colours=("#CCCCCC", "#FD8008"),
                    objects=[{"extruder": 1, "size": (60, 60, 80)},
                             {"extruder": 2, "size": (40, 40, 20), "offset": (300, 20)},
                             {"extruder": 2, "size": (30, 30, 10), "offset": (360, 20)},
                             {"extruder": 1, "size": (50, 20, 10), "offset": (20, -200)}],
                    plates=[[1], [2, 3], [4]])


def test_multi_plate_choose_question(client, tmp_path):
    jid = post(client, _skadis_like(tmp_path)).json()["id"]
    j = wait(client, jid, {"needs_input", "rejected", "failed", "sliced"})
    assert j["state"] == "needs_input"
    q = j["questions"][0]
    assert len(j["questions"]) == 1 and q["kind"] == "choose_plates"
    assert [p["plate"] for p in q["plates"]] == [1, 2, 3]
    assert q["plates"][1]["instances"] == 2 and q["plates"][1]["colours"] == ["#FD8008"]
    assert q["combine"]["possible"] is True and q["groups"] == [[1, 3], [2]]
    assert len(j["analysis"]["plate_list"]) == 3
    t0 = time.time()
    while q["estimates"]["state"] == "pending" and time.time() - t0 < 10:
        time.sleep(0.1)
        q = client.get(f"/v1/jobs/{jid}", headers=AUTH).json()["questions"][0]
    assert q["estimates"]["state"] == "ready" and set(q["estimates"]["plates"]) == {"1", "2", "3"}
    assert q["estimates"]["combined"] is not None
    png = client.get(f"/v1/jobs/{jid}/plates/2.png", headers=AUTH)
    assert png.status_code == 200 and png.content[:4] == b"\x89PNG"
    assert client.get(f"/v1/jobs/{jid}/plates/9.png", headers=AUTH).status_code == 404
    assert client.post(f"/v1/jobs/{jid}/answers", headers=AUTH, json={"plates": [7]}).status_code == 400
    assert client.post(f"/v1/jobs/{jid}/answers", headers=AUTH, json={"accept": [1]}).status_code == 400


def test_multi_plate_single_plate(client, tmp_path):
    jid = post(client, _skadis_like(tmp_path)).json()["id"]
    wait(client, jid, {"needs_input"})
    j = client.post(f"/v1/jobs/{jid}/answers", headers=AUTH, json={"plates": [2]}).json()
    j = wait(client, jid, {"sliced", "failed", "needs_input"})
    if j["state"] == "needs_input":      # orange has no close spool loaded -> accept and go
        j = client.post(f"/v1/jobs/{jid}/answers", headers=AUTH, json={"accept": [2]}).json()
        j = wait(client, jid, {"sliced", "failed"})
    assert j["state"] == "sliced", j
    assert j["plan"]["plates"] == [2] and j["plan"]["combine"] is False
    assert [f["index"] for f in j["analysis"]["filaments"]] == [2]
    log = client.get(f"/v1/jobs/{jid}/log", headers=AUTH).text
    assert "selected plate(s) [2] (2 parts)" in log


def test_multi_plate_combine_group(client, tmp_path):
    jid = post(client, _skadis_like(tmp_path)).json()["id"]
    wait(client, jid, {"needs_input"})
    client.post(f"/v1/jobs/{jid}/answers", headers=AUTH, json={"plates": [1, 3], "combine": True})
    j = wait(client, jid, {"sliced", "failed", "needs_input"})
    assert j["state"] == "sliced", j
    assert j["plan"]["plates"] == [1, 3] and j["plan"]["combine"] is True
    assert "to be arranged on one bed" in client.get(f"/v1/jobs/{jid}/log", headers=AUTH).text


def test_multi_plate_preselected_option(client, tmp_path):
    p = _skadis_like(tmp_path)
    with open(p, "rb") as fh:
        r = client.post("/v1/jobs", headers=AUTH, files={"file": ("x.3mf", fh, "model/3mf")},
                        data={"printer": json.dumps(printer_state(DEFAULT_HEADS)), "options": json.dumps({"plates": [3]})})
    j = wait(client, r.json()["id"], {"sliced", "failed", "needs_input"})
    assert j["state"] == "sliced" and j["plan"]["plates"] == [3]
    with open(p, "rb") as fh:
        r = client.post("/v1/jobs", headers=AUTH, files={"file": ("x.3mf", fh, "model/3mf")},
                        data={"printer": "{}", "options": json.dumps({"plates": "all"})})
    assert r.status_code == 400


def test_too_big_then_scale_and_blank_preview(client, tmp_path):
    p = make_3mf(tmp_path / "plate.3mf", colours=("#F4F4EF",), objects=[{"size": (305, 152, 2.8), "extruder": 1}],
                 blank_png=True)
    jid = post(client, p, name="matricula.3mf").json()["id"]
    j = wait(client, jid, {"needs_input", "sliced", "failed"})
    assert [q["kind"] for q in j["questions"]] == ["too_big"]
    j = client.post(f"/v1/jobs/{jid}/answers", headers=AUTH, json={"scale": True}).json()
    j = wait(client, jid, {"sliced", "failed"})
    assert j["state"] == "sliced" and j["plan"]["scale"] == pytest.approx(0.852, abs=0.001)
    png = client.get(f"/v1/jobs/{jid}/thumbnail.png", headers=AUTH).content
    from PIL import Image
    import io
    im = Image.open(io.BytesIO(png))
    # rendered from the mesh (the plate image was blank): opaque model pixels on a transparent canvas
    alpha = im.getchannel("A")
    assert im.size == (300, 300) and alpha.getextrema() == (0, 255)
    assert (242, 242, 238) in [c for _, c in im.convert("RGB").getcolors(1 << 16)]   # shaded off-white


def test_new_printer_state_replans(client, tmp_path):
    p = make_3mf(tmp_path / "o.3mf", colours=("#F4852A",), objects=[{"extruder": 1}])
    jid = post(client, p).json()["id"]
    j = wait(client, jid, {"needs_input", "sliced"})
    assert j["questions"][0]["kind"] == "no_match"
    heads = list(DEFAULT_HEADS)
    heads[1] = ("Snapmaker", "PLA", "Basic", "F2802A", True)
    j = client.post(f"/v1/jobs/{jid}/answers", headers=AUTH, json={"printer": printer_state(heads)}).json()
    j = wait(client, jid, {"sliced", "failed"})
    assert j["plan"]["assignments"][0]["toolhead"] == 1 and j["state"] == "sliced"


def test_list_and_delete(client, tmp_path):
    p = make_3mf(tmp_path / "d.3mf", colours=("#000000",))
    jid = post(client, p).json()["id"]
    assert any(j["id"] == jid for j in client.get("/v1/jobs", headers=AUTH).json()["jobs"])
    assert client.delete(f"/v1/jobs/{jid}", headers=AUTH).status_code == 204
    assert client.get(f"/v1/jobs/{jid}", headers=AUTH).status_code == 404
