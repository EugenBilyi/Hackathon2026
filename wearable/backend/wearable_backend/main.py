from __future__ import annotations

import dataclasses
import json
import logging
import re
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any

from fastapi import Depends, FastAPI, HTTPException, Request, Response, status

from wearable_backend import memory_link
from wearable_backend.enrichment import EnrichmentConfig, build_auto_enricher
from wearable_backend.jobs import (
    MAX_ARCHIVE_BYTES,
    RESULT_TTL_SECONDS,
    Busy,
    InvalidSession,
    JobStore,
    validate_session_archive,
)
from wearable_backend.llm.client import EnrichmentProvider, LlmEnricher, LlmError
from wearable_backend.llm.config import LlmConfigurationError
from wearable_backend.llm.models import Enrichment, EnrichmentRequest
from wearable_backend.stt import JobRunner, SpeechToText, default_stt
from wearable_backend.tokens import TokenStore

_LOG = logging.getLogger(__name__)
_LANGUAGE = re.compile(r"[a-z]{2,3}")
_FROM_ENV = object()


def create_app(
    database_path: Path | None = None,
    stt: SpeechToText | None = None,
    ttl_seconds: int = RESULT_TTL_SECONDS,
    enricher: EnrichmentProvider | None = None,
    memory: Any | None = None,
    auto_enricher: EnrichmentProvider | None | object = _FROM_ENV,
) -> FastAPI:
    """`enricher` serves `POST /enrich`; `auto_enricher` runs after STT (from `WEARABLE_ENRICHMENT` by default)."""
    path = database_path or Path("data") / "jobs.db"
    store = JobStore(path, ttl_seconds)
    tokens = TokenStore(path)
    if auto_enricher is _FROM_ENV:
        auto_enricher = build_auto_enricher(EnrichmentConfig.from_env())
    # Session memory is optional (ADR 0043) and connects lazily: without the
    # wearable-memory package or its database, the MVP runs exactly as before.
    memory_provider = memory if memory is not None else memory_link.default_provider()
    on_completed = memory_link.completion_hook(memory_provider) if memory_provider is not None else None
    runner = JobRunner(store, stt or default_stt(), auto_enricher, on_completed=on_completed)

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
    provider = enricher

    def require_token(request: Request) -> None:
        scheme, _, credential = request.headers.get("authorization", "").partition(" ")
        if scheme != "Bearer" or not tokens.is_active(credential):
            raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Unauthorized")

    def get_enricher() -> EnrichmentProvider:
        nonlocal provider
        if provider is None:
            provider = LlmEnricher.from_env()
        return provider

    @app.get("/health")
    def health() -> dict[str, str]:
        return {"status": "ok"}

    @app.post("/jobs", status_code=status.HTTP_202_ACCEPTED, dependencies=[Depends(require_token)])
    async def create_job(request: Request) -> dict[str, str]:
        language = request.headers.get("x-speech-language", "").strip().lower() or None
        if language is not None and not _LANGUAGE.fullmatch(language):
            raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail="Invalid X-Speech-Language")
        try:
            session = validate_session_archive(await _read_archive(request))
        except InvalidSession as error:
            raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail=str(error)) from error
        session = dataclasses.replace(session, language=language)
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
        return {
            "job_id": job_id,
            "status": job.status,
            "incomplete": job.incomplete,
            "result": job.result,
            # pending until the LLM finishes; completed, failed, skipped (no speech) or disabled are final.
            "enrichment_status": job.enrichment_status,
            "enrichment": json.loads(job.enrichment) if job.enrichment else None,
        }

    @app.post("/jobs/{job_id}/ack", status_code=status.HTTP_204_NO_CONTENT, dependencies=[Depends(require_token)])
    def acknowledge(job_id: str) -> Response:
        if not store.acknowledge(job_id):
            raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="No result to acknowledge")
        return Response(status_code=status.HTTP_204_NO_CONTENT)

    @app.post("/enrich", response_model=Enrichment, dependencies=[Depends(require_token)])
    def enrich(request: EnrichmentRequest) -> Enrichment:
        try:
            return get_enricher().enrich(request)
        except LlmConfigurationError as error:
            raise HTTPException(
                status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
                detail=str(error),
            ) from error
        except LlmError as error:
            _LOG.exception("LLM enrichment failed")
            raise HTTPException(
                status_code=status.HTTP_502_BAD_GATEWAY,
                detail="LLM enrichment failed",
            ) from error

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
    # Uvicorn configures only its own loggers; show the STT summary (language, speed, model).
    package_log = logging.getLogger("wearable_backend")
    if not package_log.handlers:
        handler = logging.StreamHandler()
        handler.setFormatter(logging.Formatter("%(levelname)s:     %(name)s: %(message)s"))
        package_log.addHandler(handler)
        package_log.setLevel(logging.INFO)
    return create_app()
