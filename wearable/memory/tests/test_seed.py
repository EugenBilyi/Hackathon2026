from __future__ import annotations

import json
import os
from pathlib import Path

import pytest

from wearable_memory.chunking import chunk_transcript
from wearable_memory.database import DSN_VARIABLE, MemoryNotConfigured, connect
from wearable_memory.embeddings import FakeEmbedder
from wearable_memory.seed import DEFAULT_FILE, SeedError, clear, load, main, seed, transcript_of
from wearable_memory.store import MemoryStore, SessionRecord

# --- the seed file itself, no database --------------------------------------------


def test_the_repository_seed_file_is_valid():
    data = load()
    assert len(data.sessions) >= 5
    assert {session.language for session in data.sessions} >= {"sk", "ru", "en"}
    assert all(session.session_id.startswith("5eed") for session in data.sessions)


def test_the_seed_covers_the_states_the_demo_must_show():
    data = load()
    assert any(session.incomplete for session in data.sessions), "an interrupted recording"
    assert any(not session.timestamps_exact for session in data.sessions), "approximate timings"


def test_every_seed_session_produces_chunks():
    for session in load().sessions:
        assert chunk_transcript(transcript_of(session)), session.session_id


def test_every_question_points_at_a_seeded_session():
    data = load()
    ids = {session.session_id for session in data.sessions}
    assert data.questions
    assert all(question.expect in ids for question in data.questions)


@pytest.mark.parametrize(
    "mutate",
    [
        lambda data: data["sessions"].append(dict(data["sessions"][0])),
        lambda data: data["questions"].append({"question": "x", "expect": "5eed0000-0000-4000-8000-0000000000ff"}),
        lambda data: data["sessions"][0].update(recorded_at="2026-11-24T09:30:00"),
        lambda data: data["sessions"][0]["segments"].reverse(),
        lambda data: data["sessions"][0].update(segments=[]),
    ],
    ids=["duplicate-id", "unknown-expect", "naive-time", "out-of-order", "no-segments"],
)
def test_an_invalid_seed_file_is_refused(tmp_path: Path, mutate):
    data = json.loads(DEFAULT_FILE.read_text(encoding="utf-8"))
    mutate(data)
    path = tmp_path / "seed.json"
    path.write_text(json.dumps(data), encoding="utf-8")
    with pytest.raises(SeedError):
        load(path)


def test_seeding_outside_demo_mode_is_refused_before_connecting(monkeypatch, capsys):
    monkeypatch.setenv("MEMORY_DEMO_MODE", "0")
    monkeypatch.delenv(DSN_VARIABLE, raising=False)
    assert main([]) == 1
    assert "MEMORY_DEMO_MODE=1" in capsys.readouterr().err


def test_fresh_requires_yes(capsys):
    assert main(["--fresh"]) == 1
    assert "--yes" in capsys.readouterr().err


# --- against the database -----------------------------------------------------------


@pytest.fixture
def store():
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
    memory = MemoryStore(FakeEmbedder(), demo_mode=True, connection=handle)
    yield memory
    memory.close()


def count(store: MemoryStore, table: str) -> int:
    with store._connection.cursor() as cursor:
        cursor.execute(f"SELECT count(*) FROM {table}")
        value = int(cursor.fetchone()[0])
    store._connection.rollback()
    return value


def test_seeding_registers_and_enriches_every_session(store):
    data = load()
    outcomes = seed(store, data)
    assert [outcome.skipped for outcome in outcomes] == [False] * len(data.sessions)
    assert count(store, "sessions") == len(data.sessions)
    assert count(store, "chunks") == sum(outcome.chunks for outcome in outcomes) > 0
    with store._connection.cursor() as cursor:
        cursor.execute("SELECT count(*) FROM sessions WHERE summary IS NULL OR NOT is_test_data")
        assert cursor.fetchone()[0] == 0
    store._connection.rollback()


def test_seeding_twice_changes_nothing(store):
    seed(store, load())
    sessions, chunks = count(store, "sessions"), count(store, "chunks")
    seed(store, load())
    assert (count(store, "sessions"), count(store, "chunks")) == (sessions, chunks)


def test_a_deleted_seed_session_is_skipped_not_revived(store):
    data = load()
    victim = data.sessions[2].session_id
    seed(store, data)
    store.delete_session(victim)
    outcomes = {outcome.session_id: outcome for outcome in seed(store, data)}
    assert outcomes[victim].skipped is True
    assert count(store, "sessions") == len(data.sessions) - 1


def test_every_demo_question_finds_its_session_first(store):
    """The demo depends on this. It must hold even with meaningless fake vectors,
    which is the fallback when the embedding host is unreachable."""
    data = load()
    seed(store, data)
    for question in data.questions:
        hits = store.search(question.question, limit=3)
        assert hits, question.question
        assert hits[0].session_id == question.expect, question.question
        assert hits[0].text_rank == 1, question.question


def test_fresh_clears_test_data_and_tombstones(store):
    seed(store, load())
    store.delete_session(load().sessions[0].session_id)
    assert clear(store) == len(load().sessions) - 1
    assert count(store, "sessions") == count(store, "deleted_sessions") == 0


def test_fresh_refuses_when_real_data_is_present(store):
    from datetime import datetime, timezone

    store.register_session(
        SessionRecord(
            session_id="77777777-7777-4777-8777-777777777777",
            recorded_at=datetime(2026, 11, 28, tzinfo=timezone.utc),
            duration_ms=10_000,
            incomplete=False,
            timestamps_exact=True,
            is_test_data=False,
        ),
    )
    with pytest.raises(SeedError):
        clear(store)
    assert count(store, "sessions") == 1


def test_shift_to_this_week_keeps_weekdays_and_times():
    from datetime import date

    from wearable_memory.seed import shift_to_this_week

    data = load()
    newest = max(s.recorded_at for s in data.sessions)
    shifted = shift_to_this_week(data, today=newest.date().replace(year=newest.year + 1))
    moved = max(s.recorded_at for s in shifted.sessions)
    assert 0 <= (newest.date().replace(year=newest.year + 1) - moved.date()).days < 7
    for before, after in zip(data.sessions, shifted.sessions):
        assert after.recorded_at.weekday() == before.recorded_at.weekday()
        assert after.recorded_at.timetz() == before.recorded_at.timetz()
    assert shift_to_this_week(data, today=newest.date()) is data
    assert isinstance(date.today(), date)


def test_the_field_technician_seed_is_valid():
    data = load(DEFAULT_FILE.parent / "field-technician.json")
    assert len(data.sessions) >= 30
    assert {s.language for s in data.sessions} == {"ru", "uk", "sk", "en"}


def test_the_perfume_consultant_seed_is_valid():
    data = load(DEFAULT_FILE.parent / "perfume-consultant.json")
    assert len(data.sessions) >= 15
    assert {s.language for s in data.sessions} == {"ru", "sk", "en"}
