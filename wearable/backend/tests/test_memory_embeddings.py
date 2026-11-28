from __future__ import annotations

import json
import math

import pytest

from wearable_backend.memory.database import EMBEDDING_DIMENSIONS
from wearable_backend.memory.embeddings import (
    API_KEY_VARIABLE,
    BACKEND_VARIABLE,
    DEFAULT_MODEL,
    FAKE_MODEL,
    MODEL_VARIABLE,
    URL_VARIABLE,
    EmbeddingError,
    EmbeddingModelMismatch,
    FakeEmbedder,
    HttpEmbedder,
    default_embedder,
    ensure_same_model,
)


def norm(vector) -> float:
    return math.sqrt(sum(value * value for value in vector))


class Recorder:
    """Stands in for the network: records the call and replies with a canned payload."""

    def __init__(self, reply=None, error: Exception | None = None, dimensions: int = EMBEDDING_DIMENSIONS):
        self.calls: list[dict] = []
        self._reply = reply
        self._error = error
        self._dimensions = dimensions

    def __call__(self, url, body, headers, timeout):
        payload = json.loads(body.decode("utf-8"))
        self.calls.append({"url": url, "payload": payload, "headers": dict(headers), "timeout": timeout})
        if self._error is not None:
            raise self._error
        if self._reply is not None:
            return self._reply
        entries = [
            {"index": position, "embedding": [0.5] * self._dimensions}
            for position in range(len(payload["input"]))
        ]
        return json.dumps({"data": entries}).encode("utf-8")


# --- FakeEmbedder ---------------------------------------------------------------


def test_fake_embedder_has_the_schema_width():
    vector = FakeEmbedder().embed_query("ahoj")
    assert len(vector) == EMBEDDING_DIMENSIONS == 1024


def test_fake_embedder_is_deterministic():
    first, second = FakeEmbedder(), FakeEmbedder()
    assert first.embed_query("Договорились с Ольгой") == second.embed_query("Договорились с Ольгой")


def test_fake_embedder_separates_different_texts():
    embedder = FakeEmbedder()
    assert embedder.embed_query("Ľubomír") != embedder.embed_query("Lubomir")


def test_fake_embedder_returns_unit_vectors():
    for text in ("", "a", "Standup moved to Thursday", "Ľubomír Škoda", "Ольга"):
        assert norm(FakeEmbedder().embed_query(text)) == pytest.approx(1.0)


def test_fake_embedder_batches_in_order():
    texts = ["one", "two", "three"]
    embedder = FakeEmbedder()
    assert embedder.embed_documents(texts) == tuple(embedder.embed_query(text) for text in texts)


def test_fake_embedder_handles_an_empty_batch():
    assert FakeEmbedder().embed_documents([]) == ()


def test_fake_model_name_cannot_be_mistaken_for_a_real_one():
    assert FakeEmbedder().model == FAKE_MODEL != DEFAULT_MODEL


def test_fake_embedder_rejects_a_zero_width():
    with pytest.raises(ValueError):
        FakeEmbedder(dimensions=0)


def test_fake_embedder_respects_a_narrower_width():
    assert len(FakeEmbedder(dimensions=8).embed_query("text")) == 8


# --- model guard ----------------------------------------------------------------


def test_same_model_passes():
    ensure_same_model(DEFAULT_MODEL, DEFAULT_MODEL)


def test_mixed_models_are_refused():
    with pytest.raises(EmbeddingModelMismatch) as caught:
        ensure_same_model(FAKE_MODEL, DEFAULT_MODEL)
    assert FAKE_MODEL in str(caught.value) and DEFAULT_MODEL in str(caught.value)


# --- HttpEmbedder ---------------------------------------------------------------


def test_http_embedder_posts_the_openai_shape():
    recorder = Recorder()
    embedder = HttpEmbedder(url="https://llm.example/", model="bge-m3", transport=recorder)
    embedder.embed_documents(["first", "second"])
    call = recorder.calls[0]
    assert call["url"] == "https://llm.example/v1/embeddings"
    assert call["payload"] == {"model": "bge-m3", "input": ["first", "second"]}
    assert call["headers"]["content-type"] == "application/json"


def test_http_embedder_sends_the_api_key_when_configured():
    recorder = Recorder()
    HttpEmbedder(url="https://llm.example", api_key="secret", transport=recorder).embed_query("x")
    assert recorder.calls[0]["headers"]["authorization"] == "Bearer secret"


def test_http_embedder_omits_authorization_without_a_key():
    recorder = Recorder()
    HttpEmbedder(url="https://llm.example", api_key="", transport=recorder).embed_query("x")
    assert "authorization" not in recorder.calls[0]["headers"]


def test_http_embedder_restores_the_requested_order():
    reply = json.dumps(
        {
            "data": [
                {"index": 1, "embedding": [0.2] * EMBEDDING_DIMENSIONS},
                {"index": 0, "embedding": [0.1] * EMBEDDING_DIMENSIONS},
            ],
        },
    ).encode("utf-8")
    vectors = HttpEmbedder(url="https://llm.example", transport=Recorder(reply=reply)).embed_documents(["a", "b"])
    assert vectors[0][0] == pytest.approx(0.1)
    assert vectors[1][0] == pytest.approx(0.2)


def test_http_embedder_splits_large_batches():
    recorder = Recorder()
    embedder = HttpEmbedder(url="https://llm.example", batch_size=2, transport=recorder)
    vectors = embedder.embed_documents([f"text-{index}" for index in range(5)])
    assert [len(call["payload"]["input"]) for call in recorder.calls] == [2, 2, 1]
    assert len(vectors) == 5


def test_http_embedder_rejects_a_width_the_schema_cannot_store():
    recorder = Recorder(dimensions=768)
    with pytest.raises(EmbeddingError) as caught:
        HttpEmbedder(url="https://llm.example", transport=recorder).embed_query("x")
    assert "768" in str(caught.value) and "1024" in str(caught.value)


def test_http_embedder_rejects_a_short_response():
    reply = json.dumps({"data": [{"index": 0, "embedding": [0.1] * EMBEDDING_DIMENSIONS}]}).encode("utf-8")
    with pytest.raises(EmbeddingError):
        HttpEmbedder(url="https://llm.example", transport=Recorder(reply=reply)).embed_documents(["a", "b"])


@pytest.mark.parametrize("reply", [b"not json", b"{}", b'{"data": "nope"}', b'{"data": [{"index": 0}]}'])
def test_http_embedder_rejects_malformed_responses(reply):
    with pytest.raises(EmbeddingError):
        HttpEmbedder(url="https://llm.example", transport=Recorder(reply=reply)).embed_query("x")


def test_http_embedder_rejects_non_numeric_values():
    reply = json.dumps({"data": [{"index": 0, "embedding": ["x"] * EMBEDDING_DIMENSIONS}]}).encode("utf-8")
    with pytest.raises(EmbeddingError):
        HttpEmbedder(url="https://llm.example", transport=Recorder(reply=reply)).embed_query("x")


def test_transport_failure_does_not_leak_the_submitted_text():
    secret = "Ольга назвала сумму 12000 рублей"
    recorder = Recorder(error=OSError("connection refused"))
    embedder = HttpEmbedder(url="https://llm.example", transport=recorder)
    with pytest.raises(EmbeddingError) as caught:
        embedder.embed_query(secret)
    message = str(caught.value)
    assert secret not in message
    assert "connection refused" in message


def test_http_embedder_needs_an_endpoint(monkeypatch):
    monkeypatch.delenv(URL_VARIABLE, raising=False)
    with pytest.raises(EmbeddingError):
        HttpEmbedder()


def test_http_embedder_rejects_a_zero_batch_size():
    with pytest.raises(ValueError):
        HttpEmbedder(url="https://llm.example", batch_size=0)


def test_http_embedder_empty_batch_makes_no_request():
    recorder = Recorder()
    assert HttpEmbedder(url="https://llm.example", transport=recorder).embed_documents([]) == ()
    assert recorder.calls == []


# --- factory --------------------------------------------------------------------


def test_default_embedder_is_fake_without_configuration(monkeypatch):
    monkeypatch.delenv(BACKEND_VARIABLE, raising=False)
    assert default_embedder().model == FAKE_MODEL


def test_default_embedder_uses_http_when_asked(monkeypatch):
    monkeypatch.setenv(BACKEND_VARIABLE, "http")
    monkeypatch.setenv(URL_VARIABLE, "https://llm.example")
    monkeypatch.setenv(MODEL_VARIABLE, "multilingual-e5-large")
    monkeypatch.delenv(API_KEY_VARIABLE, raising=False)
    assert default_embedder().model == "multilingual-e5-large"


def test_default_embedder_defaults_to_the_agreed_model(monkeypatch):
    monkeypatch.setenv(BACKEND_VARIABLE, "http")
    monkeypatch.setenv(URL_VARIABLE, "https://llm.example")
    monkeypatch.delenv(MODEL_VARIABLE, raising=False)
    assert default_embedder().model == DEFAULT_MODEL
