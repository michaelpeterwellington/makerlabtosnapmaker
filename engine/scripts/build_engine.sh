#!/usr/bin/env bash
# Build the phone slicing engine end to end and install it into the Android app.
#
#   engine/scripts/build_engine.sh <work-dir> [<profiles-dir>]
#
# <work-dir>      scratch space (~25 GB): sources, dependency builds, engine build
# <profiles-dir>  Snapmaker Orca 2.4.2 release profiles (the folder holding Snapmaker.json and
#                 Snapmaker/). The source repo pulls these from a submodule at build time, so take
#                 them from the released AppImage (squashfs-root/resources/profiles) or the backend
#                 image (/opt/orca/resources/profiles). If omitted, the app's existing copy is kept.
#
# Installs:
#   android/app/src/main/jniLibs/arm64-v8a/libu1slice.so   the engine (an executable; see CMakeLists)
#   android/app/src/main/assets/engine/resources/          the resources dir the engine reads
set -euo pipefail
WORK="${1:?usage: build_engine.sh <work-dir> [<profiles-dir>]}"
PROFILES="${2:-}"
HERE="$(cd "$(dirname "$0")/.." && pwd)"
APP="$HERE/../android/app/src/main"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
NDK="${ANDROID_NDK:-$SDK/ndk/28.2.13676358}"
export PATH="$SDK/cmake/3.31.6/bin:$PATH"
mkdir -p "$WORK"

"$HERE/scripts/fetch_sources.sh" "$WORK/snaporca"
"$HERE/scripts/stage_sources.sh" "$WORK/snaporca" "$WORK/staged"
SNAP_DEPS="$WORK/snaporca/deps" "$HERE/scripts/build_deps.sh" "$WORK"

cmake -S "$HERE" -B "$WORK/build-engine" -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 -DANDROID_STL=c++_static \
  -DCMAKE_BUILD_TYPE=Release -DSTAGED_SRC="$WORK/staged" -DDEPS_PREFIX="$WORK/prefix/arm64-v8a"
cmake --build "$WORK/build-engine" --target u1slice

mkdir -p "$APP/jniLibs/arm64-v8a"
cp "$WORK/build-engine/libu1slice.so" "$APP/jniLibs/arm64-v8a/libu1slice.so"

if [ -n "$PROFILES" ]; then
  RES="$APP/assets/engine/resources"
  rm -rf "$RES"; mkdir -p "$RES/profiles"
  cp "$PROFILES/Snapmaker.json" "$RES/profiles/"
  # JSON only: the bed models, covers and textures are GUI artwork.
  (cd "$PROFILES" && find Snapmaker -type f -name '*.json') | while read -r f; do
    mkdir -p "$RES/profiles/$(dirname "$f")"; cp "$PROFILES/$f" "$RES/profiles/$f"
  done
  # resources/info (nozzle/filament hardness tables) sits next to profiles/ in the release.
  [ -d "$PROFILES/../info" ] && cp -R "$PROFILES/../info" "$RES/info"
fi
ls -la "$APP/jniLibs/arm64-v8a/libu1slice.so"
echo "engine installed into the app"
