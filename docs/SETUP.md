# Setting up U1 Bridge

> **Railway is optional (2026-11-30).** The app slices on the phone by default (Settings → "Slice on this phone"). Skip the Railway steps unless you want a server fallback; you still need ntfy (optional), the app, and later Tailscale.

Do these once, in order. Steps 1–5 work before the printer arrives; 6–8 need the printer.
Nothing here needs a computer left running at home.

## 1. Let the app sign in to MakerWorld (5 min)

Google sign-in is blocked inside apps' built-in browsers (Google's policy), so the app signs in
with email + password. Your account was created with Google, so add a password to it once:

- **Bambu Handy** → Me → account / security settings → set or change password, **or**
- bambulab.com → Log in → "Forgot password" → enter your Google email → follow the email.

It's the same account (same models, printers, history), and Google sign-in keeps working everywhere
else. Then check you can log in at makerworld.com with email + password + the 6-digit code Bambu
emails you. (Menu names come from community guides; Bambu has no official page for this.)

## 2. Notifications with ntfy (5 min)

1. Install **ntfy** on the phone (Play Store or F-Droid).
2. Make up a long random topic name, for example `u1bridge-` followed by 24 random letters
   (`openssl rand -hex 12`). The topic name is the password, so keep it private.
3. In the ntfy app: Subscribe → topic name → server `https://ntfy.sh`.
4. Your `NTFY_URL` is `https://ntfy.sh/<topic>`.

## 3. Deploy the backend to Railway (15 min)

The backend is one Docker service built from `backend/` (it downloads Snapmaker Orca 2.4.2 from
Snapmaker's GitHub release and checks its SHA-256).

**Option A, from GitHub (recommended):** push this folder to a private GitHub repo, then in
Railway: New Project → Deploy from GitHub repo → pick it → Settings → **Root Directory `backend`**.
`backend/railway.json` sets the Dockerfile, health check and sleep.

**Option B, Railway CLI from this folder:** `npm i -g @railway/cli`, `railway login`,
`cd backend && railway init && railway up`.

Then in the service's **Variables**:

| Variable | Value |
|---|---|
| `BRIDGE_SECRET` | output of `openssl rand -hex 32` (the app needs it too) |
| `NTFY_URL` | `https://ntfy.sh/<your topic>` |
| `JOB_TTL_MIN` | `180` (optional; how long finished jobs stay downloadable) |

And in **Settings**:
- Networking → **Generate Domain** (gives `https://<name>.up.railway.app`).
- Resources: 2 vCPU / 4 GB is plenty (the biggest test model peaked at 1.6 GB).
- Serverless (app sleeping) is **off** in `railway.json`: a sleeping service loses its in-memory
  jobs, and staying awake costs about $2–3 of the $5 included usage. (The app also keeps its own copy
  of each sliced G-code, so a restart never loses a print that's ready.)
- Workspace → Usage → set a **usage limit** (e.g. $10) as a safety net. Expected bill: the $5 Hobby
  minimum.

Check it: `curl https://<name>.up.railway.app/v1/health` → `{"ok": true, "slicer": "Snapmaker Orca 2.4.2", ...}`.

## 4. Install the app (10 min)

See `android/README.md` for building the APK. Install with
`adb install -r android/app/build/outputs/apk/debug/app-debug.apk` (or copy the APK to the phone
and open it; allow "install unknown apps" for your file manager).

First run, open **Settings**:
- Backend URL: `https://<name>.up.railway.app`
- Backend secret: the `BRIDGE_SECRET` value
- Printer: until the printer arrives, the fake U1 (step 5); later the real one
- ntfy topic URL (shown so you can copy it)

Then **Browse** → log in to MakerWorld with email + password + code. You stay logged in.

## 5. Fake U1 for testing before the printer arrives (5 min)

Either on your Mac (same Wi-Fi as the phone):

```bash
docker build -t u1bridge-fakeu1 fakeu1
docker run -d -p 7125:7125 -e FAKE_PRINT_SECONDS=120 u1bridge-fakeu1
```

and set the app's printer to `<your Mac's LAN IP>:7125`. Open `http://localhost:7125/` to see the
fake printer: change spools, watch uploads and starts, read what the app sent.

Or as a second Railway service (Root Directory `fakeu1`), with variable `FAKE_API_KEY` set to a
random value; put the same value in the app's "Moonraker API key". Use its Railway domain on port
443 (`https://...up.railway.app`); the app accepts a full URL there.

## 6. When the printer arrives: first real print on the LAN (stock firmware)

1. Update to stock firmware 2.0.0 or later (Settings → About → Firmware).
2. Run the arrival tests in `docs/ARRIVAL-TESTS.md` (P1, P2, then P3 with you watching).
3. Point the app's printer setting at the U1's LAN IP and print Snoopy.

## 7. Printing from anywhere: Extended Firmware + Tailscale

You flash this; I haven't touched the printer.

1. Download the latest **stable** release `.bin` from
   https://github.com/paxx12-snapmaker-u1/SnapmakerU1-Extended-Firmware/releases
   (`v2.0.0-paxx12-24` at the time of writing; based on stock 2.0.0.205).
2. Copy it to a FAT32 USB stick → on the printer: Settings → About → Firmware Version →
   Local Update → pick the file → wait for the reboot.
3. On the printer: Settings → Maintenance → **Advanced Mode** on, restart.
4. Browser: `http://<printer-ip>/firmware-config/` → Remote Access → VPN Provider → **Tailscale**.
   It prints a login link: open it and approve the printer into your tailnet.
5. Tailscale admin console:
   - Machines → the printer (`lava`) → **Disable key expiry**; optionally rename it `u1`.
   - Access controls → paste `docs/tailscale-policy.hujson` (replace the email) so only your
     devices can reach it; tag the printer `tag:printer` (Machines → … → Edit ACL tags).
6. Phone: install the **Tailscale** app, log in, turn it on. In U1 Bridge settings, set the printer
   to the printer's Tailscale IP (`100.x.y.z`) or MagicDNS name (`u1`).
7. Check from mobile data: Printer tab shows the four spools.

**Rollback:** flash the official `.bin` from the Snapmaker wiki the same way (or Firmware Config →
"Recover to Backup Firmware"). Your Tailscale state lives in `/home/lava/printer_data` and survives,
but does nothing on stock firmware.

**Security after flashing:**
- SSH stays off unless you enable it. If you do, change both passwords (`root` and `lava`, default
  `snapmaker`) with `passwd`, and switch SSH off again afterwards. Firmware upgrades reset them.
- Consider Firmware Config → **Web Authentication** on. If you do, Moonraker needs an API key:
  get it from Fluidd (Settings → Authorization) and put it in the app's "Moonraker API key".
- The Extended docs warn the VPN uses CPU and memory; if you see print quality issues, turn
  Tailscale off while printing locally.

## 8. Optional: "print finished" notifications from the printer

The app watches a print while it runs and notifies you when it ends. For alerts even when the phone
is off the tailnet, the Extended Firmware's development builds include **pushraker**
(`http://<printer>/notifications/`), which can post to the same ntfy topic. It isn't in the
current stable release yet (UNVERIFIED on your unit).
