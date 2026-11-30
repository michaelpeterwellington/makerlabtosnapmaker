# Spike 01: headless slicing with Snapmaker Orca

**Result: works.** Snapmaker Orca's Linux AppImage slices real MakerWorld 3MFs for the U1 from the
command line, in an x86-64 Ubuntu 24.04 container, with no display, Xvfb or GPU. Per-object
filament assignments and painted (multi-colour) faces map to toolheads T0–T3.

Tested with v2.4.1 (latest stable) and v2.4.2 (pre-release, 2026-11-27). Use **v2.4.2**: it fixes
a v2.4.1 crash when loading stock U1 process presets.

## Files
| File | Purpose |
|---|---|
| `Dockerfile` | Extracts the AppImage with `unsquashfs` and installs the GTK/WebKit/GL runtime libraries the binary links against (needed even for CLI use) |
| `flatten_profiles.py` | Resolves the `inherits` chain of vendor presets into standalone JSON (the fork's CLI ignores `inherits`), and applies two CLI workarounds |
| `run_slice.sh` | Slices one model and reports time, peak memory and per-toolhead use |
| `tool_usage.py` | Counts extrusion moves per (object, toolhead) from G-code; this is how toolhead mapping was checked |
| `paint_3mf.py`, `set_colours.py` | Build synthetic painted test projects |
| `inject_thumbnails.py` | Adds 48x48 and 300x300 PNG thumbnail blocks from the 3MF's own `Metadata/plate_N.png` |
| `render_preview.py` | Fallback when that image is blank (Parametric Model Maker files): top-down colour render from the mesh; `is_blank()` detects the case |
| `model_to_stl.py` | Extracts a mesh to STL (used to time a 557k-triangle model) |
| `cli-help-v2.4.1.txt` | Full CLI `--help` output |

## How to reproduce
```bash
gh release download v2.4.2 -R Snapmaker/OrcaSlicer -p '*Linux*2404*.AppImage' -D .
docker build --platform linux/amd64 -t u1spike:cli .
# copy resources/profiles/Snapmaker out of the image, then:
python3 flatten_profiles.py <profiles>/Snapmaker <work>/profiles "Snapmaker U1 (0.4 nozzle)" \
  "0.20mm Standard @Snapmaker U1 (0.4 nozzle)" "filament/Snapmaker PLA Basic @U1.json"
./run_slice.sh <work> mw/model_pp.3mf out_name "profiles/Snapmaker PLA Basic @U1.json" ...
```
The AppImage and test models are not committed (size, and the models are other people's designs).

## Results
These are timings on Apple Silicon running x86-64 under Docker emulation, at `--cpus 2`. Native
x86 should be the same or faster. "pp" means the input went through `../02-conversion/preprocess.py` first.

| Model | Triangles | Filaments used | Wall time | Peak RAM | Outcome |
|---|---|---|---|---|---|
| Tolerance test (STL) | 15.5k | 1 | 4.5 s | 130 MB | OK |
| 4 copies, `--load-filament-ids 1,2,3,4` | 62k | 4 | 7.6 s | 229 MB | T0, T1, T2, T3 used |
| Synthetic painted 2-object project | 31k | 2 | 5.5 s | ~200 MB | painted half of object 0 printed on T1 |
| Dragon mesh as STL | 557k | 1 | 5.6 s (4.6 s at 4 CPUs) | 430 MB | OK |
| **MakerWorld: Cap holder** (pp) | 21.7k | 1 (fully painted with filament 3) | 19.4 s | 508 MB | all on T2; remapped to T0 with `--map 3:1` |
| **MakerWorld: Snoopy** (pp) | 265k | 4 (painted) | 13.3 s | 625 MB | T0–T3, prime tower, 3h14m |
| **MakerWorld: Snoopy** (pp + creator supports) | 265k | 4 | 18.4 s | n/m | tree supports restored, 3h54m |
| **MakerWorld: Christmas Village** (pp) | 882k | 2 (painted) | 59.9 s | 1.56 GB | T0, T1, prime tower, 7h02m |
| **MakerWorld: number plate** (Parametric Model Maker), as-is | 14k | 4 (painted) | 2.3 s | – | exit −50: no object inside the bed (305 mm wide) |
| **MakerWorld: number plate**, pp `--fit 270` (85.2%) | 14k | 4 (painted) | 9.4 s | 342 MB | T0–T3, prime tower, 1h45m |

## Traps found (each needs handling in the backend)
1. **Profiles must be flattened.** The fork's CLI does not resolve `inherits`.
2. **A flattened "User" preset needs `inherits` set to its own system name.** Otherwise the CLI
   rejects the pair with "printer is not compatible with the process preset" (exit -17), because
   compatibility is checked against the `inherits` name.
3. **v2.4.1 only:** `wipe_tower_filament` in a process JSON segfaults the loader (found by bisecting keys).
   Fixed in v2.4.2.
4. **Always pass `--allow-newer-file`.** Bambu 3MFs carry a newer version number than the CLI.
5. **Raw Bambu 3MFs fail validation** ("Invalid parameter value(s)"): Bambu writes
   `wall_filament` / `sparse_infill_filament` / `solid_infill_filament` = 0. The fork requires ≥ 1.
6. **The CLI takes the project's filament count from `filament_colour`.** If that array is shorter
   than the others, extra filaments are silently dropped and everything prints on T0.
7. **`--load-settings` replaces the creator's process settings wholesale.** All three MakerWorld
   models had supports enabled, and they printed without supports until the creator's support keys
   were copied into the process JSON.
8. **No thumbnails in CLI G-code.** Rendering needs a Wayland GL context (`glfwInit` fails even
   under Xvfb, error 65544), and the G-code export path has no thumbnail callback anyway.
   `inject_thumbnails.py` fixes this from the 3MF's plate image.
9. **Model-only 3MFs crash** (null dereference on `printer_settings_id` when there is no
   `project_settings.config`). MakerWorld project files always have one; STLs are fine.
10. **Bed size changes shift plates.** Going from a 256 mm source bed to the U1's 270 mm, the CLI moves
    every plate by +7 mm (the difference between bed centres). Scale-to-fit must centre on the source bed's
    centre or the model ends up partly off the bed.
11. **Blank plate images** exist (number plate file), so thumbnails need the render fallback.
12. **Open:** one third-party U1 project (`filament_types.3mf` from bl2u1, 557k triangles) segfaults
    during plate setup on both versions, even after pre-processing. The same mesh slices fine as an
    STL. Cause not found within the time box.

## Not tested
- Multi-plate projects (none of the supplied files have more than one plate).
- More than 4 filaments reaching the CLI (the design stops before that).
- Upstream OrcaSlicer CLI with its U1 profiles (agent research only; see PROPOSAL.md).
