#!/usr/bin/env python3
"""Command-line stand-in for the U1 Bridge app: does what the app does, step by step.

Useful for testing the backend and the (fake or real) printer without the phone.

  # slice only, using a saved printer state
  u1bridge_cli.py --backend http://localhost:18000 --secret S --printer-state heads.json model.3mf

  # full flow against a printer (fake U1 or real): read spools, slice, upload, start
  u1bridge_cli.py --backend URL --secret S --printer http://192.168.1.50:7125 model.3mf \
      --accept-close --scale --send --start --yes-the-bed-is-clear

It never starts a print unless both --start and --yes-the-bed-is-clear are given, and it always
uses Snapmaker's start call (server.files.start_local_print), never the plain Moonraker start.
Needs: pip install httpx websockets
"""
from __future__ import annotations

import argparse
import asyncio
import json
import sys
import time
from pathlib import Path

import httpx

QUERY = ("/printer/objects/query?print_task_config=filament_vendor,filament_type,filament_sub_type,"
         "filament_color_rgba,filament_exist&extruder=nozzle_diameter,nozzle_volume_type"
         "&extruder1=nozzle_diameter,nozzle_volume_type&extruder2=nozzle_diameter,nozzle_volume_type"
         "&extruder3=nozzle_diameter,nozzle_volume_type")


def say(msg: str) -> None:
    print(f"[{time.strftime('%H:%M:%S')}] {msg}", flush=True)


def read_printer(base: str, headers: dict) -> dict:
    r = httpx.get(base + QUERY, headers=headers, timeout=10)
    r.raise_for_status()
    st = r.json()["result"]["status"]
    return {"print_task_config": st["print_task_config"],
            "extruders": [st.get(k, {}) for k in ("extruder", "extruder1", "extruder2", "extruder3")]}


def printer_status(base: str, headers: dict) -> dict:
    r = httpx.get(base + "/printer/objects/query?print_stats&virtual_sdcard", headers=headers, timeout=10)
    r.raise_for_status()
    return r.json()["result"]["status"]


async def start_print(base: str, headers: dict, path: str, options: dict) -> dict:
    import websockets
    url = base.replace("http://", "ws://").replace("https://", "wss://") + "/websocket"
    async with websockets.connect(url, additional_headers=headers or None, open_timeout=10) as ws:
        await ws.send(json.dumps({"jsonrpc": "2.0", "method": "server.files.start_local_print",
                                  "params": {"path": path, "options": options}, "id": 1}))
        while True:
            msg = json.loads(await asyncio.wait_for(ws.recv(), 30))
            if msg.get("id") == 1:
                return msg


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("model", type=Path)
    ap.add_argument("--backend", required=True)
    ap.add_argument("--secret", required=True)
    ap.add_argument("--printer", help="http://host:7125 (fake U1 or real U1)")
    ap.add_argument("--api-key", help="Moonraker API key, if web auth is on")
    ap.add_argument("--printer-state", type=Path, help="JSON printer state instead of reading a printer")
    ap.add_argument("--accept-close", action="store_true", help="accept close colour matches")
    ap.add_argument("--accept-all", action="store_true", help="accept close AND no-match colours")
    ap.add_argument("--scale", action="store_true", help="accept scale-to-fit")
    ap.add_argument("--no-creator-settings", action="store_true")
    ap.add_argument("--plates", help="multi-plate projects: comma list, e.g. 2 or 1,3")
    ap.add_argument("--combine", action="store_true", help="arrange the chosen plates on one bed")
    ap.add_argument("--wait-estimates", action="store_true", help="show plate estimates before choosing")
    ap.add_argument("--out", type=Path, default=Path("out"))
    ap.add_argument("--send", action="store_true", help="upload the G-code to the printer (does not start)")
    ap.add_argument("--start", action="store_true")
    ap.add_argument("--yes-the-bed-is-clear", action="store_true")
    ap.add_argument("--bed-level", type=int, default=1)
    a = ap.parse_args()

    bh = {"Authorization": f"Bearer {a.secret}"}
    ph = {"X-Api-Key": a.api_key} if a.api_key else {}
    if a.printer_state:
        state = json.loads(a.printer_state.read_text())
    elif a.printer:
        state = read_printer(a.printer, ph)
        say("read printer spools: " + ", ".join(
            f"T{i} {t}/{c[:6]}" for i, (t, c) in enumerate(zip(state["print_task_config"]["filament_type"],
                                                               state["print_task_config"]["filament_color_rgba"]))))
    else:
        ap.error("give --printer or --printer-state")

    c = httpx.Client(base_url=a.backend, headers=bh, timeout=60)
    with a.model.open("rb") as fh:
        r = c.post("/v1/jobs", files={"file": (a.model.name, fh, "model/3mf")},
                   data={"printer": json.dumps(state),
                         "options": json.dumps({"keep_creator_settings": not a.no_creator_settings})})
    r.raise_for_status()
    job = r.json()
    jid = job["id"]
    say(f"job {jid} created")
    answered = False
    t0 = time.time()
    while job["state"] not in ("sliced", "failed", "rejected"):
        time.sleep(1)
        job = c.get(f"/v1/jobs/{jid}").json()
        if job["state"] == "needs_input" and job["questions"][0]["kind"] == "choose_plates":
            q = job["questions"][0]
            if a.wait_estimates and q["estimates"]["state"] == "pending":
                continue
            for p in q["plates"]:
                e = q["estimates"]["plates"].get(str(p["plate"]), {})
                say(f"plate {p['plate']}: {', '.join(p['objects'])} | colours {p['colours']} | "
                    f"{e.get('estimate_text', '?')} {e.get('filament_g', '?')} g")
            comb = q["estimates"].get("combined")
            say(f"combine: {q['combine']} | groups: {q.get('groups')} | combined estimate: "
                f"{comb and (comb['estimate_text'], comb['filament_g'], str(comb['tool_changes']) + ' tool changes')}")
            if not a.plates:
                say("multi-plate project: pass --plates (and --combine)")
                return 2
            ans = {"plates": [int(x) for x in a.plates.split(",")], "combine": a.combine}
            say(f"answering: {ans}")
            job = c.post(f"/v1/jobs/{jid}/answers", json=ans).json()
            continue
        if job["state"] == "needs_input":
            for q in job["questions"]:
                say(f"question ({q['kind']}): {q['message']}")
            ans: dict = {}
            acc = [q["filament"] for q in job["questions"] if
                   (q["kind"] == "close_match" and (a.accept_close or a.accept_all)) or
                   (q["kind"] == "no_match" and a.accept_all)]
            if acc:
                ans["accept"] = acc
            if any(q["kind"] == "too_big" for q in job["questions"]) and a.scale:
                ans["scale"] = True
            unresolved = [q for q in job["questions"] if not (
                (q["kind"] in ("close_match", "no_match") and q.get("filament") in acc) or (q["kind"] == "too_big" and a.scale))]
            if unresolved or answered:
                say("stopping: these need a decision the flags don't cover")
                return 2
            say(f"answering: {ans}")
            job = c.post(f"/v1/jobs/{jid}/answers", json=ans).json()
            answered = True
    if job["state"] != "sliced":
        say(f"{job['state']}: {job['error']['message']}")
        print(c.get(f"/v1/jobs/{jid}/log").text[-3000:])
        return 1
    res = job["result"]
    say(f"sliced in {time.time() - t0:.0f}s: {res['estimate_text']}, {sum(res['filament_g']):.1f} g, "
        f"toolheads {res['toolheads_used']}, preset {job['plan']['process_preset']}")
    for asg in job["plan"]["assignments"]:
        say(f"  filament {asg['filament']} -> T{asg['toolhead']} ({asg['level']}, ΔE {asg['delta_e']})")
    a.out.mkdir(parents=True, exist_ok=True)
    gpath = a.out / res["gcode_name"]
    with c.stream("GET", f"/v1/jobs/{jid}/gcode") as s, gpath.open("wb") as fh:
        for chunk in s.iter_bytes():
            fh.write(chunk)
    (a.out / (gpath.stem + ".png")).write_bytes(c.get(f"/v1/jobs/{jid}/thumbnail.png").content)
    say(f"downloaded {gpath} ({gpath.stat().st_size / 1e6:.1f} MB)")

    if not a.send:
        return 0
    if not a.printer:
        ap.error("--send needs --printer")
    st = printer_status(a.printer, ph)
    if st["print_stats"]["state"] in ("printing", "paused"):
        say("the printer is busy; not uploading")
        return 3
    with gpath.open("rb") as fh:
        r = httpx.post(a.printer + "/server/files/upload", headers=ph, timeout=600,
                       files={"file": (gpath.name, fh, "text/x-gcode")}, data={"root": "gcodes", "print": "false"})
    r.raise_for_status()
    path = r.json()["result"]["item"]["path"]
    say(f"uploaded to printer as {path} (not started)")
    if not a.start:
        return 0
    if not a.yes_the_bed_is_clear:
        say("not starting: pass --yes-the-bed-is-clear to confirm")
        return 0
    now = read_printer(a.printer, ph)
    snap = job["plan"]["toolheads_snapshot"]
    ptc = now["print_task_config"]
    for s in snap:
        i = s["toolhead"]
        if ptc["filament_type"][i] != s["type"] or "#" + ptc["filament_color_rgba"][i][:6].upper() != s["colour"]:
            say(f"loaded filaments changed on T{i} since slicing; not starting")
            return 4
    opts = dict(res["start_options"], bed_level=a.bed_level)
    resp = asyncio.run(start_print(a.printer, ph, path, opts))
    say(f"start_local_print -> {json.dumps(resp.get('result') or resp.get('error'))}")
    if not resp.get("result") or resp["result"].get("state") != "success":
        return 5
    for _ in range(600):
        st = printer_status(a.printer, ph)
        ps = st["print_stats"]
        say(f"printer: {ps['state']} {st['virtual_sdcard'].get('progress', 0) * 100:.0f}% layer "
            f"{(ps.get('info') or {}).get('current_layer')}/{(ps.get('info') or {}).get('total_layer')}")
        if ps["state"] in ("complete", "cancelled", "error", "standby"):
            break
        time.sleep(5)
    return 0


if __name__ == "__main__":
    sys.exit(main())
