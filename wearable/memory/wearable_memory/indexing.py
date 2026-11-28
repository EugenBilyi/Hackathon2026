"""Indexing of a finished transcription job (step 8 of stage 5.4, ADR 0043).

Takes plain values rather than backend types, so this package stays free of
the backend: the backend adapts its job and manifest to these arguments.
"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Sequence

from wearable_memory.chunking import chunk_transcript
from wearable_memory.store import MemoryStore, SessionDeleted, SessionRecord
from wearable_memory.transcript import Transcript, approximate

INDEXED = "indexed"
SKIPPED_DEMO_MODE_OFF = "skipped_demo_mode_off"
SKIPPED_DELETED = "skipped_deleted"


@dataclass(frozen=True)
class IndexOutcome:
    status: str
    chunks: int = 0
    timestamps_exact: bool = False


def index_completed_session(
    store: MemoryStore,
    *,
    session_id: str,
    transcript: Transcript | str,
    spans: Sequence[tuple[int, int]],
    incomplete: bool,
    recorded_at: datetime | None = None,
    language: str | None = None,
) -> IndexOutcome:
    """Registers a completed session and indexes its transcript in one transaction.

    `spans` are the manifest's `(start_ms, duration_ms)` pairs. A `Transcript`
    with timed segments is used as it is. A plain string, from an STT adapter
    that reports no timings, is spread over the spans by duration and marked
    inexact.

    `recorded_at` defaults to now: the manifest carries no wall-clock time, so
    the moment the job completed is the best available upper bound.

    The row is marked as test data. That is the policy of demo mode, the only
    mode in which anything is indexed (ADR 0043), not a property of the audio.
    Outside demo mode, or for a session the user deleted, nothing is written and
    nothing is raised: indexing is optional and must never fail a transcript.
    """
    if not store.demo_mode:
        return IndexOutcome(SKIPPED_DEMO_MODE_OFF)
    resolved = transcript if isinstance(transcript, Transcript) else approximate(transcript, spans)
    duration_ms = max((start + duration for start, duration in spans), default=0)
    if resolved.segments:
        duration_ms = max(duration_ms, resolved.segments[-1].end_ms)
    chunks = chunk_transcript(resolved)
    record = SessionRecord(
        session_id=session_id,
        recorded_at=recorded_at or datetime.now(timezone.utc),
        duration_ms=duration_ms,
        incomplete=incomplete,
        timestamps_exact=resolved.timestamps_exact,
        is_test_data=True,
        language=language,
    )
    try:
        store.register_session(record, chunks)
    except SessionDeleted:
        return IndexOutcome(SKIPPED_DELETED)
    return IndexOutcome(INDEXED, len(chunks), resolved.timestamps_exact)
