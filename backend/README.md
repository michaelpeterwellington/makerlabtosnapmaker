# Backend

FastAPI service that turns a MakerWorld 3MF plus the printer's loaded spools into U1 G-code.
API: `../docs/API.md`. Deploy: `../docs/SETUP.md` §3.

| Module | What it does |
|---|---|
| `app/threemf.py` | Reads the project: palette, plates, filaments **actually used** (paint-aware), footprint after transforms, creator settings |
| `app/printer.py` | Parses the forwarded `print_task_config` / extruders into toolheads; normalises materials |
| `app/planner.py` | Colour/material matching (CIEDE2000, minimum total ΔE), questions: close/no match, missing material, >4 colours with merge suggestions, too big, nozzle |
| `app/profiles.py` | Indexes the U1 presets inside the slicer image, picks process (nearest layer height) and filament presets (`vendor type sub_type @U1`), writes flattened JSON with the CLI workarounds |
| `app/preprocess.py` | Rewrites the 3MF: filament k → toolhead k-1 (object, part, feature and painted-face indices), 4-slot palette, CLI trap fixes, optional scale-to-fit, strips cached Bambu G-code |
| `app/slicer.py` | Runs Snapmaker Orca CLI, maps exit codes to plain-English errors, reads time/grams/layers |
| `app/thumbnails.py` | Preview from the 3MF's plate image, or a top-down render when it's blank; injects 48/300 px PNG blocks |
| `app/jobs.py` | In-memory jobs + one-at-a-time slicing queue, retry when the slicer rejects a carried-over creator setting, TTL cleanup, ntfy |
| `app/main.py` | HTTP routes, bearer-secret auth |

## Run tests

```bash
python3.12 -m venv .venv && .venv/bin/pip install -r requirements.txt pytest
.venv/bin/python -m pytest -q
```

Tests use a fake slicer (`SLICER_MODE=fake`) and synthetic 3MFs. The profile test runs only if a
copy of the Snapmaker profiles is available (`TEST_PROFILES_DIR`).

## Run locally with the real slicer

```bash
docker build --platform linux/amd64 -t u1bridge-backend .
docker run --rm -p 18000:8000 -e BRIDGE_SECRET=localtest u1bridge-backend
python ../tools/u1bridge_cli.py --backend http://localhost:18000 --secret localtest \
  --printer-state ../tools/heads.example.json model.3mf --accept-close --scale
```

On Apple Silicon the x86 image runs under emulation; slicing times above are from that and should
be similar or faster on Railway.

## Updating Snapmaker Orca

Change `ORCA_URL` and `ORCA_SHA256` in the `Dockerfile`, rebuild, then run
`../tools/regress.py` over your saved 3MFs and compare with the previous version before deploying.
