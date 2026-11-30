"""Runtime configuration, all from environment variables (no secrets in the repo)."""
from __future__ import annotations

import os
from dataclasses import dataclass, field
from pathlib import Path


def _env(name: str, default: str | None = None) -> str | None:
    v = os.environ.get(name)
    return v if v not in (None, "") else default


@dataclass(frozen=True)
class Settings:
    bridge_secret: str | None = field(default_factory=lambda: _env("BRIDGE_SECRET"))
    ntfy_url: str | None = field(default_factory=lambda: _env("NTFY_URL"))
    ntfy_token: str | None = field(default_factory=lambda: _env("NTFY_TOKEN"))
    data_dir: Path = field(default_factory=lambda: Path(_env("DATA_DIR", "/tmp/u1bridge")))
    profiles_dir: Path = field(default_factory=lambda: Path(_env("PROFILES_DIR", "/opt/orca/resources/profiles/Snapmaker")))
    orca_bin: str = field(default_factory=lambda: _env("ORCA_BIN", "/opt/orca/AppRun"))
    # "orca" runs the real slicer; "fake" writes a small stand-in G-code (tests, local UI work).
    slicer_mode: str = field(default_factory=lambda: _env("SLICER_MODE", "orca"))
    slicer_version: str = field(default_factory=lambda: _env("SLICER_VERSION", "Snapmaker Orca 2.4.2"))
    slice_timeout_s: int = field(default_factory=lambda: int(_env("SLICE_TIMEOUT_S", "300")))
    job_ttl_min: int = field(default_factory=lambda: int(_env("JOB_TTL_MIN", "180")))
    max_upload_mb: int = field(default_factory=lambda: int(_env("MAX_UPLOAD_MB", "200")))
    bed_mm: float = field(default_factory=lambda: float(_env("BED_MM", "270")))
    bed_margin_mm: float = field(default_factory=lambda: float(_env("BED_MARGIN_MM", "5")))
    ok_delta_e: float = field(default_factory=lambda: float(_env("OK_DELTA_E", "10")))
    close_delta_e: float = field(default_factory=lambda: float(_env("CLOSE_DELTA_E", "25")))
    machine_preset: str = field(default_factory=lambda: _env("MACHINE_PRESET", "Snapmaker U1 (0.4 nozzle)"))
    nozzle_mm: float = field(default_factory=lambda: float(_env("NOZZLE_MM", "0.4")))
    bed_type: str = field(default_factory=lambda: _env("BED_TYPE", "Textured PEI Plate"))


def get_settings() -> Settings:
    return Settings()
