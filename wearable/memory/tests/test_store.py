from __future__ import annotations

import os
from datetime import datetime, timezone

import pytest

from wearable_memory.chunking import Chunk, chunk_transcript
from wearable_memory.database import DSN_VARIABLE, MemoryNotConfigured, connect
from wearable_memory.embeddings import FAKE_MODEL, EmbeddingModelMismatch, FakeEmbedder
from wearable_memory.store import (
    DemoModeRequired,
    MemoryStore,
    SessionDeleted,
    SessionRecord,
)
from wearable_memory.transcript import Transcript, TranscriptSegment

# These tests exercise the real SQL, so they need the real database. The fake
# embedder makes the vector side deterministic but meaningless: a hash vector
# only matches its own text. What is verified here is the plumbing, the
# full-text side and the rank fusion, never retrieval quality.

SLOVAK = "Ľubomír Škoda doniesol zmluvu na 4500 eur a splatnosť je v piatok"
RUSSIAN = "Договорились с Ольгой о бюджете 12000 рублей на следующий квартал"
ENGLISH = "Standup moved to Thursday and Maria owns the migration"

SESSION_SK = "11111111-1111-1111-1111-111111111111"
SESSION_RU = "22222222-2222-2222-2222-222222222222"
SESSION_EN = "33333333-3333-3333-3333-333333333333"


@pytest.fixture(scope="module")
def connection():
    if not os.environ.get(DSN_VARIABLE):
        pytest.skip(f"{DSN_VARIABLE} is not set; see memory/README.md to start the database")
    try:
        handle = connect()
    except MemoryNotConfigured as error:
        pytest.skip(str(error))
    with handle.cursor() as cursor:
        cursor.execute("SELECT to_regclass('public.chunks') IS NOT NULL")
        if not cursor.fetchone()[0]:
            handle.close()
            pytest.skip("Schema is missing; run wearable-memory-migrate")
    handle.rollback()
    yield handle
    handle.close()


@pytest.fixture
def store(connection):
    with connection.cursor() as cursor:
        cursor.execute("TRUNCATE chunks, sessions, deleted_sessions")
    connection.commit()
    return MemoryStore(FakeEmbedder(), demo_mode=True, connection=connection)


def record(session_id: str, language: str, **overrides) -> SessionRecord:
    fields = {
        "session_id": session_id,
        "recorded_at": datetime(2026, 11, 28, 9, 30, tzinfo=timezone.utc),
        "duration_ms": 120_000,
        "incomplete": False,
        "timestamps_exact": True,
        "is_test_data": True,
        "language": language,
    }
    fields.update(overrides)
    return SessionRecord(**fields)


def spoken(line: str, repeats: int = 6) -> tuple[Chunk, ...]:
    transcript = Transcript(
        tuple(TranscriptSegment(index * 10_000, (index + 1) * 10_000, line) for index in range(repeats)),
        timestamps_exact=True,
    )
    return chunk_transcript(transcript)


def seed(store: MemoryStore) -> None:
    for session_id, language, line in (
        (SESSION_SK, "sk", SLOVAK),
        (SESSION_RU, "ru", RUSSIAN),
        (SESSION_EN, "en", ENGLISH),
    ):
        store.upsert_session(record(session_id, language), spoken(line))


def count(connection, table: str, session_id: str | None = None) -> int:
    with connection.cursor() as cursor:
        if session_id is None:
            cursor.execute(f"SELECT count(*) FROM {table}")
        else:
            cursor.execute(f"SELECT count(*) FROM {table} WHERE session_id = %s", (session_id,))
        value = int(cursor.fetchone()[0])
    connection.rollback()
    return value


# --- indexing -------------------------------------------------------------------


def test_upsert_stores_session_and_chunks(store, connection):
    chunks = spoken(SLOVAK)
    assert store.upsert_session(record(SESSION_SK, "sk"), chunks) == len(chunks)
    assert count(connection, "sessions") == 1
    assert count(connection, "chunks") == len(chunks)
    assert store.indexed_model() == FAKE_MODEL


def test_upsert_records_the_embedding_model_on_every_chunk(store, connection):
    store.upsert_session(record(SESSION_SK, "sk"), spoken(SLOVAK))
    with connection.cursor() as cursor:
        cursor.execute("SELECT DISTINCT embedding_model FROM chunks")
        assert [row[0] for row in cursor.fetchall()] == [FAKE_MODEL]
    connection.rollback()


def test_repeated_upsert_replaces_chunks_instead_of_duplicating(store, connection):
    store.upsert_session(record(SESSION_SK, "sk"), spoken(SLOVAK))
    first = count(connection, "chunks")
    store.upsert_session(record(SESSION_SK, "sk"), spoken(SLOVAK))
    assert count(connection, "chunks") == first
    assert count(connection, "sessions") == 1


def test_upsert_overwrites_changed_metadata(store, connection):
    store.upsert_session(record(SESSION_SK, "sk"), spoken(SLOVAK))
    store.upsert_session(
        record(SESSION_SK, "sk", incomplete=True, summary="Dohoda o zmluve", tags=["zmluva", "termín"]),
        spoken(SLOVAK),
    )
    with connection.cursor() as cursor:
        cursor.execute("SELECT incomplete, summary, tags FROM sessions WHERE session_id = %s", (SESSION_SK,))
        incomplete, summary, tags = cursor.fetchone()
    connection.rollback()
    assert incomplete is True
    assert summary == "Dohoda o zmluve"
    assert tags == ["zmluva", "termín"]


def test_action_items_round_trip_as_json(store, connection):
    items = [{"task": "poslať zmluvu", "owner": "Ľubomír", "due": "2026-12-05"}]
    store.upsert_session(record(SESSION_SK, "sk", action_items=items), spoken(SLOVAK))
    with connection.cursor() as cursor:
        cursor.execute("SELECT action_items FROM sessions WHERE session_id = %s", (SESSION_SK,))
        stored = cursor.fetchone()[0]
    connection.rollback()
    assert stored == items


def test_session_without_chunks_is_stored_but_unsearchable(store, connection):
    assert store.upsert_session(record(SESSION_SK, "sk"), ()) == 0
    assert count(connection, "sessions") == 1
    assert count(connection, "chunks") == 0
    assert store.search("zmluva") == ()


def test_indexing_is_refused_without_demo_mode(store, connection):
    guarded = MemoryStore(FakeEmbedder(), demo_mode=False, connection=connection)
    with pytest.raises(DemoModeRequired):
        guarded.upsert_session(record(SESSION_SK, "sk"), spoken(SLOVAK))
    assert count(connection, "sessions", SESSION_SK) == 0


def test_demo_mode_reads_the_environment(store, connection, monkeypatch):
    monkeypatch.setenv("MEMORY_DEMO_MODE", "1")
    assert MemoryStore(FakeEmbedder(), connection=connection).demo_mode is True
    monkeypatch.setenv("MEMORY_DEMO_MODE", "0")
    assert MemoryStore(FakeEmbedder(), connection=connection).demo_mode is False
    monkeypatch.delenv("MEMORY_DEMO_MODE")
    assert MemoryStore(FakeEmbedder(), connection=connection).demo_mode is False


# --- deletion -------------------------------------------------------------------


def test_delete_removes_chunks_and_records_a_tombstone(store, connection):
    store.upsert_session(record(SESSION_RU, "ru"), spoken(RUSSIAN))
    assert store.delete_session(SESSION_RU) is True
    assert count(connection, "sessions", SESSION_RU) == 0
    assert count(connection, "chunks", SESSION_RU) == 0
    assert store.is_deleted(SESSION_RU) is True


def test_delete_leaves_other_sessions_untouched(store, connection):
    seed(store)
    store.delete_session(SESSION_RU)
    assert count(connection, "sessions") == 2
    assert count(connection, "chunks", SESSION_SK) > 0


def test_repeated_delete_is_idempotent(store):
    store.upsert_session(record(SESSION_RU, "ru"), spoken(RUSSIAN))
    assert store.delete_session(SESSION_RU) is True
    assert store.delete_session(SESSION_RU) is False
    assert store.is_deleted(SESSION_RU) is True


def test_delete_of_an_unknown_session_still_tombstones_it(store):
    unknown = "44444444-4444-4444-4444-444444444444"
    assert store.delete_session(unknown) is False
    assert store.is_deleted(unknown) is True


def test_a_deleted_session_is_not_indexed_again(store, connection):
    store.upsert_session(record(SESSION_RU, "ru"), spoken(RUSSIAN))
    store.delete_session(SESSION_RU)
    with pytest.raises(SessionDeleted):
        store.upsert_session(record(SESSION_RU, "ru"), spoken(RUSSIAN))
    assert count(connection, "sessions", SESSION_RU) == 0
    assert count(connection, "chunks", SESSION_RU) == 0


def test_deletion_works_without_demo_mode(store, connection):
    indexing = MemoryStore(FakeEmbedder(), demo_mode=True, connection=connection)
    indexing.upsert_session(record(SESSION_RU, "ru"), spoken(RUSSIAN))
    guarded = MemoryStore(FakeEmbedder(), demo_mode=False, connection=connection)
    assert guarded.delete_session(SESSION_RU) is True


# --- search ---------------------------------------------------------------------


def test_search_on_an_empty_corpus_returns_nothing(store):
    assert store.search("anything") == ()


def test_full_text_finds_slovak_typed_without_diacritics(store):
    seed(store)
    hits = store.search("Lubomir Skoda")
    assert hits
    assert hits[0].session_id == SESSION_SK
    assert hits[0].text_rank == 1


def test_full_text_finds_an_exact_number(store):
    seed(store)
    hits = store.search("12000")
    assert hits[0].session_id == SESSION_RU
    matched = [hit for hit in hits if hit.text_rank is not None]
    assert [hit.session_id for hit in matched] == [SESSION_RU]


def test_full_text_finds_an_english_word(store):
    seed(store)
    assert store.search("Thursday standup")[0].session_id == SESSION_EN


def test_vector_side_retrieves_the_exact_chunk_text(store):
    seed(store)
    target = spoken(RUSSIAN)[0].text
    hits = store.search(target)
    assert hits[0].session_id == SESSION_RU
    assert hits[0].vector_rank == 1


def test_fusion_combines_both_sides(store):
    seed(store)
    target = spoken(SLOVAK)[0].text
    top = store.search(target)[0]
    assert top.vector_rank == 1 and top.text_rank == 1
    assert top.score == pytest.approx(2 / 61)


def test_search_respects_the_limit(store):
    seed(store)
    assert len(store.search("Lubomir Olga Thursday", limit=2)) == 2


def test_hits_carry_timings_and_the_exactness_flag(store):
    store.upsert_session(record(SESSION_SK, "sk", timestamps_exact=False), spoken(SLOVAK))
    hit = store.search("Lubomir")[0]
    assert hit.timestamps_exact is False
    assert hit.start_ms % 10_000 == 0
    assert hit.end_ms > hit.start_ms
    assert hit.language == "sk"


def test_search_is_refused_across_embedding_models(store):
    seed(store)
    other = MemoryStore(FakeEmbedder(model="bge-m3"), demo_mode=True, connection=store._connection)
    with pytest.raises(EmbeddingModelMismatch):
        other.search("Lubomir")


def test_deleted_sessions_disappear_from_search(store):
    seed(store)
    assert store.search("12000")[0].session_id == SESSION_RU
    store.delete_session(SESSION_RU)
    assert all(hit.session_id != SESSION_RU for hit in store.search("12000"))
    assert store.search("12000", max_distance=0.5) == ()


def test_an_inflected_word_does_not_discard_the_whole_text_query(store):
    """One unmatched term must not void the others: the terms are ORed, not ANDed.

    The recorded Slovak says "zmluvu"; the unstemmed configuration cannot match
    "zmluve", and with AND semantics the matching name would be discarded too.
    """
    seed(store)
    hits = store.search("co povedal Lubomir o zmluve")
    assert hits[0].session_id == SESSION_SK
    assert hits[0].text_rank == 1


def test_more_matched_terms_rank_higher(store):
    seed(store)
    hits = store.search("Lubomir Skoda Thursday")
    matched = [hit for hit in hits if hit.text_rank is not None]
    assert {hit.session_id for hit in matched} == {SESSION_SK, SESSION_EN}
    assert matched[0].session_id == SESSION_SK, "two matched terms beat one"


def test_without_a_cutoff_the_vector_branch_always_offers_candidates(store):
    """The documented contract: nearest neighbours come back however unrelated."""
    seed(store)
    hits = store.search("completely unrelated gibberish")
    assert hits
    assert all(hit.text_rank is None for hit in hits)


def test_a_distance_cutoff_makes_an_irrelevant_search_empty(store):
    seed(store)
    assert store.search("completely unrelated gibberish", max_distance=0.5) == ()


def test_a_distance_cutoff_keeps_an_exact_vector_match(store):
    seed(store)
    target = spoken(ENGLISH)[0].text
    hits = store.search(target, max_distance=0.5)
    assert [hit.session_id for hit in hits] == [SESSION_EN]


@pytest.mark.parametrize("kwargs", [{"limit": 0}, {"candidates": 0}, {"max_distance": -0.1}, {"max_distance": 2.5}])
def test_invalid_search_bounds_are_rejected(store, kwargs):
    with pytest.raises(ValueError):
        store.search("text", **kwargs)


def test_a_query_matching_nothing_returns_nothing_from_the_text_side(store):
    seed(store)
    hits = store.search("zzzzzzzz")
    assert all(hit.text_rank is None for hit in hits)


# --- recap and the phone's read-only view (ADR 0046) --------------------------------


def test_sessions_between_returns_digests_in_time_order_with_an_excerpt(store):
    base = datetime(2026, 11, 23, 8, 0, tzinfo=timezone.utc)
    # Sessions 1, 2, 0 fall inside the window in that order; session 3 is after it.
    for index, recorded in enumerate((base.replace(day=25), base, base.replace(day=24), base.replace(day=30))):
        store.register_session(
            record(f"00000000-0000-4000-8000-00000000000{index}", "sk", recorded_at=recorded),
            spoken(f"Session {index} text.", repeats=3),
        )
    store.apply_enrichment("00000000-0000-4000-8000-000000000000", None, summary="Summary zero",
                           action_items=[{"text": "Call", "owner": None}], tags=["a"], timestamps_exact=None)
    digests = store.sessions_between(base, base.replace(day=30), excerpt_chars=12)
    assert [d.session_id[-1] for d in digests] == ["1", "2", "0"]
    zero = digests[-1]
    assert zero.summary == "Summary zero" and zero.action_items == [{"text": "Call", "owner": None}]
    assert zero.tags == ("a",) and len(zero.text) == 12 and zero.text.startswith("Session 0")


def test_get_session_returns_all_chunks_and_none_for_unknown(store):
    session_id = "00000000-0000-4000-8000-0000000000aa"
    store.register_session(record(session_id, "ru"), spoken("Привет, это длинная фраза для нескольких фрагментов.", 40))
    digest = store.get_session(session_id)
    assert digest is not None and digest.language == "ru" and len(digest.chunks) >= 1
    assert digest.chunks[0][0] == 0 and digest.chunks[-1][1] == 400_000
    assert store.get_session("00000000-0000-4000-8000-0000000000ab") is None
