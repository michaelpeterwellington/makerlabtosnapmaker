# U1 Bridge

Browse MakerWorld on your Android phone, tap **Print on U1**, and your Snapmaker U1 prints it,
from anywhere, with no desktop slicer. Personal, single-user, sideloaded.

```
phone (MakerWorld in the app, Tailscale on)
  │  3MF ─▶ analyse → match colours → ask → pre-process
  │         → Snapmaker Orca 2.4.2 engine (on the phone) → preview
  │
  │  upload + start_local_print (tailnet)
  └────────────────────────────────────────────▶  Snapmaker U1 (Moonraker :7125)

optional: "Slice on this phone" off → the same steps run on the backend (Railway, Docker)
```

Nothing but the phone talks to MakerWorld or the printer. The printer is never on the public internet.

| Folder | What |
|---|---|
| [`PROPOSAL.md`](PROPOSAL.md) | Feasibility findings, design, decisions, risks, phases |
| [`docs/SETUP.md`](docs/SETUP.md) | **Start here**: one-time setup, in order |
| [`docs/ARRIVAL-TESTS.md`](docs/ARRIVAL-TESTS.md) | What to run the day the printer arrives |
| [`docs/API.md`](docs/API.md) | Backend and printer API contract |
| [`engine/`](engine/) | Snapmaker Orca 2.4.2 built for Android: the slicer inside the app |
| [`backend/`](backend/) | Optional slicing service (FastAPI + Snapmaker Orca 2.4.2 CLI) |
| [`android/`](android/) | The app (Kotlin, Jetpack Compose) |
| [`fakeu1/`](fakeu1/) | A fake U1 printer for testing before the real one arrives |
| [`tools/`](tools/) | Command-line stand-in for the app; regression runner |
| [`spikes/`](spikes/) | Throwaway feasibility experiments |

## Building the app

Snapmaker's U1 profiles aren't stored in this repo. After cloning, run `engine/scripts/fetch_profiles.sh`
once (it downloads the official Snapmaker Orca 2.4.2 release), then build `android/` as usual. The
prebuilt slicing engine is included; rebuilding it is optional (`engine/README.md`).

## Status

See PROPOSAL.md §7 "Build status" for what's built, what's tested, and what still needs the printer.
