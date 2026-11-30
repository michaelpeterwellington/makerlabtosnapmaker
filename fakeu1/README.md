# Fake U1

A stand-in Snapmaker U1 for building and testing before the printer arrives. It speaks the Moonraker
calls U1 Bridge uses (`../docs/API.md` §2), shaped from Snapmaker's firmware source:
`print_task_config` spools, nozzle fields, upload with thumbnails, the websocket
`server.files.start_local_print` with `map_table` and the same checks the U1 makes (empty
toolhead, wrong material, wrong nozzle, booleans must be 0/1). A plain Moonraker start works but is
flagged in the event log, because the real U1 skips its per-job setup that way.

Nothing moves and nothing heats; a print is a timer (`FAKE_PRINT_SECONDS`, default 120).

```bash
docker build -t u1bridge-fakeu1 .
docker run --rm -p 7125:7125 u1bridge-fakeu1
open http://localhost:7125/          # spools (editable), current print, files, event log
```

Environment: `FAKE_API_KEY` (require `X-Api-Key`, set this if it's reachable from the internet),
`FAKE_PRINT_SECONDS`, `FAKE_DATA_DIR`.

Tests: `python -m pytest -q test_fakeu1.py` (needs fastapi, httpx, pillow, pytest).

Where it may differ from the real printer: exact error wording, Moonraker's metadata fields beyond
the ones used, timing of state changes, and anything Klipper does physically. The arrival tests
(`../docs/ARRIVAL-TESTS.md`) check the real thing.
