# U1 Bridge for Android

Personal, single-user, sideloaded app. Browse MakerWorld inside the app, tap **Print on U1**, the
3MF is sliced for the Snapmaker U1 (on the phone by default, or by the backend), the phone uploads the
G-code to the printer (Moonraker) and starts it after you confirm the bed is clear. Contract:
[`../docs/API.md`](../docs/API.md).

## Slicing on the phone

Settings → **Slice on this phone** (default on) runs the backend's pipeline inside the app, in
`com.u1bridge.app.local`: a Kotlin port of `backend/app` (3MF analysis, colour/material planning and
questions, preprocessing, U1 profile selection and flattening, previews and G-code thumbnails, the
job state machine). Jobs live in `files/slicer/jobs/<id>/` and survive an app restart; ids start
with `jp_` (the backend's start with `j_`), so jobs keep going to whichever side created them when the
setting changes. With it on, the backend URL and secret aren't needed anywhere.

The slicer itself is an engine behind `local/engine/SlicerEngine.kt` (see the contract in
`SlicerEngines.kt`). Until the native Snapmaker Orca engine is part of the build, local jobs stop at
"slicing" with *slicer_unavailable*; turn the setting off to use the backend. Debug builds can pick a
**Fake slicer** that writes stand-in G-code for UI testing (never print it).

### Snapmaker profiles (fetched, not in the repo)

The app needs Snapmaker's U1 machine, process and filament presets. They come from Snapmaker's own
release and are **not stored in this repository**. After cloning, run once:

```bash
engine/scripts/fetch_profiles.sh
```

It downloads the official Snapmaker Orca 2.4.2 AppImage (pinned SHA-256, same as `backend/Dockerfile`),
extracts `resources/profiles/Snapmaker*.json` and `resources/info`, and puts the JSON files in
`app/src/main/assets/engine/resources/`. Both the slicing engine and the app's planner read that one
copy (the same files as the backend's `PROFILES_DIR`, so preset choices match the server). The build
stops with a message if they're missing. An APK built this way contains them; Snapmaker Orca is
AGPL-3.0, so if you give the APK to anyone, offer them the source (this repo plus the upstream release).

## Build

Needs JDK 17+ (Android Studio's bundled JBR works) and the Android SDK with platform 37.

```sh
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
cd android
echo "sdk.dir=$HOME/Library/Android/sdk" > local.properties   # not committed
./gradlew assembleDebug          # → app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest      # JVM unit tests, no device needed
```

Versions: AGP 9.5.3 (built-in Kotlin), Gradle 9.6.1 (wrapper), Kotlin 2.4.21, Compose BOM
2026.09.00 (Compose 1.12; BOM 2026.11 needs compileSdk 37.1), Material 3, compileSdk/targetSdk 37,
minSdk 29. Libraries: OkHttp 5 (HTTP + websocket), kotlinx.serialization, coroutines, WorkManager,
androidx.webkit. No Google Play Services, no analytics, no DI framework, no database.

## Install

Enable USB debugging on the phone, then:

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -W -a android.intent.action.VIEW -d "u1bridge://job/j_7f3a2c9e"   # deep-link test
```

## First run: Settings

The app opens on Settings until the printer is set (and, with "Slice on this phone" off, the server).

| Field | What to enter |
|---|---|
| Slice on this phone | On by default: no server needed. Off: the two backend fields below appear. |
| Backend URL | e.g. `https://u1-bridge.up.railway.app` (must be https, except private/LAN hosts for local testing) |
| Backend secret | `BRIDGE_SECRET` of the backend. Stored encrypted (AES-GCM key in the Android Keystore). |
| Printer address | Bare host/IP (`192.168.1.50`, `100.101.12.7`, `u1`) → `http://…:7125`; or a full URL (`http://192.168.1.50:7125`, `https://fakeu1-production.up.railway.app`). Websocket is derived: http→ws, https→wss, path `/websocket`. |
| Port | Used only for a bare host/IP (default 7125). |
| Moonraker API key | Optional; sent as `X-Api-Key` on every HTTP call and on the websocket handshake. Stored encrypted. |
| ntfy topic URL | The topic the backend posts to. Shown with a Copy button so you can subscribe in the ntfy app. |
| Start immediately | Off by default. On = start right after upload, without the confirm sheet (busy / spool checks still run). |
| Keep the creator's settings | Sent as `keep_creator_settings`. |
| Bed levelling before each print | Default of the toggle on the confirm sheet. |

"Test server" checks `/v1/health` and that the secret is accepted; "Test printer" calls `/server/info`.
Allow notifications when asked (Android 13+): they show upload progress, the ongoing
"Printing … 42%" notification and "Print finished". Settings shows a button if they are off.

## MakerWorld login (one-time)

Google sign-in is blocked inside app WebViews, and the app does not try to get around that.
Your Bambu account was created with Google, so add a password to it once:

1. In Bambu Handy: account → security → set/change password, or on the MakerWorld/Bambu login page
   use **Forgot password** with your Google email address. It is the same account; Google sign-in
   keeps working everywhere else.
2. In U1 Bridge, open **Browse**, tap Log in, choose email + password, and enter the code that
   Bambu emails you.

Cookies are kept (and flushed to disk) so you stay logged in. If Cloudflare shows a check, solve
it yourself. Settings → "Sign out of MakerWorld" clears the WebView cookies. The app never sees
your password, and MakerWorld cookies or signed download links are never sent to the backend:
only the 3MF bytes are.

## How printing works

1. **Browse**: on a model page (`makerworld.com[.cn]/…/models/<id>`) the native **Print on U1**
   button appears. Tap it, then tap MakerWorld's **Download → 3MF**. A document-start script
   watches fetch/XHR responses whose URL contains `f3mf` and hands `{name, url}` to the app; the
   app downloads the signed CDN URL itself (no cookies), checks it is a ZIP containing
   `3D/3dmodel.model`, and creates a job. A `DownloadListener` is a second path (https or `blob:`),
   de-duplicated against the first. If you download without arming, the app offers to send it.
2. **Share / Open with**: any `.3mf` from Files or another app also creates a job.
3. The app reads the printer's spools, posts the file + printer JSON, then polls (every 2 s on
   screen, WorkManager with backoff in the background). Needs-input questions are answered on the
   job screen.
   Multi-plate projects first show **Choose what to print**: one plate, all plates one after
   another, all on one bed (when the backend says it fits), or grouped by colour, with summed
   time/filament estimates. Queue and group choices create one extra job per remaining plate or
   group from the same 3MF (`options.plates`), named "<model> · plate 2" / "· plates 1+3" and
   shown together in the Jobs list. Each one needs its own "bed is clear" confirmation; they are
   never started automatically, and the "print finished" notification names the next plate.
4. As soon as the job is **sliced**, the background job saves the G-code and preview to app
   storage. From then on nothing depends on the backend (it may restart; a later 404 is ignored).
5. **Send to printer** uploads the local G-code (`print=false`) in an expedited foreground
   WorkManager job. Then "On printer: confirm" → confirm sheet: the app re-reads the printer,
   refuses if it is printing/paused, blocks with **Slice again** if a used toolhead's material or
   colour changed, and starts with `server.files.start_local_print` once "The bed is clear" is
   ticked.
6. While printing, a foreground service polls every 30 s, shows progress, and posts "Print
   finished / cancelled / failed" (it gives up after 10 minutes without reaching the printer).
   G-code of jobs finished more than 7 days ago is deleted.

Job history is a JSON file in app storage (`files/jobs.json`) with the original 3MF (for "Slice
again"), thumbnail and G-code alongside it. Backups are disabled.

## Network notes

The printer speaks plain HTTP on the LAN/Tailscale (100.64.0.0/10). Network security config can't
express IP ranges, so cleartext is allowed at the base level (and denied for makerworld.com,
bambulab.com and up.railway.app). The app warns in Settings if a plain-http printer address is not a
private or Tailscale address, and refuses a non-https backend URL unless it is a private host.

## Tested on an emulator (2026-11-29)

Pixel 7 emulator, Android 16 (API 36), against the real backend container (Snapmaker Orca 2.4.2)
and the fake U1, using your MakerWorld files:

- Settings: backend URL/secret, printer address/port, "Test server" (secret accepted).
- "Open with" a `.3mf` from Downloads → spools read from the printer → job submitted.
- Snoopy: close-match question → tick → Slice → preview, time, grams per toolhead → Send to printer
  (uploaded, not started) → Start sheet. With a spool changed on the printer, the sheet blocked the
  start and named the change. After restoring it: "bed is clear" → Start → `start_local_print` with
  the identity `map_table` → live layer progress → "Print finished" notification → Printed.
- Number plate: "too big" and "orange isn't loaded" cards; "I loaded it · refresh" re-planned with
  the new spools; Scale → Slice → preview drawn from the mesh in the loaded colours.
- A 3-plate project: "This project has 3 plates" refusal.
- Print again, and Cancel print (confirm sheet → printer cancelled → job Cancelled).
- Jobs list, Printer tab (4 spools, idle/printing), Browse tab renders makerworld.com.
- **By you, in the emulator:** MakerWorld login (email + password + code), then Print on U1 →
  Download 3MF captured two real models via the DownloadListener path: a 3-plate one (refused) and a
  single-plate one (sliced). Bug found and fixed: names from MakerWorld's
  `filename*=utf-8''…` header came through garbled; `ThreeMf.fileNameFrom` now parses it.

## Not tested

- Whether the fetch/XHR (f3mf) hook also fires; the DownloadListener path got there first and
  works.
- A real phone: Doze / app kill during long uploads and prints, Tailscale, mobile data.
- "Start immediately" (Android may refuse to start the print watcher from the background; the app
  then only follows that print while it is open).
- The real Snapmaker U1: see `../docs/ARRIVAL-TESTS.md`.
