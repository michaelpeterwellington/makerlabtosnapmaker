#!/usr/bin/env python3
"""Flatten OrcaSlicer vendor profiles (resolve the `inherits` chain) into
standalone JSON files that the CLI's --load-settings / --load-filaments accept.

usage: flatten_profiles.py <vendor_dir> <out_dir> <profile name> [<profile name> ...]
e.g.   flatten_profiles.py profiles/Snapmaker out "Snapmaker U1 (0.4 nozzle)" \
           "0.20mm Standard @Snapmaker U1 (0.4 nozzle)" "filament/Snapmaker PLA Basic @U1.json"
"""
import json, os, sys

def index(vendor_dir):
    by_name = {}
    for sub in ("machine", "process", "filament"):
        d = os.path.join(vendor_dir, sub)
        for root, _, files in os.walk(d):
            for f in files:
                if f.endswith(".json"):
                    with open(os.path.join(root, f), encoding="utf-8-sig") as fh:
                        data = json.load(fh)
                    if "name" in data:
                        by_name[data["name"]] = data
    return by_name

def resolve(name, by_name, seen=(), node=None):
    if name in seen:
        raise ValueError(f"inheritance loop at {name}")
    node = node or by_name[name]
    parent = node.get("inherits")
    merged = resolve(parent, by_name, seen + (name,)) if parent else {}
    merged.update({k: v for k, v in node.items() if k != "inherits"})
    return merged

def main():
    vendor_dir, out_dir, names = sys.argv[1], sys.argv[2], sys.argv[3:]
    by_name = index(vendor_dir)
    os.makedirs(out_dir, exist_ok=True)
    for n in names:
        if n.endswith(".json"):   # a file path relative to vendor_dir (names can collide, e.g. "Generic PLA")
            with open(os.path.join(vendor_dir, n), encoding="utf-8-sig") as fh:
                node = json.load(fh)
            n = node["name"]
            flat = resolve(n, by_name, node=node)
        else:
            flat = resolve(n, by_name)
        # CLI quirks (Snapmaker Orca 2.4.1, src/Snapmaker_Orca.cpp):
        #  - a "User" preset's compatibility is checked via its `inherits` name, so point
        #    `inherits` at the system preset it was flattened from;
        #  - `wipe_tower_filament` as a JSON string segfaults load_from_json, so drop it
        #    (default 0 = auto is what the U1 profile sets anyway).
        flat["from"] = "User"
        flat["inherits"] = n
        flat.pop("instantiation", None)
        flat.pop("wipe_tower_filament", None)
        path = os.path.join(out_dir, n.replace("/", "_") + ".json")
        with open(path, "w", encoding="utf-8") as fh:
            json.dump(flat, fh, indent=2, ensure_ascii=False)
        print(f"{path}: {len(flat)} keys, type={flat.get('type')}")

if __name__ == "__main__":
    main()
