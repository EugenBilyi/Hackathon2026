"""The one place the backend touches session memory (ADR 0043).

Session memory lives in its own project, `wearable/memory` (package
`wearable_memory`). The backend does not need it: without it installed, the
MVP runs exactly as before and the memory endpoints are simply not mounted.
With it installed, this module mounts the endpoints and indexes each completed
job. Nothing else in the backend imports `wearable_memory`.
"""

from __future__ import annotations

import logging
from typing import Any, Callable

from fastapi import FastAPI

from wearable_backend.jobs import ValidatedSession
from wearable_backend.stt import CompletionHook, Transcript

_LOG = logging.getLogger(__name__)

try:
    from wearable_memory.api import MemoryProvider, MemoryUnavailable, memory_router
    from wearable_memory.database import is_connection_error
    from wearable_memory.indexing import index_completed_session
    from wearable_memory.transcript import Transcript as MemoryTranscript
    from wearable_memory.transcript import TranscriptSegment as MemorySegment
except ModuleNotFoundError as error:
    # Only an absent package means "memory is not part of this deployment". A
    # package that is installed but broken, say with psycopg missing, must fail
    # loudly instead of quietly turning the feature off.
    if not (error.name or "").startswith("wearable_memory"):
        raise
    AVAILABLE = False
else:
    AVAILABLE = True


class Unavailable(RuntimeError):
    """Memory is not configured or its database is down."""


def store_of(provider: Any) -> Any:
    """The connected memory store; raises `Unavailable` instead of the package's own error."""
    try:
        return provider.get()
    except MemoryUnavailable as error:
        raise Unavailable("memory is not available") from error


def default_provider() -> Any | None:
    """A lazily connecting provider, or None when the memory package is absent."""
    return MemoryProvider() if AVAILABLE else None


def mount(app: FastAPI, require_token: Callable[..., None], provider: Any) -> None:
    app.include_router(memory_router(require_token, provider))


def completion_hook(provider: Any) -> CompletionHook:
    """Indexes a completed job: registers the session and stores its chunks.

    The job is already `completed` when this runs, so nothing here can delay or
    fail the phone's transcript. Outside demo mode, without a configured memory
    database, or for a session the user deleted, it writes nothing.

    STT reports timed segments, so memory stores their timings as exact and can
    cite them. The language is STT's final answer: the one chosen on the phone,
    else the detected one; None for a conversation detected per segment.
    """

    def index(session: ValidatedSession, transcript: Transcript, enriched: Any = None) -> None:
        try:
            store = provider.get()
        except MemoryUnavailable:
            _LOG.info("Memory indexing skipped for job %s: memory is not available", session.session_id)
            return
        try:
            outcome = index_completed_session(
                store,
                session_id=session.session_id,
                transcript=to_memory_transcript(transcript),
                spans=[(segment.start_ms, segment.duration_ms) for segment in session.segments],
                incomplete=session.incomplete,
                language=transcript.language,
                recorded_at=session.recorded_at,
            )
            if enriched is not None and outcome.chunks:
                # The backend enriches by itself (ADR 0044), so memory gets the summary here
                # rather than through the n8n callback; chunks=None keeps the indexed text.
                store.apply_enrichment(
                    session.session_id,
                    None,
                    summary=enriched.summary,
                    action_items=[item.model_dump(mode="json") for item in enriched.action_items],
                    tags=list(enriched.topics),
                    timestamps_exact=None,
                )
        except Exception as error:
            if is_connection_error(error):
                provider.reset()
            raise
        _LOG.info(
            "Memory indexing for job %s: %s, %d chunk(s)", session.session_id, outcome.status, outcome.chunks,
        )

    return index


def to_memory_transcript(transcript: Transcript) -> Any:
    """Converts the STT result into memory's own type; gaps carry no text and are dropped."""
    return MemoryTranscript(
        tuple(MemorySegment(segment.start_ms, segment.end_ms, segment.text) for segment in transcript.segments),
        timestamps_exact=True,
    )
