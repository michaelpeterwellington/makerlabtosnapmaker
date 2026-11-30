#!/usr/bin/env bash
# Stage the Snapmaker Orca v2.4.2 engine sources for the Android build.
#
#   engine/scripts/stage_sources.sh <snapmaker-orca-checkout> <out-dir>
#
# Copies only what the headless engine needs (libslic3r, bundled third-party code, the CLI and a
# few GUI-free helpers), then overlays engine/overlay/ (stubs replacing OCCT/OpenCV-only features)
# and applies engine/patches/*.patch in order. Every Android change is therefore either an
# overlay file or a patch in this repo; the upstream checkout is never modified.
#
# Get the checkout with engine/scripts/fetch_sources.sh.
set -euo pipefail
SNAP="${1:?usage: stage_sources.sh <snapmaker-orca-checkout> <out-dir>}"
OUT="${2:?usage: stage_sources.sh <snapmaker-orca-checkout> <out-dir>}"
HERE="$(cd "$(dirname "$0")/.." && pwd)"

[ -f "$SNAP/src/libslic3r/Print.cpp" ] || { echo "not a Snapmaker Orca checkout: $SNAP" >&2; exit 1; }
rm -rf "$OUT"
mkdir -p "$OUT/src/slic3r/Utils" "$OUT/reference"
cp -R "$SNAP/src/libslic3r" "$OUT/src/libslic3r"
cp -R "$SNAP/src/common_func" "$OUT/src/common_func"
cp -R "$SNAP/deps_src" "$OUT/deps_src"
cp -R "$SNAP/cmake" "$OUT/cmake"
cp "$SNAP/version.inc" "$OUT/version.inc"
cp "$SNAP/src/Snapmaker_Orca.cpp" "$SNAP/src/Snapmaker_Orca.hpp" "$OUT/src/"
cp "$SNAP/src/slic3r/Utils/ColorSpaceConvert.cpp" "$SNAP/src/slic3r/Utils/ColorSpaceConvert.hpp" "$OUT/src/slic3r/Utils/"
# Reference only (engine/src/headless ports the parts the CLI uses). Kept out of src/ so the CLI's
# #include "slic3r/GUI/PartPlate.hpp" resolves to the headless header, not the GUI original.
cp "$SNAP/src/slic3r/GUI/PartPlate.hpp" "$SNAP/src/slic3r/GUI/PartPlate.cpp" "$OUT/reference/" 2>/dev/null || true

if [ -d "$HERE/overlay" ]; then
  (cd "$HERE/overlay" && find . -type f) | while read -r f; do
    mkdir -p "$OUT/$(dirname "$f")"
    cp "$HERE/overlay/$f" "$OUT/$f"
  done
fi
shopt -s nullglob
for p in "$HERE"/patches/*.patch; do
  echo "applying $(basename "$p")"
  patch -d "$OUT" -p1 --no-backup-if-mismatch -s < "$p"
done
echo "staged into $OUT"
