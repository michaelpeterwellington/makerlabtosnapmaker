#!/usr/bin/env bash
# Slice a 3MF headless with Snapmaker Orca + flattened U1 profiles, report time/memory/tool use.
# usage: run_slice.sh <work_dir> <model.3mf|.stl relative to work_dir> <out_name> [filament json ...]
# work_dir must contain profiles/ produced by flatten_profiles.py.
set -euo pipefail
WORK=$1; MODEL=$2; OUT=$3; shift 3
FILS=$(printf '%s;' "$@"); FILS=${FILS%;}; [ -z "$FILS" ] && FILS="profiles/Snapmaker PLA Basic @U1.json"
docker run --rm --platform linux/amd64 --cpus "${CPUS:-2}" --memory "${MEM:-4g}" -v "$WORK:/work" "${IMAGE:-u1spike:cli}" bash -c "
cd /work; mkdir -p out/$OUT; s=\$(date +%s%N)
/opt/orca/AppRun --debug 3 --allow-newer-file --slice 0 \
  --load-settings 'profiles/Snapmaker U1 (0.4 nozzle).json;profiles/0.20mm Standard @Snapmaker U1 (0.4 nozzle).json' \
  --load-filaments '$FILS' --outputdir out/$OUT '$MODEL' > out/$OUT.log 2>&1; rc=\$?
echo exit=\$rc wall_ms=\$(( (\$(date +%s%N)-s)/1000000 )) peak_mb=\$(( \$(cat /sys/fs/cgroup/memory.peak)/1048576 ))
cat out/$OUT/result.json 2>/dev/null | grep -E 'error_string|triangle_count' || tail -3 out/$OUT.log"
for g in "$WORK/out/$OUT"/plate_*.gcode; do
  [ -f "$g" ] || continue
  echo "== $(basename "$g")"; grep -E '^; (estimated printing time \(normal mode\)|filament_colour|filament_type) =' "$g" || true
  python3 -I "$(dirname "$0")/tool_usage.py" "$g"
done
