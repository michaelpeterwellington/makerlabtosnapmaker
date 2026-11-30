"""HTTP API (see docs/API.md)."""
from __future__ import annotations

import hmac
import json
import logging
from contextlib import asynccontextmanager

from fastapi import Depends, FastAPI, File, Form, Header, HTTPException, Request, UploadFile
from fastapi.responses import FileResponse, JSONResponse, PlainTextResponse, Response

from .config import get_settings
from .jobs import JobStore

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")
settings = get_settings()


@asynccontextmanager
async def lifespan(app: FastAPI):
    if not settings.bridge_secret:
        logging.getLogger("u1bridge").warning("BRIDGE_SECRET is not set: every request except /v1/health is refused")
    app.state.store = JobStore(settings)
    app.state.store.start()
    yield
    await app.state.store.stop()


app = FastAPI(title="U1 Bridge", version="1.0", lifespan=lifespan, docs_url=None, redoc_url=None)


def auth(authorization: str | None = Header(default=None)) -> None:
    expected = settings.bridge_secret
    given = (authorization or "").removeprefix("Bearer ").strip()
    if not expected or not hmac.compare_digest(given.encode(), expected.encode()):
        raise HTTPException(status_code=401, detail="Missing or wrong backend secret.")


def store(request: Request) -> JobStore:
    return request.app.state.store


def get_job(job_id: str, request: Request):
    job = store(request).jobs.get(job_id)
    if job is None:
        raise HTTPException(status_code=404, detail="Job not found. It may have expired; send the model again.")
    return job


@app.get("/v1/health")
async def health(request: Request):
    s = store(request)
    try:
        bundle = s.index.bundle_hash
    except Exception:  # noqa: BLE001
        bundle = None
    return {"ok": True, "slicer": settings.slicer_version if settings.slicer_mode == "orca" else "fake",
            "profiles": bundle, "queue": s.queue.qsize()}


@app.post("/v1/jobs", status_code=202, dependencies=[Depends(auth)])
async def create_job(request: Request, file: UploadFile = File(...), printer: str = Form(...),
                     options: str | None = Form(default=None)):
    data = await file.read()
    if len(data) > settings.max_upload_mb * 1024 * 1024:
        raise HTTPException(status_code=413, detail=f"File is larger than {settings.max_upload_mb} MB.")
    if data[:4] != b"PK\x03\x04":
        raise HTTPException(status_code=400, detail="That isn't a 3MF file.")
    try:
        printer_state = json.loads(printer)
        opts = json.loads(options) if options else {}
    except ValueError:
        raise HTTPException(status_code=400, detail="printer/options must be JSON.")
    plates = opts.get("plates")
    if plates is not None and not (isinstance(plates, list) and all(isinstance(p, int) for p in plates) and plates):
        raise HTTPException(status_code=400, detail="options.plates must be a list of plate numbers.")
    job = store(request).create(file.filename or "model.3mf", data, printer_state,
                                bool(opts.get("keep_creator_settings", True)), plates, bool(opts.get("combine")))
    return job.to_api()


@app.get("/v1/jobs", dependencies=[Depends(auth)])
async def list_jobs(request: Request):
    jobs = sorted(store(request).jobs.values(), key=lambda j: j.created_ts, reverse=True)
    return {"jobs": [j.to_api() for j in jobs]}


@app.get("/v1/jobs/{job_id}", dependencies=[Depends(auth)])
async def read_job(job_id: str, request: Request):
    return get_job(job_id, request).to_api()


@app.post("/v1/jobs/{job_id}/answers", dependencies=[Depends(auth)])
async def answer(job_id: str, request: Request):
    job = get_job(job_id, request)
    if job.state != "needs_input":
        raise HTTPException(status_code=409, detail=f"This job is {job.state}, not waiting for answers.")
    try:
        body = await request.json()
    except ValueError:
        raise HTTPException(status_code=400, detail="Body must be JSON.")
    try:
        await store(request).answer(job, body or {})
    except ValueError as e:
        raise HTTPException(status_code=400, detail=str(e))
    return job.to_api()


@app.get("/v1/jobs/{job_id}/gcode", dependencies=[Depends(auth)])
async def gcode(job_id: str, request: Request):
    job = get_job(job_id, request)
    path = store(request).gcode_path(job)
    if path is None or not path.exists():
        raise HTTPException(status_code=409, detail="G-code isn't ready.")
    return FileResponse(path, media_type="text/x-gcode", filename=job.result["gcode_name"])


@app.get("/v1/jobs/{job_id}/thumbnail.png", dependencies=[Depends(auth)])
async def thumbnail(job_id: str, request: Request):
    job = get_job(job_id, request)
    p = job.dir / "thumbnail.png"
    if not p.exists():
        raise HTTPException(status_code=404, detail="No preview yet.")
    return FileResponse(p, media_type="image/png")


@app.get("/v1/jobs/{job_id}/plates/{n}.png", dependencies=[Depends(auth)])
async def plate_png(job_id: str, n: int, request: Request):
    job = get_job(job_id, request)
    p = await store(request).plate_image(job, n)
    if p is None:
        raise HTTPException(status_code=404, detail="No such plate (or the job isn't analysed yet).")
    return FileResponse(p, media_type="image/png")


@app.get("/v1/jobs/{job_id}/log", dependencies=[Depends(auth)])
async def job_log(job_id: str, request: Request):
    job = get_job(job_id, request)
    p = job.dir / "log.txt"
    return PlainTextResponse(p.read_text(encoding="utf-8") if p.exists() else "")


@app.delete("/v1/jobs/{job_id}", status_code=204, dependencies=[Depends(auth)])
async def delete_job(job_id: str, request: Request):
    store(request).delete(get_job(job_id, request))
    return Response(status_code=204)


@app.exception_handler(HTTPException)
async def http_error(_: Request, exc: HTTPException):
    return JSONResponse(status_code=exc.status_code, content={"detail": exc.detail})
