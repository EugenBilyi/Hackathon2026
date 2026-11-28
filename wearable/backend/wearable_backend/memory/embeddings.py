from __future__ import annotations

import hashlib
import json
import logging
import math
import os
import struct
import urllib.error
import urllib.request
from typing import Callable, Mapping, Protocol, Sequence

from wearable_backend.memory.database import EMBEDDING_DIMENSIONS

_LOG = logging.getLogger(__name__)

# Covers English, Russian and Slovak and needs no query/passage prefixes (ADR 0040).
DEFAULT_MODEL = "bge-m3"
# Deliberately not a real model name: a corpus indexed with it must never be
# searched with real embeddings, and the recorded name is what makes that visible.
FAKE_MODEL = "fake-1024"
DEFAULT_BATCH_SIZE = 32
DEFAULT_TIMEOUT_SECONDS = 60.0

URL_VARIABLE = "WEARABLE_EMBEDDINGS_URL"
MODEL_VARIABLE = "WEARABLE_EMBEDDINGS_MODEL"
API_KEY_VARIABLE = "WEARABLE_EMBEDDINGS_API_KEY"
BACKEND_VARIABLE = "WEARABLE_EMBEDDINGS_BACKEND"

Vector = tuple[float, ...]
Transport = Callable[[str, bytes, Mapping[str, str], float], bytes]


class EmbeddingError(RuntimeError):
    """Raised when embeddings cannot be produced. Never carries the submitted text."""


class EmbeddingModelMismatch(EmbeddingError):
    """Raised when a query model differs from the model an index was built with."""


class Embedder(Protocol):
    @property
    def model(self) -> str: ...

    def embed_documents(self, texts: Sequence[str]) -> tuple[Vector, ...]: ...

    def embed_query(self, text: str) -> Vector: ...


def ensure_same_model(indexed: str, querying: str) -> None:
    """Refuses a search across models; quietly degraded results are worse than an error."""
    if indexed != querying:
        raise EmbeddingModelMismatch(
            f"Chunks were embedded with {indexed!r} but the query used {querying!r}. "
            "Re-index the corpus or query with the same model.",
        )


class FakeEmbedder:
    """Deterministic embeddings derived from the text hash, for tests and offline work.

    Carries no semantics: similarity between two of its vectors is meaningless.
    It exists so the pipeline, the schema and the SQL can be exercised without a
    GPU or an external service, per the project's rule that tests run without
    external keys.
    """

    def __init__(self, dimensions: int = EMBEDDING_DIMENSIONS, model: str = FAKE_MODEL) -> None:
        if dimensions < 1:
            raise ValueError("Dimensions must be positive")
        self._dimensions = dimensions
        self._model = model

    @property
    def model(self) -> str:
        return self._model

    def embed_documents(self, texts: Sequence[str]) -> tuple[Vector, ...]:
        return tuple(self._vector(text) for text in texts)

    def embed_query(self, text: str) -> Vector:
        return self._vector(text)

    def _vector(self, text: str) -> Vector:
        """Expands the text digest into a unit vector of the required width."""
        values: list[float] = []
        counter = 0
        while len(values) < self._dimensions:
            digest = hashlib.sha256(f"{counter}:{text}".encode("utf-8")).digest()
            # 8 floats per digest, each mapped from a 4-byte word into [-1, 1).
            for (word,) in struct.iter_unpack(">I", digest):
                values.append(word / 2**31 - 1.0)
                if len(values) == self._dimensions:
                    break
            counter += 1
        norm = math.sqrt(sum(value * value for value in values)) or 1.0
        return tuple(value / norm for value in values)


class HttpEmbedder:
    """Calls an OpenAI-compatible `/v1/embeddings` endpoint.

    The endpoint runs on the host serving the LLM (ADR 0040): transcript text
    leaves the backend to reach it, so the connection must be a tunnel or an
    authenticated TLS proxy, and that host must not persist requests. This client
    never writes submitted text to the log, including on failure.
    """

    def __init__(
        self,
        url: str | None = None,
        model: str | None = None,
        api_key: str | None = None,
        dimensions: int = EMBEDDING_DIMENSIONS,
        batch_size: int = DEFAULT_BATCH_SIZE,
        timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
        transport: Transport | None = None,
    ) -> None:
        resolved = url or os.environ.get(URL_VARIABLE)
        if not resolved:
            raise EmbeddingError(f"Set {URL_VARIABLE} to the embeddings endpoint base URL.")
        if batch_size < 1:
            raise ValueError("Batch size must be positive")
        self._url = resolved.rstrip("/") + "/v1/embeddings"
        self._model = model or os.environ.get(MODEL_VARIABLE) or DEFAULT_MODEL
        self._api_key = api_key if api_key is not None else os.environ.get(API_KEY_VARIABLE)
        self._dimensions = dimensions
        self._batch_size = batch_size
        self._timeout = timeout_seconds
        self._transport = transport or _urllib_transport

    @property
    def model(self) -> str:
        return self._model

    def embed_documents(self, texts: Sequence[str]) -> tuple[Vector, ...]:
        vectors: list[Vector] = []
        for position in range(0, len(texts), self._batch_size):
            vectors.extend(self._request(list(texts[position:position + self._batch_size])))
        return tuple(vectors)

    def embed_query(self, text: str) -> Vector:
        # bge-m3 needs no query prefix; a model that does would wrap the text here.
        return self._request([text])[0]

    def _request(self, batch: list[str]) -> tuple[Vector, ...]:
        if not batch:
            return ()
        headers = {"content-type": "application/json"}
        if self._api_key:
            headers["authorization"] = f"Bearer {self._api_key}"
        body = json.dumps({"model": self._model, "input": batch}).encode("utf-8")
        try:
            raw = self._transport(self._url, body, headers, self._timeout)
        except Exception as error:
            # The message is deliberately built from the error only, never the batch.
            raise EmbeddingError(f"Embeddings request to {self._url} failed: {error}") from error
        return self._parse(raw, len(batch))

    def _parse(self, raw: bytes, expected: int) -> tuple[Vector, ...]:
        try:
            payload = json.loads(raw.decode("utf-8"))
            entries = payload["data"]
        except (UnicodeDecodeError, json.JSONDecodeError, KeyError, TypeError) as error:
            raise EmbeddingError(f"Malformed embeddings response: {error}") from error
        if not isinstance(entries, list) or len(entries) != expected:
            raise EmbeddingError(f"Expected {expected} embeddings, got {_count(entries)}")
        ordered = sorted(entries, key=lambda entry: entry.get("index", 0))
        vectors: list[Vector] = []
        for entry in ordered:
            values = entry.get("embedding") if isinstance(entry, dict) else None
            if not isinstance(values, list) or len(values) != self._dimensions:
                raise EmbeddingError(
                    f"Expected {self._dimensions}-dimensional embeddings from {self._model!r}, "
                    f"got {_width(values)}. The schema and the model must agree.",
                )
            try:
                vectors.append(tuple(float(value) for value in values))
            except (TypeError, ValueError) as error:
                raise EmbeddingError(f"Non-numeric value in embedding: {error}") from error
        return tuple(vectors)


def _urllib_transport(url: str, body: bytes, headers: Mapping[str, str], timeout: float) -> bytes:
    request = urllib.request.Request(url, data=body, headers=dict(headers), method="POST")
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:  # noqa: S310 - fixed https/http base URL from configuration.
            return response.read()
    except urllib.error.HTTPError as error:
        # Read the status only; a body may echo the submitted text back.
        raise EmbeddingError(f"Embeddings endpoint returned HTTP {error.code}") from error


def _count(entries: object) -> str:
    return str(len(entries)) if isinstance(entries, list) else "a non-list"


def _width(values: object) -> str:
    return f"{len(values)} values" if isinstance(values, list) else "a non-list"


def default_embedder() -> Embedder:
    """Chooses the backend from the environment; fake unless an endpoint is configured."""
    backend = os.environ.get(BACKEND_VARIABLE, "fake").lower()
    if backend == "http":
        embedder = HttpEmbedder()
        _LOG.info("Using HTTP embeddings backend with model %s", embedder.model)
        return embedder
    _LOG.info("Using fake embeddings backend (%s=%s)", BACKEND_VARIABLE, backend)
    return FakeEmbedder()
