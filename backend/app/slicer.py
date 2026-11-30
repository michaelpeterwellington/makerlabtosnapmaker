"""Running the Snapmaker Orca CLI and reading what it produced."""
from __future__ import annotations

import asyncio
import json
import re
import zipfile
from dataclasses import dataclass, field
from pathlib import Path

# Plain-English versions of the CLI's result.json errors we've seen.
_KNOWN = {
    -50: "Nothing fits inside the U1's print area. The model may be too big or off the bed.",
    -17: "The U1 printer and process presets didn't match (internal profile problem).",
    -24: "The slicer refused the file version.",
}


class SliceError(Exception):
    def __init__(self, code: str, message: str, detail: str = ""):
        super().__init__(message)
        self.code, self.message, self.detail = code, message, detail


@dataclass
class SliceOutput:
    gcode: Path
    estimate_s: int
    estimate_text: str
    filament_g: list[float]
    layer_count: int
    log_tail: str = ""
    command: list[str] = field(default_factory=list)


_INVALID_RE = re.compile(r"^([a-z0-9_]+): .*(?:not in range|invalid|not valid)", re.M)


def invalid_keys(out_dir: Path) -> list[str]:
    """Keys the CLI's validator rejected ('Param values in 3mf/config error:' block)."""
    p = out_dir / "slicer.log"
    if not p.exists():
        return []
    text = p.read_text(errors="replace")
    if "Param values in 3mf/config error" not in text:
        return []
    return _INVALID_RE.findall(text.split("Param values in 3mf/config error", 1)[1])


def parse_duration(text: str) -> int:
    total = 0
    for n, unit in re.findall(r"(\d+)\s*([dhms])", text):
        total += int(n) * {"d": 86400, "h": 3600, "m": 60, "s": 1}[unit]
    return total


def short_duration(seconds: int) -> str:
    h, m = divmod(round(seconds / 60), 60)
    return f"{h}h {m:02d}m" if h else f"{m}m"


def parse_footer(gcode: Path) -> tuple[int, list[float], int]:
    """(estimate seconds, grams per tool padded to 4, layer count) from the G-code footer/header."""
    size = gcode.stat().st_size
    with gcode.open("rb") as fh:
        head = fh.read(4096).decode("utf-8", "replace")
        fh.seek(max(0, size - 300_000))
        tail = fh.read().decode("utf-8", "replace")
    est = re.search(r"^; estimated printing time \(normal mode\) = (.+)$", tail, re.M)
    grams = re.search(r"^; filament used \[g\] = (.+)$", tail, re.M)
    layers = re.search(r"^; total layers count = (\d+)", tail, re.M) or re.search(r"^; total layer number: (\d+)", head, re.M)
    g = [float(x) for x in grams.group(1).split(",")] if grams else []
    g = (g + [0.0] * 4)[:4]
    return (parse_duration(est.group(1)) if est else 0, g, int(layers.group(1)) if layers else 0)


def tool_changes(gcode: Path) -> int:
    size = gcode.stat().st_size
    with gcode.open("rb") as fh:
        fh.seek(max(0, size - 300_000))
        tail = fh.read().decode("utf-8", "replace")
    m = re.search(r"^; total filament change = (\d+)", tail, re.M)
    return int(m.group(1)) if m else 0


def project_colours(model: Path) -> list[str]:
    """filament_colour of a prepared 3MF (one entry per toolhead after pre-processing)."""
    try:
        with zipfile.ZipFile(model) as z:
            cfg = json.loads(z.read("Metadata/project_settings.config"))
        return [c for c in cfg.get("filament_colour", []) if isinstance(c, str)]
    except (KeyError, ValueError, zipfile.BadZipFile):
        return []


async def run_orca(orca_bin: str, machine: Path, process: Path, filaments: list[Path], model: Path,
                   out_dir: Path, timeout_s: int, arrange: bool = False) -> SliceOutput:
    out_dir.mkdir(parents=True, exist_ok=True)
    # Passing the toolhead colours makes the CLI rebuild flush_volumes_matrix for all toolheads from
    # those colours (Snapmaker's own flush calculator). Otherwise it keeps the project's matrix, which
    # is too small when the project had fewer than 4 colours (out-of-range reads; a crash on Android)
    # and isn't remapped when colours move to other toolheads.
    colours = project_colours(model)
    cmd = [orca_bin, "--debug", "2", "--allow-newer-file"] + (["--arrange", "1"] if arrange else []) \
        + (["--filament-colour", ";".join(colours)] if colours else []) + ["--slice", "0",
           "--load-settings", f"{machine};{process}",
           "--load-filaments", ";".join(str(f) for f in filaments),
           "--outputdir", str(out_dir), str(model)]
    proc = await asyncio.create_subprocess_exec(*cmd, cwd=str(out_dir), stdout=asyncio.subprocess.PIPE,
                                                stderr=asyncio.subprocess.STDOUT)
    try:
        stdout, _ = await asyncio.wait_for(proc.communicate(), timeout=timeout_s)
    except asyncio.TimeoutError:
        proc.kill()
        await proc.wait()
        raise SliceError("timeout", f"Slicing took longer than {timeout_s // 60} minutes and was stopped.")
    log = stdout.decode("utf-8", "replace")
    (out_dir / "slicer.log").write_text(log)
    tail = "\n".join(log.splitlines()[-40:])
    result = {}
    rpath = out_dir / "result.json"
    if rpath.exists():
        try:
            result = json.loads(rpath.read_text())
        except ValueError:
            pass
    gcodes = sorted(out_dir.glob("plate_*.gcode"))
    if proc.returncode in (139, -11) or (proc.returncode and not result):
        raise SliceError("slicer_crashed",
                         "The slicer crashed on this model. It's a slicer bug, not something you did.",
                         f"exit {proc.returncode}\n{tail}")
    if proc.returncode != 0 or not gcodes:
        rc = result.get("return_code")
        msg = _KNOWN.get(rc, result.get("error_string") or "The slicer reported an error.")
        raise SliceError("slicer_error", msg, f"exit {proc.returncode}, return_code {rc}: {result.get('error_string')}\n{tail}")
    est, grams, layers = parse_footer(gcodes[0])
    return SliceOutput(gcodes[0], est, short_duration(est), grams, layers, tail, cmd)


async def run_fake(model: Path, out_dir: Path, mapping_tools: list[int]) -> SliceOutput:
    """Stand-in for tests and UI work without the 1.4 GB slicer image."""
    out_dir.mkdir(parents=True, exist_ok=True)
    await asyncio.sleep(0.2)
    grams = [0.0] * 4
    for t in mapping_tools:
        grams[t] += 5.0
    body = ["; HEADER_BLOCK_START", "; generated by Snapmaker Orca 2.4.2 (fake slicer)", "; total layer number: 10",
            "; HEADER_BLOCK_END", "PRINT_START"]
    for layer in range(10):
        body.append(";LAYER_CHANGE")
        for t in sorted(set(mapping_tools)):
            body += [f"T{t}", "G1 X10 Y10 E1.0"]
    body += ["PRINT_END", f"; filament used [g] = {', '.join(f'{g:.2f}' for g in grams)}",
             f"; total filament used [g] = {sum(grams):.2f}", "; total layers count = 10",
             "; estimated printing time (normal mode) = 1h 2m 3s",
             "; filament_type = PLA;PLA;PLA;PLA"]
    g = out_dir / "plate_1.gcode"
    g.write_text("\n".join(body) + "\n")
    est, grams2, layers = parse_footer(g)
    return SliceOutput(g, est, short_duration(est), grams2, layers, "fake slicer", ["fake"])
