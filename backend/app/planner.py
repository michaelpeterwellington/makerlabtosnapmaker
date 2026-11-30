"""Colour and material matching: which toolhead prints each filament, and what to ask.

Rules (PROPOSAL.md §3.3): material must match; minimise total CIEDE2000 ΔE over all
assignments; ΔE ≤ ok auto-accepts, ≤ close asks, above that is "no match"; more than 4 colours,
missing materials, wrong nozzles and models too big for the bed stop and ask. Never guess.
"""
from __future__ import annotations

import itertools
from dataclasses import dataclass, field

from .colour import colour_name, delta_e
from .printer import Head, norm_material

MATERIAL_PENALTY = 10_000.0


@dataclass
class Assignment:
    filament: int
    toolhead: int
    delta_e: float
    level: str            # ok | close | none | material | merged | empty
    accepted: bool

    def to_api(self) -> dict:
        return {"filament": self.filament, "toolhead": self.toolhead, "delta_e": round(self.delta_e, 1),
                "level": self.level, "accepted": self.accepted}


@dataclass
class Plan:
    assignments: list[Assignment] = field(default_factory=list)
    questions: list[dict] = field(default_factory=list)
    scale: float = 1.0

    def mapping(self) -> dict[int, int]:
        return {a.filament: a.toolhead for a in self.assignments}


@dataclass
class PlanInput:
    filaments: list[dict]                 # used palette entries [{index, colour, type}]
    heads: list[Head]
    size_mm: list[float]
    bed_mm: float = 270.0
    margin_mm: float = 5.0
    nozzle_mm: float = 0.4
    ok: float = 10.0
    close: float = 25.0
    overrides: dict[int, int] = field(default_factory=dict)       # filament -> toolhead (user)
    accepted: dict[int, int] = field(default_factory=dict)        # filament -> toolhead it was accepted on
    scale_accepted: bool = False


def _cost(f: dict, h: Head) -> float:
    if not h.present:
        return MATERIAL_PENALTY * 2
    d = delta_e(f["colour"], h.colour)
    return d + (MATERIAL_PENALTY if norm_material(f["type"]) != h.material else 0.0)


def _best_assignment(fils: list[dict], heads: list[Head], fixed: dict[int, int]) -> dict[int, int]:
    """Assign free filaments to distinct free heads, minimising total cost."""
    free_f = [f for f in fils if f["index"] not in fixed]
    taken = set(fixed.values())
    free_h = [h for h in heads if h.index not in taken]
    result = dict(fixed)
    if not free_f:
        return result
    best, best_cost = None, None
    k = min(len(free_f), len(free_h))
    for combo in itertools.permutations(free_h, k):
        cost = sum(_cost(f, h) for f, h in zip(free_f, combo))
        if best_cost is None or cost < best_cost:
            best, best_cost = combo, cost
    for f, h in zip(free_f, best or ()):
        result[f["index"]] = h.index
    return result


def merge_suggestions(fils: list[dict], target: int = 4) -> list[list[int]]:
    """Greedy nearest-colour merges (same material first) until at most `target` remain."""
    groups = [[f] for f in fils]
    out = []
    while len(groups) > target:
        best = None
        for (i, a), (j, b) in itertools.combinations(enumerate(groups), 2):
            pen = 0 if norm_material(a[0]["type"]) == norm_material(b[0]["type"]) else 1000
            d = pen + delta_e(a[0]["colour"], b[0]["colour"])
            if best is None or d < best[0]:
                best = (d, i, j)
        _, i, j = best
        out.append([groups[j][0]["index"], groups[i][0]["index"]])
        groups[i].extend(groups[j])
        del groups[j]
    return out


def plan(inp: PlanInput) -> Plan:
    p = Plan()
    fils = inp.filaments
    heads = {h.index: h for h in inp.heads}
    present = [h for h in inp.heads if h.present]

    # --- bed fit -------------------------------------------------------------------------
    usable = inp.bed_mm - 2 * inp.margin_mm
    w, d = inp.size_mm[0], inp.size_mm[1]
    if max(w, d) > usable:
        s = round(usable / max(w, d), 3)
        if inp.scale_accepted:
            p.scale = s
        else:
            p.questions.append({
                "id": "q_too_big", "kind": "too_big", "size_mm": [round(w, 1), round(d, 1)],
                "bed_mm": inp.bed_mm, "scale": s,
                "message": (f"Too big for the U1 bed: {w:.0f} × {d:.0f} mm (bed {inp.bed_mm:.0f} × {inp.bed_mm:.0f} mm). "
                            f"Scale to {s * 100:.0f}% ({w * s:.0f} × {d * s:.0f} mm)? Everything shrinks, including thickness."),
            })

    # --- assignment ------------------------------------------------------------------------
    overrides = {f: t for f, t in inp.overrides.items() if any(x["index"] == f for x in fils) and t in heads}
    covered = {f["index"] for f in fils} <= set(overrides)
    if len(fils) > 4 and not covered:
        p.questions.append({
            "id": "q_too_many", "kind": "too_many_colours", "count": len(fils),
            "suggestions": merge_suggestions(fils),
            "message": f"This model uses {len(fils)} colours; the U1 has 4 toolheads. Choose which colours to merge.",
        })
        return p
    if len(fils) > len(present) and not covered:
        p.questions.append({
            "id": "q_too_many", "kind": "too_many_colours", "count": len(fils),
            "suggestions": merge_suggestions(fils, max(1, len(present))),
            "message": f"This model uses {len(fils)} colours but only {len(present)} toolheads have filament.",
        })
        return p

    mapping = _best_assignment(fils, [heads[i] for i in sorted(heads)], overrides)
    counts: dict[int, int] = {}
    for t in mapping.values():
        counts[t] = counts.get(t, 0) + 1

    for f in fils:
        t = mapping[f["index"]]
        h = heads[t]
        de = delta_e(f["colour"], h.colour) if h.present else 99.0
        if not h.present:
            level = "empty"
        elif norm_material(f["type"]) != h.material:
            level = "material"
        elif counts[t] > 1:
            level = "merged"
        elif de <= inp.ok:
            level = "ok"
        elif de <= inp.close:
            level = "close"
        else:
            level = "none"
        accepted = level in ("ok", "merged") or inp.accepted.get(f["index"]) == t
        a = Assignment(f["index"], t, de, level, accepted)
        p.assignments.append(a)
        fname, hname = colour_name(f["colour"]), colour_name(h.colour)
        mat = norm_material(f["type"])
        if level == "empty":
            p.questions.append({"id": f"q_material_{f['index']}", "kind": "material_missing", "filament": f["index"],
                                "material": mat, "message": f"T{t} is empty. Load {mat} or pick another toolhead for {fname}."})
        elif level == "material":
            has = [x for x in present if x.material == mat]
            msg = (f"The model wants {mat} for {fname}; nothing loaded is {mat}." if not has else
                   f"{fname} needs {mat}, but T{t} has {h.material}. Pick a {mat} toolhead.")
            p.questions.append({"id": f"q_material_{f['index']}", "kind": "material_missing", "filament": f["index"],
                                "material": mat, "message": msg})
        elif level == "close" and not accepted:
            p.questions.append({"id": f"q_close_{f['index']}", "kind": "close_match", "filament": f["index"],
                                "toolhead": t, "delta_e": round(de, 1),
                                "message": f"{fname} is only a close match for {hname} on T{t} (ΔE {de:.0f})."})
        elif level == "none" and not accepted:
            p.questions.append({"id": f"q_none_{f['index']}", "kind": "no_match", "filament": f["index"],
                                "toolhead": t, "delta_e": round(de, 1),
                                "message": (f"{fname} isn't loaded. The closest is {hname} on T{t} (ΔE {de:.0f}). "
                                            f"Load {fname.lower()} {mat} and refresh, or print it in {hname.lower()}.")})
        if h.present and abs(h.nozzle - inp.nozzle_mm) > 1e-3:
            p.questions.append({"id": f"q_nozzle_{t}", "kind": "nozzle_mismatch", "toolhead": t,
                                "nozzle_diameter": h.nozzle,
                                "message": f"T{t} has a {h.nozzle} mm nozzle; only {inp.nozzle_mm} mm is supported."})
    # de-duplicate nozzle questions
    seen, qs = set(), []
    for q in p.questions:
        if q["id"] in seen:
            continue
        seen.add(q["id"])
        qs.append(q)
    p.questions = qs
    return p
