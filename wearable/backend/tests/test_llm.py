import json
from pathlib import Path
from types import SimpleNamespace

import pytest
from fastapi.testclient import TestClient

from wearable_backend.llm import bench
from wearable_backend.llm.client import LlmEnricher, LlmError, LlmResponseError, load_prompt
from wearable_backend.llm.config import LlmConfigurationError, LlmSettings
from wearable_backend.llm.models import Enrichment, EnrichmentRequest
from wearable_backend.main import create_app
from wearable_backend.stt import Transcript, TranscriptSegment

ENRICHMENT = {
    "summary": "Иван отправит документ в пятницу.",
    "action_items": [{
        "text": "Отправить документ",
        "owner": "Иван",
        "due_date": "в пятницу",
        "start_ms": 0,
        "end_ms": 3000,
    }],
    "topics": ["документ"],
}


class FakeCompletions:
    def __init__(self, content: str) -> None:
        self.content = content
        self.calls: list[dict[str, object]] = []

    def create(self, **kwargs: object):
        self.calls.append(kwargs)
        message = SimpleNamespace(content=self.content)
        usage = SimpleNamespace(prompt_tokens=120, completion_tokens=40)
        return SimpleNamespace(choices=[SimpleNamespace(message=message)], usage=usage)


def make_enricher(content: str, reasoning_effort: str | None = "low") -> tuple[LlmEnricher, FakeCompletions]:
    completions = FakeCompletions(content)
    client = SimpleNamespace(chat=SimpleNamespace(completions=completions))
    return LlmEnricher(client, "deepseek-v4.1-flash", "Versioned system prompt", reasoning_effort), completions


def post_enrich(app, body: dict[str, object]):
    _, token = app.state.tokens.issue()
    with TestClient(app) as client:
        return client.post("/enrich", headers={"Authorization": f"Bearer {token}"}, json=body)


def test_enricher_sends_timed_segments_once_and_validates_response() -> None:
    enricher, completions = make_enricher(json.dumps(ENRICHMENT))

    result, usage = enricher.enrich_with_usage(EnrichmentRequest(
        transcript="Иван отправит документ в пятницу.",
        segments=[{"start_ms": 0, "end_ms": 3000, "text": "Иван отправит документ в пятницу."}],
        language="ru",
    ))

    assert result == Enrichment.model_validate(ENRICHMENT)
    assert (usage.prompt_tokens, usage.completion_tokens) == (120, 40)
    call = completions.calls[0]
    assert call["model"] == "deepseek-v4.1-flash"
    assert call["reasoning_effort"] == "low"
    assert call["messages"][0] == {"role": "system", "content": "Versioned system prompt"}
    user = call["messages"][1]["content"]
    assert "Language: ru" in user
    assert user.count("Иван отправит документ") == 1
    assert "[0-3000] Иван отправит документ в пятницу." in user
    assert call["response_format"]["json_schema"]["strict"] is True


def test_local_fallback_omits_reasoning_effort_and_accepts_fenced_json() -> None:
    enricher, completions = make_enricher(f"```json\n{json.dumps(ENRICHMENT)}\n```", reasoning_effort=None)

    assert enricher.enrich(EnrichmentRequest(transcript="Текст встречи")).summary == ENRICHMENT["summary"]
    assert "reasoning_effort" not in completions.calls[0]
    assert "Transcript (no segment times):\nТекст встречи" in completions.calls[0]["messages"][1]["content"]


def test_enricher_rejects_invalid_json() -> None:
    enricher, _ = make_enricher('{"summary": "missing fields"}')

    with pytest.raises(LlmResponseError):
        enricher.enrich(EnrichmentRequest(transcript="Текст встречи"))


def test_settings_select_perun_or_local_provider() -> None:
    perun = LlmSettings.from_env({"PERUN_API_KEY": "test-key"})
    assert (perun.provider, perun.model, perun.reasoning_effort) == ("perun", "deepseek-v4.1-flash", "low")
    assert perun.base_url == "https://api.telit-hackathon2026.com/v1"

    local = LlmSettings.from_env({"WEARABLE_LLM_BACKEND": "local", "LOCAL_LLM_MODEL": "llama3.1:8b"})
    assert (local.provider, local.model, local.reasoning_effort) == ("local", "llama3.1:8b", None)
    assert local.base_url == "http://127.0.0.1:11434/v1"

    with pytest.raises(LlmConfigurationError, match="PERUN_API_KEY"):
        LlmSettings.from_env({})
    with pytest.raises(LlmConfigurationError, match="Unknown"):
        LlmSettings.from_env({"WEARABLE_LLM_BACKEND": "openai"})
    with pytest.raises(LlmConfigurationError, match="loopback"):
        LlmSettings.from_env({"WEARABLE_LLM_BACKEND": "local", "LOCAL_LLM_BASE_URL": "http://10.0.0.5:11434/v1"})


def test_request_from_stt_transcript_keeps_timeline_and_language() -> None:
    transcript = Transcript(
        (TranscriptSegment(0, 4_000, "Олег отправит отчёт"), TranscriptSegment(15_000, 15_000, "Да.")),
        gaps_ms=(4_000,),
        language="ru",
    )

    request = EnrichmentRequest.from_transcript(transcript)

    assert request.transcript == "Олег отправит отчёт [gap] Да."
    assert [(s.start_ms, s.end_ms) for s in request.segments] == [(0, 4_000), (15_000, 15_000)]
    assert request.language == "ru"
    assert request.gaps_ms == [4_000]


def test_gap_is_rendered_between_segments() -> None:
    enricher, completions = make_enricher(json.dumps(ENRICHMENT))

    enricher.enrich(EnrichmentRequest(
        transcript="Олег отправит отчёт [gap] до понедельника нужно согласовать бюджет.",
        segments=[
            {"start_ms": 0, "end_ms": 4000, "text": "Олег отправит отчёт"},
            {"start_ms": 15000, "end_ms": 20000, "text": "до понедельника нужно согласовать бюджет."},
        ],
        gaps_ms=[4000],
    ))

    user = completions.calls[0]["messages"][1]["content"]
    assert "[0-4000] Олег отправит отчёт\n[gap]\n[15000-20000] до понедельника" in user


def test_packaged_prompt_is_multilingual() -> None:
    prompt = load_prompt()
    assert "[gap]" in prompt and "Slovak" in prompt


def test_prompt_keeps_concrete_actions_without_an_assigned_owner() -> None:
    prompt = load_prompt()

    assert "even when no owner is assigned" in prompt
    assert "set owner to null instead of omitting the task" in prompt
    assert "Do not turn a completed decision, schedule change or event" in prompt
    assert "A date is a due_date only when it is a deadline for a concrete next step." in prompt
    assert 'preserve prepositions such as "on Friday" instead of shortening them to "Friday"' in prompt


def test_endpoint_returns_enrichment(tmp_path: Path) -> None:
    enricher, _ = make_enricher('{"summary":"Резюме","action_items":[],"topics":["проект"]}')

    response = post_enrich(create_app(tmp_path / "jobs.db", enricher=enricher), {"transcript": "Текст встречи"})

    assert response.status_code == 200
    assert response.json()["summary"] == "Резюме"


def test_endpoint_returns_503_for_missing_configuration(tmp_path: Path) -> None:
    class UnconfiguredProvider:
        model = "test-model"

        def enrich(self, request: EnrichmentRequest):
            raise LlmConfigurationError("PERUN_API_KEY is required")

    response = post_enrich(create_app(tmp_path / "jobs.db", enricher=UnconfiguredProvider()), {"transcript": "Текст"})

    assert response.status_code == 503
    assert response.json() == {"detail": "PERUN_API_KEY is required"}


@pytest.mark.parametrize(
    ("api_key", "timeout", "detail"),
    [
        ("", "300", "PERUN_API_KEY is required"),
        ("test-key", "invalid", "PERUN_TIMEOUT_SECONDS must be a number"),
        ("test-key", "0", "PERUN_TIMEOUT_SECONDS must be positive"),
    ],
)
def test_endpoint_returns_503_for_invalid_environment_configuration(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    api_key: str,
    timeout: str,
    detail: str,
) -> None:
    # Exercise the real env loader without a developer's backend/.env (it may select `local`).
    monkeypatch.setattr("wearable_backend.llm.config.load_backend_dotenv", lambda: None)
    monkeypatch.setenv("WEARABLE_LLM_BACKEND", "perun")
    monkeypatch.setenv("PERUN_API_KEY", api_key)
    monkeypatch.setenv("PERUN_TIMEOUT_SECONDS", timeout)

    response = post_enrich(create_app(tmp_path / "jobs.db"), {"transcript": "Текст встречи"})

    assert response.status_code == 503
    assert response.json() == {"detail": detail}


def test_endpoint_returns_502_for_provider_failure(tmp_path: Path) -> None:
    class FailingProvider:
        model = "test-model"

        def enrich(self, request: EnrichmentRequest):
            raise LlmError("provider unavailable")

    response = post_enrich(create_app(tmp_path / "jobs.db", enricher=FailingProvider()), {"transcript": "Текст"})

    assert response.status_code == 502
    assert response.json() == {"detail": "LLM enrichment failed"}


def test_endpoint_returns_502_for_invalid_provider_json(tmp_path: Path) -> None:
    enricher, _ = make_enricher('{"summary":"missing fields"}')

    response = post_enrich(
        create_app(tmp_path / "jobs.db", enricher=enricher),
        {"transcript": "Текст встречи"},
    )

    assert response.status_code == 502
    assert response.json() == {"detail": "LLM enrichment failed"}


def test_endpoint_rejects_reversed_segment_times(tmp_path: Path) -> None:
    enricher, completions = make_enricher(json.dumps(ENRICHMENT))
    body = {"transcript": "x", "segments": [{"start_ms": 5000, "end_ms": 1000, "text": "x"}]}

    response = post_enrich(create_app(tmp_path / "jobs.db", enricher=enricher), body)

    assert response.status_code == 422
    assert completions.calls == []


def test_bench_prints_results_for_json_and_text_inputs(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str],
) -> None:
    enricher, _ = make_enricher(json.dumps(ENRICHMENT))
    monkeypatch.setattr(LlmEnricher, "from_settings", classmethod(lambda cls, settings: enricher))
    # Keep a developer's real backend/.env out of the test process.
    monkeypatch.setattr(bench, "load_backend_dotenv", lambda: None)
    monkeypatch.setenv("WEARABLE_LLM_BACKEND", "perun")
    monkeypatch.setenv("PERUN_API_KEY", "test-key")
    request = tmp_path / "meeting.json"
    request.write_text(json.dumps({"transcript": "Иван отправит документ.", "language": "ru"}), encoding="utf-8")
    note = tmp_path / "note.txt"
    note.write_text("Иван отправит документ.", encoding="utf-8")

    assert bench.main([str(request), str(note)]) == 0

    output = capsys.readouterr().out
    assert "meeting.json: " in output and "120 prompt + 40 completion tokens" in output
    assert "total: 2 ok, 0 failed" in output
