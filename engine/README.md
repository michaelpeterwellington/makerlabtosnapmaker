# Phone slicing engine

Snapmaker Orca **v2.4.2** — the same slicer the backend runs in Docker — compiled for Android
(arm64-v8a) so the app can slice on the phone with no backend.

It is the desktop command-line slicer itself, not a re-implementation: Snapmaker's `libslic3r`
plus their `Snapmaker_Orca.cpp` CLI, with the GUI pieces the CLI leans on replaced by headless
equivalents. The app runs it as a child process with exactly the arguments
`backend/app/slicer.py` passes today, and reads the same outputs (`plate_1.gcode`, `result.json`).

## Why a child process, not JNI

* **Parity**: identical arguments and outputs to the desktop CLI, so behaviour can be checked by
  diffing G-code against the backend (see *Testing*).
* **Isolation**: a slicer crash or out-of-memory kills the child, not the app.
* **Timeouts**: a stuck slice is killed (`Process.destroyForcibly`).
* **Memory**: everything is returned to the OS when the slice ends.

Android (10+) only lets an app execute binaries from its native-library directory, so the
executable ships as `lib/arm64-v8a/libu1slice.so` and the app is built with legacy JNI packaging
(libraries extracted at install).

## What is changed from upstream

Everything is either a patch or an overlay file, applied to a pristine checkout by
`scripts/stage_sources.sh`:

| File | Change | Why |
|---|---|---|
| `patches/0001-no-wx-no-openvdb.patch` | drops two wxColour helpers; stubs OpenVDB-based SLA hollowing | GUI / resin-only |
| `patches/0002-cli-headless.patch` | CLI uses the headless plate list; no OpenGL thumbnails, Sentry or wx; resources dir from `U1_RESOURCES_DIR` | no GUI on the phone |
| `overlay/.../Format/STEP.*`, `svg.cpp`, `Shape/TextShape.cpp` | stubs returning "not supported" | need OpenCASCADE; MakerWorld models arrive as 3MF |
| `src/headless/PartPlate.*` | GL-free port of the plate bookkeeping the CLI uses | the original is part of the GUI library |
| `src/headless/GuiStubs.cpp` | `BitmapCache::parse_color4`, `get_min_flush_volumes` copied from the GUI sources | the CLI calls them |

Not available on the phone: STEP/SVG import, text-shape generation, SLA hollowing, rendered
thumbnails (the app makes its own preview, as the backend does).

## Building

Needs macOS or Linux, the Android SDK with `ndk;28.2.13676358` and `cmake;3.31.6`, ~25 GB of scratch
space, and the Snapmaker Orca 2.4.2 release profiles (from the AppImage's
`squashfs-root/resources/profiles`, or `docker cp u1b-test:/opt/orca/resources/profiles .`).

```bash
engine/scripts/fetch_profiles.sh            # Snapmaker's U1 profiles into the app (not stored in git)
engine/scripts/build_engine.sh ~/u1-engine-work
```

That fetches the sources (pinned commit), stages them, cross-compiles the dependencies (first run
~20 minutes), builds the engine (~10 minutes on 18 cores) and installs `libu1slice.so` and the
profiles into `android/app/src/main`. The scripts can also be run one at a time
(`fetch_sources.sh`, `stage_sources.sh`, `build_deps.sh`).

## Testing

`scripts/device_test.sh` slices backend job folders on a device or emulator over adb and diffs the
G-code against the desktop CLI's output (`scripts/compare_gcode.py`):

```bash
docker cp u1b-test:/data/jobs/<job-id> golden/snoopy
engine/scripts/device_test.sh ~/u1-engine-work/build-engine/u1slice ~/snapmaker-resources golden/snoopy
```

It works in `/data/local/tmp/u1t` as the adb shell user and touches nothing else.

### Results (2026-11-30, arm64 emulator with 6 GB, vs the desktop CLI in Docker)

Bit-identical G-code isn't expected (LLVM libc++ and Bionic libm vs libstdc++ and glibc change
sort tie-breaks and the last bits of trig functions; desktop macOS vs Linux builds differ the same
way), so `compare_gcode.py` checks equivalence: every setting, start/end G-code, per-layer Z / tool
sequence / feature types, tool changes, and filament per tool.

| Job | Phone time | Result |
|---|---|---|
| Cap holder (1 colour, supports) | 8 s | equivalent; filament −0.04 %, time 6h18m54s vs 6h19m13s |
| Snoopy (painted, 4 colours, 375 tool changes) | 6 s | equivalent; per-tool filament within 0.4 % |
| Number plate (scaled to fit, 4 colours) | 4 s | equivalent; within 0.02 % |
| Skadis plate 2 | 5 s | equivalent; filament identical |
| Village (2 colours, tree supports, 0.16 mm) | 26 s | one small support-interface patch missing on layers 185–198 (~0.3 % filament); everything else matches |
| Skadis plates 1+3 combined (`--arrange 1`) | 8 s | auto-arrange chose a different, valid layout (part order differs); per-layer extrusion within 3.5 %, totals within 0.01 % |

Memory: peak use tracks the desktop (~2.7 GB on Village). The first build ran a 2.5 GB emulator out
of memory during G-code export; patch 0003 removed an accidental copy of the preview data.

## Licences

The engine is a derivative of Snapmaker Orca and is **AGPL-3.0**; so is any APK that contains it.
For personal use nothing more is needed; if the APK is ever given to anyone else, its complete
corresponding source (this repo plus the pinned upstream commit) must be offered with it.

Linked third-party libraries (all compatible with AGPL-3.0):

| Library | Version | Licence |
|---|---|---|
| Snapmaker Orca (libslic3r, CLI, profiles) | 2.4.2 | AGPL-3.0 |
| Boost | 1.84.0 | BSL-1.0 |
| oneTBB | 2021.5.0 | Apache-2.0 |
| CGAL | 5.4 | GPL-3.0+ / LGPL-3.0+ (per package) |
| GMP / MPFR | 6.2.1 / 4.2.2 | LGPL-3.0+ |
| OpenSSL (libcrypto) | 3.5.7 | Apache-2.0 |
| libpng | 1.6.35 | libpng licence |
| libjpeg-turbo | 3.0.1 | IJG + BSD-3-Clause |
| zlib | NDK | zlib |
| NLopt | 2.5.0 | MIT (+ LGPL for some algorithms) |
| libnoise | Orca fork 1.0 | LGPL-2.1+ |
| cereal | 1.3.0 | BSD-3-Clause |
| Bundled in deps_src (admesh, clipper, libigl, libnest2d, mcut, qhull, miniz, expat, eigen, …) | as in Snapmaker 2.4.2 | various permissive / LGPL / MPL-2.0 |
