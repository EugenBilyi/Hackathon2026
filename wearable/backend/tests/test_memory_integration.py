"""Integration between the backend and the separate session memory package (ADR 0041).

Covers what only the backend can test: real token auth on the memory endpoints,
the MVP running without memory, and step 8, where a completed job is indexed.
The memory package's own behaviour is tested in wearable/memory/tests.
"""

from __future__ import annotations

import hashlib
import io
import json
import os
import time
import zipfile
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from wearable_backend import memory_link
from wearable_backend.main import create_app
from wearable_backend.stt import FakeSpeechToText, Transcript, TranscriptSegment


class TimedSpeechToText:
    """Returns two timed segments and the phone's language, as the real STT does."""

    def transcribe(self, session):
        return Transcript(
            (
                TranscriptSegment(0, 4_000, "Ľubomír Škoda doniesol zmluvu"),
                TranscriptSegment(4_000, 9_500, "na 4500 eur a splatnosť je v piatok"),
            ),
            language=session.language,
            audio_ms=20_000,
        )

pytestmark = pytest.mark.skipif(
    not memory_link.AVAILABLE, reason="wearable-memory is not installed (pip install -e ../memory)",
)

SESSION = "99999999-9999-4999-8999-999999999999"


def session_zip(session_id: str = SESSION, segments: int = 2, incomplete: bool = False) -> bytes:
    audio = [f"segment-{index}".encode() for index in range(segments)]
    manifest = {
        "version": 1,
        "session_id": session_id,
        "incomplete": incomplete,
        "segments": [
            {
                "index": index,
                "file": f"{index:06d}.ogg",
                "start_ms": index * 10_000,
                "duration_ms": 10_000,
                "sha256": hashlib.sha256(audio[index]).hexdigest(),
            }
            for index in range(segments)
        ],
    }
    stream = io.BytesIO()
    with zipfile.ZipFile(stream, "w", zipfile.ZIP_STORED) as archive:
        archive.writestr("manifest.json", json.dumps(manifest))
        for index, data in enumerate(audio):
            archive.writestr(f"{index:06d}.ogg", data)
    return stream.getvalue()


def headers_for(app) -> dict[str, str]:
    _, token = app.state.tokens.issue()
    return {"Authorization": f"Bearer {token}"}


def wait_until(predicate, timeout: float = 5.0):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        value = predicate()
        if value:
            return value
        time.sleep(0.02)
    raise AssertionError("condition not reached in time")


def completed(client: TestClient, headers: dict[str, str], session_id: str = SESSION) -> dict:
    def check():
        body = client.get(f"/jobs/{session_id}", headers=headers).json()
        return body if body.get("status") == "completed" else None

    return wait_until(check)


class Unavailable:
    """A provider whose database is not configured."""

    def get(self):
        from wearable_memory.api import MemoryUnavailable

        raise MemoryUnavailable("not configured")

    def reset(self):
        pass

    def close(self):
        pass


class Exploding(Unavailable):
    """A provider that fails in an unexpected way, to prove the job survives it."""

    def get(self):
        raise RuntimeError("Ľubomír Škoda doniesol zmluvu")


# --- without a database -----------------------------------------------------------


def test_memory_endpoints_use_the_backend_token(tmp_path: Path):
    app = create_app(tmp_path / "jobs.db", stt=FakeSpeechToText(), memory=Unavailable())
    with TestClient(app) as client:
        assert client.post("/ask", json={"question": "x"}).status_code == 401
        token_id, token = app.state.tokens.issue()
        headers = {"Authorization": f"Bearer {token}"}
        assert client.post("/ask", json={"question": "x"}, headers=headers).status_code == 503
        app.state.tokens.revoke(token_id)
        assert client.post("/ask", json={"question": "x"}, headers=headers).status_code == 401
        assert client.delete(f"/sessions/{SESSION}", headers=headers).status_code == 401


def test_the_mvp_runs_without_the_memory_package(tmp_path: Path, monkeypatch):
    monkeypatch.setattr(memory_link, "default_provider", lambda: None)
    app = create_app(tmp_path / "jobs.db", stt=FakeSpeechToText())
    with TestClient(app) as client:
        headers = headers_for(app)
        assert client.post("/ask", json={"question": "x"}, headers=headers).status_code == 404
        assert client.post("/jobs", content=session_zip(), headers=headers).status_code == 202
        assert completed(client, headers)["result"]


def test_unconfigured_memory_does_not_touch_the_job(tmp_path: Path):
    app = create_app(tmp_path / "jobs.db", stt=FakeSpeechToText(), memory=Unavailable())
    with TestClient(app) as client:
        headers = headers_for(app)
        client.post("/jobs", content=session_zip(), headers=headers)
        assert completed(client, headers)["result"]


def test_a_failing_memory_hook_never_fails_the_job_or_leaks_text(tmp_path: Path, caplog):
    app = create_app(tmp_path / "jobs.db", stt=FakeSpeechToText(), memory=Exploding())
    with TestClient(app) as client:
        headers = headers_for(app)
        client.post("/jobs", content=session_zip(), headers=headers)
        assert completed(client, headers)["result"]
        wait_until(lambda: any("hook failed" in record.getMessage() for record in caplog.records))
    for record in caplog.records:
        assert "Ľubomír" not in record.getMessage()
        assert "Ľubomír" not in (record.exc_text or "")


# --- step 8, against the database ---------------------------------------------------


@pytest.fixture
def database():
    if not os.environ.get("WEARABLE_MEMORY_DSN"):
        pytest.skip("WEARABLE_MEMORY_DSN is not set; see wearable/memory/README.md")
    from wearable_memory.database import MemoryNotConfigured, connect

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


def live_app(tmp_path: Path, demo_mode: bool = True, stt=None):
    from wearable_memory.api import MemoryProvider
    from wearable_memory.embeddings import FakeEmbedder
    from wearable_memory.store import MemoryStore

    provider = MemoryProvider(factory=lambda: MemoryStore(FakeEmbedder(), demo_mode=demo_mode))
    return create_app(tmp_path / "jobs.db", stt=stt or FakeSpeechToText(), memory=provider)


def row(database, session_id: str = SESSION):
    with database.cursor() as cursor:
        cursor.execute(
            "SELECT incomplete, timestamps_exact, is_test_data, duration_ms, summary, language "
            "FROM sessions WHERE session_id = %s",
            (session_id,),
        )
        value = cursor.fetchone()
    database.rollback()
    return value


def chunks(database, session_id: str = SESSION) -> int:
    with database.cursor() as cursor:
        cursor.execute("SELECT count(*) FROM chunks WHERE session_id = %s", (session_id,))
        value = int(cursor.fetchone()[0])
    database.rollback()
    return value


def test_a_completed_job_is_registered_and_searchable(database, tmp_path: Path):
    app = live_app(tmp_path)
    with TestClient(app) as client:
        headers = headers_for(app)
        assert client.post("/jobs", content=session_zip(incomplete=True), headers=headers).status_code == 202
        completed(client, headers)
        incomplete, exact, test_data, duration, summary, _ = wait_until(lambda: row(database))
        assert incomplete is True, "the manifest's flag reaches memory"
        assert exact is True, "STT reports timed segments, so memory can cite them"
        assert test_data is True
        assert duration == 20_000
        assert summary is None
        assert chunks(database) > 0
        hits = client.post("/ask", json={"question": "transcript"}, headers=headers).json()
        assert hits["found"] is True
        assert hits["hits"][0]["session_id"] == SESSION
        assert hits["hits"][0]["timestamps_exact"] is True


CALLBACK_SECRET = "integration-callback-secret"


def signed_enrichment(client: TestClient, session_id: str, body: dict, extra_headers=None):
    """Signs the callback as n8n does, with the secret the backend reads from its environment."""
    from wearable_memory.signing import sign

    raw = json.dumps(body).encode("utf-8")
    stamp = str(int(time.time()))
    headers = {
        "Content-Type": "application/json",
        "X-Wearable-Timestamp": stamp,
        "X-Wearable-Signature": sign(CALLBACK_SECRET, stamp, raw),
        **(extra_headers or {}),
    }
    return client.post(f"/jobs/{session_id}/enrichment", content=raw, headers=headers)


def test_enrichment_after_completion_now_succeeds_and_keeps_the_chunks(database, tmp_path: Path, monkeypatch):
    """The loop the earlier steps could not close: completion registers, n8n enriches."""
    monkeypatch.setenv("WEARABLE_MEMORY_CALLBACK_SECRET", CALLBACK_SECRET)
    app = live_app(tmp_path)
    with TestClient(app) as client:
        headers = headers_for(app)
        client.post("/jobs", content=session_zip(), headers=headers)
        completed(client, headers)
        wait_until(lambda: chunks(database))
        before = chunks(database)
        response = signed_enrichment(client, SESSION, {"summary": "Short test session"})
        assert response.status_code == 200
        assert response.json()["chunks"] == before
        assert row(database)[4] == "Short test session"


def test_the_phone_token_cannot_post_enrichment_through_the_backend(tmp_path: Path, monkeypatch):
    """The n8n README forbids the phone token as a server secret; the backend enforces it."""
    monkeypatch.setenv("WEARABLE_MEMORY_CALLBACK_SECRET", CALLBACK_SECRET)
    app = create_app(tmp_path / "jobs.db", stt=FakeSpeechToText(), memory=Unavailable())
    with TestClient(app) as client:
        headers = headers_for(app)
        assert client.post(f"/jobs/{SESSION}/enrichment", json={"summary": "x"}, headers=headers).status_code == 401
        # A valid signature gets through to memory, which is unavailable here.
        assert signed_enrichment(client, SESSION, {"summary": "x"}).status_code == 503


def test_outside_demo_mode_the_job_completes_and_nothing_is_indexed(database, tmp_path: Path):
    app = live_app(tmp_path, demo_mode=False)
    with TestClient(app) as client:
        headers = headers_for(app)
        client.post("/jobs", content=session_zip(), headers=headers)
        assert completed(client, headers)["result"]
    # Leaving the client waits for the worker, so the hook has finished by now.
    assert row(database) is None


def test_a_session_deleted_before_its_job_completes_stays_deleted(database, tmp_path: Path):
    app = live_app(tmp_path)
    with TestClient(app) as client:
        headers = headers_for(app)
        assert client.delete(f"/sessions/{SESSION}", headers=headers).status_code == 204
        client.post("/jobs", content=session_zip(), headers=headers)
        assert completed(client, headers)["result"]
    assert row(database) is None
    assert chunks(database) == 0


def test_stt_timings_and_the_phone_language_reach_memory(database, tmp_path: Path):
    app = live_app(tmp_path, stt=TimedSpeechToText())
    with TestClient(app) as client:
        headers = {**headers_for(app), "X-Speech-Language": "sk"}
        assert client.post("/jobs", content=session_zip(), headers=headers).status_code == 202
        completed(client, headers)
        assert wait_until(lambda: row(database))[5] == "sk"
        hit = client.post("/ask", json={"question": "Lubomir Skoda"}, headers=headers).json()["hits"][0]
    assert (hit["start_ms"], hit["end_ms"]) == (0, 9_500), "chunk bounds come from STT, not the manifest"
    assert hit["timestamps_exact"] is True
