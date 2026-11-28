import hashlib
import io
import json
import sqlite3
import threading
import time
import zipfile
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from wearable_backend import admin
from wearable_backend.jobs import MAX_ARCHIVE_BYTES, Segment, ValidatedSession
from wearable_backend.main import create_app
from wearable_backend.stt import FasterWhisperSpeechToText

SESSION = "550e8400-e29b-41d4-a716-446655440000"
AUDIO = b"test-ogg-bytes"


def session_zip(session_id: str = SESSION) -> bytes:
    manifest = {
        "version": 1,
        "session_id": session_id,
        "incomplete": False,
        "segments": [{
            "index": 0,
            "file": "000000.ogg",
            "start_ms": 0,
            "duration_ms": 10_000,
            "sha256": hashlib.sha256(AUDIO).hexdigest(),
        }],
    }
    stream = io.BytesIO()
    with zipfile.ZipFile(stream, "w", zipfile.ZIP_STORED) as archive:
        archive.writestr("manifest.json", json.dumps(manifest))
        archive.writestr("000000.ogg", AUDIO)
    return stream.getvalue()


class GatedSpeechToText:
    """Holds each transcription until the test releases it."""

    def __init__(self) -> None:
        self.started = threading.Event()
        self.release = threading.Event()
        self.calls = 0
        self.fail = False

    def transcribe(self, session: ValidatedSession) -> str:
        self.calls += 1
        self.started.set()
        assert self.release.wait(5)
        if self.fail:
            raise RuntimeError("provider unavailable")
        return f"Transcript for {len(session.segments)} segment(s)."


def wait_for_status(client: TestClient, headers: dict[str, str], expected: str) -> dict[str, object]:
    deadline = time.monotonic() + 5
    while time.monotonic() < deadline:
        body = client.get(f"/jobs/{SESSION}", headers=headers).json()
        if body["status"] == expected:
            return body
        time.sleep(0.01)
    raise AssertionError(f"Job did not reach {expected}")


def issue(app) -> dict[str, str]:
    _, token = app.state.tokens.issue()
    return {"Authorization": f"Bearer {token}"}


def test_health_returns_ok(tmp_path: Path) -> None:
    with TestClient(create_app(tmp_path / "jobs.db")) as client:
        assert client.get("/health").json() == {"status": "ok"}


def test_job_moves_through_queued_processing_and_completed(tmp_path: Path) -> None:
    stt = GatedSpeechToText()
    app = create_app(tmp_path / "jobs.db", stt)
    headers = issue(app)
    with TestClient(app) as client:
        response = client.post("/jobs", content=session_zip(), headers=headers)
        assert response.status_code == 202
        assert response.json()["job_id"] == SESSION
        assert stt.started.wait(5)
        assert client.get(f"/jobs/{SESSION}", headers=headers).json()["status"] == "processing"
        assert client.post(f"/jobs/{SESSION}/ack", headers=headers).status_code == 404
        stt.release.set()
        body = wait_for_status(client, headers, "completed")
        assert body["result"] == "Transcript for 1 segment(s)."


def test_repeated_upload_does_not_create_second_result(tmp_path: Path) -> None:
    stt = GatedSpeechToText()
    stt.release.set()
    app = create_app(tmp_path / "jobs.db", stt)
    headers = issue(app)
    with TestClient(app) as client:
        assert client.post("/jobs", content=session_zip(), headers=headers).status_code == 202
        wait_for_status(client, headers, "completed")
        assert client.post("/jobs", content=session_zip(), headers=headers).status_code == 202
        assert stt.calls == 1


def test_provider_failure_is_not_a_transcript_and_allows_retry(tmp_path: Path, caplog: pytest.LogCaptureFixture) -> None:
    stt = GatedSpeechToText()
    stt.fail = True
    stt.release.set()
    app = create_app(tmp_path / "jobs.db", stt)
    headers = issue(app)
    with TestClient(app) as client:
        client.post("/jobs", content=session_zip(), headers=headers)
        assert wait_for_status(client, headers, "failed")["result"] is None
        assert "provider unavailable" in caplog.text
        stt.fail = False
        client.post("/jobs", content=session_zip(), headers=headers)
        assert wait_for_status(client, headers, "completed")["result"] == "Transcript for 1 segment(s)."


def test_scenario_21_phone_restart_finds_same_job(tmp_path: Path) -> None:
    app = create_app(tmp_path / "jobs.db")
    headers = issue(app)
    with TestClient(app) as client:
        job_id = client.post("/jobs", content=session_zip(), headers=headers).json()["job_id"]
        # The phone keeps only the session id across its own restart.
        assert wait_for_status(client, headers, "completed")["job_id"] == job_id


def test_scenario_22_and_32_restart_interrupts_processing_but_keeps_completed(tmp_path: Path) -> None:
    database = tmp_path / "jobs.db"
    other = "6ba7b810-9dad-11d1-80b4-00c04fd430c8"
    stt = GatedSpeechToText()
    first = create_app(database, stt)
    headers = issue(first)
    with TestClient(first) as client:
        client.post("/jobs", content=session_zip(other), headers=headers)
        stt.release.set()
        deadline = time.monotonic() + 5
        while client.get(f"/jobs/{other}", headers=headers).json()["status"] != "completed":
            assert time.monotonic() < deadline
            time.sleep(0.01)
        stt.release.clear()
        stt.started.clear()
        client.post("/jobs", content=session_zip(), headers=headers)
        assert stt.started.wait(5)
        # Simulate a crash: reopen the database while the job is still processing.
        restarted = create_app(database)
        stt.release.set()
    with TestClient(restarted) as client:
        assert client.get(f"/jobs/{SESSION}", headers=headers).json()["status"] == "interrupted"
        assert client.get(f"/jobs/{other}", headers=headers).json()["result"] == "Transcript for 1 segment(s)."
        assert client.post("/jobs", content=session_zip(), headers=headers).status_code == 202
        assert wait_for_status(client, headers, "completed")["result"] == "Test transcript for 1 segment(s)."
    for path in tmp_path.iterdir():
        assert AUDIO not in path.read_bytes()


def test_scenario_23_ack_deletes_text_and_unclaimed_result_expires(tmp_path: Path) -> None:
    app = create_app(tmp_path / "jobs.db", ttl_seconds=0)
    headers = issue(app)
    with TestClient(app) as client:
        client.post("/jobs", content=session_zip(), headers=headers)
        assert wait_for_status(client, headers, "expired")["result"] is None
    app = create_app(tmp_path / "jobs.db")
    with TestClient(app) as client:
        assert client.post("/jobs", content=session_zip(), headers=headers).status_code == 202
        assert wait_for_status(client, headers, "completed")["result"]
        assert client.post(f"/jobs/{SESSION}/ack", headers=headers).status_code == 204
        assert client.get(f"/jobs/{SESSION}", headers=headers).json()["result"] is None
    with sqlite3.connect(tmp_path / "jobs.db") as connection:
        assert connection.execute("SELECT result FROM jobs").fetchall() == [(None,)]


def test_scenario_24_missing_or_revoked_token_is_rejected_and_new_token_works(tmp_path: Path) -> None:
    app = create_app(tmp_path / "jobs.db")
    token_id, token = app.state.tokens.issue()
    old = {"Authorization": f"Bearer {token}"}
    with TestClient(app) as client:
        assert client.post("/jobs", content=session_zip()).status_code == 401
        assert client.post("/jobs", content=session_zip(), headers={"Authorization": "Bearer wrong"}).status_code == 401
        assert client.post("/jobs", content=session_zip(), headers=old).status_code == 202
        wait_for_status(client, old, "completed")
        assert app.state.tokens.revoke(token_id)
        assert client.get(f"/jobs/{SESSION}", headers=old).status_code == 401
        assert client.post(f"/jobs/{SESSION}/ack", headers=old).status_code == 401
        new = issue(app)
        assert client.get(f"/jobs/{SESSION}", headers=new).json()["status"] == "completed"
        assert client.post(f"/jobs/{SESSION}/ack", headers=new).status_code == 204


def test_scenario_25_admin_issue_stores_only_hash(tmp_path: Path, capsys: pytest.CaptureFixture[str]) -> None:
    database = tmp_path / "jobs.db"
    assert admin.main(["--database", str(database), "issue", "--server", "https://example.com"]) == 0
    output = capsys.readouterr().out
    assert "Token #1 issued" in output
    with sqlite3.connect(database) as connection:
        stored = connection.execute("SELECT hash FROM tokens").fetchone()[0]
    assert len(stored) == 64 and stored not in output
    assert admin.main(["--database", str(database), "revoke", "1"]) == 0
    assert admin.main(["--database", str(database), "revoke", "1"]) == 1
    assert admin.main(["--database", str(database), "list"]) == 0
    assert "revoked" in capsys.readouterr().out


def test_admin_rejects_non_https_server(tmp_path: Path) -> None:
    with pytest.raises(SystemExit):
        admin.main(["--database", str(tmp_path / "jobs.db"), "issue", "--server", "http://example.com"])


def test_scenario_38_lost_204_is_retried_without_reprocessing(tmp_path: Path) -> None:
    stt = GatedSpeechToText()
    stt.release.set()
    app = create_app(tmp_path / "jobs.db", stt)
    headers = issue(app)
    with TestClient(app) as client:
        client.post("/jobs", content=session_zip(), headers=headers)
        wait_for_status(client, headers, "completed")
        assert client.post(f"/jobs/{SESSION}/ack", headers=headers).status_code == 204
        assert client.post(f"/jobs/{SESSION}/ack", headers=headers).status_code == 204
        assert stt.calls == 1


def test_faster_whisper_adapter_merges_per_segment_transcripts(monkeypatch: pytest.MonkeyPatch) -> None:
    class FakeModel:
        def __init__(self, *args, **kwargs) -> None:
            self.calls = []

        def transcribe(self, audio_path: str, *args, **kwargs):
            self.calls.append(audio_path)
            return [{"text": f"segment:{audio_path}", "start": 0.0, "end": 1.0}]

    def fake_run(*args, **kwargs):
        return type("Completed", (), {"returncode": 0, "stdout": b"wav-bytes", "stderr": b""})()

    monkeypatch.setattr("subprocess.run", fake_run)

    session = ValidatedSession(
        session_id=SESSION,
        incomplete=False,
        segments=(
            Segment(index=0, start_ms=0, duration_ms=10_000, audio=b"first"),
            Segment(index=1, start_ms=10_000, duration_ms=10_000, audio=b"second"),
        ),
    )

    adapter = FasterWhisperSpeechToText(
        model_size="tiny",
        device="cpu",
        model_factory=lambda *a, **k: FakeModel(),
        temp_dir=None,
    )
    assert adapter.transcribe(session) == "segment:/tmp/segment-000000.wav segment:/tmp/segment-000001.wav"


def test_faster_whisper_converts_ogg_to_wav_before_transcribing(monkeypatch: pytest.MonkeyPatch) -> None:
    calls: list[str] = []

    class FakeModel:
        def transcribe(self, audio_path: str, *args, **kwargs):
            calls.append(audio_path)
            return [{"text": "converted text", "start": 0.0, "end": 1.0}]

    def fake_run(*args, **kwargs):
        calls.append("ffmpeg")
        return type("Completed", (), {"returncode": 0, "stdout": b"wav-bytes", "stderr": b""})()

    monkeypatch.setattr("subprocess.run", fake_run)
    session = ValidatedSession(
        session_id=SESSION,
        incomplete=False,
        segments=(Segment(index=0, start_ms=0, duration_ms=10_000, audio=b"not-real-ogg-blob"),),
    )
    adapter = FasterWhisperSpeechToText(
        model_size="tiny",
        device="cpu",
        model_factory=lambda *a, **k: FakeModel(),
        temp_dir=None,
    )

    assert adapter.transcribe(session) == "converted text"
    assert "ffmpeg" in calls


def test_unknown_job_returns_404(tmp_path: Path) -> None:
    app = create_app(tmp_path / "jobs.db")
    headers = issue(app)
    with TestClient(app) as client:
        assert client.get(f"/jobs/{SESSION}", headers=headers).status_code == 404
        assert client.post(f"/jobs/{SESSION}/ack", headers=headers).status_code == 404


def test_rejects_bad_archive_before_job_creation(tmp_path: Path) -> None:
    app = create_app(tmp_path / "jobs.db")
    headers = issue(app)
    with TestClient(app) as client:
        assert client.post("/jobs", content=b"not a zip", headers=headers).status_code == 400
        assert client.get(f"/jobs/{SESSION}", headers=headers).status_code == 404


def test_rejects_oversized_upload_before_zip_parsing(tmp_path: Path) -> None:
    app = create_app(tmp_path / "jobs.db")
    headers = issue(app)
    with TestClient(app) as client:
        response = client.post("/jobs", content=b"x" * (MAX_ARCHIVE_BYTES + 1), headers=headers)
        assert response.status_code == 413
