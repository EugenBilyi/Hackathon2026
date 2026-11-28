import json
from types import SimpleNamespace

import pytest
from fastapi.testclient import TestClient

from wearable_backend.llm.client import PerunEnricher, PerunError, PerunResponseError
from wearable_backend.llm.config import LlmConfigurationError
from wearable_backend.llm.models import Enrichment, EnrichmentRequest
from wearable_backend.main import create_app


class FakeCompletions:
    def __init__(self, content: str) -> None:
        self.content = content
        self.calls: list[dict[str, object]] = []

    def create(self, **kwargs: object):
        self.calls.append(kwargs)
        message = SimpleNamespace(content=self.content)
        return SimpleNamespace(choices=[SimpleNamespace(message=message)])


def make_enricher(content: str) -> tuple[PerunEnricher, FakeCompletions]:
    completions = FakeCompletions(content)
    client = SimpleNamespace(chat=SimpleNamespace(completions=completions))
    return PerunEnricher(client, "deepseek-v4.1-flash", "Versioned system prompt"), completions


def test_enricher_requests_schema_and_validates_response() -> None:
    expected = {
        "summary": "Иван отправит документ в пятницу.",
        "action_items": [{
            "text": "Отправить документ",
            "owner": "Иван",
            "due_date": "2026-12-04",
            "start_ms": 0,
            "end_ms": 3000,
        }],
        "topics": ["документ"],
    }
    enricher, completions = make_enricher(json.dumps(expected))

    result = enricher.enrich(EnrichmentRequest(
        transcript="Иван отправит документ в пятницу.",
        segments=[{"start_ms": 0, "end_ms": 3000, "text": "Иван отправит документ в пятницу."}],
    ))

    assert result == Enrichment.model_validate(expected)
    call = completions.calls[0]
    assert call["model"] == "deepseek-v4.1-flash"
    assert call["reasoning_effort"] == "low"
    assert call["messages"][0] == {"role": "system", "content": "Versioned system prompt"}
    assert "Иван отправит" in call["messages"][1]["content"]
    assert call["response_format"]["json_schema"]["strict"] is True


def test_enricher_rejects_invalid_perun_json() -> None:
    enricher, _ = make_enricher('{"summary": "missing fields"}')

    with pytest.raises(PerunResponseError):
        enricher.enrich(EnrichmentRequest(transcript="Текст встречи"))


def test_llm_endpoint_uses_injected_provider(tmp_path) -> None:
    enricher, _ = make_enricher(
        '{"summary":"Резюме","action_items":[],"topics":["проект"]}',
    )
    app = create_app(tmp_path / "jobs.db", enricher=enricher)
    _, token = app.state.tokens.issue()

    with TestClient(app) as client:
        response = client.post(
            "/enrich",
            headers={"Authorization": f"Bearer {token}"},
            json={"transcript": "Текст встречи"},
        )

    assert response.status_code == 200
    assert response.json()["summary"] == "Резюме"


def test_llm_endpoint_returns_503_for_missing_configuration(tmp_path) -> None:
    class UnconfiguredProvider:
        model = "test-model"

        def enrich(self, request: EnrichmentRequest):
            raise LlmConfigurationError("PERUN_API_KEY is required")

    app = create_app(tmp_path / "jobs.db", enricher=UnconfiguredProvider())
    _, token = app.state.tokens.issue()

    with TestClient(app) as client:
        response = client.post(
            "/enrich",
            headers={"Authorization": f"Bearer {token}"},
            json={"transcript": "Текст встречи"},
        )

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
def test_llm_endpoint_returns_503_for_invalid_environment_configuration(
    tmp_path, monkeypatch: pytest.MonkeyPatch, api_key: str, timeout: str, detail: str,
) -> None:
    monkeypatch.setenv("PERUN_API_KEY", api_key)
    monkeypatch.setenv("PERUN_TIMEOUT_SECONDS", timeout)
    app = create_app(tmp_path / "jobs.db")
    _, token = app.state.tokens.issue()

    with TestClient(app) as client:
        response = client.post(
            "/enrich",
            headers={"Authorization": f"Bearer {token}"},
            json={"transcript": "Текст встречи"},
        )

    assert response.status_code == 503
    assert response.json() == {"detail": detail}


def test_llm_endpoint_returns_502_for_provider_failure(tmp_path) -> None:
    class FailingProvider:
        model = "test-model"

        def enrich(self, request: EnrichmentRequest):
            raise PerunError("provider unavailable")

    app = create_app(tmp_path / "jobs.db", enricher=FailingProvider())
    _, token = app.state.tokens.issue()

    with TestClient(app) as client:
        response = client.post(
            "/enrich",
            headers={"Authorization": f"Bearer {token}"},
            json={"transcript": "Текст встречи"},
        )

    assert response.status_code == 502
    assert response.json() == {"detail": "PERUN enrichment failed"}
