#!/usr/bin/env bash
# Put Snapmaker's U1 printer profiles into the Android app (they are not stored in this repo).
#
#   engine/scripts/fetch_profiles.sh [<cache-dir>]
#
# Downloads the official Snapmaker Orca v2.4.2 Linux AppImage from Snapmaker's GitHub release
# (same pinned URL and SHA-256 as backend/Dockerfile), extracts resources/profiles/Snapmaker*.json
# and resources/info, and copies the JSON files to
#   android/app/src/main/assets/engine/resources/
# which both the slicing engine and the app's planner read. Run it once after cloning, and again
# only if you change Snapmaker Orca versions.
#
# Needs curl and either `unsquashfs` (brew install squashfs / apt install squashfs-tools) or Docker.
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
APP_ASSETS="$HERE/../android/app/src/main/assets/engine/resources"
CACHE="${1:-${XDG_CACHE_HOME:-$HOME/.cache}/u1bridge}"
URL=https://github.com/Snapmaker/OrcaSlicer/releases/download/v2.4.2/Snapmaker_Orca_Linux_ubuntu_2404_V2.4.2.AppImage
SHA=aa0a0fd603f8070911edd6346dafc388daf75e1d3fe08cff8f8c910e36f07b58
IMG="$CACHE/Snapmaker_Orca_V2.4.2.AppImage"
OUT="$CACHE/orca-resources"

mkdir -p "$CACHE"
if [ ! -f "$IMG" ] || [ "$(shasum -a 256 "$IMG" | cut -d' ' -f1)" != "$SHA" ]; then
  echo "downloading Snapmaker Orca 2.4.2 AppImage (~230 MB)…"
  curl -fL --retry 3 -o "$IMG.part" "$URL"
  got=$(shasum -a 256 "$IMG.part" | cut -d' ' -f1)
  [ "$got" = "$SHA" ] || { echo "SHA-256 mismatch: $got" >&2; rm -f "$IMG.part"; exit 1; }
  mv "$IMG.part" "$IMG"
fi

# The squashfs payload starts where the AppImage's ELF runtime ends (end of the section header table).
OFF=$(python3 -c "import struct,sys;d=open(sys.argv[1],'rb').read(64);s=struct.unpack_from('<Q',d,0x28)[0];e,n=struct.unpack_from('<HH',d,0x3A);print(s+e*n)" "$IMG")
PATHS="resources/profiles/Snapmaker resources/profiles/Snapmaker.json resources/info"
rm -rf "$OUT"
if command -v unsquashfs >/dev/null; then
  unsquashfs -q -o "$OFF" -d "$OUT" "$IMG" $PATHS
elif command -v docker >/dev/null; then
  docker run --rm -v "$CACHE:/w" debian:bookworm-slim sh -c \
    "apt-get update -qq && apt-get install -y -qq squashfs-tools >/dev/null && unsquashfs -q -o $OFF -d /w/orca-resources /w/$(basename "$IMG") $PATHS && chmod -R a+rwX /w/orca-resources"
else
  echo "need unsquashfs (brew install squashfs) or Docker" >&2; exit 1
fi

rm -rf "$APP_ASSETS"
mkdir -p "$APP_ASSETS/profiles"
cp "$OUT/resources/profiles/Snapmaker.json" "$APP_ASSETS/profiles/"
# JSON only: bed models, covers and textures are GUI artwork.
(cd "$OUT/resources/profiles" && find Snapmaker -type f -name '*.json') | while read -r f; do
  mkdir -p "$APP_ASSETS/profiles/$(dirname "$f")"; cp "$OUT/resources/profiles/$f" "$APP_ASSETS/profiles/$f"
done
cp -R "$OUT/resources/info" "$APP_ASSETS/info"
echo "profiles installed: $(find "$APP_ASSETS" -name '*.json' | wc -l | tr -d ' ') JSON files in android/app/src/main/assets/engine/resources"
