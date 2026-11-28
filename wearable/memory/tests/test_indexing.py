from __future__ import annotations

import os
from datetime import datetime, timezone

import pytest

from wearable_memory.database import DSN_VARIABLE, MemoryNotConfigured, connect
from wearable_memory.embeddings import FakeEmbedder
from wearable_memory.indexing import (
    INDEXED,
    SKIPPED_DELETED,
    SKIPPED_DEMO_MODE_OFF,
    index_completed_session,
)
from wearable_memory.store import MemoryStore
from wearable_memory.transcript import Transcript, TranscriptSegment

SESSION = "88888888-8888-4888-8888-888888888888"
SPANS = [(0, 10_000), (10_000, 10_000), (20_000, 7_000)]
TEXT = "Ľubomír Škoda doniesol zmluvu na 4500 eur a splatnosť je v piatok"


@pytest.fixture
def connection():
    if not os.environ.get(DSN_VARIABLE):
        pytest.skip(f"{DSN_VARIABLE} is not set; see memory/README.md to start the database")
    try:
        handle = connect()
    except MemoryNotConfigured as error:
        pytest.skip(str(error))
    with handle.cursor() as cursor:
        cursor.execute("SELECT to_regclass('public.chunks') IS NOT NULL")
        ready = cursor.fetchone()[0]
        if ready:
            cursor.execute("TRUNCATE chunks, sessions, deleted_sessions")
    handle.commit()
    if not ready:
        handle.close()
        pytest.skip("Schema is missing; run wearable-memory-migrate")
    yield handle
    handle.close()


@pytest.fixture
def store(connection):
    return MemoryStore(FakeEmbedder(), demo_mode=True, connection=connection)


def session_row(connection) -> tuple | None:
    with connection.cursor() as cursor:
        cursor.execute(
            "SELECT duration_ms, incomplete, timestamps_exact, is_test_data, summary, language "
            "FROM sessions WHERE session_id = %s",
            (SESSION,),
        )
        row = cursor.fetchone()
    connection.rollback()
    return row


def chunk_count(connection) -> int:
    with connection.cursor() as cursor:
        cursor.execute("SELECT count(*) FROM chunks WHERE session_id = %s", (SESSION,))
        value = int(cursor.fetchone()[0])
    connection.rollback()
    return value


def test_a_plain_string_transcript_is_indexed_with_approximate_timings(store, connection):
    outcome = index_completed_session(store, session_id=SESSION, transcript=TEXT, spans=SPANS, incomplete=True)
    assert outcome.status == INDEXED
    assert outcome.chunks == chunk_count(connection) > 0
    assert outcome.timestamps_exact is False
    duration, incomplete, exact, test_data, summary, language = session_row(connection)
    assert duration == 27_000
    assert incomplete is True
    assert exact is False
    assert test_data is True
    assert summary is None
    assert language is None
    assert store.search("Lubomir Skoda")[0].session_id == SESSION


def test_a_timestamped_transcript_keeps_its_exact_timings(store, connection):
    transcript = Transcript(
        (TranscriptSegment(0, 4_000, "Ľubomír Škoda"), TranscriptSegment(4_000, 27_000, "doniesol zmluvu")),
        timestamps_exact=True,
    )
    outcome = index_completed_session(
        store, session_id=SESSION, transcript=transcript, spans=SPANS, incomplete=False, language="sk",
    )
    assert outcome.timestamps_exact is True
    _, _, exact, _, _, language = session_row(connection)
    assert exact is True
    assert language == "sk"


def test_recorded_at_defaults_to_completion_time(store, connection):
    before = datetime.now(timezone.utc)
    index_completed_session(store, session_id=SESSION, transcript=TEXT, spans=SPANS, incomplete=False)
    with connection.cursor() as cursor:
        cursor.execute("SELECT recorded_at FROM sessions WHERE session_id = %s", (SESSION,))
        recorded = cursor.fetchone()[0]
    connection.rollback()
    assert before <= recorded <= datetime.now(timezone.utc)


def test_nothing_is_written_outside_demo_mode(connection):
    guarded = MemoryStore(FakeEmbedder(), demo_mode=False, connection=connection)
    outcome = index_completed_session(guarded, session_id=SESSION, transcript=TEXT, spans=SPANS, incomplete=False)
    assert outcome.status == SKIPPED_DEMO_MODE_OFF
    assert session_row(connection) is None


def test_a_deleted_session_is_not_indexed_again(store, connection):
    index_completed_session(store, session_id=SESSION, transcript=TEXT, spans=SPANS, incomplete=False)
    store.delete_session(SESSION)
    outcome = index_completed_session(store, session_id=SESSION, transcript=TEXT, spans=SPANS, incomplete=False)
    assert outcome.status == SKIPPED_DELETED
    assert session_row(connection) is None
    assert chunk_count(connection) == 0


def test_a_rerun_keeps_what_enrichment_wrote(store, connection):
    """A re-uploaded job completes again; n8n's summary must survive it."""
    index_completed_session(store, session_id=SESSION, transcript=TEXT, spans=SPANS, incomplete=False)
    store.apply_enrichment(SESSION, None, summary="Dohoda o zmluve", tags=["zmluva"])
    index_completed_session(store, session_id=SESSION, transcript=TEXT, spans=SPANS, incomplete=False)
    assert session_row(connection)[4] == "Dohoda o zmluve"
    assert chunk_count(connection) > 0


def test_a_rerun_replaces_chunks_instead_of_duplicating(store, connection):
    index_completed_session(store, session_id=SESSION, transcript=TEXT, spans=SPANS, incomplete=False)
    first = chunk_count(connection)
    index_completed_session(store, session_id=SESSION, transcript=TEXT, spans=SPANS, incomplete=False)
    assert chunk_count(connection) == first


def test_an_empty_transcript_registers_the_session_without_chunks(store, connection):
    outcome = index_completed_session(store, session_id=SESSION, transcript="", spans=SPANS, incomplete=True)
    assert outcome.status == INDEXED
    assert outcome.chunks == 0
    assert session_row(connection) is not None


def test_register_without_chunks_leaves_existing_chunks(store, connection):
    index_completed_session(store, session_id=SESSION, transcript=TEXT, spans=SPANS, incomplete=False)
    before = chunk_count(connection)
    from wearable_memory.store import SessionRecord

    store.register_session(
        SessionRecord(
            session_id=SESSION,
            recorded_at=datetime.now(timezone.utc),
            duration_ms=27_000,
            incomplete=False,
            timestamps_exact=False,
            is_test_data=True,
        ),
    )
    assert chunk_count(connection) == before
