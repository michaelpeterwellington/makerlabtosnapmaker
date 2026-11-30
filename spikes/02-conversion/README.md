# Spike 02: Bambu → U1 conversion

**Result: a small pre-processor plus the slicer CLI is enough. A separate converter tool is not
needed.** The CLI does the heavy lifting (`--load-settings` / `--load-filaments` replace the Bambu
printer, process and filament settings). What remains is a few hundred lines of 3MF
manipulation, written here from scratch (no code copied from bl2u1 or u1convert).

| File | What it does | Proved on |
|---|---|---|
| `inspect_3mf.py` | Reads palette, plates, object/part extruders and decodes `paint_color` to find which filaments each plate **actually** uses (ignores an object's base filament when every face is painted) | 4 MakerWorld files + fixtures |
| `preprocess.py` | Fixes the CLI validation traps; remaps filament indices across object/part extruders, feature-filament keys and painted faces; trims palette arrays; strips cached Bambu G-code; `--fit <bed>` scales down and centres an oversized plate | 4 MakerWorld files |

## Evidence
- Cap holder: palette has 3 colours, but `inspect_3mf.py` reports only filament 3 is used (all 7,156
  faces of each object are painted with it). The slicer agrees: everything prints on T2.
  `--map 3:1` moved it to T0.
- Snoopy: `--map 1:2,2:1,3:3,4:4` swapped the T0/T1 extrusion counts exactly
  (26,877 / 159,327 → 26,879 / 159,313). This shows the paint re-encoder is correct on 265k real faces.
- Village (H3C source, 330x320 bed): sliced on the 270 mm U1 bed with no out-of-bounds flag.
- Number plate (Parametric Model Maker, A1 source): 305 × 152 mm, so it can't fit 270 mm in any
  orientation. The CLI refuses it (exit −50). `--fit 270` scaled it to 85.2% and it sliced, with all
  4 colours on T0–T3. The footprint must include the component transform (Bambu puts the +128 mm
  offset there), and centring must use the source bed's centre (see spike 01, trap 10).

## Not done
- Multi-plate positioning and plate selection (no multi-plate sample yet).
- More than 4 colours: merge or swap-pause logic (design only, see PROPOSAL.md §3.3).
- The whitelist of creator settings to carry over was tested only for supports, brim and infill.
