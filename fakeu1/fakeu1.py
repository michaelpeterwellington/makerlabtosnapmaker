"""Fake Snapmaker U1: the Moonraker subset U1 Bridge uses, for development before the printer arrives.

Behaviour is modelled on Snapmaker's open-source firmware (u1-moonraker 2.0.0/2.1.0, u1-klipper):
  * `print_task_config` per-toolhead filament fields, `extruder`..`extruder3` nozzle fields;
  * upload to the gcodes root, PNG thumbnails parsed from '; thumbnail begin' blocks into .thumbs/;
  * websocket JSON-RPC `server.files.start_local_print` with `options.map_table`, booleans as ints,
    and the checks Klipper's SET_PRINT_TASK_PARAMETERS makes (empty toolhead, wrong material,
    wrong nozzle) - plus the plain start, which "works" but is flagged as skipping per-job setup.
It moves nothing and heats nothing: a print is a timer.
"""
from __future__ import annotations

import asyncio
import base64
import json
import os
import re
import time
from pathlib import Path

from fastapi import FastAPI, File, Form, Request, UploadFile, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse, HTMLResponse, JSONResponse

API_KEY = os.environ.get("FAKE_API_KEY") or None
PRINT_SECONDS = float(os.environ.get("FAKE_PRINT_SECONDS", "120"))
ROOT = Path(os.environ.get("FAKE_DATA_DIR", "/tmp/fakeu1"))
GCODES = ROOT / "gcodes"

DEFAULT_HEADS = [
    {"vendor": "Snapmaker", "type": "PLA", "sub_type": "Basic", "color": "F2F2EE", "exist": True},
    {"vendor": "Snapmaker", "type": "PLA", "sub_type": "Matte", "color": "C3322A", "exist": True},
    {"vendor": "Snapmaker", "type": "PLA", "sub_type": "Basic", "color": "1C1C1C", "exist": True},
    {"vendor": "Generic", "type": "PLA", "sub_type": "NONE", "color": "2E5F35", "exist": True},
]


class State:
    def __init__(self) -> None:
        self.reset()

    def reset(self) -> None:
        self.heads = [dict(h, nozzle=0.4, volume="standard") for h in DEFAULT_HEADS]
        self.files: dict[str, dict] = {}
        self.job: dict | None = None
        self.events: list[dict] = []
        GCODES.mkdir(parents=True, exist_ok=True)
        for p in GCODES.rglob("*"):
            if p.is_file():
                p.unlink()

    def event(self, kind: str, detail: str, level: str = "info") -> None:
        self.events.append({"ts": time.strftime("%H:%M:%S"), "kind": kind, "detail": detail, "level": level})
        self.events = self.events[-300:]

    # --- simulated print -------------------------------------------------------------
    def tick(self) -> None:
        j = self.job
        if not j or j["state"] != "printing":
            return
        elapsed = time.time() - j["started"] - j["paused_total"]
        j["progress"] = min(1.0, elapsed / PRINT_SECONDS)
        j["current_layer"] = max(1, round(j["total_layer"] * j["progress"]))
        if j["progress"] >= 1.0:
            j["state"] = "complete"
            self.event("print", f"{j['filename']} complete")

    def print_stats(self) -> dict:
        self.tick()
        j = self.job
        if not j:
            return {"state": "standby", "filename": "", "print_duration": 0.0, "total_duration": 0.0,
                    "info": {"current_layer": None, "total_layer": None}, "message": ""}
        return {"state": j["state"], "filename": j["filename"],
                "print_duration": max(0.0, time.time() - j["started"] - j["paused_total"]),
                "total_duration": time.time() - j["started"],
                "info": {"current_layer": j["current_layer"], "total_layer": j["total_layer"]},
                "message": j.get("message", "")}

    def objects(self) -> dict:
        ps = self.print_stats()
        j = self.job
        h = self.heads
        ptc = {
            "filament_vendor": [x["vendor"] if x["exist"] else "NONE" for x in h],
            "filament_type": [x["type"] if x["exist"] else "NONE" for x in h],
            "filament_sub_type": [x["sub_type"] if x["exist"] else "NONE" for x in h],
            "filament_color": [int("FF" + x["color"], 16) for x in h],
            "filament_color_rgba": [x["color"].upper() + "FF" for x in h],
            "filament_color_multi": [{"nums": 1, "alpha": 255, "mode": 0, "colors": [x["color"].upper()]} for x in h],
            "filament_exist": [bool(x["exist"]) for x in h],
            "filament_official": [False] * 4, "filament_edit": [bool(x["exist"]) for x in h],
            "filament_soft": [x["type"] == "TPU" for x in h], "filament_sku": [0] * 4,
            "extruder_map_table": (j["map_list"] if j else list(range(4))) + list(range(4, 32)),
            "extruders_used": j["extruders_used"] if j else [False] * 4,
            "auto_bed_leveling": bool(j and j.get("bed_level")), "flow_calibrate": bool(j and j.get("flow_calibrate")),
            "time_lapse_camera": False,
        }
        out = {
            "print_task_config": ptc,
            "print_stats": ps,
            "virtual_sdcard": {"progress": j["progress"] if j else 0.0, "is_active": bool(j and j["state"] == "printing"),
                               "file_path": str(GCODES / j["filename"]) if j else None, "file_position": 0},
            "display_status": {"progress": j["progress"] if j else 0.0, "message": None},
            "webhooks": {"state": "ready", "state_message": "Printer is ready"},
        }
        for i, name in enumerate(["extruder", "extruder1", "extruder2", "extruder3"]):
            out[name] = {"temperature": 25.0, "target": 0.0, "nozzle_diameter": h[i]["nozzle"],
                         "nozzle_volume_type": h[i]["volume"], "extruder_index": i}
        return out


S = State()
app = FastAPI(title="Fake Snapmaker U1", docs_url=None, redoc_url=None)


def _filter(obj: dict, wanted: dict[str, list[str] | None]) -> dict:
    out = {}
    for name, fields in wanted.items():
        if name not in obj:
            continue
        out[name] = obj[name] if not fields else {k: v for k, v in obj[name].items() if k in fields}
    return out


def _parse_query(params) -> dict[str, list[str] | None]:
    wanted = {}
    for k in params.keys():
        v = params.get(k)
        wanted[k] = [f for f in v.split(",") if f] if v else None
    return wanted


@app.middleware("http")
async def key_check(request: Request, call_next):
    p = request.url.path
    if API_KEY and p not in ("/", "/favicon.ico") and request.headers.get("x-api-key") != API_KEY:
        return JSONResponse({"error": {"code": 401, "message": "Unauthorized"}}, status_code=401)
    if not p.startswith("/fake") and p not in ("/", "/favicon.ico"):
        S.event("http", f"{request.method} {p}{('?' + request.url.query) if request.url.query else ''}")
    return await call_next(request)


# ---------------- Moonraker HTTP ----------------
@app.get("/server/info")
async def server_info():
    return {"result": {"klippy_connected": True, "klippy_state": "ready", "moonraker_version": "fake-u1 (2.1.0 shape)",
                       "components": ["file_manager", "job_queue", "snapmakercloud", "history", "octoprint_compat"]}}


@app.get("/printer/info")
async def printer_info():
    return {"result": {"state": "ready", "state_message": "Printer is ready", "hostname": "lava",
                       "software_version": "fake-u1"}}


@app.get("/access/info")
async def access_info():
    return {"result": {"default_source": "moonraker", "login_required": bool(API_KEY), "trusted": not API_KEY}}


@app.get("/server/job_queue/status")
async def job_queue():
    return {"result": {"queued_jobs": [], "queue_state": "ready"}}


@app.api_route("/printer/objects/query", methods=["GET", "POST"])
async def objects_query(request: Request):
    wanted = _parse_query(request.query_params)
    if request.method == "POST":
        try:
            body = await request.json()
            wanted.update(body.get("objects", {}))
        except ValueError:
            pass
    return {"result": {"eventtime": time.monotonic(), "status": _filter(S.objects(), wanted)}}


@app.get("/printer/objects/list")
async def objects_list():
    return {"result": {"objects": list(S.objects().keys()) + ["filament_detect", "filament_feed left", "filament_feed right"]}}


THUMB_RE = re.compile(r"; thumbnail begin (\d+)x(\d+) (\d+)\n((?:; [A-Za-z0-9+/=]+\n)+); thumbnail end")


def _metadata(path: Path) -> dict:
    size = path.stat().st_size
    with path.open("rb") as fh:
        head = fh.read(200_000).decode("utf-8", "replace")
        fh.seek(max(0, size - 300_000))
        tail = fh.read().decode("utf-8", "replace")

    def grab(pat, text=tail, conv=str, default=None):
        m = re.search(pat, text, re.M)
        return conv(m.group(1)) if m else default

    grams = grab(r"^; filament used \[g\] = (.+)$", conv=lambda s: [float(x) for x in s.split(",")], default=[])
    types = grab(r"^; filament_type = (.+)$", conv=lambda s: s.split(";"), default=[])
    nozzles = grab(r"^; nozzle_diameter = (.+)$", conv=lambda s: [float(x) for x in s.split(",")], default=[])
    est = grab(r"^; estimated printing time \(normal mode\) = (.+)$", default="")
    secs = sum(int(n) * {"d": 86400, "h": 3600, "m": 60, "s": 1}[u] for n, u in re.findall(r"(\d+)\s*([dhms])", est))
    thumbs = []
    thumb_dir = GCODES / ".thumbs"
    thumb_dir.mkdir(exist_ok=True)
    for m in THUMB_RE.finditer(head):
        w, h = int(m.group(1)), int(m.group(2))
        png = base64.b64decode("".join(l[2:] for l in m.group(4).splitlines()))
        tp = thumb_dir / f"{path.stem}-{w}x{h}.png"
        tp.write_bytes(png)
        thumbs.append({"width": w, "height": h, "size": len(png), "thumbnail_path": f".thumbs/{tp.name}",
                       "relative_path": f".thumbs/{tp.name}"})
    return {"filename": path.name, "size": size, "modified": path.stat().st_mtime,
            "slicer": grab(r"^; generated by (\S+ \S+) ", head, default="unknown"),
            "estimated_time": secs, "filament_weights": grams, "filament_type": types,
            "nozzle_diameters": nozzles, "layer_count": grab(r"^; total layers count = (\d+)", conv=int, default=0),
            "thumbnails": thumbs}


@app.post("/server/files/upload", status_code=201)
async def upload(file: UploadFile = File(...), root: str = Form("gcodes"), path: str = Form(""),
                 print_: str = Form("false", alias="print")):
    name = Path(file.filename or "upload.gcode").name
    dest = GCODES / path / name
    dest.parent.mkdir(parents=True, exist_ok=True)
    with dest.open("wb") as fh:
        while chunk := await file.read(1 << 20):
            fh.write(chunk)
    meta = _metadata(dest)
    S.files[name] = meta
    S.event("upload", f"{name} ({meta['size'] / 1e6:.1f} MB, {len(meta['thumbnails'])} thumbnails, slicer {meta['slicer']})")
    started = False
    if print_ == "true":
        _plain_start(name)
        started = True
    return {"result": {"item": {"path": name, "root": root, "modified": meta["modified"], "size": meta["size"]},
                       "print_started": started, "print_queued": False, "action": "create_file"}}


@app.get("/server/files/list")
async def files_list():
    return {"result": [{"path": n, "modified": m["modified"], "size": m["size"]} for n, m in S.files.items()]}


@app.get("/server/files/metadata")
async def files_metadata(filename: str):
    if filename not in S.files:
        return JSONResponse({"error": {"code": 404, "message": f"Metadata not available for <{filename}>"}}, 404)
    return {"result": S.files[filename]}


@app.get("/server/files/thumbnails")
async def files_thumbnails(filename: str):
    m = S.files.get(filename)
    return {"result": m["thumbnails"] if m else []}


@app.get("/server/files/gcodes/{rel:path}")
async def files_get(rel: str):
    p = (GCODES / rel).resolve()
    if not str(p).startswith(str(GCODES.resolve())) or not p.is_file():
        return JSONResponse({"error": {"code": 404, "message": "File not found"}}, 404)
    return FileResponse(p)


def _busy() -> bool:
    S.tick()
    return bool(S.job and S.job["state"] in ("printing", "paused"))


def _begin(name: str, method: str, map_list: list[int], used: list[bool], opts: dict) -> None:
    meta = S.files[name]
    S.job = {"filename": name, "state": "printing", "started": time.time(), "paused_total": 0.0, "paused_at": None,
             "progress": 0.0, "current_layer": 0, "total_layer": meta.get("layer_count") or 100,
             "map_list": map_list, "extruders_used": used, "method": method, **opts}


def _plain_start(name: str) -> None:
    if _busy():
        raise ValueError("Printer is busy")
    _begin(name, "plain", list(range(4)), [False] * 4, {})
    S.event("start", f"PLAIN START of {name}: SDCARD_PRINT_FILE without SET_PRINT_TASK_PARAMETERS. On a real U1 this "
                     f"skips auto-feed, tool checks, flow calibration and bed mesh. U1 Bridge should never do this.", "warn")


@app.post("/printer/print/start")
async def print_start(filename: str):
    try:
        _plain_start(filename)
    except ValueError as e:
        return JSONResponse({"error": {"code": 400, "message": str(e)}}, 400)
    return {"result": "ok"}


def _norm(t: str) -> str:
    t = (t or "").upper()
    return "PETG" if t.startswith("PETG") else t.split("-")[0].split(" ")[0]


def start_local_print(params: dict) -> dict:
    path = params.get("path", "")
    opts = params.get("options") or {}
    name = Path(path).name
    if name not in S.files:
        return {"state": "error", "message": f"File {path} does not exist"}
    if _busy():
        return {"state": "error", "message": "Printer is busy"}
    for k in ("bed_level", "flow_calibrate", "time_lapse_camera"):
        if k in opts and not (isinstance(opts[k], int) and not isinstance(opts[k], bool)):
            # Moonraker sends str(v); Klipper's get_int('True') fails. Booleans must be 0/1.
            return {"state": "error", "message": f"Unable to parse '{str(opts[k])}' as an int for {k.upper()}"}
    mt = opts.get("map_table", [[i, i] for i in range(4)])
    if not (isinstance(mt, list) and all(isinstance(p, list) and len(p) == 2 and all(isinstance(x, int) for x in p) for p in mt)):
        return {"state": "error", "message": "MAP_TABLE must be a list of [logical, physical] int pairs"}
    map_list = list(range(32))
    for logical, physical in mt:
        if not (0 <= logical < 32 and 0 <= physical < 4):
            return {"state": "error", "message": f"MAP_TABLE entry {[logical, physical]} out of range"}
        map_list[logical] = physical
    meta = S.files[name]
    grams = meta["filament_weights"] or []
    used = [False] * 4
    for logical, g in enumerate(grams):
        if g <= 0:
            continue
        phys = map_list[logical]
        used[phys] = True
        head = S.heads[phys]
        if not head["exist"]:
            return {"state": "error", "message": f"Extruder {phys} has no filament loaded"}
        want = meta["filament_type"][logical] if logical < len(meta["filament_type"]) else ""
        if want and _norm(want) != _norm(head["type"]):
            return {"state": "error", "message": f"Filament type mismatch on extruder {phys}: file wants {want}, loaded {head['type']}"}
        nz = meta["nozzle_diameters"][logical] if logical < len(meta["nozzle_diameters"]) else head["nozzle"]
        if abs(nz - head["nozzle"]) > 1e-3:
            return {"state": "error", "message": f"Nozzle diameter mismatch on extruder {phys}: file {nz}, installed {head['nozzle']}"}
    _begin(name, "start_local_print", map_list[:4], used, {k: opts.get(k, 0) for k in ("bed_level", "flow_calibrate", "time_lapse_camera")})
    S.event("start", f"start_local_print {name}: map_table={mt}, toolheads used {[i for i, u in enumerate(used) if u]}, "
                     f"bed_level={opts.get('bed_level', 0)} flow_calibrate={opts.get('flow_calibrate', 0)} (full U1 start sequence)")
    return {"state": "success", "message": "Print started", "filename": name}


def _control(action: str) -> dict | None:
    j = S.job
    S.tick()
    if not j or j["state"] not in ("printing", "paused"):
        return {"code": 400, "message": "No print in progress"}
    if action == "pause" and j["state"] == "printing":
        j["state"], j["paused_at"] = "paused", time.time()
    elif action == "resume" and j["state"] == "paused":
        j["paused_total"] += time.time() - (j["paused_at"] or time.time())
        j["state"] = "printing"
    elif action == "cancel":
        j["state"] = "cancelled"
    S.event("control", f"{action} -> {j['state']}")
    return None


@app.post("/printer/print/{action}")
async def print_control(action: str):
    if action not in ("pause", "resume", "cancel"):
        return JSONResponse({"error": {"code": 404, "message": "Not found"}}, 404)
    err = _control(action)
    return JSONResponse({"error": err}, 400) if err else {"result": "ok"}


@app.post("/printer/gcode/script")
async def gcode_script(script: str):
    S.event("gcode", script)
    m = re.match(r'SDCARD_PRINT_FILE_WITH_PARAMETERS FILENAME="?([^"\s]+)"?', script)
    if m:
        res = start_local_print({"path": m.group(1), "options": {}})
        if res["state"] != "success":
            return JSONResponse({"error": {"code": 400, "message": res["message"]}}, 400)
    return {"result": "ok"}


# ---------------- Moonraker websocket (JSON-RPC 2.0) ----------------
@app.websocket("/websocket")
async def websocket(ws: WebSocket):
    if API_KEY and ws.headers.get("x-api-key") != API_KEY:
        await ws.close(code=4001)
        return
    await ws.accept()
    subs: dict[str, list[str] | None] = {}

    async def pusher():
        while True:
            await asyncio.sleep(1)
            if subs:
                await ws.send_text(json.dumps({"jsonrpc": "2.0", "method": "notify_status_update",
                                               "params": [_filter(S.objects(), subs), time.monotonic()]}))

    task = asyncio.create_task(pusher())
    try:
        while True:
            msg = json.loads(await ws.receive_text())
            mid, method, params = msg.get("id"), msg.get("method"), msg.get("params") or {}
            S.event("ws", f"{method} {json.dumps(params)[:300]}")
            result, error = None, None
            if method == "server.info":
                result = (await server_info())["result"]
            elif method == "printer.info":
                result = (await printer_info())["result"]
            elif method == "printer.objects.query":
                result = {"eventtime": time.monotonic(), "status": _filter(S.objects(), params.get("objects", {}))}
            elif method == "printer.objects.subscribe":
                subs = dict(params.get("objects", {}))
                result = {"eventtime": time.monotonic(), "status": _filter(S.objects(), subs)}
            elif method == "server.files.start_local_print":
                result = start_local_print(params)
            elif method in ("printer.print.pause", "printer.print.resume", "printer.print.cancel"):
                err = _control(method.rsplit(".", 1)[1])
                error = err and {"code": -32000, "message": err["message"]}
                result = None if err else "ok"
            elif method == "printer.print.start":
                try:
                    _plain_start(params.get("filename", ""))
                    result = "ok"
                except ValueError as e:
                    error = {"code": -32000, "message": str(e)}
            elif method == "server.files.list":
                result = (await files_list())["result"]
            else:
                error = {"code": -32601, "message": f"Method not found: {method}"}
            reply = {"jsonrpc": "2.0", "id": mid}
            reply["error" if error else "result"] = error or result
            await ws.send_text(json.dumps(reply))
    except WebSocketDisconnect:
        pass
    finally:
        task.cancel()


# ---------------- development extras ----------------
@app.get("/fake/state")
async def fake_state():
    return {"heads": S.heads, "print_stats": S.print_stats(), "job": S.job, "files": list(S.files.values()),
            "print_seconds": PRINT_SECONDS}


@app.post("/fake/toolheads/{n}")
async def fake_toolhead(n: int, request: Request):
    body = await request.json()
    h = S.heads[n]
    for k in ("vendor", "type", "sub_type", "exist", "nozzle"):
        if k in body:
            h[k] = body[k]
    if "color" in body:
        h["color"] = str(body["color"]).lstrip("#").upper()[:6]
    S.event("fake", f"T{n} set to {h['vendor']} {h['type']} {h['sub_type']} #{h['color']} exist={h['exist']}")
    return h


@app.post("/fake/reset")
async def fake_reset():
    S.reset()
    S.event("fake", "reset")
    return {"ok": True}


@app.get("/fake/events")
async def fake_events():
    return {"events": S.events}


@app.get("/", response_class=HTMLResponse)
async def page():
    return (Path(__file__).parent / "page.html").read_text()
