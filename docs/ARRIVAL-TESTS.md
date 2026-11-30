# Arrival tests: the day the U1 arrives

Run these before using the app with the real printer. They check what firmware source alone
couldn't tell us. **You** run them; P3–P5 touch the printer, so only start them when you're there
and the bed is clear.

Setup on your Mac (same network as the printer):

```bash
python3 -m venv /tmp/u1v && /tmp/u1v/bin/pip install -r tools/requirements.txt
export PRINTER=192.168.1.50        # the U1's IP (Settings → Network on the printer)
```

## P1. Read-only probe (2 min)

```bash
PRINTER=$PRINTER spikes/03-printer-api/probe.sh > probe-output.txt
```

Look for:
- `/server/info` answers and `klippy_state` is `ready` (so port 7125 is open without a key).
- `print_task_config` shows your four spools correctly (type, sub-type, colour).
- `extruder`..`extruder3` show `nozzle_diameter: 0.4`.

If something is off, send me `probe-output.txt`.

## P2. Firmware version

Settings → About. If it's older than 2.0.0, update first and rerun P1.

## P3. Start-method test (supervised, about 15 min)

This slices a small 2-colour test with your loaded spools, uploads it, and starts it with
Snapmaker's start call (`server.files.start_local_print`), exactly as the app does.

1. Put a small 2-colour model in `test.3mf` (any 2-colour MakerWorld model under 30 minutes).
2. Clear the bed. Then:

```bash
/tmp/u1v/bin/python tools/u1bridge_cli.py --backend https://<name>.up.railway.app --secret <BRIDGE_SECRET> \
  --printer http://$PRINTER:7125 test.3mf --accept-close --send --start --yes-the-bed-is-clear
```

Watch the printer and confirm:
- it **feeds and pre-extrudes only the two toolheads the model uses**;
- it runs flow calibration and bed levelling (bed levelling is on by default);
- each colour prints with the right toolhead;
- the progress the script prints matches the screen.

Cancel after the first layers if you like (printer screen, or `curl -X POST http://$PRINTER:7125/printer/print/cancel`).

## P4. Optional: confirm why we avoid the plain start

Upload the same file and start it with Moonraker's plain start. Expect the U1 to skip auto-feed,
the toolhead checks, flow calibration and bed mesh:

```bash
curl -X POST "http://$PRINTER:7125/printer/print/start?filename=<the uploaded .gcode name>"
```

Cancel it straight away once you've seen whether the feed and calibration steps are skipped.

## P5. Thumbnail

After P3, check the 300×300 preview shows on the U1's screen in the file list, and in Fluidd
(`http://$PRINTER`).

## After Phase 3 (Tailscale)

```bash
PRINTER=<tailscale-ip> spikes/03-printer-api/probe.sh > probe-tailscale.txt
```

`/access/info` should show `trusted: true` (the Extended Firmware trusts 100.64.0.0/10).
