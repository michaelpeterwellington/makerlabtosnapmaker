"""ntfy notifications (optional). Failures never break a job."""
from __future__ import annotations

import logging

import httpx

log = logging.getLogger("u1bridge.notify")

_TEXT = {
    "needs_input": ("Needs your input", "default"),
    "sliced": ("Sliced and ready to send", "default"),
    "failed": ("Slicing failed", "high"),
    "rejected": ("Can't print this file", "high"),
}


async def notify(url: str | None, token: str | None, job_id: str, name: str, state: str, extra: str = "") -> None:
    if not url or state not in _TEXT:
        return
    words, prio = _TEXT[state]
    headers = {"Title": name.encode("utf-8", "replace").decode("latin-1", "replace"),
               "Click": f"u1bridge://job/{job_id}", "Tags": "printer", "Priority": prio}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    body = words + (f" · {extra}" if extra else "")
    try:
        async with httpx.AsyncClient(timeout=10) as c:
            await c.post(url, content=body.encode(), headers=headers)
    except Exception as e:  # noqa: BLE001
        log.warning("ntfy failed: %s", e)
