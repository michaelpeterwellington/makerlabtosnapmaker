# Spike 04: slicing on the phone (OrcaSlicer Mobile)

**Result (2026-11-30): not usable for the U1 today.** Don't replace the backend with it.

Tested [CodeMasterCody3D/OrcaSlicer-Mobile](https://github.com/CodeMasterCody3D/OrcaSlicer-Mobile)
release 0.4.6. The APK SHA-256 `25bd3b72…bbdd` matched GitHub's digest. Tested on the Android 16
arm64 emulator (Apple Silicon). It's AGPL-3.0, an alpha with one maintainer and no commits since
2026-06-13. Its engine reports "OrcaSlicer v2.4 Beta", which is upstream Orca, not Snapmaker's fork.

| Step | Result |
|---|---|
| Install, setup wizard, enable "Snapmaker U1" and all Snapmaker filaments | OK. Upstream U1 profiles are bundled (0.4, 0.4+0.6, 0.6 nozzle; Klipper; 270 mm bed). There are no U1-specific print profiles, only generic ones. |
| Open Snoopy (MakerWorld 3MF) via "open with" | OK. It shows the painted colours and a prime tower, but it **switches the printer to the file's "Bambu Lab P1S"** (like "Open Project" on the desktop) |
| Slice with the U1 printer and the file's Bambu print profile | **Failed:** `-1 not in range [0, FLT_MAX]`, a Bambu "auto" value; the app doesn't say which setting |
| Slice with the U1 printer and the generic "0.20 Quality" profile | **Native crash (SIGSEGV)** in `Slic3r::DynamicPrintConfig::update_values_to_printer_extruders` ← `Print::apply` |
| Slice a plain single-colour STL with the U1 printer | **Same crash** |
| Control: the same STL with the Bambu P1S profile | Failed with the same `-1 not in range` error from the leftover imported settings |

What it would take to use it anyway: fix the multi-extruder crash in its native engine, port the
backend's pre-processing (analysis, colour matching, paint remap, creator-settings clean-up,
thumbnails) to Kotlin, and rebuild its native dependencies, which aren't in its repo. That's a large
job on an inactive alpha, and it would still produce upstream rather than Snapmaker U1 G-code.

To drop the $5/month instead, keep the backend and change the host: Google Cloud Run (scales to
zero, free tier) or Oracle Cloud's free ARM servers (Snapmaker Orca ships an ARM64 Linux build).
Both are untested.
