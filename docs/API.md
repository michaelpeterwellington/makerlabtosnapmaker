# U1 Bridge API contract

There are two APIs: the **backend** (our slicing service on Railway) and the **printer** (Moonraker on
the Snapmaker U1, or the fake U1 in `fakeu1/`). The Android app talks to both. The backend never
talks to the printer or to MakerWorld.

All JSON uses `snake_case`. Times are ISO-8601 UTC strings. Colours are `#RRGGBB` (upper case).
Filament indices in the backend API are **1-based** (as in a 3MF). Toolhead indices are **0-based**
(T0–T3, as on the printer).

---

## 1. Backend

Base URL: e.g. `https://u1-bridge.up.railway.app`. Every route except `GET /v1/health` needs
`Authorization: Bearer <BRIDGE_SECRET>`; a wrong or missing secret returns `401`.

On Railway with Serverless sleep, the first request after idle can return `502`/`503`: clients
retry with backoff (1 s, 2 s, 4 s, 8 s, then give up).

### 1.1 Printer state (sent by the app)

The app reads the printer and forwards the raw Moonraker objects; the backend does all the parsing.

```json
{
  "print_task_config": {
    "filament_vendor":    ["Snapmaker", "Snapmaker", "Snapmaker", "Generic"],
    "filament_type":      ["PLA", "PLA", "PLA", "PLA"],
    "filament_sub_type":  ["Basic", "Matte", "Basic", "NONE"],
    "filament_color_rgba":["F2F2EEFF", "C3322AFF", "1C1C1CFF", "2E5F35FF"],
    "filament_exist":     [true, true, true, true]
  },
  "extruders": [
    {"nozzle_diameter": 0.4, "nozzle_volume_type": "standard"},
    {"nozzle_diameter": 0.4, "nozzle_volume_type": "standard"},
    {"nozzle_diameter": 0.4, "nozzle_volume_type": "standard"},
    {"nozzle_diameter": 0.4, "nozzle_volume_type": "standard"}
  ]
}
```

`print_task_config` is the `status.print_task_config` object from Moonraker as-is (extra fields are
ignored). `extruders` is `extruder`, `extruder1`, `extruder2`, `extruder3` in order.

### 1.2 Routes

| Method & path | Request | Response |
|---|---|---|
| `GET /v1/health` | – | `200 {"ok": true, "slicer": "Snapmaker Orca 2.4.2", "profiles": "<hash>", "queue": 0}` |
| `POST /v1/jobs` | multipart: `file` (the `.3mf`), `printer` (JSON string, §1.1), `options` (JSON string, optional: `{"keep_creator_settings": true, "plates": [2], "combine": false}`; `plates` pre-selects plates of a multi-plate project and skips the `choose_plates` question) | `202` Job (§1.3). `400` not a 3MF, `413` too large. |
| `GET /v1/jobs` | – | `200 {"jobs": [Job, ...]}` newest first (only jobs still in memory) |
| `GET /v1/jobs/{id}` | – | `200` Job, `404` unknown or expired |
| `POST /v1/jobs/{id}/answers` | JSON Answers (§1.4) | `200` Job. `409` if the job is not in `needs_input`. |
| `GET /v1/jobs/{id}/gcode` | – | `200` `text/x-gcode`, `Content-Disposition: attachment; filename="<gcode_name>"`. `409` if not `sliced`. |
| `GET /v1/jobs/{id}/thumbnail.png` | – | `200` 300×300 PNG (after slicing) |
| `GET /v1/jobs/{id}/plates/{n}.png` | – | `200` preview of plate *n* of the original project (available once analysed) |
| `GET /v1/jobs/{id}/log` | – | `200` `text/plain`: pre-processor report, slicer command, slicer log tail |
| `DELETE /v1/jobs/{id}` | – | `204` |

### 1.3 Job

```json
{
  "id": "j_7f3a2c9e",
  "name": "Snoopy with Christmas Gift",
  "state": "needs_input",
  "created_at": "2026-11-29T18:40:00Z",
  "updated_at": "2026-11-29T18:40:04Z",
  "analysis": {
    "plates": 1,
    "size_mm": [34.0, 55.0, 80.0],
    "source_printer": "Bambu Lab P1S",
    "creator_layer_height": 0.2,
    "filaments": [
      {"index": 1, "colour": "#FFFFFF", "type": "PLA"},
      {"index": 2, "colour": "#C12E1F", "type": "PLA"}
    ],
    "creator_settings": {"enable_support": "1", "support_type": "tree(auto)", "sparse_infill_density": "10%"},
    "plate_list": [
      {"plate": 1, "objects": ["Snoopy"], "instances": 1, "filaments": [1, 2], "colours": ["#FFFFFF", "#C12E1F"],
       "size_mm": [34.0, 55.0, 80.0]}
    ]
  },
  "plan": {
    "assignments": [
      {"filament": 1, "toolhead": 0, "delta_e": 2.1, "level": "ok", "accepted": true},
      {"filament": 4, "toolhead": 3, "delta_e": 14.2, "level": "close", "accepted": false}
    ],
    "process_preset": "0.20mm Standard @Snapmaker U1 (0.4 nozzle)",
    "filament_presets": ["Snapmaker PLA Basic @U1", "Snapmaker PLA Matte @U1", "Snapmaker PLA Basic @U1", "Generic PLA"],
    "keep_creator_settings": true,
    "scale": 1.0,
    "plates": [1],
    "combine": false,
    "toolheads_snapshot": [
      {"toolhead": 0, "type": "PLA", "colour": "#F2F2EE"},
      {"toolhead": 3, "type": "PLA", "colour": "#2E5F35"}
    ]
  },
  "questions": [
    {"id": "q_close_4", "kind": "close_match", "filament": 4, "toolhead": 3, "delta_e": 14.2,
     "message": "Green is only a close match for Dark green on T3 (ΔE 14)."}
  ],
  "result": null,
  "error": null
}
```

**States**

| state | meaning | next |
|---|---|---|
| `analysing` | reading the 3MF | `needs_input`, `queued`, `rejected`, `failed` |
| `needs_input` | `questions` is non-empty; waiting for `POST answers` | `queued` |
| `queued` | waiting for the slicer (one job at a time) | `slicing` |
| `slicing` | slicer running | `sliced`, `failed` |
| `sliced` | `result` is set; G-code ready | terminal (for the backend) |
| `rejected` | the file can't be handled (`error.code` says why) | terminal |
| `failed` | something went wrong (`error` set) | terminal |

**`level`** for an assignment: `ok` (ΔE ≤ 10), `close` (10 < ΔE ≤ 25), `none` (ΔE > 25),
`material` (the toolhead holds a different material), `merged` (two filaments share a toolhead
because you merged them), `empty` (the toolhead has no filament).

**Question kinds**

| kind | fields | resolved by |
|---|---|---|
| `close_match` | `filament`, `toolhead`, `delta_e` | `accept: [filament]`, or `mapping` to another toolhead |
| `no_match` | `filament`, `toolhead` (best candidate), `delta_e` | `accept: [filament]` (print it in that colour anyway), `mapping`, or new `printer` state |
| `material_missing` | `filament`, `material` | `mapping` to a toolhead of the right material, or new `printer` state |
| `too_many_colours` | `count`, `suggestions: [[from, into], ...]` (nearest pairs) | `mapping` covering every filament (several filaments may share a toolhead = merge) |
| `too_big` | `size_mm`, `bed_mm`, `scale` (suggested, e.g. 0.852) | `scale: true` |
| `nozzle_mismatch` | `toolhead`, `nozzle_diameter` | new `printer` state (only 0.4 mm is supported) |
| `choose_plates` | see below; asked alone, before any colour questions | `plates: [n]`, or `plates: [a, b, ...]` + `combine: true` |

**Multi-plate projects (`choose_plates`).** `analysis.filaments` and the colour questions cover only the
chosen plates, so this question comes first and alone:

```json
{"id": "q_plates", "kind": "choose_plates",
 "message": "This project has 3 plates. Print one, all of them one after another, or combine them.",
 "plates": [
   {"plate": 1, "objects": ["Skadis"], "instances": 1, "filaments": [1], "colours": ["#CCCCCC"], "size_mm": [80, 80, 120]},
   {"plate": 2, "objects": ["Inner Box", "Bottom Plate", "Thread Cap"], "instances": 3, "filaments": [2], "colours": ["#FD8008"], "size_mm": [152, 117, 100]},
   {"plate": 3, "objects": ["Base", "Rollor Plate", "Assembly"], "instances": 3, "filaments": [1], "colours": ["#CCCCCC"], "size_mm": [135, 71, 28]}],
 "combine": {"possible": true, "reason": null},
 "groups": [[1, 3], [2]],
 "estimates": {"state": "ready",
   "plates": {"1": {"estimate_s": 10758, "estimate_text": "2h 59m", "filament_g": 97.1},
              "2": {"estimate_s": 10064, "estimate_text": "2h 47m", "filament_g": 117.0},
              "3": {"estimate_s": 2742, "estimate_text": "45m", "filament_g": 24.5}},
   "combined": {"estimate_s": 32605, "estimate_text": "9h 03m", "filament_g": 280.9, "tool_changes": 501}}}
```

- `combine.possible` is false (with a plain-English `reason`) when the plates use more than 4 colours
  together, use different per-plate settings, or clearly won't fit on one bed.
- `groups` lists plates that share exactly the same colours. It is present only when grouping
  gives fewer prints than plates, e.g. `[[1, 3], [2]]` = "plates 1 + 3 together (grey, no colour
  changes), then plate 2".
- `estimates` are worked out in the background with a provisional colour match. `state` is
  `pending`, then `ready` (or `failed`). The question can be answered before they arrive. The
  estimate for a group is the sum of its plates.
- The app implements the choices like this:
  - **One plate:** answer `{"plates": [2]}`.
  - **All, one after another:** answer `{"plates": [1]}`, then `POST /v1/jobs` once per other
    plate with the same file and `options.plates = [n]`.
  - **All on one bed:** answer `{"plates": [1, 2, 3], "combine": true}`.
  - **Group by colour:** answer the first group with `combine: true` (or as a single plate if it
    has one), then post a new job for each other group.
- A combined job is arranged automatically on the U1 bed (prime tower in a fixed corner).
- After every slice the backend counts the parts in the G-code. If any are missing (e.g. outside
  the bed), the job fails with `error.code = "parts_missing"`: it never sends a print with parts
  silently left out.

**`result`** (when `sliced`)

```json
{
  "gcode_name": "Snoopy_with_Christmas_Gift_j7f3a2c.gcode",
  "gcode_bytes": 13697712,
  "estimate_s": 14061,
  "estimate_text": "3h 54m",
  "filament_g": [38.1, 9.6, 7.9, 10.4],
  "toolheads_used": [0, 1, 2, 3],
  "layer_count": 400,
  "start_options": {"map_table": [[0, 0], [1, 1], [2, 2], [3, 3]], "bed_level": 1, "flow_calibrate": 0, "time_lapse_camera": 0}
}
```

The G-code is sliced so that **filament k of the file prints on toolhead k−1 physically**, so
`map_table` is the identity. The app passes `start_options` to the printer unchanged, overriding
`bed_level`, `flow_calibrate` and `time_lapse_camera` with what you choose on the confirm screen.

**`error`**: `{"code": "slicer_crashed" | "slicer_error" | "parts_missing" | "not_a_project" | "too_many_colours_unresolved" | "timeout" | "internal", "message": "plain-English reason", "detail": "technical detail"}`

### 1.4 Answers

```json
{
  "accept":  [4],
  "mapping": {"4": 1},
  "scale":   true,
  "printer": { "...": "printer state as in §1.1, after you changed spools" },
  "plates":  [1, 3],
  "combine": true,
  "keep_creator_settings": true
}
```

All fields are optional. `mapping` keys are filament indices (strings), values are toolheads.
A `mapping` replaces the planner's choice for those filaments only. Sending `printer` re-plans from
scratch with the new spools (previous acceptances are kept only if the toolhead didn't change).

### 1.5 Notifications

If `NTFY_URL` is set, the backend posts to it when a job reaches `needs_input`, `sliced`, `failed`
or `rejected`. `Title`: model name; body: the state in words; `Click: u1bridge://job/<id>`;
`Tags: printer`. The ntfy app shows it; tapping opens the U1 Bridge app at that job.

---

## 2. Printer (Moonraker subset the app uses)

Base URL: `http://<printer>:7125`. On a trusted network no auth is needed. If Moonraker web
authentication is on, send `X-Api-Key: <key>` on every request (and as `?token=` is not used).

| Purpose | Call |
|---|---|
| Health | `GET /server/info` → `result.klippy_state == "ready"` |
| Read spools | `GET /printer/objects/query?print_task_config=filament_vendor,filament_type,filament_sub_type,filament_color_rgba,filament_exist&extruder=nozzle_diameter,nozzle_volume_type&extruder1=nozzle_diameter,nozzle_volume_type&extruder2=nozzle_diameter,nozzle_volume_type&extruder3=nozzle_diameter,nozzle_volume_type` → `result.status.{print_task_config,extruder,extruder1,...}` |
| Status | `GET /printer/objects/query?print_stats&virtual_sdcard&display_status` → `print_stats.state` (`standby`, `printing`, `paused`, `complete`, `cancelled`, `error`), `print_stats.filename`, `print_stats.info.current_layer`/`total_layer`, `virtual_sdcard.progress` (0–1) |
| Upload | `POST /server/files/upload` multipart: `file` (filename = `gcode_name`), `root=gcodes`, `print=false` → `201 {"result": {"item": {"path": "x.gcode", ...}}}` |
| Start | Websocket `ws://<printer>:7125/websocket` (with `X-Api-Key` header if needed), send `{"jsonrpc":"2.0","method":"server.files.start_local_print","params":{"path":"x.gcode","options":{"map_table":[[0,0],[1,1],[2,2],[3,3]],"bed_level":1,"flow_calibrate":0,"time_lapse_camera":0}},"id":1}` → `{"result":{"state":"success","message":"Print started","filename":"x.gcode"}}` or `{"result":{"state":"error","message":"..."}}` (or a JSON-RPC `error`). Booleans as 0/1. |
| Pause / resume / cancel | `POST /printer/print/pause`, `/printer/print/resume`, `/printer/print/cancel` |
| Thumbnail (optional) | `GET /server/files/thumbnails?filename=x.gcode` → `result[].relative_path`, then `GET /server/files/gcodes/<relative_path>` |

**Never** use `POST /printer/print/start` or `upload` with `print=true`: they skip the U1's per-job
setup (auto-feed, tool checks, calibration, bed mesh).

### 2.1 Fake U1 extras (development only)

The fake printer in `fakeu1/` implements everything in §2 plus:

| Call | Purpose |
|---|---|
| `GET /` | Web page: toolheads (editable), current print, uploaded files, event log |
| `GET /fake/state` | Full fake state as JSON |
| `POST /fake/toolheads/{n}` | JSON `{"vendor","type","sub_type","color":"RRGGBB","exist":true}`: change a spool |
| `POST /fake/reset` | Back to the default spools, no files, idle |
| `GET /fake/events` | Log of every call the app made (method, path, params), newest last |

Set `FAKE_API_KEY` to require `X-Api-Key` (do this if you deploy it publicly). Set
`FAKE_PRINT_SECONDS` (default 120) for how long a simulated print takes.
