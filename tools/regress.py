#!/usr/bin/env python3
"""Regression run: slice every .3mf in a folder through the backend and report pass/fail.

Run it before switching the backend to a new Snapmaker Orca version. It answers colour and size
questions automatically (accept + scale), so it only checks that slicing works, not your choices.

  regress.py --backend http://localhost:18000 --secret S --printer-state heads.json ~/3mf-library
"""
from __future__ import annotations

import argparse
import json
import sys
import time
from pathlib import Path

import httpx


def run_one(c: httpx.Client, path: Path, state: dict, timeout: float) -> tuple[str, str]:
    with path.open("rb") as fh:
        job = c.post("/v1/jobs", files={"file": (path.name, fh, "model/3mf")},
                     data={"printer": json.dumps(state)}).json()
    jid, t0, answered = job["id"], time.time(), False
    while time.time() - t0 < timeout:
        job = c.get(f"/v1/jobs/{jid}").json()
        st = job["state"]
        if st == "needs_input" and not answered:
            acc = [q["filament"] for q in job["questions"] if q["kind"] in ("close_match", "no_match")]
            ans = {"accept": acc, "scale": any(q["kind"] == "too_big" for q in job["questions"])}
            c.post(f"/v1/jobs/{jid}/answers", json=ans)
            answered = True
        elif st == "needs_input":
            return "needs-input", "; ".join(q["message"] for q in job["questions"])
        elif st == "sliced":
            r = job["result"]
            return "ok", f"{r['estimate_text']}, {sum(r['filament_g']):.0f} g, T{r['toolheads_used']}, {time.time() - t0:.0f}s"
        elif st in ("failed", "rejected"):
            return st, job["error"]["message"]
        time.sleep(1)
    return "timeout", f">{timeout:.0f}s"


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("folder", type=Path)
    ap.add_argument("--backend", required=True)
    ap.add_argument("--secret", required=True)
    ap.add_argument("--printer-state", type=Path, required=True)
    ap.add_argument("--timeout", type=float, default=600)
    a = ap.parse_args()
    state = json.loads(a.printer_state.read_text())
    c = httpx.Client(base_url=a.backend, headers={"Authorization": f"Bearer {a.secret}"}, timeout=120)
    print(f"backend: {c.get('/v1/health').json()}")
    bad = 0
    for p in sorted(a.folder.glob("*.3mf")):
        status, detail = run_one(c, p, state, a.timeout)
        bad += status not in ("ok", "rejected")
        print(f"{status:12s} {p.name}: {detail}", flush=True)
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
