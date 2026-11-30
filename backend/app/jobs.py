"""Jobs: an in-process store and a single-worker slicing queue (one user, one job at a time)."""
from __future__ import annotations

import asyncio
import json
import logging
import re
import secrets
import shutil
import time
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path

from . import notify, planner, preprocess, profiles, slicer, thumbnails, threemf
from .config import Settings
from .printer import Head, parse_printer, snapshot

log = logging.getLogger("u1bridge.jobs")


def clean_name(filename: str | None) -> str:
    """'Peppermint%20Star%20Tree.3mf;filename*=utf-8''Pepp' -> 'Peppermint Star Tree'."""
    from urllib.parse import unquote
    n = (filename or "").split(";")[0].strip().strip('"')
    if "%" in n:
        n = unquote(n)
    n = Path(n.replace("\\", "/")).name
    n = re.sub(r"\.3mf$", "", n, flags=re.I).strip()
    return n or "model"


def _instances(path: Path) -> int | None:
    import zipfile
    z = zipfile.ZipFile(path)
    if "Metadata/model_settings.config" not in z.namelist():
        return None
    ents = [e for e in threemf.plate_entries(z.read("Metadata/model_settings.config").decode("utf-8", "replace")) if e["objects"]]
    return ents[0]["instances"] if ents else None


def _now() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


@dataclass
class Job:
    id: str
    name: str
    dir: Path
    printer_state: dict
    keep_creator_settings: bool = True
    state: str = "analysing"
    created_at: str = field(default_factory=_now)
    updated_at: str = field(default_factory=_now)
    created_ts: float = field(default_factory=time.time)
    overrides: dict[int, int] = field(default_factory=dict)
    accepted: dict[int, int] = field(default_factory=dict)
    scale_accepted: bool = False
    plates: list[int] | None = None          # chosen plates of a multi-plate project
    combine: bool = False                     # several plates arranged onto one bed
    expected_parts: int | None = None
    source: str = "input.3mf"                 # file the planner/slicer works from (selected.3mf for plate jobs)
    analysis: dict | None = None
    plan: dict | None = None
    questions: list[dict] = field(default_factory=list)
    result: dict | None = None
    error: dict | None = None

    # not serialised to the API
    _analysis_obj: threemf.Analysis | None = None
    _full: threemf.Analysis | None = None
    _plan_obj: planner.Plan | None = None
    _heads: list[Head] = field(default_factory=list)

    def to_api(self) -> dict:
        return {k: getattr(self, k) for k in ("id", "name", "state", "created_at", "updated_at", "analysis",
                                                 "plan", "questions", "result", "error")}

    def log(self, line: str) -> None:
        with (self.dir / "log.txt").open("a", encoding="utf-8") as fh:
            fh.write(f"[{_now()}] {line}\n")

    def touch(self, state: str | None = None) -> None:
        if state:
            self.state = state
        self.updated_at = _now()
        try:
            (self.dir / "job.json").write_text(json.dumps(self.to_api(), indent=1))
        except OSError:
            pass


class JobStore:
    def __init__(self, settings: Settings):
        self.s = settings
        self.jobs: dict[str, Job] = {}
        self.queue: asyncio.Queue[str] = asyncio.Queue()
        self.root = settings.data_dir / "jobs"
        self.root.mkdir(parents=True, exist_ok=True)
        self._tasks: list[asyncio.Task] = []
        self._index: profiles.ProfileIndex | None = None
        self.slice_lock = asyncio.Lock()

    # --- lifecycle -------------------------------------------------------------------------
    def start(self) -> None:
        self._tasks = [asyncio.create_task(self._worker()), asyncio.create_task(self._janitor())]

    async def stop(self) -> None:
        for t in self._tasks:
            t.cancel()

    @property
    def index(self) -> profiles.ProfileIndex:
        if self._index is None:
            self._index = profiles.load_index(str(self.s.profiles_dir), self.s.machine_preset)
        return self._index

    # --- create / answer -------------------------------------------------------------------
    def create(self, filename: str, data: bytes, printer_state: dict, keep_creator: bool,
               plates: list[int] | None = None, combine: bool = False) -> Job:
        jid = "j_" + secrets.token_hex(4)
        d = self.root / jid
        d.mkdir(parents=True)
        (d / "input.3mf").write_bytes(data)
        name = clean_name(filename)
        job = Job(jid, name, d, printer_state, keep_creator)
        if plates:
            job.plates, job.combine = sorted({int(p) for p in plates}), bool(combine) and len(set(plates)) > 1
        self.jobs[jid] = job
        job.log(f"received {filename} ({len(data)} bytes)")
        job.touch()
        asyncio.create_task(self._analyse(job))
        return job

    async def answer(self, job: Job, ans: dict) -> Job:
        if any(q["kind"] == "choose_plates" for q in job.questions):
            plates = sorted({int(p) for p in (ans.get("plates") or [])})
            valid = {p["plate"] for p in (job._full.plate_details if job._full else [])}
            if not plates or not set(plates) <= valid:
                raise ValueError(f"Choose one or more of plates {sorted(valid)}.")
            if "printer" in ans and isinstance(ans["printer"], dict):
                job.printer_state = ans["printer"]
            job.plates, job.combine = plates, bool(ans.get("combine")) and len(plates) > 1
            job.log(f"plates chosen: {plates}{' combined' if job.combine else ''}")
            await self._select(job)
            return job
        if "printer" in ans and isinstance(ans["printer"], dict):
            job.printer_state = ans["printer"]
            job.log("printer state updated")
        for k, v in (ans.get("mapping") or {}).items():
            job.overrides[int(k)] = int(v)
        current = job._plan_obj.mapping() if job._plan_obj else {}
        for f in ans.get("accept") or []:
            f = int(f)
            t = job.overrides.get(f, current.get(f))
            if t is not None:
                job.accepted[f] = t
        if ans.get("scale"):
            job.scale_accepted = True
        if "keep_creator_settings" in ans:
            job.keep_creator_settings = bool(ans["keep_creator_settings"])
        job.log(f"answers: {json.dumps(ans)[:500]}")
        await self._plan_and_route(job)
        return job

    def delete(self, job: Job) -> None:
        self.jobs.pop(job.id, None)
        shutil.rmtree(job.dir, ignore_errors=True)

    # --- pipeline --------------------------------------------------------------------------
    async def _analyse(self, job: Job) -> None:
        try:
            a = await asyncio.to_thread(threemf.analyse, job.dir / "input.3mf", job.name)
        except threemf.NotAProject as e:
            job.error = {"code": "not_a_project", "message": str(e), "detail": ""}
            job.touch("rejected")
            await self._notify(job)
            return
        except Exception as e:  # noqa: BLE001
            log.exception("analyse failed")
            job.error = {"code": "internal", "message": "Couldn't read this 3MF.", "detail": repr(e)}
            job.touch("failed")
            await self._notify(job)
            return
        job._full = a
        job.analysis = a.to_api()
        job.log(f"analysis: plates={a.plates} used={a.filaments_used} size={a.size_mm} source={a.source_printer}")
        if a.plates > 1:
            job.analysis["size_mm"] = []         # the whole multi-plate grid isn't a meaningful size
            if job.plates:
                await self._select(job)
                return
            job.questions = [self._choose_question(job)]
            job.touch("needs_input")
            await self._notify(job)
            asyncio.create_task(self._estimate(job))
            return
        job._analysis_obj = a
        job.expected_parts = await asyncio.to_thread(_instances, job.dir / "input.3mf")
        await self._plan_and_route(job)

    # --- multi-plate ------------------------------------------------------------------------
    def _choose_question(self, job: Job) -> dict:
        full = job._full
        details = full.plate_details
        union = sorted({f for p in details for f in p["filaments"]})
        settings = {json.dumps(p["settings"], sort_keys=True) for p in details}
        usable = self.s.bed_mm - 2 * self.s.bed_margin_mm
        area = sum(p["size_mm"][0] * p["size_mm"][1] for p in details)
        reason = None
        if len(union) > 4:
            reason = f"Together the plates use {len(union)} colours; the U1 has 4 toolheads."
        elif len(settings) > 1:
            reason = "The plates use different print settings, so they can't share one print."
        elif any(max(p["size_mm"][0], p["size_mm"][1]) > usable for p in details) or area > 0.7 * usable * usable:
            reason = f"The parts won't fit together on the {self.s.bed_mm:.0f} mm bed."
        groups: dict[str, list[int]] = {}
        for p in details:
            groups.setdefault(",".join(map(str, p["filaments"])), []).append(p["plate"])
        grouped = list(groups.values())
        q = {
            "id": "q_plates", "kind": "choose_plates",
            "message": f"This project has {len(details)} plates. Print one, all of them one after another, or combine them.",
            "plates": [full.plate_api(p) for p in details],
            "combine": {"possible": reason is None, "reason": reason},
            "estimates": {"state": "pending", "plates": {}, "combined": None},
        }
        if len(grouped) < len(details) and len(grouped) > 1:
            q["groups"] = grouped
        return q

    async def _select(self, job: Job) -> None:
        full = job._full
        sel = job.dir / ("selected_" + "_".join(map(str, job.plates)) + ".3mf")
        try:
            n, report = await asyncio.to_thread(preprocess.select_plates, job.dir / "input.3mf", sel, job.plates,
                                                full.printable_area_centre)
            a = await asyncio.to_thread(threemf.analyse, sel, job.name)
        except Exception as e:  # noqa: BLE001
            log.exception("select plates failed")
            job.error = {"code": "internal", "message": "Couldn't separate the chosen plates.", "detail": repr(e)}
            job.touch("failed")
            await self._notify(job)
            return
        for line in report:
            job.log("plates: " + line)
        job.source, job.expected_parts, job._analysis_obj = sel.name, n, a
        api = a.to_api()
        api["plates"], api["plate_list"] = full.plates, full.to_api()["plate_list"]
        job.analysis = api
        await self._plan_and_route(job)

    async def _estimate(self, job: Job) -> None:
        """Background time/filament estimates for the choose_plates question (provisional colour match)."""
        q = next((x for x in job.questions if x["kind"] == "choose_plates"), None)
        if q is None:
            return
        est = q["estimates"]

        def still_choosing() -> bool:
            return job.state == "needs_input" and any(x["kind"] == "choose_plates" for x in job.questions)

        try:
            full = job._full
            heads = parse_printer(job.printer_state)
            union = sorted({f for p in full.plate_details for f in p["filaments"]})
            fils = [x for x in full.palette if x["index"] in union]
            mapping = None
            if len(fils) <= 4:
                pl = planner.plan(planner.PlanInput(filaments=fils, heads=heads, size_mm=[0, 0, 0],
                                                    ok=self.s.ok_delta_e, close=self.s.close_delta_e))
                if pl.assignments and not any(q2["kind"] in ("too_many_colours",) for q2 in pl.questions):
                    mapping = pl.mapping()
            if mapping is None:
                est["state"], est["reason"] = "failed", "Estimates need the plates' colours to fit on 4 toolheads."
                return
            est_dir = job.dir / "estimates"
            # every plate separately, one slicer run
            if not still_choosing():
                return
            res = await self._run_estimate(job, job.dir / "input.3mf", est_dir / "separate", mapping, heads,
                                           arrange=False, plates=[p["plate"] for p in full.plate_details])
            for p in full.plate_details:
                r = res.get(p["plate"])
                if r:
                    est["plates"][str(p["plate"])] = r
            # everything on one bed
            if q["combine"]["possible"] and still_choosing():
                sel = est_dir / "all.3mf"
                await asyncio.to_thread(preprocess.select_plates, job.dir / "input.3mf", sel,
                                        [p["plate"] for p in full.plate_details], full.printable_area_centre)
                res2 = await self._run_estimate(job, sel, est_dir / "combined", mapping, heads, arrange=True, plates=[1])
                if res2.get(1):
                    est["combined"] = res2[1]
            est["state"] = "ready" if est["plates"] else "failed"
        except Exception as e:  # noqa: BLE001
            log.warning("estimates failed: %s", e)
            est["state"], est["reason"] = "failed", "Couldn't work out estimates."
        finally:
            job.touch()

    async def _run_estimate(self, job: Job, src: Path, work: Path, mapping: dict[int, int], heads: list[Head],
                            arrange: bool, plates: list[int]) -> dict[int, dict]:
        while not self.queue.empty():          # real jobs first
            await asyncio.sleep(1)
        async with self.slice_lock:
            work.mkdir(parents=True, exist_ok=True)
            prepared = work / "prepared.3mf"
            a = job._full
            fil_presets = [profiles.pick_filament(self.index, h) for h in heads] if self.s.slicer_mode != "fake" else ["Generic PLA"] * 4
            await asyncio.to_thread(preprocess.preprocess, src, prepared, mapping, [h.colour for h in heads],
                                    fil_presets, 1.0, a.printable_area_centre)
            out = work / "out"
            shutil.rmtree(out, ignore_errors=True)
            results: dict[int, dict] = {}
            if self.s.slicer_mode == "fake":
                for n in plates:
                    r = await slicer.run_fake(prepared, out / str(n), list(mapping.values()))
                    results[n] = {"estimate_s": r.estimate_s, "estimate_text": r.estimate_text,
                                  "filament_g": round(sum(r.filament_g), 1), "tool_changes": 0}
                return results
            creator = profiles.sanitise_creator(a.creator_settings) if job.keep_creator_settings else None
            m, pr, fils = await asyncio.to_thread(profiles.write_job_profiles, self.index, work / "profiles",
                                                  profiles.pick_process(self.index, a.creator_layer_height),
                                                  fil_presets, creator, self.s.bed_type, arrange)
            try:
                await slicer.run_orca(self.s.orca_bin, m, pr, fils, prepared, out, self.s.slice_timeout_s, arrange=arrange)
            except slicer.SliceError as e:
                job.log(f"estimate slice failed ({'combined' if arrange else 'separate'}): {e.message}")
            expected = {p["plate"]: p["instances"] for p in a.plate_details} if not arrange else {1: sum(p["instances"] for p in a.plate_details)}
            for n in plates:
                g = out / f"plate_{n}.gcode"
                if not g.exists():
                    continue
                parts = preprocess.count_parts(g)
                if parts is not None and parts < expected.get(n, 0):
                    job.log(f"estimate for plate {n}: slicer printed {parts} of {expected[n]} parts; ignored")
                    continue
                secs, grams, _ = slicer.parse_footer(g)
                results[n] = {"estimate_s": secs, "estimate_text": slicer.short_duration(secs),
                              "filament_g": round(sum(grams), 1), "tool_changes": slicer.tool_changes(g)}
            return results

    async def _plan_and_route(self, job: Job) -> None:
        a = job._analysis_obj
        if a is None:
            return
        heads = parse_printer(job.printer_state)
        job._heads = heads
        p = planner.plan(planner.PlanInput(
            filaments=a.used_palette(), heads=heads, size_mm=[0, 0, 0] if job.combine else a.size_mm, bed_mm=self.s.bed_mm,
            margin_mm=self.s.bed_margin_mm, nozzle_mm=self.s.nozzle_mm, ok=self.s.ok_delta_e,
            close=self.s.close_delta_e, overrides=job.overrides, accepted=job.accepted,
            scale_accepted=job.scale_accepted))
        job._plan_obj = p
        try:
            idx = self.index
            process = profiles.pick_process(idx, a.creator_layer_height)
            fil_presets = [profiles.pick_filament(idx, h) for h in heads]
            bundle = idx.bundle_hash
        except Exception as e:  # noqa: BLE001 - profiles missing (e.g. tests without slicer image)
            log.warning("profiles unavailable: %s", e)
            process, fil_presets, bundle = "0.20mm Standard @Snapmaker U1 (0.4 nozzle)", ["Generic PLA"] * 4, "none"
        used = sorted({x.toolhead for x in p.assignments})
        job.plan = {
            "assignments": [x.to_api() for x in p.assignments],
            "process_preset": process,
            "filament_presets": fil_presets,
            "keep_creator_settings": job.keep_creator_settings,
            "scale": p.scale,
            "plates": job.plates or [1],
            "combine": job.combine,
            "toolheads_snapshot": snapshot(heads, used),
            "profile_bundle": bundle,
        }
        job.questions = p.questions
        job.result, job.error = None, None
        if p.questions:
            job.log("needs input: " + "; ".join(q["message"] for q in p.questions))
            job.touch("needs_input")
            await self._notify(job)
        else:
            job.touch("queued")
            await self.queue.put(job.id)

    async def _worker(self) -> None:
        while True:
            jid = await self.queue.get()
            job = self.jobs.get(jid)
            if job is None or job.state != "queued":
                continue
            try:
                async with self.slice_lock:
                    await self._slice(job)
            except slicer.SliceError as e:
                job.error = {"code": e.code, "message": e.message, "detail": e.detail[-4000:]}
                job.log(f"slice failed: {e.code}: {e.message}\n{e.detail}")
                job.touch("failed")
            except Exception as e:  # noqa: BLE001
                log.exception("slice crashed")
                job.error = {"code": "internal", "message": "Something went wrong preparing this model.", "detail": repr(e)}
                job.log(f"internal error: {e!r}")
                job.touch("failed")
            await self._notify(job)

    async def _slice(self, job: Job) -> None:
        job.touch("slicing")
        a, p, heads = job._analysis_obj, job._plan_obj, job._heads
        mapping = p.mapping()
        head_colours = [h.colour for h in heads]
        prepared = job.dir / "prepared.3mf"
        report = await asyncio.to_thread(
            preprocess.preprocess, job.dir / job.source, prepared, mapping, head_colours,
            job.plan["filament_presets"], p.scale, a.printable_area_centre)
        for line in report:
            job.log("preprocess: " + line)
        out = job.dir / "out"
        if out.exists():
            shutil.rmtree(out)
        if self.s.slicer_mode == "fake":
            res = await slicer.run_fake(prepared, out, list(mapping.values()))
        else:
            creator = profiles.sanitise_creator(a.creator_settings) if job.keep_creator_settings else None
            if creator:
                job.log("creator settings: " + ", ".join(f"{k}={v}" for k, v in sorted(creator.items())))
            for attempt in range(3):
                m, pr, fils = await asyncio.to_thread(
                    profiles.write_job_profiles, self.index, job.dir / "profiles", job.plan["process_preset"],
                    job.plan["filament_presets"], creator, self.s.bed_type, job.combine)
                try:
                    res = await slicer.run_orca(self.s.orca_bin, m, pr, fils, prepared, out, self.s.slice_timeout_s,
                                                arrange=job.combine)
                    break
                except slicer.SliceError:
                    bad = [k for k in slicer.invalid_keys(out) if creator and k in creator]
                    if attempt == 2 or not bad:
                        raise
                    for k in bad:
                        creator.pop(k, None)
                    job.log(f"slicer rejected creator settings {bad}; dropped them (U1 defaults used) and retrying")
                    shutil.rmtree(out, ignore_errors=True)
        job.log("slicer: " + " ".join(res.command))
        job.log("slicer log tail:\n" + res.log_tail)
        parts = await asyncio.to_thread(preprocess.count_parts, res.gcode)
        if parts is not None and job.expected_parts and parts < job.expected_parts:
            raise slicer.SliceError(
                "parts_missing",
                f"The slicer left out {job.expected_parts - parts} of {job.expected_parts} parts (probably outside the bed). "
                "Nothing was sent to the printer.",
                f"expected {job.expected_parts} parts, G-code has {parts}")
        if parts is not None:
            job.log(f"parts check: {parts} of {job.expected_parts or parts} parts in the G-code")
        if job.combine:
            imgs = [await self.plate_image(job, n) for n in job.plates]
            preview = await asyncio.to_thread(thumbnails.collage, [i for i in imgs if i])
        else:
            preview = await asyncio.to_thread(thumbnails.make_preview, job.dir / job.source, prepared, head_colours)
        preview.save(job.dir / "thumbnail.png")
        await asyncio.to_thread(thumbnails.inject, res.gcode, preview)
        safe = re.sub(r"[^A-Za-z0-9._-]+", "_", job.name).strip("_")[:60] or "model"
        gname = f"{safe}_{job.id.replace('_', '')}.gcode"
        final = job.dir / gname
        res.gcode.replace(final)
        used = [i for i, g in enumerate(res.filament_g) if g > 0] or sorted(set(mapping.values()))
        job.result = {
            "gcode_name": gname,
            "gcode_bytes": final.stat().st_size,
            "estimate_s": res.estimate_s,
            "estimate_text": res.estimate_text,
            "filament_g": [round(g, 1) for g in res.filament_g],
            "toolheads_used": used,
            "layer_count": res.layer_count,
            "start_options": {"map_table": [[i, i] for i in range(4)], "bed_level": 1,
                              "flow_calibrate": 0, "time_lapse_camera": 0},
        }
        job.log(f"sliced: {res.estimate_text}, {sum(res.filament_g):.1f} g, toolheads {used}")
        job.touch("sliced")

    async def _notify(self, job: Job) -> None:
        extra = ""
        if job.state == "sliced" and job.result:
            extra = job.result["estimate_text"]
        elif job.error:
            extra = job.error["message"]
        await notify.notify(self.s.ntfy_url, self.s.ntfy_token, job.id, job.name, job.state, extra)

    async def _janitor(self) -> None:
        while True:
            await asyncio.sleep(300)
            cutoff = time.time() - self.s.job_ttl_min * 60
            for job in list(self.jobs.values()):
                if job.created_ts < cutoff and job.state not in ("slicing", "queued"):
                    self.delete(job)

    async def plate_image(self, job: Job, n: int) -> Path | None:
        full = job._full
        if full is None:
            return None
        valid = {p["plate"] for p in full.plate_details} or {1}
        if n not in valid:
            return None
        out = job.dir / "plates" / f"{n}.png"
        if out.exists():
            return out
        out.parent.mkdir(parents=True, exist_ok=True)
        src = job.dir / "input.3mf"
        if full.plates > 1:
            tmp = job.dir / "plates" / f"{n}.3mf"
            await asyncio.to_thread(preprocess.select_plates, src, tmp, [n], full.printable_area_centre)
            src = tmp
        colours = [p["colour"] for p in full.palette]
        img = await asyncio.to_thread(thumbnails.make_preview, src, src, colours)
        img.save(out)
        return out

    def gcode_path(self, job: Job) -> Path | None:
        if job.state != "sliced" or not job.result:
            return None
        return job.dir / job.result["gcode_name"]
