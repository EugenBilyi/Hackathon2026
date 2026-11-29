"""Loads invented demo sessions into memory so `/ask` has something to find.

Goes through the same two calls as the live pipeline, `register_session` and
then `apply_enrichment`, so a successful seed also exercises that split.
Every seeded row is test data (ADR 0043); the store refuses all of it unless
the server runs with MEMORY_DEMO_MODE=1.
"""

from __future__ import annotations

import argparse
import json
import sys
from dataclasses import dataclass
from datetime import date, datetime, timedelta
from pathlib import Path
from typing import Any

from pydantic import BaseModel, Field, ValidationError, model_validator

from wearable_memory.transcript import MAX_SESSION_MS
from wearable_memory.api import SegmentIn
from wearable_memory.chunking import chunk_transcript
from wearable_memory.database import MemoryNotConfigured
from wearable_memory.embeddings import EmbeddingError, default_embedder
from wearable_memory.store import (
    DEMO_MODE_VARIABLE,
    DemoModeRequired,
    MemoryStore,
    SessionDeleted,
    SessionRecord,
    demo_mode_enabled,
)
from wearable_memory.transcript import Transcript, TranscriptSegment

DEFAULT_FILE = Path(__file__).resolve().parents[1] / "seeds" / "demo-sessions.json"


class SeedError(RuntimeError):
    pass


class SeedSession(BaseModel):
    session_id: str
    recorded_at: datetime
    language: str | None = None
    incomplete: bool
    timestamps_exact: bool
    summary: str | None = None
    action_items: list[dict[str, Any]] | None = None
    tags: list[str] | None = None
    segments: list[SegmentIn] = Field(min_length=1)

    @model_validator(mode="after")
    def _timeline(self) -> SeedSession:
        if self.recorded_at.tzinfo is None:
            raise ValueError("recorded_at needs a timezone offset")
        previous_end = 0
        for segment in self.segments:
            if segment.start_ms < previous_end:
                raise ValueError("segments must be in order and must not overlap")
            previous_end = segment.end_ms
        if previous_end > MAX_SESSION_MS:
            raise ValueError("a session cannot exceed 30 minutes")
        return self

    @property
    def duration_ms(self) -> int:
        return self.segments[-1].end_ms


class SeedQuestion(BaseModel):
    question: str = Field(min_length=1)
    expect: str


class SeedFile(BaseModel):
    comment: str | None = None
    sessions: list[SeedSession] = Field(min_length=1)
    questions: list[SeedQuestion] = Field(default_factory=list)

    @model_validator(mode="after")
    def _consistent(self) -> SeedFile:
        ids = [session.session_id for session in self.sessions]
        if len(ids) != len(set(ids)):
            raise ValueError("session ids must be unique")
        for question in self.questions:
            if question.expect not in ids:
                raise ValueError(f"question expects an unknown session {question.expect}")
        return self


@dataclass(frozen=True)
class SeedOutcome:
    session_id: str
    language: str | None
    chunks: int
    skipped: bool


def load(path: Path = DEFAULT_FILE) -> SeedFile:
    try:
        return SeedFile.model_validate(json.loads(path.read_text(encoding="utf-8")))
    except FileNotFoundError as error:
        raise SeedError(f"No seed file at {path}") from error
    except (json.JSONDecodeError, ValidationError) as error:
        raise SeedError(f"Invalid seed file {path}: {error}") from error


def transcript_of(session: SeedSession) -> Transcript:
    return Transcript(
        tuple(TranscriptSegment(item.start_ms, item.end_ms, item.text) for item in session.segments),
        timestamps_exact=session.timestamps_exact,
    )


def shift_to_this_week(data: SeedFile, today: date | None = None) -> SeedFile:
    """Moves every session by whole weeks so the newest one falls within the last 7 days.

    Whole weeks keep weekdays and times, so recurring patterns (every Monday at
    7:45) survive; recap periods such as "this week" then have data on any demo day.
    """
    today = today or datetime.now().astimezone().date()
    newest = max(session.recorded_at for session in data.sessions).date()
    weeks = (today - newest).days // 7
    if weeks == 0:
        return data
    delta = timedelta(weeks=weeks)
    return data.model_copy(update={
        "sessions": [session.model_copy(update={"recorded_at": session.recorded_at + delta}) for session in data.sessions],
    })


def seed(store: MemoryStore, data: SeedFile) -> list[SeedOutcome]:
    """Registers and enriches every session; a deleted one is skipped, not revived."""
    outcomes: list[SeedOutcome] = []
    for session in data.sessions:
        record = SessionRecord(
            session_id=session.session_id,
            recorded_at=session.recorded_at,
            duration_ms=session.duration_ms,
            incomplete=session.incomplete,
            timestamps_exact=session.timestamps_exact,
            is_test_data=True,
            language=session.language,
        )
        try:
            store.register_session(record)
        except SessionDeleted:
            outcomes.append(SeedOutcome(session.session_id, session.language, 0, skipped=True))
            continue
        count = store.apply_enrichment(
            session.session_id,
            chunk_transcript(transcript_of(session)),
            summary=session.summary,
            action_items=session.action_items,
            tags=session.tags,
            timestamps_exact=session.timestamps_exact,
        )
        outcomes.append(SeedOutcome(session.session_id, session.language, count, skipped=False))
    return outcomes


def clear(store: MemoryStore) -> int:
    """Empties memory, tombstones included; refuses if anything is not test data."""
    connection = store._connection
    with connection.cursor() as cursor:
        cursor.execute("SELECT count(*) FROM sessions WHERE NOT is_test_data")
        real = int(cursor.fetchone()[0])
        if real:
            connection.rollback()
            raise SeedError(
                f"Refusing --fresh: {real} session(s) are not marked as test data. "
                "Use wearable-memory-wipe if you really mean to destroy them.",
            )
        cursor.execute("SELECT count(*) FROM sessions")
        removed = int(cursor.fetchone()[0])
        cursor.execute("TRUNCATE chunks, sessions, deleted_sessions")
    connection.commit()
    return removed


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="wearable-memory-seed",
        description=f"Load invented demo sessions into memory. Requires {DEMO_MODE_VARIABLE}=1.",
    )
    parser.add_argument("--dsn", help="Connection string; defaults to the environment.")
    parser.add_argument("--file", type=Path, default=DEFAULT_FILE, help="Seed file (JSON).")
    parser.add_argument(
        "--fresh",
        action="store_true",
        help="Empty memory first, tombstones included. Refused if any session is not test data.",
    )
    parser.add_argument("--yes", action="store_true", help="Required together with --fresh.")
    parser.add_argument(
        "--shift-to-this-week",
        action="store_true",
        help="Move all sessions by whole weeks so the newest falls within the last 7 days (weekdays kept).",
    )
    args = parser.parse_args(argv)

    if args.fresh and not args.yes:
        print("Refusing --fresh without --yes.", file=sys.stderr)
        return 1
    # Checked before connecting, so the refusal is immediate and needs no database.
    if not demo_mode_enabled():
        print(f"Refusing to seed: set {DEMO_MODE_VARIABLE}=1 (ADR 0043).", file=sys.stderr)
        return 1
    try:
        data = load(args.file)
        if args.shift_to_this_week:
            data = shift_to_this_week(data)
        store = MemoryStore(default_embedder(), dsn=args.dsn, demo_mode=True)
    except (SeedError, MemoryNotConfigured, EmbeddingError) as error:
        print(str(error), file=sys.stderr)
        return 1
    try:
        if args.fresh:
            print(f"Cleared {clear(store)} session(s) and all tombstones.")
        outcomes = seed(store, data)
    except (SeedError, DemoModeRequired, EmbeddingError) as error:
        print(str(error), file=sys.stderr)
        return 1
    finally:
        store.close()
    for outcome in outcomes:
        state = "skipped: deleted earlier, not revived" if outcome.skipped else f"{outcome.chunks} chunk(s)"
        print(f"{outcome.session_id}  [{outcome.language or '?'}]  {state}")
    seeded = sum(1 for outcome in outcomes if not outcome.skipped)
    print(f"Seeded {seeded} of {len(outcomes)} session(s) with embedding model {store.embedding_model}.")
    if any(outcome.skipped for outcome in outcomes):
        print("Use --fresh --yes to clear tombstones and seed everything.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
