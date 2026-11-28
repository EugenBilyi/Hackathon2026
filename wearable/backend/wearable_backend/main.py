from __future__ import annotations

from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any

from fastapi import Depends, FastAPI, HTTPException, Request, Response, status

from wearable_backend import memory_link
from wearable_backend.jobs import (
    MAX_ARCHIVE_BYTES,
    RESULT_TTL_SECONDS,
    Busy,
    InvalidSession,
    JobStore,
    validate_session_archive,
)
from wearable_backend.stt import JobRunner, SpeechToText, default_stt
from wearable_backend.tokens import TokenStore


def create_app(
    database_path: Path | None = None,
    stt: SpeechToText | None = None,
    ttl_seconds: int = RESULT_TTL_SECONDS,
    memory: Any | None = None,
) -> FastAPI:
    path = database_path or Path("data") / "jobs.db"
    store = JobStore(path, ttl_seconds)
    tokens = TokenStore(path)
    # Session memory is optional (ADR 0040) and connects lazily: without the
    # wearable-memory package or its database, the MVP runs exactly as before.
    memory_provider = memory if memory is not None else memory_link.default_provider()
    on_completed = memory_link.completion_hook(memory_provider) if memory_provider is not None else None
    runner = JobRunner(store, stt or default_stt(), on_completed=on_completed)

    @asynccontextmanager
    async def lifespan(_: FastAPI):
        yield
        runner.close()
        store.close()
        tokens.close()
        if memory_provider is not None:
            memory_provider.close()

    app = FastAPI(title="Wearable API", docs_url=None, redoc_url=None, openapi_url=None, lifespan=lifespan)
    app.state.store = store
    app.state.tokens = tokens
    app.state.runner = runner

    def require_token(request: Request) -> None:
        scheme, _, credential = request.headers.get("authorization", "").partition(" ")
        if scheme != "Bearer" or not tokens.is_active(credential):
            raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Unauthorized")

    @app.get("/health")
    def health() -> dict[str, str]:
        return {"status": "ok"}

    @app.post("/jobs", status_code=status.HTTP_202_ACCEPTED, dependencies=[Depends(require_token)])
    async def create_job(request: Request) -> dict[str, str]:
        try:
            session = validate_session_archive(await _read_archive(request))
        except InvalidSession as error:
            raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail=str(error)) from error
        try:
            if store.reserve(session):
                runner.submit(session)
        except Busy as error:
            raise HTTPException(
                status_code=status.HTTP_503_SERVICE_UNAVAILABLE, detail=str(error), headers={"Retry-After": "30"},
            ) from error
        job = store.get(session.session_id)
        return {"job_id": session.session_id, "status": job.status if job else "queued"}

    @app.get("/jobs/{job_id}", dependencies=[Depends(require_token)])
    def get_job(job_id: str) -> dict[str, object]:
        job = store.get(job_id)
        if job is None:
            raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Job not found")
        return {"job_id": job_id, "status": job.status, "incomplete": job.incomplete, "result": job.result}

    @app.post("/jobs/{job_id}/ack", status_code=status.HTTP_204_NO_CONTENT, dependencies=[Depends(require_token)])
    def acknowledge(job_id: str) -> Response:
        if not store.acknowledge(job_id):
            raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="No result to acknowledge")
        return Response(status_code=status.HTTP_204_NO_CONTENT)

    if memory_provider is not None:
        memory_link.mount(app, require_token, memory_provider)
    app.state.memory = memory_provider
    return app


async def _read_archive(request: Request) -> bytes:
    content_length = request.headers.get("content-length")
    if content_length:
        try:
            declared = int(content_length)
        except ValueError as error:
            raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail="Invalid content length") from error
        if declared > MAX_ARCHIVE_BYTES:
            raise HTTPException(status_code=status.HTTP_413_CONTENT_TOO_LARGE, detail="Archive exceeds 16 MiB")
    archive = bytearray()
    async for chunk in request.stream():
        archive.extend(chunk)
        if len(archive) > MAX_ARCHIVE_BYTES:
            raise HTTPException(status_code=status.HTTP_413_CONTENT_TOO_LARGE, detail="Archive exceeds 16 MiB")
    return bytes(archive)


def app() -> FastAPI:
    return create_app()
