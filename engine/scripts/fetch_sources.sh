#!/usr/bin/env bash
# Fetch the Snapmaker Orca v2.4.2 sources the phone engine is built from (sparse: no GUI code
# except the two reference files, no translations, only the Snapmaker profiles).
#
#   engine/scripts/fetch_sources.sh <dest-dir>
set -euo pipefail
DEST="${1:?usage: fetch_sources.sh <dest-dir>}"
TAG=v2.4.2
COMMIT=e8f1aa06d6881c87083fcb79c674479dae22b6a7
if [ ! -d "$DEST/.git" ]; then
  git clone -q --depth 1 --branch "$TAG" --filter=blob:none --sparse https://github.com/Snapmaker/OrcaSlicer.git "$DEST"
fi
cd "$DEST"
got=$(git rev-parse HEAD)
[ "$got" = "$COMMIT" ] || { echo "unexpected commit $got for $TAG (expected $COMMIT)" >&2; exit 1; }
git sparse-checkout set --no-cone '/src/*' '!/src/slic3r/' '/src/slic3r/GUI/PartPlate.cpp' '/src/slic3r/GUI/PartPlate.hpp' \
  '/src/slic3r/Utils/ColorSpaceConvert.cpp' '/src/slic3r/Utils/ColorSpaceConvert.hpp' \
  '/CMakeLists.txt' '/version.inc' '/deps/' '/deps_src/' '/cmake/' \
  '/resources/profiles/Snapmaker.json' '/resources/profiles/Snapmaker/'
echo "Snapmaker Orca $TAG at $DEST"
