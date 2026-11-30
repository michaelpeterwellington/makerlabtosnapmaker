#!/usr/bin/env bash
# Slice a backend job folder on an Android device/emulator with the phone engine and compare the
# G-code with what the desktop CLI produced for the same inputs.
#
#   engine/scripts/device_test.sh <u1slice-binary> <resources-dir> <job-dir> [<job-dir> ...]
#
# <job-dir> is a copy of a backend job folder (docker cp u1b-test:/data/jobs/<id> ...): it holds
# prepared.3mf, profiles/*.json, log.txt (with the CLI command line) and the desktop G-code.
# Runs as the adb shell user in /data/local/tmp; touches nothing else on the device.
set -euo pipefail
BIN="${1:?usage: device_test.sh <u1slice> <resources> <job-dir>...}"; RES="${2:?}"; shift 2
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
HERE="$(cd "$(dirname "$0")" && pwd)"
D=/data/local/tmp/u1t

"$ADB" shell "mkdir -p $D/res $D/tmp"
"$ADB" push -q "$BIN" "$D/u1slice"
"$ADB" shell "chmod 755 $D/u1slice"
"$ADB" push -q "$RES/." "$D/res/"

for job in "$@"; do
  name=$(basename "$job")
  arrange=""
  grep -q -- "--arrange 1" "$job/log.txt" && arrange="--arrange 1"
  fil=$(ls "$job"/profiles/filament_T*.json | sort | while read -r f; do printf '%s;' "$D/$name/profiles/$(basename "$f")"; done)
  fil=${fil%;}
  # Toolhead colours from the prepared project, as the app and backend pass them (--filament-colour).
  colours=$(python3 -c 'import json,sys,zipfile; print(";".join(json.loads(zipfile.ZipFile(sys.argv[1]).read("Metadata/project_settings.config")).get("filament_colour", [])))' "$job/prepared.3mf")
  "$ADB" shell "rm -rf $D/$name && mkdir -p $D/$name/profiles $D/$name/out"
  "$ADB" push -q "$job/prepared.3mf" "$D/$name/prepared.3mf"
  "$ADB" push -q "$job/profiles/." "$D/$name/profiles/"
  echo "== $name ${arrange:+(arrange)}"
  t0=$(date +%s)
  set +e
  "$ADB" shell "cd $D && U1_RESOURCES_DIR=$D/res TMPDIR=$D/tmp ./u1slice --debug 2 --allow-newer-file $arrange ${colours:+--filament-colour '$colours'} --slice 0 \
    --load-settings '$D/$name/profiles/machine.json;$D/$name/profiles/process.json' \
    --load-filaments '$fil' --outputdir $D/$name/out $D/$name/prepared.3mf > $D/$name/out/stdout.log 2>&1 & \
    P=\$!; peak=0; while kill -0 \$P 2>/dev/null; do r=\$(awk '/VmHWM/{print \$2}' /proc/\$P/status 2>/dev/null); \
    [ -n \"\$r\" ] && peak=\$r; sleep 0.3; done; wait \$P; echo exit=\$? peak_mb=\$((peak / 1024))" | tail -1
  set -e
  echo "   took $(( $(date +%s) - t0 ))s"
  rm -rf "$job/phone"; mkdir -p "$job/phone"
  "$ADB" pull -q "$D/$name/out/." "$job/phone/" || true
  if ls "$job"/phone/*.gcode >/dev/null 2>&1; then
    desktop=$(ls "$job"/*.gcode | head -1)
    python3 "$HERE/compare_gcode.py" "$desktop" "$(ls "$job"/phone/*.gcode | head -1)" || true
  else
    echo "   no G-code; result.json:"; cat "$job/phone/result.json" 2>/dev/null || true
    tail -20 "$job/phone/stdout.log" 2>/dev/null || true
  fi
done
