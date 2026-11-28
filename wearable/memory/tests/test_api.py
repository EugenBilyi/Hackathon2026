from __future__ import annotations

import json
import logging
import os
import time
from datetime import datetime, timezone
from pathlib import Path

from contextlib import asynccontextmanager

import pytest
from fastapi import FastAPI, HTTPException, Request
from fastapi.testclient import TestClient

from wearable_memory.api import MemoryProvider, memory_router
from wearable_memory.signing import CallbackNotConfigured, sign
from wearable_memory.chunking import Chunk
from wearable_memory.database import DSN_VARIABLE, MemoryNotConfigured, connect
from wearable_memory.embeddings import EmbeddingError, FakeEmbedder
from wearable_memory.store import MemoryStore, SessionRecord

SESSION = "11111111-1111-1111-1111-111111111111"
OTHER = "22222222-2222-2222-2222-222222222222"

# Sentinels for the log test: none of these may appear in any log record.
SPOKEN = "Ľubomír Škoda doniesol zmluvu na 4500 eur a splatnosť je v piatok"
SUMMARY = "Dohoda: Ľubomír pošle podpísanú zmluvu do piatku"
QUESTION = "Koľko eur doniesol Ľubomír Škoda"


def segments(line: str = SPOKEN, repeats: int = 6) -> list[dict[str, object]]:
    return [
        {"start_ms": index * 10_000, "end_ms": (index + 1) * 10_000, "text": line}
        for index in range(repeats)
    ]


def record(session_id: str = SESSION) -> SessionRecord:
    return SessionRecord(
        session_id=session_id,
        recorded_at=datetime(2026, 11, 28, 9, 30, tzinfo=timezone.utc),
        duration_ms=60_000,
        incomplete=False,
        timestamps_exact=True,
        is_test_data=True,
        language="sk",
    )


def unavailable() -> MemoryStore:
    raise MemoryNotConfigured("not configured")


TOKEN = "memory-test-token"
SECRET = "callback-test-secret"


def make_app(provider: MemoryProvider, callback_secret_source=lambda: SECRET) -> FastAPI:
    """Mounts the router the way the backend does, with a stand-in token check.

    The real token store belongs to the backend; its integration with these
    endpoints is tested there. Here only the router's own behaviour is under test.
    """

    def require_token(request: Request) -> None:
        if request.headers.get("authorization") != f"Bearer {TOKEN}":
            raise HTTPException(status_code=401, detail="Unauthorized")

    @asynccontextmanager
    async def lifespan(_: FastAPI):
        yield
        provider.close()

    app = FastAPI(lifespan=lifespan)
    app.include_router(memory_router(require_token, provider, callback_secret_source))
    return app


def headers_for(app) -> dict[str, str]:
    return {"Authorization": f"Bearer {TOKEN}"}


def enrich(client, session_id: str, body: dict, *, secret: str = SECRET, timestamp: int | None = None, headers=None):
    """Posts an enrichment callback signed the way n8n signs it."""
    raw = json.dumps(body, ensure_ascii=False).encode("utf-8")
    stamp = str(int(time.time()) if timestamp is None else timestamp)
    signed = {
        "Content-Type": "application/json",
        "X-Wearable-Timestamp": stamp,
        "X-Wearable-Signature": sign(secret, stamp, raw),
        **(headers or {}),
    }
    return client.post(f"/jobs/{session_id}/enrichment", content=raw, headers=signed)


class DownEmbedder(FakeEmbedder):
    """Shares the fake model name, so the model guard passes and the call itself fails."""

    def embed_query(self, text):
        raise EmbeddingError("connection refused")

    def embed_documents(self, texts):
        raise EmbeddingError("connection refused")


# --- without a database ---------------------------------------------------------


@pytest.fixture
def offline():
    app = make_app(MemoryProvider(factory=unavailable))
    with TestClient(app) as client:
        yield app, client


@pytest.mark.parametrize(
    ("method", "path", "body"),
    [
        ("post", "/ask", {"question": "x"}),
        ("delete", f"/sessions/{SESSION}", None),
    ],
)
def test_memory_endpoints_require_a_token(offline, method, path, body):
    _, client = offline
    kwargs = {} if body is None else {"json": body}
    assert getattr(client, method)(path, **kwargs).status_code == 401
    bad = {"Authorization": "Bearer not-a-token"}
    assert getattr(client, method)(path, headers=bad, **kwargs).status_code == 401


def test_unconfigured_memory_answers_503_not_500(offline):
    app, client = offline
    headers = headers_for(app)
    for response in (
        client.post("/ask", json={"question": "x"}, headers=headers),
        enrich(client, SESSION, {"segments": []}),
        client.delete(f"/sessions/{SESSION}", headers=headers),
    ):
        assert response.status_code == 503
        assert response.headers["retry-after"] == "30"




def test_delete_of_a_non_uuid_is_204_without_touching_memory(offline):
    app, client = offline
    assert client.delete("/sessions/not-a-uuid", headers=headers_for(app)).status_code == 204


def test_enrichment_for_a_non_uuid_is_404(offline):
    app, client = offline
    response = enrich(client, "not-a-uuid", {"segments": []})
    assert response.status_code == 404


@pytest.mark.parametrize(
    "body",
    [
        {"question": ""},
        {"question": "x" * 2001},
        {"question": "x", "limit": 0},
        {"question": "x", "limit": 21},
        {"question": "x", "max_distance": -0.1},
        {"question": "x", "max_distance": 2.5},
    ],
)
def test_ask_validates_its_input(offline, body):
    app, client = offline
    assert client.post("/ask", json=body, headers=headers_for(app)).status_code == 422


# --- callback signature, no database ----------------------------------------------
# The offline provider has no database, so a request that gets past the signature
# check answers 503; one that does not answers 401.


def test_a_correctly_signed_callback_gets_past_the_signature_check(offline):
    _, client = offline
    assert enrich(client, SESSION, {"segments": []}).status_code == 503


def test_the_phone_token_does_not_open_the_callback(offline):
    _, client = offline
    response = client.post(f"/jobs/{SESSION}/enrichment", json={"segments": []}, headers=headers_for(None))
    assert response.status_code == 401


def test_an_unsigned_callback_is_rejected(offline):
    _, client = offline
    assert client.post(f"/jobs/{SESSION}/enrichment", json={"segments": []}).status_code == 401


def test_a_callback_signed_with_another_secret_is_rejected(offline):
    """For example the outgoing webhook secret: a signature is valid in one direction only."""
    _, client = offline
    assert enrich(client, SESSION, {"segments": []}, secret="outgoing-webhook-secret").status_code == 401


def test_a_tampered_body_is_rejected(offline):
    _, client = offline
    stamp = str(int(time.time()))
    headers = {
        "Content-Type": "application/json",
        "X-Wearable-Timestamp": stamp,
        "X-Wearable-Signature": sign(SECRET, stamp, b'{"summary":"original"}'),
    }
    response = client.post(f"/jobs/{SESSION}/enrichment", content=b'{"summary":"forged"}', headers=headers)
    assert response.status_code == 401


@pytest.mark.parametrize("offset", [-301, 301], ids=["stale", "future"])
def test_a_timestamp_outside_the_window_is_rejected(offline, offset):
    _, client = offline
    assert enrich(client, SESSION, {"segments": []}, timestamp=int(time.time()) + offset).status_code == 401


def test_a_timestamp_inside_the_window_is_accepted(offline):
    _, client = offline
    assert enrich(client, SESSION, {"segments": []}, timestamp=int(time.time()) - 250).status_code == 503


@pytest.mark.parametrize(
    "headers",
    [
        {"X-Wearable-Timestamp": "yesterday"},
        {"X-Wearable-Signature": "md5=abc"},
    ],
    ids=["malformed-timestamp", "unknown-scheme"],
)
def test_malformed_signature_headers_are_rejected(offline, headers):
    _, client = offline
    assert enrich(client, SESSION, {"segments": []}, headers=headers).status_code == 401


def test_callbacks_are_refused_until_a_secret_is_configured():
    def missing() -> str:
        raise CallbackNotConfigured("not set")

    with TestClient(make_app(MemoryProvider(factory=unavailable), callback_secret_source=missing)) as client:
        response = enrich(client, SESSION, {"segments": []})
    assert response.status_code == 503
    assert response.json() == {"detail": "Callbacks are not configured on this server"}


def test_enrichment_rejects_reversed_segment_timings(offline):
    app, client = offline
    body = {"segments": [{"start_ms": 5_000, "end_ms": 1_000, "text": "x"}]}
    assert enrich(client, SESSION, body).status_code == 422


# --- with the database ----------------------------------------------------------


@pytest.fixture(scope="module")
def database():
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
def clean(database):
    with database.cursor() as cursor:
        cursor.execute("TRUNCATE chunks, sessions, deleted_sessions")
    database.commit()
    return database


def build(tmp_path: Path | None = None, embedder=None, demo_mode: bool = True):
    store = MemoryStore(embedder or FakeEmbedder(), demo_mode=demo_mode)
    return make_app(MemoryProvider(store=store)), store


@pytest.fixture
def online(clean, tmp_path: Path):
    app, store = build(tmp_path)
    with TestClient(app) as client:
        yield app, client, store


def rows(database, table: str, session_id: str) -> int:
    with database.cursor() as cursor:
        cursor.execute(f"SELECT count(*) FROM {table} WHERE session_id = %s", (session_id,))
        value = int(cursor.fetchone()[0])
    database.rollback()
    return value


def test_enrichment_indexes_a_registered_session(online, clean):
    app, client, store = online
    store.register_session(record())
    body = {"summary": SUMMARY, "tags": ["zmluva"], "action_items": [{"task": "poslať zmluvu"}], "segments": segments()}
    response = enrich(client, SESSION, body)
    assert response.status_code == 200
    assert response.json()["session_id"] == SESSION
    assert response.json()["chunks"] == rows(clean, "chunks", SESSION) > 0


def test_enrichment_without_segments_keeps_the_existing_chunks(online, clean):
    """A summary-only callback must not make the session unsearchable."""
    app, client, store = online
    headers = headers_for(app)
    store.register_session(record())
    enrich(client, SESSION, {"segments": segments()})
    before = rows(clean, "chunks", SESSION)
    response = enrich(client, SESSION, {"summary": SUMMARY})
    assert response.status_code == 200
    assert response.json()["chunks"] == before == rows(clean, "chunks", SESSION) > 0
    assert client.post("/ask", json={"question": "Lubomir"}, headers=headers).json()["found"] is True


def test_enrichment_with_empty_segments_clears_the_chunks(online, clean):
    app, client, store = online
    headers = headers_for(app)
    store.register_session(record())
    enrich(client, SESSION, {"segments": segments()})
    response = enrich(client, SESSION, {"segments": []})
    assert response.json()["chunks"] == 0 == rows(clean, "chunks", SESSION)


def test_enrichment_never_creates_a_session(online, clean):
    app, client, _ = online
    response = enrich(client, SESSION, {"segments": segments()})
    assert response.status_code == 404
    assert rows(clean, "sessions", SESSION) == 0
    assert rows(clean, "chunks", SESSION) == 0


def test_enrichment_for_a_deleted_session_is_409_and_writes_nothing(online, clean):
    app, client, store = online
    headers = headers_for(app)
    store.register_session(record())
    assert client.delete(f"/sessions/{SESSION}", headers=headers).status_code == 204
    response = enrich(client, SESSION, {"segments": segments()})
    assert response.status_code == 409
    assert rows(clean, "sessions", SESSION) == 0
    assert rows(clean, "chunks", SESSION) == 0


def test_enrichment_is_refused_without_demo_mode(clean, tmp_path):
    seeding = MemoryStore(FakeEmbedder(), demo_mode=True)
    seeding.register_session(record())
    seeding.close()
    app, _ = build(tmp_path, demo_mode=False)
    with TestClient(app) as client:
        response = enrich(client, SESSION, {"segments": segments()})
    assert response.status_code == 403
    assert rows(clean, "chunks", SESSION) == 0


def test_delete_is_204_twice_and_leaves_a_tombstone(online, clean):
    app, client, store = online
    headers = headers_for(app)
    store.upsert_session(record(), ())
    assert client.delete(f"/sessions/{SESSION}", headers=headers).status_code == 204
    assert client.delete(f"/sessions/{SESSION}", headers=headers).status_code == 204
    assert rows(clean, "sessions", SESSION) == 0
    assert rows(clean, "deleted_sessions", SESSION) == 1


def test_delete_of_an_unknown_session_is_204_and_tombstones_it(online, clean):
    app, client, _ = online
    assert client.delete(f"/sessions/{OTHER}", headers=headers_for(app)).status_code == 204
    assert rows(clean, "deleted_sessions", OTHER) == 1


def test_delete_works_without_demo_mode(clean, tmp_path):
    seeding = MemoryStore(FakeEmbedder(), demo_mode=True)
    seeding.register_session(record())
    seeding.close()
    app, _ = build(tmp_path, demo_mode=False)
    with TestClient(app) as client:
        assert client.delete(f"/sessions/{SESSION}", headers=headers_for(app)).status_code == 204
    assert rows(clean, "sessions", SESSION) == 0


def test_ask_on_an_empty_corpus_has_the_nothing_found_shape(online):
    app, client, _ = online
    response = client.post("/ask", json={"question": QUESTION}, headers=headers_for(app))
    assert response.status_code == 200
    assert response.json() == {"found": False, "count": 0, "hits": []}


def test_ask_with_a_cutoff_that_filters_everything_is_empty_not_an_error(online):
    app, client, store = online
    store.upsert_session(record(OTHER), ())
    store.register_session(record())
    headers = headers_for(app)
    enrich(client, SESSION, {"segments": segments("Standup moved to Thursday")})
    response = client.post("/ask", json={"question": "zzzz unrelated", "max_distance": 0.5}, headers=headers)
    assert response.status_code == 200
    assert response.json() == {"found": False, "count": 0, "hits": []}


def test_ask_returns_the_agreed_fields(online):
    app, client, store = online
    headers = headers_for(app)
    store.register_session(record())
    enrich(client, SESSION, {"segments": segments()})
    body = client.post("/ask", json={"question": "Lubomir Skoda", "limit": 3}, headers=headers).json()
    assert body["found"] is True
    assert body["count"] == len(body["hits"]) >= 1
    hit = body["hits"][0]
    assert set(hit) == {"session_id", "start_ms", "end_ms", "text", "timestamps_exact", "score"}
    assert hit["session_id"] == SESSION
    assert hit["timestamps_exact"] is True
    assert hit["end_ms"] > hit["start_ms"]


def test_ask_answers_503_when_the_embedder_is_down(clean, tmp_path):
    # The corpus needs a chunk, or the search returns early without calling the embedder.
    seeding = MemoryStore(FakeEmbedder(), demo_mode=True)
    seeding.upsert_session(record(), (Chunk(0, 0, 10_000, SPOKEN),))
    seeding.close()
    app, _ = build(tmp_path, embedder=DownEmbedder())
    with TestClient(app, raise_server_exceptions=False) as client:
        response = client.post("/ask", json={"question": QUESTION}, headers=headers_for(app))
    assert response.status_code == 503
    assert response.headers["retry-after"] == "30"
    assert response.json() == {"detail": "Embedding service is unavailable"}


def test_enrichment_answers_503_when_the_embedder_is_down_and_writes_nothing(clean, tmp_path):
    seeding = MemoryStore(FakeEmbedder(), demo_mode=True)
    seeding.register_session(record())
    seeding.close()
    app, _ = build(tmp_path, embedder=DownEmbedder())
    with TestClient(app, raise_server_exceptions=False) as client:
        response = enrich(client, SESSION, {"segments": segments()})
    assert response.status_code == 503
    assert rows(clean, "chunks", SESSION) == 0


def test_ask_across_embedding_models_is_500_with_a_reindex_hint(online, tmp_path):
    app, client, store = online
    store.register_session(record())
    enrich(client, SESSION, {"segments": segments()})
    other_app, _ = build(embedder=FakeEmbedder(model="bge-m3"))
    with TestClient(other_app, raise_server_exceptions=False) as other:
        response = other.post("/ask", json={"question": QUESTION}, headers=headers_for(other_app))
    assert response.status_code == 500
    assert "re-index" in response.json()["detail"]


def test_a_lost_connection_is_503_and_the_next_request_reconnects(clean, tmp_path):
    provider = MemoryProvider(factory=lambda: MemoryStore(FakeEmbedder(), demo_mode=True))
    app = make_app(provider)
    with TestClient(app, raise_server_exceptions=False) as client:
        headers = headers_for(app)
        assert client.post("/ask", json={"question": "x"}, headers=headers).status_code == 200
        provider.get()._connection.close()
        assert client.post("/ask", json={"question": "x"}, headers=headers).status_code == 503
        assert client.post("/ask", json={"question": "x"}, headers=headers).status_code == 200


def test_no_transcript_text_or_question_reaches_the_logs(online, clean, caplog):
    """Covers the success paths and the refusal paths, where leaks usually hide."""
    caplog.set_level(logging.DEBUG)
    app, client, store = online
    headers = headers_for(app)
    store.register_session(record())
    body = {"summary": SUMMARY, "segments": segments()}
    assert enrich(client, SESSION, body).status_code == 200
    assert client.post("/ask", json={"question": QUESTION}, headers=headers).status_code == 200
    assert client.delete(f"/sessions/{SESSION}", headers=headers).status_code == 204
    assert enrich(client, SESSION, body).status_code == 409
    assert enrich(client, OTHER, body).status_code == 404

    logged = [
        " ".join((record.getMessage(), record.exc_text or "", str(record.args)))
        for record in caplog.records
    ]
    memory_lines = [line for line in logged if "Enrichment" in line or "Ask returned" in line]
    assert len(memory_lines) >= 3, "the memory endpoints must actually log, or this test proves nothing"
    for line in logged:
        for secret in (SPOKEN, SUMMARY, QUESTION, "Ľubomír", "zmluvu", "doniesol"):
            assert secret not in line, f"log line leaks {secret!r}: {line!r}"
