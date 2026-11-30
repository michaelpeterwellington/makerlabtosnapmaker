"""Snapmaker U1 presets: index the vendor profiles, pick presets, write flattened JSON for the CLI.

CLI quirks handled here (found in spikes/01-headless-slicing):
  * the fork's CLI ignores `inherits`, so presets are flattened;
  * a flattened "User" preset is checked for compatibility via its `inherits` name, so `inherits`
    is set to the system preset it came from;
  * `wipe_tower_filament` in a process JSON crashed v2.4.1, so it is dropped;
  * filament presets must have unique names per slot or the prime tower is disabled (#1119).
"""
from __future__ import annotations

import hashlib
import json
import re
from dataclasses import dataclass
from functools import lru_cache
from pathlib import Path

from .printer import Head

_PROCESS_RE = re.compile(r"^(\d+\.\d+)mm (.+) @Snapmaker U1 \((\d\.\d) nozzle\)$")


@dataclass(frozen=True)
class ProfileIndex:
    by_name: dict
    filaments: dict          # normalised base name -> preset name (compatible with the machine)
    processes: list          # [(layer_height, label, name)]
    machine: str
    bundle_hash: str


def _base(name: str) -> str:
    """'Snapmaker PLA Matte @U1' / 'Generic ASA @U1 0.4 nozzle' -> 'snapmaker pla matte'."""
    n = re.sub(r"\s*@U1.*$", "", name)
    return re.sub(r"\s+", " ", n).strip().lower()


@lru_cache(maxsize=4)
def load_index(vendor_dir: str, machine: str) -> ProfileIndex:
    root = Path(vendor_dir)
    by_name: dict[str, dict] = {}
    h = hashlib.sha256()
    for sub in ("machine", "process", "filament"):
        for f in sorted((root / sub).rglob("*.json")):
            raw = f.read_bytes()
            h.update(raw)
            try:
                data = json.loads(raw.decode("utf-8-sig"))
            except ValueError:
                continue
            if "name" not in data:
                continue
            prev = by_name.get(data["name"])
            # Names collide across printers (e.g. several "Generic PLA"): keep the U1-compatible one.
            if prev is None or (machine in (data.get("compatible_printers") or [])
                                and machine not in (prev.get("compatible_printers") or [])):
                by_name[data["name"]] = data
    nozzle = re.search(r"\((\d\.\d) nozzle\)", machine)
    nozzle_s = nozzle.group(1) if nozzle else "0.4"
    filaments: dict[str, str] = {}
    for name, d in by_name.items():
        if d.get("type") != "filament" or d.get("instantiation") != "true":
            continue
        compat = d.get("compatible_printers") or []
        if machine not in compat:
            continue
        b = _base(name)
        # prefer the plain name over '... @U1 0.4 nozzle' duplicates
        if b not in filaments or len(name) < len(filaments[b]):
            filaments[b] = name
    processes = []
    for name, d in by_name.items():
        m = _PROCESS_RE.match(name)
        if m and d.get("instantiation", "true") == "true" and m.group(3) == nozzle_s:
            processes.append((float(m.group(1)), m.group(2), name))
    return ProfileIndex(by_name, filaments, sorted(processes), machine, h.hexdigest()[:12])


def resolve(idx: ProfileIndex, name: str) -> dict:
    seen = []
    node = idx.by_name[name]
    chain = [node]
    while node.get("inherits"):
        parent = node["inherits"]
        if parent in seen or parent not in idx.by_name:
            break
        seen.append(parent)
        node = idx.by_name[parent]
        chain.append(node)
    flat: dict = {}
    for n in reversed(chain):
        flat.update({k: v for k, v in n.items() if k != "inherits"})
    flat["from"] = "User"
    flat["inherits"] = name
    flat.pop("instantiation", None)
    return flat


def pick_process(idx: ProfileIndex, creator_layer_height: float | None) -> str:
    if not idx.processes:
        raise RuntimeError("no U1 process presets found")
    target = creator_layer_height or 0.2

    def score(p):
        lh, label, _ = p
        return (abs(lh - target), 0 if label == "Standard" else 1 if label == "High Quality" else 2)

    return min(idx.processes, key=score)[2]


def pick_filament(idx: ProfileIndex, head: Head) -> str:
    """Snapmaker Orca's own rule: '<vendor> <type> <sub_type>' -> '<...> @U1'. Fall back to Generic."""
    t = head.type or "PLA"
    cands = []
    if head.vendor:
        if head.sub_type:
            cands.append(f"{head.vendor} {t} {head.sub_type}")
        cands.append(f"{head.vendor} {t}")
    if head.sub_type:
        cands.append(f"Generic {t} {head.sub_type}")
    cands += [f"Generic {t}", "Generic PLA"]
    for c in cands:
        hit = idx.filaments.get(re.sub(r"\s+", " ", c).strip().lower())
        if hit:
            return hit
    return next(iter(idx.filaments.values()))


def sanitise_creator(creator: dict[str, str]) -> dict[str, str]:
    """Drop creator values that mean 'auto' in Bambu Studio but are invalid in Snapmaker Orca."""
    out = {}
    for k, v in creator.items():
        try:
            if float(v) < 0 and (k.endswith("_count") or k.endswith("_layers") or k == "wall_loops"):
                continue           # e.g. tree_support_wall_count = -1 (Bambu 'auto'); fork wants 0..2
        except ValueError:
            pass
        if k in ("support_air_filtration", "support_chamber_temp_control", "support_object_skip_flush"):
            continue               # printer-feature flags, not geometry
        out[k] = v
    return out


def write_job_profiles(idx: ProfileIndex, out_dir: Path, process_name: str, filament_names: list[str],
                       creator: dict[str, str] | None, bed_type: str, arrange: bool = False) -> tuple[Path, Path, list[Path]]:
    out_dir.mkdir(parents=True, exist_ok=True)
    machine = resolve(idx, idx.machine)
    mpath = out_dir / "machine.json"
    mpath.write_text(json.dumps(machine, indent=1, ensure_ascii=False))

    proc = resolve(idx, process_name)
    proc.pop("wipe_tower_filament", None)
    if creator:
        for k, v in creator.items():
            proc[k] = v
    proc["curr_bed_type"] = bed_type
    if arrange:
        # Auto-arrange doesn't reserve room for the prime tower at its default spot; pin it to the
        # back-right corner, which the arranger then avoids (spike: Skadis, 7 parts from 3 plates).
        proc["wipe_tower_x"] = ["235"]
        proc["wipe_tower_y"] = ["220"]
    ppath = out_dir / "process.json"
    ppath.write_text(json.dumps(proc, indent=1, ensure_ascii=False))

    fpaths, seen = [], {}
    for i, n in enumerate(filament_names):
        f = resolve(idx, n)
        seen[n] = seen.get(n, 0) + 1
        if seen[n] > 1:
            f["name"] = f"{n} T{i}"           # unique per slot (fork issue #1119)
        p = out_dir / f"filament_T{i}.json"
        p.write_text(json.dumps(f, indent=1, ensure_ascii=False))
        fpaths.append(p)
    return mpath, ppath, fpaths
