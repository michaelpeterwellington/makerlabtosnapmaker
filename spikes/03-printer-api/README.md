# Spike 03: printer API (Moonraker on the Snapmaker U1)

**Status: source research done; on-device checks still pending (no printer access in this session).**

## What the research established (source-verified, not hardware-verified)
- Upload: `POST /server/files/upload` (multipart `file`, `print=false`) to the gcodes root.
- Start: **use Snapmaker's websocket JSON-RPC `server.files.start_local_print`**, not plain
  `/printer/print/start`. The plain start skips `SET_PRINT_TASK_PARAMETERS`, so the U1's
  auto-feed, preheat, tool checks, flow calibration and bed mesh are skipped.
- `options.map_table` (pairs of [sliced tool, physical toolhead]) remaps tools at print time.
- Loaded filament per toolhead: Klipper object `print_task_config` (`filament_type`,
  `filament_sub_type`, `filament_vendor`, `filament_color_rgba`, `filament_exist`, ...),
  arrays of 4 indexed by physical toolhead. Nozzles: `extruder`..`extruder3`.
- Thumbnails: only PNG `; thumbnail begin` blocks are parsed; stored under `gcodes/.thumbs/`.

Full evidence with file/line links is in PROPOSAL.md §1.3.

## What you need to run (read-only)
`probe.sh` issues GET requests only. Run on the same LAN as the printer:

```bash
PRINTER=<u1-ip> ./probe.sh > probe-output.txt
```

Send me `probe-output.txt`. It confirms object names, the filament data shape on your firmware,
auth mode, and whether the job queue component is present.

## Not covered here (needs your explicit go-ahead in a later session)
A supervised test print using `start_local_print` with `map_table`, to confirm the U1 runs
its full start sequence. See PROPOSAL.md §6, test P3.
