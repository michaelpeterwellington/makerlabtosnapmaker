# Proposal: MakerWorld → Snapmaker U1 one-tap print bridge

Date: 2026-11-29 (updated 2026-11-30) · Status: **built; slices on the phone (no backend needed); verified end to end with a fake printer; waiting for the real U1** (see §7) · Spikes: [`spikes/`](spikes/)

> **2026-11-30 update: the slicer now runs inside the Android app.** Snapmaker Orca 2.4.2 — the
> same slicer the backend runs — is cross-compiled for Android ([`engine/`](engine/)) and the
> backend's pipeline is ported to Kotlin, so the app analyses, asks, slices and prints with no
> server. Railway is optional (a switch in Settings). See §1.7 and §7. Sections below that describe
> the backend still apply to it, and to the phone, which runs the same steps.

## Summary

**It is feasible.** The highest-risk part, headless slicing, works. Snapmaker Orca's Linux build
slices your four MakerWorld files for the U1 in a display-less x86 container. Painted
multi-colour faces land on the right toolheads. It took 9–60 s and at most 1.6 GB of memory.
One file (the number plate) was too big for the 270 mm bed; scaling it to fit worked.

The brief's architecture mostly holds. Three changes are recommended:

1. **The backend does not join Tailscale. The phone does.** The phone already has to be on the
   tailnet to read the printer's loaded filaments, so it also uploads the G-code and starts the
   print. Railway then never holds a tailnet key, needs no proxy, and can sleep when idle.
   Railway has no TUN device, so the brief's option would mean userspace Tailscale behind a proxy,
   which has a reported large-transfer bug on Railway.
2. **No separate converter.** Neither bl2u1 nor u1convert is needed. The slicer CLI already
   replaces Bambu printer, process and filament settings when given U1 profiles. What is left is a
   ~300-line pre-processor (prototyped in `spikes/02-conversion`). It fixes three CLI traps,
   remaps filament indices (including painted faces) onto your toolheads, and carries over a
   whitelist of creator settings such as supports.
3. **Start prints with Snapmaker's own start call, not plain Moonraker.** Moonraker's standard
   `/printer/print/start` skips the U1's per-job setup: auto-feed, tool checks, flow calibration
   and bed mesh. Snapmaker Orca instead uses the websocket method `server.files.start_local_print`,
   and so should we.

Your printer hasn't arrived yet, so Phase 1 is built and tested against a **fake U1**: a small
service that speaks the same Moonraker API, shaped from Snapmaker's firmware source. The first real
print is Phase 2, on the day the printer arrives, on stock firmware and the home network.

## Decisions (2026-11-29)

| # | Question | Your answer | What it changes |
|---|---|---|---|
| 1 | Remote printing | **The phone sends G-code to the printer** | Backend stays off the tailnet (architecture as in §2) |
| 2 | MakerWorld login | **Google account, and stay in the app** (no Chrome) | Google blocks its sign-in inside app WebViews. Plan: add a password to the same Bambu account once, then log in inside the app with email + password + emailed code (§1.6). The in-app browser moves into Phase 1. |
| 3 | Extended Firmware | **OK to flash** | Phase 3 (remote) |
| 4 | Creator settings | **Keep them** by default | §3.4 whitelist carried over |
| 5 | Colour tolerance | **ΔE ≤ 10 automatic, 10–25 ask, > 25 no match** | §3.3 as written |
| 6 | Plates | First "single-plate only"; **revised 2026-11-30: pick, queue or combine** | Multi-plate projects ask what to print: one plate, all one after another, all on one bed, or grouped by colour, with time/filament estimates for each (§1.2) |
| 7 | Accounts | **Railway and Tailscale: yes** | — |
| 8 | Printer probe | **Answer it from source instead** | Done: §1.3 "Answered from firmware source". What source can't show becomes arrival tests. |
| 9–10 | Firmware version, loaded spools | **No printer yet** | Fake U1 for development; acceptance tests on arrival (§6) |
| 11 | Where slicing runs (2026-11-30) | **In the Android app** ("fix the slicer, I'd prefer it in the app") | Snapmaker's engine built for Android and run on the phone; Kotlin port of the pipeline; backend kept as an optional fallback (§1.7) |

---

## 1. Findings

Labels: **VERIFIED** means proven by a spike in this repo, or read in source/official docs (with a
link). **UNVERIFIED** means inferred, or a third-party claim. **NEEDS PRINTER** means only you can
confirm it on the U1.

### 1.1 Headless slicing (highest risk): **feasible, VERIFIED by spike**

Details, scripts and the full results table are in [`spikes/01-headless-slicing/README.md`](spikes/01-headless-slicing/README.md).

**Does Snapmaker's fork have a working CLI on Linux x86? Yes.**
- Repo: [Snapmaker/OrcaSlicer](https://github.com/Snapmaker/OrcaSlicer), AGPL-3.0.
- Asset: `Snapmaker_Orca_Linux_ubuntu_2404_V2.4.2.AppImage` (v2.4.2, 2026-11-27, marked pre-release).
  v2.4.1 (latest stable) also works but has a process-preset crash, [#689](https://github.com/Snapmaker/OrcaSlicer/issues/689).
  I reproduced that crash and found its cause by bisecting the profile keys. v2.4.2 fixes it (verified).
- Command shape that works:

  ```
  AppRun --allow-newer-file --slice 0 \
    --load-settings "U1 machine (flat).json;U1 process (flat, + creator whitelist).json" \
    --load-filaments "T0.json;T1.json;T2.json;T3.json" \
    --outputdir out model_preprocessed.3mf
  # → out/plate_N.gcode + out/result.json (return_code, error_string, per-plate times)
  ```
- Profile files: `resources/profiles/Snapmaker/{machine,process,filament}/` inside the AppImage.
  - Machine: `Snapmaker U1 (0.4 nozzle).json` → `fdm_U1` → `fdm_toolchanger`. Variants exist for 0.2, 0.6 and 0.8.
  - 18 U1 process presets, e.g. `0.20mm Standard @Snapmaker U1 (0.4 nozzle)`.
  - About 48 U1 filament presets for the 0.4 nozzle, e.g. `Snapmaker PLA Matte @U1`.
  - **They must be flattened.** The fork's CLI ignores `inherits`. See `flatten_profiles.py`.

**Can it run in a container with no display? Yes, VERIFIED.**
- No Xvfb or GPU is needed.
- The binary is dynamically linked against GTK3, WebKitGTK 4.1, GStreamer and GL, so those
  libraries must be installed even though they are never used. The resulting image is 1.37 GB.
- The AppImage is extracted with `unsquashfs`. Running the AppImage runtime under emulation fails.
- **Thumbnails are the one gap.**
  - The CLI never writes G-code thumbnails: the export path passes no thumbnail callback, and its
    GL context is Wayland-only ([#1298](https://github.com/Snapmaker/OrcaSlicer/issues/1298)).
  - `glfwInit` fails even under Xvfb. I tried it.
  - Fix: `inject_thumbnails.py` builds 48×48 and 300×300 PNG blocks from the 3MF's own
    `Metadata/plate_N.png`. Tested: valid PNGs, in the format Moonraker parses.
  - Fallback: files from MakerWorld's **Parametric Model Maker** (the number plate) contain a
    *blank* plate image. `render_preview.py` detects this and draws a top-down colour preview
    from the mesh itself. Tested: recognisable. It only shows what's visible from above, so
    some colours may be missing from the preview.

**Can per-object and painted colours be mapped to specific toolheads? Yes, VERIFIED.**
- Filament *k* in the project prints on toolhead T(*k*−1).
  - Proven by counting extrusion moves per object and toolhead (`tool_usage.py`).
  - Synthetic painting moved exactly the painted half of an object to T1.
  - On Snoopy (265k real painted faces), swapping filaments 1↔2 in the pre-processor swapped the
    T0/T1 extrusion counts.
- There is no "filament map" CLI option for 3MF input, so mapping is done by rewriting indices
  inside the 3MF (`preprocess.py --map`).
- Two traps:
  - The CLI takes the filament count from `filament_colour`. A short array silently collapses
    everything onto T0.
  - Duplicate filament preset names disable the prime tower ([#1119](https://github.com/Snapmaker/OrcaSlicer/issues/1119)).

**Time and memory: VERIFIED.** Measured at 2 vCPUs, x86 emulated on Apple Silicon:

| Model | Triangles | Colours | Time | Peak RAM |
|---|---|---|---|---|
| Cap holder (MakerWorld) | 22k | 1 effective | 19 s | 0.5 GB |
| Snoopy (MakerWorld) | 265k | 4 painted | 13 s (18 s with supports) | 0.6 GB |
| Christmas Village (MakerWorld) | 882k | 2 painted | 60 s | 1.6 GB |
| Number plate "matricula_leonida" (Parametric Model Maker), scaled to 85% | 14k | 4 painted | 9 s | 0.3 GB |

**Bed fit: VERIFIED.**
- The number plate is 305 × 152 mm. It fits the U1's 270 mm bed in no orientation, and doesn't
  fit the 256 mm A1 it was made for either.
- The CLI refuses it cleanly: exit −50, "no object fully inside" the print volume.
- `preprocess.py --fit 270` scales it uniformly to 85.2% (260 × 130 mm) and centres it. It then
  sliced fine with all four colours on T0–T3, in 1h45m.
- Trap: when the bed size changes, the CLI itself shifts every plate by the difference between the
  two bed centres. For a 256 mm source bed that is +7 mm. So the fit step must centre the model on
  the *source* bed's centre, not the U1's. Getting this wrong pushed the model off the edge.
- Uniform scaling also thins the model (2.8 → 2.4 mm here). An XY-only scale is possible, but it
  changes proportions.

Plan for **2 vCPU / 4 GB**. Native x86 on Railway should be similar or faster (UNVERIFIED until
deployed).

**Does upstream OrcaSlicer work too? Probably; untested.**
- Upstream has had U1 profiles since v2.3.1, and its CLI resolves `inherits`.
- But its U1 start G-code differs (it lacks the fork's `chamber_cooling_mode` logic).
- The U1's Klipper checks for the slicer name `SnapmakerOrca`
  ([print_task_config.py L15](https://github.com/Snapmaker/u1-klipper/blob/7ac453b50fe6779b2ec0b759038a17da5e6d671d/klippy/extras/print_task_config.py#L15)).
- **Use the fork.** Keep upstream only as a fallback.

**Other CLI traps found**, all handled by the pre-processor or the profile flattener:
- `--allow-newer-file` is mandatory.
- Bambu's `wall/sparse_infill/solid_infill_filament = 0` fails validation.
- A flattened preset must keep `inherits` = its own system name, or the compatibility check fails.
- 3MFs with no project settings crash. MakerWorld files always have them.
- **Open:** one third-party U1 project (bl2u1's `filament_types.3mf`) segfaults on both versions.
  The same mesh slices fine as an STL. Possibly [#1117](https://github.com/Snapmaker/OrcaSlicer/issues/1117).

### 1.2 Conversion

**How reliable is bl2u1? Not reliable enough. VERIFIED by code reading.**
- On `main` it never renumbers painted colours, so paint lands on the wrong toolhead whenever
  filaments are dropped or reordered. A forum report of "3 colours became 1" fits this bug.
- It fails on unsliced projects. All four of your files are unsliced: no `plate_N.gcode`, and an
  empty filament list in `slice_info`.
- It replaces every creator setting with a fixed U1 template.
- It ignores plate positions on multi-plate projects.
- Open PR [#8](https://github.com/josuanbn/bl2u1/pull/8) fixes paint and unsliced files. The
  author has not touched the code since March.
- Licence: **GPL-3.0** (the README wrongly says MIT).

**Library, vendor or reimplement? Reimplement, small and focused. Spike done.**
- The logic that is actually needed turned out to be small, because the CLI handles settings
  replacement. The spike's `preprocess.py` and `inspect_3mf.py` are
  independent implementations, written from the paint-format description, not copied.
- On your four files they (~110–150 lines each):
  - fix the validation traps;
  - strip cached Bambu G-code;
  - remap object, part, feature and paint indices;
  - trim the palette;
  - work out which filaments each plate actually uses. Cap holder lists 3 colours, but every
    face is painted black, so it needs only 1 toolhead;
  - scale and centre an oversized plate onto the U1 bed (`--fit`), but only when you agree to it.
- **u1convert** ([thadius83/bambu-to-snapmaker-u1](https://github.com/thadius83/bambu-to-snapmaker-u1),
  the tool behind Snapmaker's wiki guide):
  - It is the most complete existing converter: settings filtering, placement, swap pauses.
  - Licence is **PolyForm Noncommercial 1.0.0**, which allows personal use.
  - It is ~4.9k lines with no tests.
  - Use it as a **reference** for multi-plate placement and the >4-colour strategy, not as a dependency.

**Multi-plate projects: pick, queue or combine (revised decision, 2026-11-30). VERIFIED on your Skadis organiser.**
- **Why creators split plates:**
  - colour (single-nozzle Bambu printers would otherwise swap filament mid-print);
  - size (doesn't fit one bed);
  - different settings per plate;
  - variants;
  - risk or time.

  Your Skadis organiser is split purely by colour: plate 1 grey, plate 2 orange, plate 3 grey. All of it fits on one bed.
- **Measured on the U1** (Snapmaker Orca 2.4.2, with the creator's settings):

  | Choice | Prints | Time | Filament | Notes |
  |---|---|---|---|---|
  | Three plates separately | 3 | 7h07m | 287 g | no colour changes |
  | All on one bed | 1 | 9h36m | 329 g | 501 tool changes plus a prime tower |
  | Grey plates 1 + 3 together, then plate 2 | 2 | 7h07m | 287 g | same time as separate, one fewer bed clear |
- **What the app does:**
  - A multi-plate project asks one question first: "choose what to print". Each plate has its preview, parts, colours and size.
  - Options: one plate; all one after another (one job per plate, each with its own bed-clear confirmation); all on one bed (only when ≤4 colours, the plates share settings, and the parts plausibly fit); group by colour (when that saves prints).
  - Estimates are sliced in the background with a provisional colour match.
- **How it works:**
  - The backend keeps only the chosen plates' parts.
  - A single plate is centred on the bed.
  - Combined plates are arranged by the slicer (`--arrange 1`), with the prime tower pinned to the back-right corner, because the arranger doesn't keep its default spot clear.
- **Safety check (all jobs):** after slicing, the backend counts the parts in the G-code. If any are missing, the job fails with `parts_missing` and nothing is sent. Found in a spike: merging plates *without* re-arranging made the slicer print 1 part and silently skip the other 6, which were outside the bed.
- **Not verified:** whether the U1 prints cleanly without the prime tower (it would save ~2h on the combined Skadis).

**Which Bambu settings are lost, and does it matter? Yes, it matters. VERIFIED.**
- `--load-settings` replaces the creator's process settings wholesale.
- Three of your four models had **tree supports** enabled, and they came out with none until the
  creator's support keys were copied over. After that, Snoopy had 1,036 support segments, up from 0.
- The Village creator used 0.16 mm layers and 5% infill; the default gave 0.20 mm and 15%.
- Policy:
  - Pick the U1 process preset with the nearest layer height.
  - Carry a whitelist of creator keys: `enable_support`, `support_*` (except the filament keys),
    `brim_*`, wall loops, top/bottom shells, infill density and pattern, `print_sequence`.
  - Everything machine- and filament-specific comes from the U1 presets. That covers temperatures,
    speeds and accelerations, start/end G-code, and the prime tower position.
- Lost on purpose: Bambu-only features (AMS mapping, timelapse settings, Bambu calibration flags)
  and filament profiles. Filament profiles come from what is actually loaded.

### 1.3 Printer API

Sources: [u1-klipper](https://github.com/Snapmaker/u1-klipper) and
[u1-moonraker](https://github.com/Snapmaker/u1-moonraker) (Snapmaker's open-sourced firmware,
GPL-3.0), plus the Snapmaker Orca source. The pinned links are in the research notes; key ones are below.

| Need | Endpoint | Status |
|---|---|---|
| Upload | `POST :7125/server/files/upload`, multipart `file`, `print=false`, to the gcodes root | VERIFIED source ([file_manager.py L1026](https://github.com/Snapmaker/u1-moonraker/blob/ed7b3752a9a938c87ee086f3b7b21a9352a2a0c9/moonraker/components/file_manager/file_manager.py#L1026)). This is what Snapmaker Orca does. |
| Start | **websocket** `ws://:7125/websocket`, JSON-RPC `server.files.start_local_print` `{"path":"x.gcode","options":{"map_table":[[0,0],[1,1]],"bed_level":1,"flow_calibrate":0,"time_lapse_camera":0}}` | VERIFIED source ([snapmakercloud.py L135](https://github.com/Snapmaker/u1-moonraker/blob/ed7b3752a9a938c87ee086f3b7b21a9352a2a0c9/moonraker/components/snapmakercloud.py#L135-L138)); not available over HTTP. NEEDS PRINTER. |
| Why not the plain start | `/printer/print/start` sends `SDCARD_PRINT_FILE` without `SET_PRINT_TASK_PARAMETERS`, so `extruders_used` stays false and the start macros skip auto-feed, preheat, tool checks, flow calibration and bed mesh | VERIFIED source ([virtual_sdcard.py L359](https://github.com/Snapmaker/u1-klipper/blob/7ac453b50fe6779b2ec0b759038a17da5e6d671d/klippy/extras/virtual_sdcard.py#L359-L370)). Effect on hardware: NEEDS PRINTER. |
| Status | `GET /printer/objects/query?print_stats&virtual_sdcard&display_status`, or websocket `printer.objects.subscribe` | VERIFIED (standard Moonraker) |
| Thumbnails | `GET /server/files/thumbnails?filename=` → `/server/files/gcodes/.thumbs/...`. **PNG `; thumbnail begin` blocks only.** | VERIFIED source |
| Pause / resume / cancel | `POST /printer/print/{pause,resume,cancel}` | VERIFIED |
| Job queue | Moonraker's `job_queue` is loaded but starts jobs with the plain start, so **we don't use it**; the queue lives in the app | VERIFIED source |

**Answered from firmware source (instead of running the probe).** Checked in Snapmaker's
release commits for both stock **2.0.0** (`a308cfa` / `93cb12f`) and **2.1.0** (`ed7b375` / `7ac453b`):

| Probe question | Answer from source | Status |
|---|---|---|
| Moonraker reachable on the LAN without a key? | Yes: `host: all`, port 7125, trusts 10/8, 172.16/12, 192/8 in `lava/moonraker.conf` in both versions | VERIFIED source; also reported by Printago and ha-snapmaker-u1 |
| Tailscale range trusted? | Not on stock (no `100.64` in either version). Extended adds it with a patch. | VERIFIED source |
| `print_task_config` fields | `filament_vendor`, `filament_type`, `filament_sub_type`, `filament_color_rgba`, `filament_color_multi`, `filament_exist`, `extruder_map_table` present in both versions | VERIFIED source |
| `start_local_print` available? | Present in `snapmakercloud.py` in both versions; Klipper's `SDCARD_PRINT_FILE_WITH_PARAMETERS` present in both | VERIFIED source |
| Job queue | Core Moonraker component, always loaded | VERIFIED source |
| Which Extended build? | Stable: `v2.0.0-paxx12-24` (stock 2.0.0.205, Tailscale 1.104.1). Development: stock 2.1.2. | VERIFIED (releases) |

What source cannot tell us, so these become arrival tests (§6): the actual values with your spools
loaded, whether anything on the printer blocks port 7125 (none found in source), how the U1
really behaves on each start method, and whether the thumbnail shows on its screen.

**Loaded filament per toolhead: VERIFIED in source (both 2.0.0 and 2.1.0); values need the printer.**
- Klipper object `print_task_config`
  ([print_task_config.py](https://github.com/Snapmaker/u1-klipper/blob/7ac453b50fe6779b2ec0b759038a17da5e6d671d/klippy/extras/print_task_config.py)).
  It holds arrays of 4, indexed by physical toolhead:
  - `filament_type` (`PLA`, `PETG`, …) and `filament_sub_type` (`Matte`, `Basic`, `HF`, …)
  - `filament_vendor`
  - `filament_color_rgba` (`"FF6600FF"`)
  - `filament_exist` (bool; false = empty)
  - `filament_official` (from an RFID tag) and `filament_soft`
- Nozzles: `extruder`..`extruder3` → `nozzle_diameter`, `nozzle_volume_type`.
- This is exactly what Snapmaker Orca's "sync filaments" reads
  ([GatewayDevice.cpp L209](https://github.com/Snapmaker/OrcaSlicer/blob/e8f1aa06d6881c87083fcb79c674479dae22b6a7/src/slic3r/Utils/GatewayDevice.cpp#L209-L288)).
  Its preset naming rule is `vendor + type + sub_type`, e.g. `Snapmaker PLA Matte` → preset
  `Snapmaker PLA Matte @U1`.

**Stock vs Extended Firmware:**
- Stock Moonraker listens on all interfaces at :7125 and trusts 10/8, 172.16/12 and 192/8, so the
  LAN needs no key.
- It does **not** trust the Tailscale range 100.64/10. Extended Firmware adds it.
- Extended's optional "Web Authentication" enables `force_logins`, so the app sends an optional
  `X-Api-Key`.
- Everything above works the same on both.

**G-code header and start-macro needs:**
- Nothing beyond what the official U1 profile already emits: `gcode_flavor klipper`, a bare
  `PRINT_START`, Snapmaker `SM_PRINT_*` macros, and native `T0`–`T3`.
- Plus PNG thumbnails, which we inject.
- The footer metadata (`filament_type`, `filament used [g]`, …) is parsed by Moonraker and passed
  to `SDCARD_PRINT_FILE_WITH_PARAMETERS`. That is how `start_local_print` knows which toolheads
  are used.

### 1.4 Networking

**Can Railway join a tailnet reliably? Possible, but poor. VERIFIED.**
- Railway has no `/dev/net/tun` and no `NET_ADMIN`
  ([open feature request](https://station.railway.com/feedback/request-dev-net-tun-or-net-admin-capab-a9470a3f)).
- Railway's official Tailscale guide works in the opposite direction (tailnet → Railway).
- It *can* be done:
  - run `tailscaled --tun=userspace-networking` in the container, and reach the printer through
    its local HTTP proxy;
  - use a tagged OAuth-client secret (it doesn't expire) with `ephemeral=false`;
  - mount a volume for state (otherwise every redeploy adds a new `name-1` node);
  - set `TS_AUTH_ONCE=true`.
- Downsides:
  - The container can never sleep.
  - There is a reported (UNVERIFIED) Railway bug where userspace TCP hangs on responses larger
    than 4 KB. G-code is 14–42 MB.

**Is there a simpler alternative? Yes: the phone is the tailnet client.**
- The phone runs the Tailscale Android app, which it needs anyway to read printer state remotely.
- The flow: the app sends the 3MF plus printer state to Railway over HTTPS, downloads the G-code,
  uploads it to the printer over the tailnet, and starts the print.
- It meets every decision in the brief:
  - Railway never touches MakerWorld or the tailnet.
  - The printer is never public.
  - No home hardware is needed.
- Costs:
  - The phone must be on the tailnet during the upload.
  - Android allows only one VPN at a time.
  - G-code travels to the phone and back out (about 1 minute on mobile data for 40 MB).
  - The app uses a foreground WorkManager job so the upload survives being backgrounded.

### 1.5 Extended Firmware

Source: [paxx12-snapmaker-u1/SnapmakerU1-Extended-Firmware](https://github.com/paxx12-snapmaker-u1/SnapmakerU1-Extended-Firmware), GPL-3.0, based on stock 2.1.2.

**Install. VERIFIED from the docs; you do the flashing.**
1. Copy the `.bin` to a FAT32 USB stick.
2. On the screen: Settings → About → Firmware Version → Local Update.

**Rollback:**
- Flash the official `.bin` from the Snapmaker wiki the same way.
- Or use "Recover to Backup Firmware" (A/B slots).
- USB recovery files: `extended-recover.txt` (resets the extended config) and `full-recover.txt`.

**Official firmware update:**
- It replaces the root filesystem, so all extended features disappear.
- `/home/lava/printer_data` persists, which includes the Tailscale state. It is inert on stock
  (UNVERIFIED).
- Extended disables the cloud update check by default.

**Stock features affected:**
- The project claims Snapmaker Cloud/App, camera and AI detection still work, with its own camera
  stack. RFID is unchanged.
- UNVERIFIED by me. Snapmaker's [notice](https://forum.snapmaker.com/t/third-party-firmware-risk-and-important-notice/40526)
  says official features aren't guaranteed on third-party firmware.

**Tailscale on the printer:**
- It is experimental, pinned to 1.104.7, with a memory cap.
- Setup is interactive (`tailscale up` prints a login URL); there is no auth-key field.
- The docs warn the VPN "may affect print quality".
- The default hostname is `lava`.

**Security defaults to change:**
- SSH is off by default. If you turn it on, the credentials are the well-known `root/snapmaker` and
  `lava/snapmaker`, so change them with `passwd`.
  - Persisting `/etc` needs `/oem/.debug`, which upgrades wipe, so re-check after every upgrade.
- Moonraker trusts LAN + Tailscale with no login.
- Firmware Config (which can run root actions) is reachable from the LAN in Advanced Mode unless
  Web Authentication is enabled.
- Recommended:
  - Tailscale ACL: the printer node is reachable only by your devices.
  - Disable key expiry on the printer node.
  - Leave SSH off except when needed.
  - Enable Web Authentication, and store the Moonraker API key in the app.

### 1.6 Android app

**Can a WebView hold a MakerWorld login? Yes for email + password, no for Google. VERIFIED policy.**
- Google sign-in in a WebView returns `disallowed_useragent`
  ([Google policy](https://developers.googleblog.com/en/upcoming-security-changes-to-googles-oauth-20-authorization-endpoint-in-embedded-webviews/)).
  Facebook is blocked too.
- Email + password + the emailed 6-digit code works
  ([Bambu wiki](https://wiki.bambulab.com/en/studio-handy/account-multifactor-authentication)).
- MakerWorld is behind Cloudflare. Show any challenge to yourself; never automate it.

**Your case: Google account, stay in the app. Recommended: add a password to the same account.**
- Accounts created with Google can have a password added: in Bambu Handy under the account's
  security settings ("Change Password"), or with "Forgot password" on the email address. It is the
  same account with the same models, history and printers, and Google sign-in keeps working
  everywhere else. Source: community reports and guides
  ([forum](https://forum.bambulab.com/t/cannot-login-to-handy/109912/6),
  [forum](https://forum.bambulab.com/t/unable-to-sign-in-using-apple-id-form-android/39518));
  no official Bambu page covers it, so menu names are UNVERIFIED.
- Then log in once inside the app with email + password + the emailed code. The WebView keeps the
  session (cookies persist), so this is a one-time step. **Chrome is never involved.**
- Alternatives considered:

  | Option | Stays in app? | One-tap print? | Verdict |
  |---|---|---|---|
  | Password on same account + WebView | Yes | Yes | **Recommended** |
  | Auth Tab / Custom Tab for login | Looks in-app, but it is Chrome underneath; its cookies stay in Chrome, so the WebView never sees the session | No | Doesn't work for this |
  | Browse inside a Custom Tab instead of a WebView | Looks in-app (Chrome underneath) | No: the app can't add its button or catch the download; files land in Chrome's downloads | Fallback only |
  | Disguise the WebView as a normal browser so Google allows it | Yes | Yes | **Rejected**: against Google's policy, and Google also detects WebViews by other signals, so it can break at any time |
**Best way to capture the 3MF:**
- MakerWorld's Download makes an authenticated XHR/fetch to `…/instance/{id}/f3mf`. That returns
  JSON `{name, url}` with a signed, cookie-less CDN URL. Source: the MIT-licensed
  [U1 browser extension](https://github.com/Dragon2203/makerworld-to-snapmaker-u1)'s working code.
- Recommended capture:
  - Install a document-start script (`WebViewCompat.addDocumentStartJavaScript`, restricted to
    makerworld.com) that wraps fetch/XHR.
  - When the user taps Download, pass `{name, url}` to Kotlin via `addWebMessageListener`.
  - **The phone** downloads the bytes and sends only bytes to the backend.
  - `DownloadListener` stays as a second path (https → native fetch; blob → read back in JS).
- **UNVERIFIED:** which of these MakerWorld triggers inside a WebView.

**How fragile is an injected button?**
- Very. The extension broke when MakerWorld switched fetch → XHR, and again on layout changes.
- Don't inject a button. Show a **native floating button** whenever the URL matches
  `makerworld.com/*/models/<id>`, which can never break.
- That button arms the hook and asks you to tap MakerWorld's own Download → 3MF.
- **Fallback:** a share / "Open with" target for `.3mf` files (from Files or any app), which
  needs no injection at all. You want to stay in the app, so this is a backup, not the main route.

**Status and notifications:**
- [ntfy](https://docs.ntfy.sh/) with a long random topic. The backend makes one POST; you install
  the ntfy app. It works under Doze and needs no Firebase.
- Print-finished alerts can come from the printer itself: Extended Firmware ships ntfy/Apprise
  notifications (UNVERIFIED on your unit).
- In-app polling is only for the live screen.

### 1.7 Cost and operations

**Railway:**
- Hobby plan: **$5/month flat**. It includes $5 of usage
  ([pricing](https://railway.com/pricing): $0.000463/vCPU-min, $0.000232/GB-min).
- 30 slices × 1 min × 2 vCPU × 2 GB costs about $0.03.
- Always-on idle memory is about $2–3. With Serverless sleep enabled it is near $0.
- Either way the bill is $5. Set a usage cap.

**Queue:** an in-process asyncio queue with concurrency 1 and a job directory in `/tmp` with a 2 h TTL.
- No Redis and no database. The app's local DB is the system of record for print history.
- Trade-off: a Railway restart loses in-flight jobs. The app sees `404` and offers to resubmit,
  which is acceptable for one user.

**Slicing on the phone: done (2026-11-30).**
- *First look* (`spikes/04-phone-slicer`): OrcaSlicer Mobile 0.4.6 crashes with the U1 profile
  (SIGSEGV in its own config juggling) and is built on upstream Orca, ~77k diff lines away from
  Snapmaker's fork. So instead of fixing that app, **Snapmaker Orca 2.4.2 itself was ported**
  ([`engine/`](engine/)):
  - all dependencies cross-compiled with the NDK (r28, arm64, 16 KB pages) at the exact versions
    and hashes Snapmaker pins; Snapmaker's `libslic3r` compiles unchanged apart from three small
    patches (GUI colour helpers, OpenVDB hollowing, and a missing move-assignment that doubled
    memory during G-code export);
  - the desktop CLI itself, with the GUI plate classes replaced by a faithful headless port;
  - run by the app as a child process (`libu1slice.so`, 19 MB) with the backend's exact
    arguments: crash isolation, hard timeout, memory returned after each slice.
- *Equivalence with the desktop slicer* (`engine/scripts/device_test.sh`, six golden jobs from the
  Docker backend, sliced on an arm64 emulator): for the plain, painted 4-colour, scaled and
  single-plate cases every setting, the start/end G-code, every layer's Z, tool sequence and
  feature types and the tool-change count are identical; filament per tool within 0.4 %, time
  within 20 s. Bit-identical output isn't possible (libc++/Bionic vs libstdc++/glibc change sort
  tie-breaks and last-bit maths, as desktop macOS vs Linux builds also differ). Two known
  differences: auto-arrange packs combined plates in a different (valid) layout, and on the
  Village model tree supports omit one small support-interface patch (~0.3 % filament).
- *Speed and memory*: 4–27 s per model on the emulator (desktop: 10–47 s). Peak memory follows the
  desktop (~2.5 GB on the largest model), so phones with 6 GB+ are fine; on smaller phones a huge
  model can be killed by Android, and the app says so and offers the server.
- *Pipeline*: analysis, colour planning, questions, pre-processing, profiles, previews,
  multi-plate choose/queue/combine and estimates are ported to Kotlin and checked byte-for-byte
  against the Python on the real models (104 unit tests).
- The backend stays as an optional fallback ("Slice on this phone" off in Settings).
- *Cost*: Railway is no longer needed at all.

**Failure diagnosis:** every job keeps four things.
- The pre-processor report (palette, plan, remap, carried settings).
- The CLI exit code mapped to its message. The CLI writes `result.json` with an `error_string`.
- A CLI log tail.
- The analysis JSON.

The app shows a one-line reason and a "Details / Share log" view; failures also send an ntfy alert.

### 1.8 Assumptions from the brief, resolved

| Assumption | Result |
|---|---|
| Snapmaker's Orca fork can slice from the CLI in a container | **VERIFIED**, with pre-processing and flattened profiles |
| Tailscale works inside a Railway container | **Partly.** Userspace mode only, behind a proxy; large transfers reportedly unreliable (UNVERIFIED). Recommend not doing it. |
| Moonraker reports per-toolhead filament colour and material | **VERIFIED in source** (`print_task_config`). NEEDS PRINTER for confirmation. |
| MakerWorld has no public API | No public, documented API found. The site's internal endpoints are not used by this design. |

---

## 2. Recommended architecture

```mermaid
flowchart LR
  subgraph Phone["Android phone (Tailscale app on)"]
    WV["MakerWorld WebView<br/>(you log in; native Print FAB)"]
    SH["Share / Open-with .3mf<br/>(Files, backup route)"]
    APP["U1 Bridge app<br/>job list · colour match · confirm"]
    WV --> APP
    SH --> APP
  end
  MW[(makerworld.com<br/>+ CDN)] <-- "normal browsing<br/>+ download (phone only)" --> WV
  APP -- "HTTPS + bearer secret<br/>3MF + printer state" --> BE
  subgraph Railway["Railway (1 container, x86, 2 vCPU / 4 GB)"]
    BE["FastAPI backend<br/>analyse → plan → pre-process<br/>→ Snapmaker Orca CLI → thumbnails"]
  end
  BE -- "G-code + estimate" --> APP
  BE -- "slice done / failed" --> NT[(ntfy.sh)]
  NT --> PH["ntfy app<br/>notifications"]
  APP -- "tailnet (WireGuard)<br/>read print_task_config<br/>upload · start_local_print · status" --> U1["Snapmaker U1<br/>Moonraker :7125<br/>(Extended FW + Tailscale)"]
  U1 -. "print done (Extended FW notifier)" .-> NT
```

**Changes from the brief, and why:**

| Brief | Proposal | Why |
|---|---|---|
| Backend joins tailnet, reads filaments, uploads and starts | **Phone** reads filaments, uploads and starts. Backend is a stateless slice service. | Railway has no TUN; userspace Tailscale needs a proxy, a key, a volume and an always-on container, and has a reported large-transfer bug. The phone needs tailnet access anyway. |
| Convert with bl2u1 | **Own small pre-processor** + CLI settings override | bl2u1 mis-maps paint and fails on unsliced files (all four of yours). The CLI already replaces settings, so only ~300 lines of index remapping and trap fixes remain. Spike proved this on your files. |
| "Uploads and optionally starts" via Moonraker | Upload, then **`server.files.start_local_print` over websocket** | A plain start skips the U1's feed, tool-check, calibration and bed-mesh setup |
| Inject a "Print Now" button | **Native floating button** + fetch/XHR hook; share target first | DOM injection broke repeatedly for the browser extension |
| Notifications: unspecified | **ntfy** from the backend (slicing) and the printer (print done) | No Firebase project, works under Doze |
| Extended Firmware required | **First real print on stock firmware (LAN)**, Extended only for remote | Gets a real print without flashing anything |

**Fallback architecture (option B):** if relaying through the phone proves annoying (VPN clashes,
large uploads on mobile data), move the upload and start into the backend with userspace Tailscale
on Railway. The API below is designed so this is an additive change.

---

## 3. Component design

### 3.1 Backend API (FastAPI, Python 3.12, single container)

All routes need `Authorization: Bearer $BRIDGE_SECRET`. HTTPS is provided by Railway. The app
retries 502/503 with backoff, because the first request after Serverless sleep may fail.

| Method & path | Body / response |
|---|---|
| `POST /v1/jobs` | multipart: `file` (3MF ≤ 200 MB), `printer` (JSON: the `print_task_config` subset + nozzle per toolhead, as read by the phone), `options` (JSON: `process_policy`, `mapping` override, `carry_creator_settings`). Multi-plate projects get a `choose_plates` question (or `options.plates` pre-selects). Returns `202 {job_id}`. |
| `GET /v1/jobs/{id}` | `{state, analysis, plan, questions[], result?, error?}` (see below) |
| `POST /v1/jobs/{id}/answers` | `{mapping?: {"3":2,...}, merge?: [[5,2]], scale?: 0.852, accept_approximate?: true}`. Re-plans, then queues slicing. |
| `GET /v1/jobs/{id}/gcode` | G-code file (streamed). Name: `<model>_p<plate>_<jobid>.gcode` |
| `GET /v1/jobs/{id}/thumbnail.png` | 300×300 preview |
| `GET /v1/jobs/{id}/log` | Pre-processor report + CLI log tail |
| `GET /v1/health` | Slicer version, profile bundle hash, queue length |

`analysis` = the output of `inspect_3mf.py` (palette, plates with `filaments_used`, plate image list,
source printer, creator layer height).

`plan` = the chosen U1 process preset, `mapping` (model filament → toolhead, each with ΔE and a
material match), the filament presets per toolhead, and the carried creator settings.

`result` = `{estimate_s, filament_g[4], toolheads_used[], gcode_bytes, sliced_at}`.

Config (environment only): `BRIDGE_SECRET`, `NTFY_TOPIC`, `NTFY_SERVER` (default ntfy.sh),
`MAX_UPLOAD_MB`, `JOB_TTL_MIN`. The printer address and any Moonraker API key live **only in the
app** (Android EncryptedSharedPreferences), never in the backend or the repo.

### 3.2 Job lifecycle

```mermaid
stateDiagram-v2
  [*] --> RECEIVED: POST /v1/jobs
  RECEIVED --> ANALYSED: inspect 3MF
  ANALYSED --> NEEDS_INPUT: >4 colours / missing material / ΔE too high / too big for bed
  ANALYSED --> NEEDS_INPUT: more than one plate (choose / queue / combine)
  NEEDS_INPUT --> PLANNED: POST answers
  ANALYSED --> PLANNED: all filaments matched
  PLANNED --> SLICING: queue (concurrency 1)
  SLICING --> SLICED: plate_N.gcode + thumbnails
  SLICING --> FAILED: CLI error / timeout (300 s)
  SLICED --> UPLOADING: app downloads + uploads (phone)
  UPLOADING --> AWAITING_CONFIRM: on printer, not started (default)
  UPLOADING --> STARTING: immediate-start setting on
  AWAITING_CONFIRM --> STARTING: you confirm "bed is clear"
  STARTING --> PRINTING: start_local_print success
  PRINTING --> DONE
  PRINTING --> FAILED
  PRINTING --> CANCELLED
  AWAITING_CONFIRM --> CANCELLED
```

The backend owns RECEIVED→SLICED; the app owns the rest and stores the full history locally (Room).

Before STARTING, the app re-reads `print_task_config`. If the loaded filaments changed since the
plan was made, it goes back to NEEDS_INPUT; it never prints with stale assumptions.

It also refuses to start if `print_stats.state` is `printing` or `paused`.

### 3.3 Colour and material matching rules

Inputs: per plate, the filaments **actually used** (paint-aware, from `inspect_3mf`), each with a
colour and a material. The loaded toolheads come from `print_task_config`; any with
`filament_exist = false` are ignored.

1. **Count.**
   - More than 4 used filaments → **NEEDS_INPUT**. Offer "merge X into Y", with the two nearest
     colours pre-selected, and show the merged preview colours.
   - Never drop a used filament silently.
2. **Material gate.** Each model filament may only go to a toolhead with the same base material.
   - Normalise: Bambu `PLA Basic/Matte/Silk+` → `PLA`; `PETG-HF`/`PETG Translucent` → `PETG`;
     `PLA-CF` stays distinct from `PLA`; `TPU` only to a toolhead with `filament_soft`.
   - A sub-type difference (Matte vs Basic) is allowed and shown as a note.
   - No toolhead with the material → **NEEDS_INPUT** ("Model wants PETG; nothing loaded has it").
3. **Colour.** Use CIEDE2000 ΔE between hex colours, ignoring alpha.
   - Find the assignment that minimises total ΔE. With ≤4×4 it's at most 24 permutations, so
     brute force is fine.
   - Each toolhead serves at most one model filament (after any merge).
4. **Thresholds.** Defaults, configurable in the app:
   - ΔE ≤ 10: auto-accept.
   - 10–25: "approximate" → NEEDS_INPUT, with a one-tap accept that shows swatches side by side.
   - Over 25: "no match" → NEEDS_INPUT.
   - A single-colour model may use any toolhead of the right material: pick the closest, then the
     one with the most remaining filament if known.
5. **Output.**
   - The mapping becomes `preprocess.py --map k:t+1`, so model filament *k* prints as T*t*, the
     physical toolhead.
   - The filament profile for each toolhead is `"<vendor> <type> <sub_type> @U1"` when that preset
     exists (Snapmaker Orca's own rule), else `Generic <type> @U1`.
   - Every slot gets a unique preset name (prime-tower bug #1119).
   - Start with an identity `map_table`. The U1's runtime remap (`map_table`) is kept for a later
     "reprint with different loading" feature.
6. **Nozzle.** Every used toolhead must have the nozzle diameter of the chosen machine preset.
   Otherwise NEEDS_INPUT. Phase 1 assumes all 0.4 mm.
7. **Bed fit.** If the plate footprint is over 260 mm (270 mm bed minus margins) → NEEDS_INPUT:
   "305 × 152 mm; scale to 85%?", showing the new size and thickness. Never auto-scale.

### 3.4 Settings policy

- The machine preset comes from the nozzle size.
- The process preset is the U1 preset with the nearest layer height to the creator's (0.16 →
  `0.16mm Standard`).
- Then overlay the creator whitelist (§1.2).
- `curr_bed_type`: a configurable default (Textured PEI), because the U1 profiles key bed
  temperatures on it.
- Store the merged settings with `--export-settings` in the job log, to audit what actually got used.

### 3.5 Android app: screens and flows

- **Home / Jobs:** a list of jobs with state chips (Slicing, Needs input, On printer: confirm,
  Printing 42%, Done, Failed). Tap opens the job.
- **MakerWorld (WebView):** the real site; you log in yourself once with email + password + code (your Google account with a password added). On a model page a native
  **"Print on U1"** FAB appears. Tapping it arms the download hook and prompts you to tap
  MakerWorld's Download → 3MF. On capture, the app creates a job.
- **Share target:** "U1 Bridge" appears in Share / Open-with for `.3mf`. It goes straight to job creation.
- **Plan / Needs input:**
  - "too big for the bed: scale to N%?" card;
  - colour-mapping table: model swatch → toolhead swatch, material, ΔE badge;
  - merge dialog when there are more than 4 colours;
  - process preset dropdown;
  - "keep creator settings" toggle (default on).
- **Ready:** preview thumbnail, time, grams per toolhead. Buttons **"Send to printer"**, or
  "Send & start" when immediate start is enabled.
- **Confirm start:** "Is the bed clear?" checkbox, bed-level and flow-calibration toggles (passed
  to `start_local_print`). The Start button stays disabled until the box is ticked.
- **Printer:** loaded toolheads (colour, material, empty), current print progress, pause / resume / cancel.
- **Settings:**
  - backend URL and secret;
  - printer address (LAN IP, or Tailscale IP/MagicDNS);
  - optional Moonraker API key;
  - ntfy topic (shown as a QR code to subscribe in the ntfy app);
  - immediate start (off by default);
  - ΔE thresholds;
  - default bed type.
- **Job detail → Diagnostics:** state history, plan, backend log, "Share log".

Background work: a WorkManager expedited job does poll backend → download G-code → upload to
printer, so leaving the app doesn't stall it.

---

## 4. Risks

| # | Risk | Likelihood / impact | Mitigation or fallback |
|---|---|---|---|
| R1 | A Snapmaker Orca release changes CLI behaviour or crashes on some models (seen: v2.4.1 preset crash; the dragon fixture crash) | Medium / High | Pin the slicer version and profile bundle in the image. Run a regression suite of your saved 3MFs before bumping. On a CLI crash, report "slicer crashed on this model" with the log. Fallback: upstream OrcaSlicer image with its U1 profiles. |
| R2 | Plain-Moonraker assumptions wrong on the device: `start_local_print` not reachable from our client, or different on your firmware | Low–Medium / High | Test P3 (supervised). Fallback (UNVERIFIED): `SDCARD_PRINT_FILE_WITH_PARAMETERS ... MAP_TABLE=... FILAMENT_USED_G=...` via `/printer/gcode/script`. |
| R3 | Creator settings lost or mis-carried, e.g. supports dropped (seen in the spike) | High if unhandled / High | Whitelist carry-over (§3.4). The plan screen shows "supports: tree, from creator". Regression check: support segments present when the source had supports. |
| R4 | MakerWorld changes its download flow, or the WebView hook stops firing | High over time / Low | The share target always works. The FAB itself never breaks. The hook watches by URL pattern, not DOM. |
| R5 | MakerWorld login in the WebView fails: adding a password to your Google-created account doesn't work, or Cloudflare loops | Low–Medium / High (you want no Chrome) | Test it first thing in Phase 1. Show challenges to you. Fallback: browse in a Custom Tab (Chrome underneath, looks in-app) and accept losing one-tap capture. |
| R6 | Tailscale on the U1 (experimental) unstable or affects print quality | Medium / Medium | The first real print (Phase 2) works without it, on the LAN. Pin the Extended version. If it is flaky, option: run Tailscale only when away. |
| R7 | Phone relay: VPN conflicts, large uploads on mobile data, Android kills the upload | Medium / Low | Foreground WorkManager with resumable retry. Fallback architecture B (backend on tailnet). |
| R8 | Models too big for the 270 mm U1 bed. Seen: the 305 mm number plate. Village came from a 330×320 H3C but fitted. | Medium / Low | `inspect` checks the plate footprint (component × item transforms) against 270 mm → NEEDS_INPUT ("305 mm wide; scale to 85%?"). Never auto-scale. `--fit` is verified. The CLI's exit −50 is a backstop. |
| R13 | Blank or missing plate preview in some files (Parametric Model Maker) | Medium / Low | Detect a blank image and render a top-down preview from the mesh (`render_preview.py`, verified) |
| R9 | Multi-plate projects: a combined print fails or drops parts | Medium / Medium | Parts check on every job (`parts_missing`). Combining is offered only when colours/settings/size allow. Fall back to one plate at a time. |
| R14 | The fake U1 differs from the real printer, so Phase 1 passes but Phase 2 fails | Medium / Medium | Build the fake from the firmware source (field names, start-call parameters, validation). Arrival tests P1–P5 run before anything else on the real printer. |
| R10 | Wrong toolhead because the printer's filament data is stale or manually mis-set | Low / Medium | Re-read before start. Show the mapping on the confirm screen. RFID-tagged spools show as "official". |
| R11 | Licence: Snapmaker Orca is AGPL-3.0; U1 profiles have no licence file | Low / Low | Private, single-user, unmodified binary, not distributed and not offered to others, so no AGPL obligations arise. Don't publish the image. Profiles are used from inside the official AppImage, not redistributed. |
| R12 | Railway sleep or restart loses in-flight jobs | Low / Low | The app resubmits on 404. Jobs take minutes. |

---

## 5. Phased build plan

Each phase ends with a test you can run.

**Phase 0: accounts and login (about 30 min, you)**
- Add a password to your Bambu account (Bambu Handy → account security, or "Forgot password").
- Create the Railway project and a Tailscale tailnet. No printer needed.
- *Milestone:* you can log in to MakerWorld with email + password + emailed code.

**Phase 1: everything except the real printer (fake U1)**
- Fake U1: a small service implementing the Moonraker calls we use (`/server/info`,
  `/printer/objects/query` with a `print_task_config` you can edit, `/server/files/upload`,
  websocket `server.files.start_local_print` with the same parameter checks as Klipper, simulated
  `print_stats` progress, pause/cancel). Built from the firmware source; runs on your laptop or as a
  second Railway service behind a token.
- Backend: Docker image (Snapmaker Orca 2.4.2 + flattened U1 profiles); `POST /v1/jobs`, `GET`,
  `/gcode`; analyse → match → pre-process → slice → thumbnails; deploy to Railway.
- App (Kotlin): **in-app MakerWorld WebView with persistent login**, native "Print on U1" button and
  download capture; share target for `.3mf` from Files; settings; read toolheads; submit, poll,
  download, upload; "Start print" with the bed-clear confirm → `start_local_print`.
- *Milestone:* on your phone, log in to MakerWorld inside the app, open Snoopy, tap Print on U1 →
  sliced on Railway → uploaded to the fake U1 → start call arrives with the right `map_table` and
  options, and the app shows progress. Chrome is never opened.

**Phase 2: first real print (the day the printer arrives)**
- Update the U1 to stock 2.0.0 or later. Run arrival tests P1–P5 (§6) before anything else.
- Point the app at the printer's LAN address.
- *Milestone:* Snoopy prints from the app on home Wi-Fi, with each colour on the right toolhead and
  the U1's normal feed and calibration start.

**Phase 3: anywhere + notifications**
- You flash Extended Firmware (`v2.0.0-paxx12-24` or newer) and enable Tailscale; the phone joins
  the tailnet; set the ACL.
- The app uses the Tailscale address; ntfy alerts for slice done/failed; printer status screen;
  pause/cancel; diagnostics view.
- *Milestone:* from mobile data, away from home: browse → Print on U1 → "On printer: confirm" →
  start → ntfy alert when slicing finishes, progress visible in the app.

**Phase 4: the stop-and-ask rules in full**
- Colour/material matching with ΔE thresholds and the Needs-input screen; >4-colour merge dialog.
- Creator-settings whitelist and nearest-layer-height preset; bed-fit check; multi-plate choose/queue/combine;
  immediate-start opt-in.
- *Milestone:* a 6-colour model triggers the merge dialog. A PETG model with only PLA loaded is
  refused with a clear message. A multi-plate project offers one plate, all, combined or grouped by colour. Village slices at 0.16 mm with the
  creator's supports. The number plate asks "scale to 85%?" and prints at 260 × 130 mm.

**Phase 5 (optional)**
- Printer-side ntfy for print done.
- Reprint with different loading using `map_table`.
- Option B (backend on the tailnet) if the phone relay annoys you.
- A regression suite of your saved 3MFs run on every slicer bump.

---

## 6. Open questions

All seven decisions are answered (see Decisions at the top). Still open:

**Nothing blocking right now.** Useful but optional:
- A MakerWorld 3MF with more than 4 colours, to test the merge rule on a real file. Otherwise I'll
  build a synthetic one from Snoopy.

**Arrival tests (the day the printer arrives)**

Read-only, you run them:
- P1. `PRINTER=<ip> spikes/03-printer-api/probe.sh > probe-output.txt` on the home network. It
  confirms the values the source can't give: your spools in `print_task_config`, nozzle sizes,
  firmware version, and that port 7125 answers without a key.
- P2. Firmware version (Settings → About). Update to stock 2.0.0 or later if it shipped older.
- P2b. After Phase 3, the same probe over the Tailscale IP, to confirm 100.x is trusted.

These touch the printer, so only with your explicit go-ahead in that session; I won't run them:
- P3. **Start-method test**, supervised:
  1. Upload a small 2-colour test G-code (I'll slice one for your loaded spools first).
  2. Start it with `start_local_print` (`map_table` identity, `bed_level=1`).
  3. Confirm the U1 runs auto-feed and flow calibration for the two used toolheads only, and
     prints T0/T1 correctly.
  4. Cancel after the first layer if you like.
- P4. **Optional comparison:** the same file with plain `/printer/print/start`, to confirm the U1
  skips feed and calibration. This confirms the reason for the design choice.
- P5. **Thumbnail check:** after the P3 upload, check that the 300×300 preview shows on the U1
  screen and in Fluidd.

---

## 7. Build status (updated 2026-11-30)

Everything in Phases 1, 3 and 4 is built. Phase 2 (first real print) and the device side of
Phase 3 (Tailscale on the printer) wait for the printer. Start with [`docs/SETUP.md`](docs/SETUP.md).

| Part | Where | How it was verified |
|---|---|---|
| Backend: analyse, match colours, ask, pre-process, slice, thumbnails, ntfy, jobs | `backend/` | 27 unit/API tests. Docker image with the real Snapmaker Orca 2.4.2 sliced all four of your MakerWorld files through the API, with the right toolheads, the creator's supports, a prime tower and thumbnails. Snoopy asks about the green, the number plate asks to scale and about orange, and the bl2u1 project asks for PETG/ABS/TPU. |
| Fake U1 (Moonraker subset, start checks, web page) | `fakeu1/` | 7 tests; used for every end-to-end run |
| Android app | `android/` | 45 unit tests, then driven on an Android 16 emulator against the backend + fake U1: open a 3MF → question → slice → send → spool-change guard → bed-clear confirm → `start_local_print` → progress → "Print finished" notification; scale + "I loaded it" re-plan; multi-plate refusal; print again; cancel. Details in `android/README.md`. |
| Multi-plate: choose / queue / combine / group, estimates, parts check | `backend/`, `android/` | 31 backend tests, 56 app tests. Real slicer on your Skadis organiser: each choice sliced with every part accounted for (3/3, 4/4, 7/7). On the emulator: the chooser with plate previews and estimates, and "group by colour" creating two grouped jobs. |
| CLI stand-in for the app, regression runner | `tools/` | Full flow against the fake U1 (`--send --start`); regression over 5 files |
| Setup, deploy, arrival tests, Tailscale policy | `docs/` | Written; Railway and Tailscale steps not run (your accounts) |
| **Phone slicing engine** (Snapmaker Orca 2.4.2 for Android) | `engine/` | Six golden backend jobs sliced on an arm64 emulator and compared layer by layer with the desktop G-code (§1.7); patches re-apply to a pristine checkout and reproduce the build tree exactly |
| **On-phone pipeline** (Kotlin port of the backend) | `android/.../local/` | 112 app tests; outputs compared with the Python on the real models. In the emulator with no backend (0 requests): Snoopy → colour question → sliced on the phone (4h 01m, 66 g, as the backend) → uploaded to the fake U1 → `start_local_print` with the toolhead map → printing; Village sliced in-app in 27 s; Skadis chooser with on-phone estimates matching the backend's (7h 07m / 287 g; 9h 37m / 329 g / 501 changes) |

**Changes made during the build** (beyond §2):
- **Creator settings are carried over and checked.** Bambu writes some values the fork rejects
  (e.g. `tree_support_wall_count = -1` for "auto"). Known ones are dropped up front. If the slicer
  rejects any other carried key, the backend drops that key, logs it and retries, so a quirky
  setting never fails a print.
- **The U1 process preset now follows the creator's layer height** (the Village slices at 0.16 mm).
  That, plus supports, makes print times longer than in the spike: Cap holder 6h19m with supports,
  versus 4h11m without.
- **Railway sleep is off.** A sleeping service loses its in-memory jobs, and staying awake fits in
  the $5 included usage. The app also downloads the G-code as soon as a job is sliced, so a
  backend restart never loses a print that's ready.
- **Previews are cropped to the model.** Bambu plate images show the whole plate, which made the
  model tiny on the U1 screen.
- **The flush matrix comes from the toolhead colours** (found on the phone, affects the server
  too). The slicer CLI only rebuilds `flush_volumes_matrix` when `--filament-colour` is passed;
  otherwise it uses the project's own matrix, which can be smaller than the four toolheads (2×2 for
  a two-colour model) and isn't remapped. That read past the end of the matrix: PocketPal crashed in
  `ToolOrdering` on the phone and got wrong purge volumes on the server. Both now pass the four
  toolhead colours.
- **Phone slicing runs in a foreground service with real progress.** The engine prints
  plate and percent lines; the app shows preparing (0–15 %), slicing (15–96 %) and preview steps,
  and slicing carries on with the app in the background.
- **Preparing big painted models is fast on the phone.** The Grinch (3.7 million painted
  triangles) took about 9 minutes to prepare on a Pixel; now about 5 seconds. The cause was
  millions of tiny writes into the zip stream, each of which Android's JNI layer turned into a copy
  of the whole 100 MB mesh; a 1 MB buffer fixed it. Plate selection also drops the meshes of
  plates you didn't choose. Reading a project reads each mesh file once (Grinch: 2.6 s → 0.8 s on a
  computer), with results checked identical to the old path.
- **Big projects are estimated a plate at a time** (over 150 MB of mesh) so the phone doesn't
  run out of memory; analysis and estimates are cached, so reopening a job is instant.
- **Release builds** are signed with the local debug key so they install over debug builds.
- **Snapmaker's profiles are not in the repo** (it's public, and Snapmaker's licence for them
  isn't clear). `engine/scripts/fetch_profiles.sh` downloads the official Snapmaker Orca 2.4.2
  AppImage (pinned SHA-256) and extracts them into the app's assets; the build stops with that
  instruction if they're missing.
- **Print-finished alerts come from the app.** It watches the print with a foreground service. The
  Extended Firmware's pushraker can do it from the printer too, but only in its development builds.

**Still not verified** (needs your account, phone or printer):
1. ~~MakerWorld login and capture~~: **confirmed by you** in the emulator. Login with email +
   password + code worked, and Download 3MF was captured (a 3-plate model was refused, a
   single-plate one sliced). That run found a garbled-filename bug, now fixed.
2. The real U1: spool values, `start_local_print` running the full start sequence, thumbnails on its
   screen (`docs/ARRIVAL-TESTS.md`, P1–P5).
3. Tailscale on phone and printer (`docs/SETUP.md` §7). The Railway deploy is now optional.
4. A real phone: long uploads and prints with the app in the background (Doze), and "Start
   immediately". Slicing on a Pixel is **verified**: PocketPal all on one bed (1h 27m, 23 g, 16/16
   parts, same as the server) and Grinch plate 2 (2h 58m, 24.2 g), including leaving the app
   mid-slice.

---

## Appendix A: licences

| Component | Licence | How it's used |
|---|---|---|
| Snapmaker Orca ([Snapmaker/OrcaSlicer](https://github.com/Snapmaker/OrcaSlicer)) | AGPL-3.0 | Backend: unmodified AppImage in a private container. **App: compiled into the APK** (`engine/`, small patches), so the APK is AGPL-3.0 too; fine for personal use, but if you ever give the APK to anyone, offer them the full source (this repo + the pinned upstream commit). Engine dependencies and their licences: `engine/README.md`. |
| U1 profiles ([Snapmaker/snapmaker-profiles](https://github.com/Snapmaker/snapmaker-profiles)) | No licence file (shipped inside the AGPL Snapmaker Orca release) | Read from inside the official AppImage; the backend image and the APK both bundle them. Don't publish either. |
| Upstream OrcaSlicer (fallback only) | AGPL-3.0 | Not used unless needed |
| bl2u1 | GPL-3.0 (README wrongly says MIT) | Not used; reference only |
| u1convert (thadius83) | PolyForm Noncommercial 1.0.0 | Not used; reference for placement and >4 colours. Personal use permitted. |
| MakerWorld U1 extension (Dragon2203) | MIT + PolyForm-NC parts | Reference for the download mechanism only |
| Extended Firmware | GPL-3.0 | You install it on the printer |
| u1-klipper / u1-moonraker | GPL-3.0 | API reference only |
| Tailscale client | BSD-3-Clause | Android app + printer |
| ntfy | Apache-2.0 / GPL-2.0 | Hosted ntfy.sh + Android app |
| Spike code in this repo | Yours | Written from scratch |

## Appendix B: what's in `spikes/`

- `01-headless-slicing/`: container, profile flattener, slice runner, thumbnail injector, blank-preview
  renderer and toolhead-usage checker. **Proved:** headless multi-colour slicing of real MakerWorld files,
  timings, traps.
- `02-conversion/`: paint-aware analyser and pre-processor/remapper. **Proved:** Bambu → U1 with
  correct toolhead mapping on your four files, plus bed fit by scaling.
- `03-printer-api/`: read-only probe script. **Pending:** run on the printer.

Questions 4–7 (networking, Extended Firmware, Android, cost) were answered by documentation and
source research, with links above. They had no code spike: each needs accounts or the printer to
test properly, and each is covered by a phase milestone.
