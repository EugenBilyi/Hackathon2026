"""HTTP endpoints for session memory (ADR 0043).

Logging rule: identifiers, counts, statuses and exception class names only.
Never transcript text, chunk text, summaries or questions. This includes
exception messages from the database: a PostgreSQL constraint error carries the
failing row in its detail, which here would be conversation text, so
unexpected errors are logged by class name and never with a traceback.
"""

from __future__ import annotations

import logging
import threading
import uuid
from typing import Any, Callable

from fastapi import APIRouter, Depends, HTTPException, Request, Response, status
from pydantic import BaseModel, Field, model_validator

from wearable_memory.transcript import MAX_SESSION_MS
from wearable_memory.chunking import chunk_transcript
from wearable_memory.database import MemoryNotConfigured, is_connection_error
from wearable_memory.embeddings import EmbeddingError, EmbeddingModelMismatch, default_embedder
from wearable_memory.signing import (
    SIGNATURE_HEADER,
    TIMESTAMP_HEADER,
    CallbackNotConfigured,
    CallbackRejected,
    callback_secret,
    verify,
)
from wearable_memory.store import (
    MAX_COSINE_DISTANCE,
    DemoModeRequired,
    MemoryStore,
    MixedEmbeddingModels,
    SessionDeleted,
    SessionDigest,
    SessionNotRegistered,
)
from wearable_memory.transcript import Transcript, TranscriptSegment

_LOG = logging.getLogger(__name__)

RETRY_AFTER_SECONDS = "30"
MAX_QUESTION_CHARS = 2_000
MAX_SEGMENTS = 5_000
MAX_SEGMENT_CHARS = 10_000
MAX_SUMMARY_CHARS = 20_000
MAX_TAGS = 50
MAX_HITS = 20


class MemoryUnavailable(RuntimeError):
    pass


class MemoryProvider:
    """Opens the memory store on first use and reopens it after a lost connection.

    Lazy on purpose: the MVP backend runs without a memory database, and must
    start and serve `/jobs` exactly as before. Only the memory endpoints notice
    the database is absent, and they answer `503` rather than failing startup.
    """

    def __init__(
        self,
        factory: Callable[[], MemoryStore] | None = None,
        store: MemoryStore | None = None,
    ) -> None:
        self._factory = factory or (lambda: MemoryStore(default_embedder()))
        self._store = store
        self._lock = threading.Lock()

    def get(self) -> MemoryStore:
        with self._lock:
            if self._store is None:
                try:
                    self._store = self._factory()
                except (MemoryNotConfigured, EmbeddingError) as error:
                    _LOG.warning("Memory store unavailable: %s", type(error).__name__)
                    raise MemoryUnavailable(str(error)) from error
            return self._store

    def reset(self) -> None:
        """Drops a store whose connection failed, so the next request reconnects."""
        with self._lock:
            store, self._store = self._store, None
        if store is not None:
            try:
                store.close()
            except Exception as error:  # noqa: BLE001 - the connection is already broken.
                _LOG.info("Closing a broken memory connection raised %s", type(error).__name__)

    def close(self) -> None:
        self.reset()


class SegmentIn(BaseModel):
    start_ms: int = Field(ge=0, le=MAX_SESSION_MS)
    end_ms: int = Field(ge=0, le=MAX_SESSION_MS)
    text: str = Field(max_length=MAX_SEGMENT_CHARS)

    @model_validator(mode="after")
    def _ordered(self) -> SegmentIn:
        if self.end_ms < self.start_ms:
            raise ValueError("end_ms must not precede start_ms")
        return self


class EnrichmentIn(BaseModel):
    summary: str | None = Field(default=None, max_length=MAX_SUMMARY_CHARS)
    action_items: list[dict[str, Any]] | None = None
    tags: list[str] | None = Field(default=None, max_length=MAX_TAGS)
    # When the segments carry STT timings, n8n says so; otherwise the value the
    # backend recorded at registration stands.
    timestamps_exact: bool | None = None
    # Absent means "leave the chunks alone"; an explicit [] clears them. With a
    # plain default of [], a summary-only callback would erase every chunk and
    # make the session unsearchable without anyone asking for that.
    segments: list[SegmentIn] | None = Field(default=None, max_length=MAX_SEGMENTS)


class AskIn(BaseModel):
    # In the body, never the URL: a question in a path or query string would land
    # in access logs and proxy logs.
    question: str = Field(min_length=1, max_length=MAX_QUESTION_CHARS)
    limit: int = Field(default=5, ge=1, le=MAX_HITS)
    max_distance: float | None = Field(default=None, ge=0, le=MAX_COSINE_DISTANCE)


def memory_router(
    require_token: Callable[..., None],
    provider: MemoryProvider,
    callback_secret_source: Callable[[], str] = callback_secret,
) -> APIRouter:
    """Phone endpoints take the phone's bearer token; the n8n callback takes a signature.

    `callback_secret_source` returns the callback secret, read on every request so
    a rotated secret takes effect without a restart; tests pass their own.
    """
    router = APIRouter()

    async def require_signature(request: Request) -> None:
        try:
            secret = callback_secret_source()
        except CallbackNotConfigured as error:
            _LOG.warning("Enrichment callback refused: no callback secret is configured")
            raise HTTPException(
                status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
                detail="Callbacks are not configured on this server",
            ) from error
        # The body is read here and cached by Starlette, so the route still parses it.
        body = await request.body()
        try:
            verify(secret, request.headers.get(TIMESTAMP_HEADER), request.headers.get(SIGNATURE_HEADER), body)
        except CallbackRejected as error:
            _LOG.info("Enrichment callback rejected: %s", error)
            raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Invalid signature") from error

    @router.post("/jobs/{job_id}/enrichment", dependencies=[Depends(require_signature)])
    def apply_enrichment(job_id: str, body: EnrichmentIn) -> dict[str, object]:
        session_id = _session_id_or_none(job_id)
        if session_id is None:
            raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Unknown session")
        chunks = None
        if body.segments is not None:
            transcript = Transcript(
                tuple(TranscriptSegment(item.start_ms, item.end_ms, item.text) for item in body.segments),
                timestamps_exact=bool(body.timestamps_exact),
            )
            chunks = chunk_transcript(transcript)
        store = _store(provider)
        try:
            count = store.apply_enrichment(
                session_id,
                chunks,
                summary=body.summary,
                action_items=body.action_items,
                tags=body.tags,
                timestamps_exact=body.timestamps_exact,
            )
        except SessionDeleted as error:
            _LOG.info("Enrichment refused for deleted session %s", session_id)
            raise HTTPException(status_code=status.HTTP_409_CONFLICT, detail="Session was deleted") from error
        except SessionNotRegistered as error:
            _LOG.info("Enrichment refused for unregistered session %s", session_id)
            raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Unknown session") from error
        except DemoModeRequired as error:
            _LOG.warning("Enrichment refused: server is not in demo mode")
            raise HTTPException(
                status_code=status.HTTP_403_FORBIDDEN, detail="Indexing is disabled on this server",
            ) from error
        except Exception as error:
            raise _translate(error, provider) from error
        _LOG.info("Enrichment applied to session %s with %d chunk(s)", session_id, count)
        return {"session_id": session_id, "chunks": count}

    @router.post("/ask", dependencies=[Depends(require_token)])
    def ask(body: AskIn) -> dict[str, object]:
        store = _store(provider)
        try:
            hits = store.search(body.question, limit=body.limit, max_distance=body.max_distance)
        except Exception as error:
            raise _translate(error, provider) from error
        _LOG.info("Ask returned %d hit(s)", len(hits))
        return {
            "found": bool(hits),
            "count": len(hits),
            "hits": [
                {
                    "session_id": hit.session_id,
                    "start_ms": hit.start_ms,
                    "end_ms": hit.end_ms,
                    "text": hit.text,
                    "timestamps_exact": hit.timestamps_exact,
                    "score": hit.score,
                }
                for hit in hits
            ],
        }

    @router.get("/sessions/{session_id}", dependencies=[Depends(require_token)])
    def get_session(session_id: str) -> dict[str, object]:
        """Read-only view of one session, for recap sources that are not on the phone (demo data)."""
        normalized = _session_id_or_none(session_id)
        if normalized is None:
            raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Unknown session")
        store = _store(provider)
        try:
            digest = store.get_session(normalized)
        except Exception as error:
            raise _translate(error, provider) from error
        if digest is None:
            raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Unknown session")
        return session_view(digest)

    @router.delete(
        "/sessions/{session_id}",
        status_code=status.HTTP_204_NO_CONTENT,
        dependencies=[Depends(require_token)],
    )
    def delete_session(session_id: str) -> Response:
        normalized = _session_id_or_none(session_id)
        if normalized is None:
            # Nothing can be stored under an identifier that is not a UUID, so the
            # intended end state already holds.
            return Response(status_code=status.HTTP_204_NO_CONTENT)
        # A 503 here is deliberate: the phone keeps the delete queued and retries.
        # Answering 204 without writing the tombstone would let it forget.
        store = _store(provider)
        try:
            removed = store.delete_session(normalized)
        except Exception as error:
            raise _translate(error, provider) from error
        _LOG.info("Session %s deleted (row present: %s)", normalized, removed)
        return Response(status_code=status.HTTP_204_NO_CONTENT)

    return router


def session_view(digest: SessionDigest) -> dict[str, object]:
    return {
        "session_id": digest.session_id,
        "recorded_at": digest.recorded_at.isoformat(),
        "duration_ms": digest.duration_ms,
        "language": digest.language,
        "summary": digest.summary,
        "action_items": digest.action_items or [],
        "tags": list(digest.tags),
        "is_test_data": digest.is_test_data,
        "segments": [{"start_ms": a, "end_ms": b, "text": t} for a, b, t in digest.chunks],
    }


def _store(provider: MemoryProvider) -> MemoryStore:
    try:
        return provider.get()
    except MemoryUnavailable as error:
        raise HTTPException(
            status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
            detail="Memory is not available",
            headers={"Retry-After": RETRY_AFTER_SECONDS},
        ) from error


def _translate(error: Exception, provider: MemoryProvider) -> HTTPException:
    """Maps a store failure to a response without echoing its message to logs."""
    if isinstance(error, (EmbeddingModelMismatch, MixedEmbeddingModels)):
        # Retrying cannot fix this; the corpus has to be re-indexed.
        _LOG.error("Memory search refused: %s", type(error).__name__)
        return HTTPException(
            status_code=status.HTTP_500_INTERNAL_SERVER_ERROR,
            detail="Memory index was built with a different embedding model; re-index required",
        )
    if isinstance(error, EmbeddingError):
        _LOG.warning("Embedding service failed: %s", type(error).__name__)
        return HTTPException(
            status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
            detail="Embedding service is unavailable",
            headers={"Retry-After": RETRY_AFTER_SECONDS},
        )
    if is_connection_error(error):
        _LOG.warning("Memory database connection failed: %s", type(error).__name__)
        provider.reset()
        return HTTPException(
            status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
            detail="Memory database is unavailable",
            headers={"Retry-After": RETRY_AFTER_SECONDS},
        )
    _LOG.error("Memory request failed: %s", type(error).__name__)
    return HTTPException(status_code=status.HTTP_500_INTERNAL_SERVER_ERROR, detail="Memory request failed")


def _session_id_or_none(value: str) -> str | None:
    try:
        return str(uuid.UUID(value))
    except ValueError:
        return None
