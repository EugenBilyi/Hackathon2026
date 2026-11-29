"""Automatic enrichment after STT: statuses, storage, API and cleanup (ADR 0044)."""
import json
import threading
import time
from pathlib import Path
from types import SimpleNamespace

import pytest
from fastapi.testclient import TestClient

from wearable_backend import enrichment
from wearable_backend.enrichment import EnrichmentConfig, FakeEnricher, build_auto_enricher, request_for
from wearable_backend.jobs import JobStore, Segment, ValidatedSession
from wearable_backend.llm.client import LlmEnricher
from wearable_backend.llm.models import Enrichment, EnrichmentRequest
from wearable_backend.main import create_app
from wearable_backend.stt import Transcript, TranscriptSegment
from test_api import SESSION, issue, session_zip

ENRICHMENT = {
    "summary": "Иван отправит документ в пятницу.",
    "action_items": [{"text": "Отправить документ", "owner": "Иван", "due_date": "в пятницу",
                      "start_ms": 0, "end_ms": 3000}],
    "topics": ["документ"],
    "suggested_actions": [],
    "products": [],
    "orders": [],
}


class SpeechToText:
    def __init__(self, text: str = "Иван отправит документ в пятницу.") -> None:
        self.text = text
        self.calls = 0

    def transcribe(self, session: ValidatedSession) -> Transcript:
        self.calls += 1
        segments = (TranscriptSegment(0, 3_000, self.text),) if self.text else ()
        return Transcript(segments, language="ru", audio_ms=3_000)


class GatedEnricher:
    """Holds enrichment until the test releases it, so the pending state can be observed."""

    model = "test"

    def __init__(self, outcome: object = None) -> None:
        self.release = threading.Event()
        self.calls: list[EnrichmentRequest] = []
        self.outcome = outcome

    def enrich(self, request: EnrichmentRequest) -> Enrichment:
        self.calls.append(request)
        assert self.release.wait(5)
        if isinstance(self.outcome, Exception):
            raise self.outcome
        return Enrichment.model_validate({k: v for k, v in ENRICHMENT.items() if k != "orders"})


def wait_for(client: TestClient, headers: dict[str, str], predicate) -> dict:
    deadline = time.monotonic() + 5
    while time.monotonic() < deadline:
        body = client.get(f"/jobs/{SESSION}", headers=headers).json()
        if predicate(body):
            return body
        time.sleep(0.01)
    raise AssertionError(f"condition not reached, last body: {body}")


def run_job(tmp_path: Path, stt: SpeechToText, enricher) -> tuple:
    app = create_app(tmp_path / "jobs.db", stt, auto_enricher=enricher)
    headers = issue(app)
    client = TestClient(app)
    client.__enter__()
    assert client.post("/jobs", content=session_zip(), headers=headers).status_code == 202
    return app, client, headers


def test_transcript_is_completed_while_enrichment_is_pending_then_enrichment_arrives(tmp_path: Path) -> None:
    enricher = GatedEnricher()
    _, client, headers = run_job(tmp_path, SpeechToText(), enricher)
    pending = wait_for(client, headers, lambda b: b["status"] == "completed")
    assert pending["result"] == "Иван отправит документ в пятницу."
    assert (pending["enrichment_status"], pending["enrichment"]) == ("pending", None)
    enricher.release.set()
    done = wait_for(client, headers, lambda b: b["enrichment_status"] != "pending")
    assert done["enrichment_status"] == "completed"
    assert done["enrichment"] == ENRICHMENT
    assert enricher.calls[0].language == "ru" and enricher.calls[0].segments[0].end_ms == 3_000
    client.__exit__(None, None, None)


def test_llm_failure_keeps_transcript_and_marks_enrichment_failed(tmp_path: Path, caplog) -> None:
    enricher = GatedEnricher(outcome=RuntimeError("PERUN down"))
    enricher.release.set()
    _, client, headers = run_job(tmp_path, SpeechToText(), enricher)
    body = wait_for(client, headers, lambda b: b.get("enrichment_status") == "failed")
    assert body["status"] == "completed" and body["result"] and body["enrichment"] is None
    assert "Иван" not in caplog.text, "transcript text must not reach the logs"
    client.__exit__(None, None, None)


def test_invalid_provider_json_marks_enrichment_failed(tmp_path: Path) -> None:
    completions = SimpleNamespace(create=lambda **_: SimpleNamespace(
        choices=[SimpleNamespace(message=SimpleNamespace(content='{"summary": ""}'))], usage=None))
    enricher = LlmEnricher(SimpleNamespace(chat=SimpleNamespace(completions=completions)), "m", "prompt")
    _, client, headers = run_job(tmp_path, SpeechToText(), enricher)
    body = wait_for(client, headers, lambda b: b.get("enrichment_status") == "failed")
    assert body["result"] == "Иван отправит документ в пятницу."
    client.__exit__(None, None, None)


def test_no_speech_is_skipped_without_calling_the_llm(tmp_path: Path) -> None:
    enricher = GatedEnricher()
    _, client, headers = run_job(tmp_path, SpeechToText(text=""), enricher)
    body = wait_for(client, headers, lambda b: b["status"] == "completed")
    assert body["enrichment_status"] == "skipped" and enricher.calls == []
    client.__exit__(None, None, None)


def test_without_provider_enrichment_is_disabled(tmp_path: Path) -> None:
    _, client, headers = run_job(tmp_path, SpeechToText(), None)
    body = wait_for(client, headers, lambda b: b["status"] == "completed")
    assert (body["enrichment_status"], body["enrichment"]) == ("disabled", None)
    client.__exit__(None, None, None)


def test_ack_deletes_transcript_and_enrichment_and_late_result_is_dropped(tmp_path: Path) -> None:
    enricher = GatedEnricher()
    app, client, headers = run_job(tmp_path, SpeechToText(), enricher)
    wait_for(client, headers, lambda b: b["status"] == "completed")
    # An old phone acknowledges without waiting; the late enrichment must not reappear.
    assert client.post(f"/jobs/{SESSION}/ack", headers=headers).status_code == 204
    enricher.release.set()
    time.sleep(0.1)
    body = client.get(f"/jobs/{SESSION}", headers=headers).json()
    assert body["result"] is None and body["enrichment"] is None and body["enrichment_status"] == "pending"
    client.__exit__(None, None, None)


def test_ack_after_enrichment_deletes_both(tmp_path: Path) -> None:
    enricher = GatedEnricher()
    enricher.release.set()
    _, client, headers = run_job(tmp_path, SpeechToText(), enricher)
    wait_for(client, headers, lambda b: b.get("enrichment_status") == "completed")
    assert client.post(f"/jobs/{SESSION}/ack", headers=headers).status_code == 204
    body = client.get(f"/jobs/{SESSION}", headers=headers).json()
    assert (body["result"], body["enrichment"], body["enrichment_status"]) == (None, None, "completed")
    client.__exit__(None, None, None)


def test_expiry_deletes_enrichment(tmp_path: Path) -> None:
    store = JobStore(tmp_path / "jobs.db", ttl_seconds=0)
    session = ValidatedSession(SESSION, False, (Segment(0, 0, 1_000, b"x"),))
    assert store.reserve(session)
    store.mark_processing(SESSION)
    store.complete(SESSION, "text", "pending")
    store.finish_enrichment(SESSION, "completed", json.dumps(ENRICHMENT))
    time.sleep(1.1)
    job = store.get(SESSION)
    assert (job.status, job.result, job.enrichment) == ("expired", None, None)


def test_enrichment_survives_restart_and_pending_becomes_failed(tmp_path: Path) -> None:
    database = tmp_path / "jobs.db"
    store = JobStore(database)
    for session_id, finished in (("11111111-1111-4111-8111-111111111111", True), (SESSION, False)):
        assert store.reserve(ValidatedSession(session_id, False, (Segment(0, 0, 1_000, b"x"),)))
        store.mark_processing(session_id)
        store.complete(session_id, "text", "pending")
        if finished:
            store.finish_enrichment(session_id, "completed", json.dumps(ENRICHMENT))
    store.close()
    reopened = JobStore(database)
    done = reopened.get("11111111-1111-4111-8111-111111111111")
    assert done.enrichment_status == "completed" and json.loads(done.enrichment) == ENRICHMENT
    assert reopened.get(SESSION).enrichment_status == "failed"


def test_completed_job_is_not_reprocessed(tmp_path: Path) -> None:
    stt, enricher = SpeechToText(), GatedEnricher()
    enricher.release.set()
    _, client, headers = run_job(tmp_path, stt, enricher)
    wait_for(client, headers, lambda b: b.get("enrichment_status") == "completed")
    assert client.post("/jobs", content=session_zip(), headers=headers).status_code == 202
    time.sleep(0.1)
    assert stt.calls == 1 and len(enricher.calls) == 1
    client.__exit__(None, None, None)


def test_config_defaults_to_off_and_validates() -> None:
    assert EnrichmentConfig.from_env({}) == EnrichmentConfig("off", 45.0)
    assert EnrichmentConfig.from_env({"WEARABLE_ENRICHMENT": "AUTO", "WEARABLE_ENRICHMENT_TIMEOUT": "20"}) == \
        EnrichmentConfig("auto", 20.0)
    with pytest.raises(ValueError):
        EnrichmentConfig.from_env({"WEARABLE_ENRICHMENT": "always"})


def test_build_auto_enricher_modes() -> None:
    assert build_auto_enricher(EnrichmentConfig("off")) is None
    assert isinstance(build_auto_enricher(EnrichmentConfig("fake")), FakeEnricher)
    # auto without a key: disabled rather than failing every job
    assert build_auto_enricher(EnrichmentConfig("auto"), env={"WEARABLE_LLM_BACKEND": "perun"}) is None
    enricher = build_auto_enricher(EnrichmentConfig("auto", 30), env={"PERUN_API_KEY": "test-key"})
    assert enricher._client.max_retries == 0 and enricher._client.timeout == 30


def test_request_drops_language_names_and_fake_summary_uses_first_sentence() -> None:
    transcript = Transcript((TranscriptSegment(0, 1_000, "Dobrý deň. Ako sa máš?"),), language="slovak")
    request = request_for(transcript)
    assert request.language is None
    assert FakeEnricher().enrich(request).summary == "Test summary: Dobrý deň."
    assert enrichment.TERMINAL == {"completed", "failed", "skipped", "disabled"}
