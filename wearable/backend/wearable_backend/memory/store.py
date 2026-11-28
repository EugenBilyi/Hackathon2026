from __future__ import annotations

import json
import os
import threading
from dataclasses import dataclass
from datetime import datetime
from typing import Any, Sequence

from wearable_backend.memory.chunking import Chunk
from wearable_backend.memory.database import connect
from wearable_backend.memory.embeddings import Embedder, ensure_same_model

DEMO_MODE_VARIABLE = "MEMORY_DEMO_MODE"
DEFAULT_CANDIDATES = 50
DEFAULT_LIMIT = 5
# Reciprocal rank fusion constant. Ranks are fused rather than scores because
# cosine distance and ts_rank_cd live on different scales, and normalising them
# would mean tuning weights per corpus.
RRF_K = 60
# pgvector's cosine distance spans [0, 2], so this admits every row.
MAX_COSINE_DISTANCE = 2.0


class MemoryError_(RuntimeError):
    """Base class for refusals raised by the memory store."""


class SessionDeleted(MemoryError_):
    """Raised when a session was deleted and must not be indexed again."""


class DemoModeRequired(MemoryError_):
    """Raised when indexing is attempted without demo mode."""


class MixedEmbeddingModels(MemoryError_):
    """Raised when the corpus holds chunks from more than one embedding model."""


@dataclass(frozen=True)
class SessionRecord:
    session_id: str
    recorded_at: datetime
    duration_ms: int
    incomplete: bool
    timestamps_exact: bool
    is_test_data: bool
    language: str | None = None
    summary: str | None = None
    action_items: Any | None = None
    tags: Sequence[str] | None = None


@dataclass(frozen=True)
class SearchHit:
    session_id: str
    chunk_index: int
    start_ms: int
    end_ms: int
    text: str
    language: str | None
    # False means the timings were approximated; ADR 0040 forbids showing those
    # as citation points into a recording.
    timestamps_exact: bool
    score: float
    vector_rank: int | None
    text_rank: int | None


_UPSERT_SESSION = """
INSERT INTO sessions (session_id, recorded_at, duration_ms, incomplete, language,
                      timestamps_exact, summary, action_items, tags, is_test_data)
VALUES (%s, %s, %s, %s, %s, %s, %s, %s::jsonb, %s, %s)
ON CONFLICT (session_id) DO UPDATE SET
    recorded_at = excluded.recorded_at,
    duration_ms = excluded.duration_ms,
    incomplete = excluded.incomplete,
    language = excluded.language,
    timestamps_exact = excluded.timestamps_exact,
    summary = excluded.summary,
    action_items = excluded.action_items,
    tags = excluded.tags,
    is_test_data = excluded.is_test_data
"""

_INSERT_CHUNK = """
INSERT INTO chunks (session_id, chunk_index, start_ms, end_ms, text, language,
                    embedding, embedding_model)
VALUES (%s, %s, %s, %s, %s, %s, %s::vector, %s)
"""

_SEARCH = """
WITH search_query AS (
    -- `websearch_to_tsquery` joins terms with AND, so a single word absent from
    -- a chunk discards it entirely. Without stemming for three languages that
    -- happens constantly: "zmluve" would not match the recorded "zmluvu". The
    -- query is rewritten to OR and ts_rank_cd then rewards the chunks that match
    -- the most terms. Phrases from quoted input keep their `<->` operator.
    SELECT replace(websearch_to_tsquery('multi', %(query)s)::text, '&', '|')::tsquery AS tsq
), vector_hits AS (
    SELECT id, row_number() OVER (ORDER BY embedding <=> %(vector)s::vector) AS rank
    FROM chunks
    WHERE embedding <=> %(vector)s::vector <= %(max_distance)s
    ORDER BY embedding <=> %(vector)s::vector
    LIMIT %(candidates)s
), text_hits AS (
    SELECT chunks.id,
           row_number() OVER (ORDER BY ts_rank_cd(chunks.tsv, search_query.tsq) DESC) AS rank
    FROM chunks, search_query
    WHERE chunks.tsv @@ search_query.tsq
    ORDER BY ts_rank_cd(chunks.tsv, search_query.tsq) DESC
    LIMIT %(candidates)s
)
SELECT c.session_id::text, c.chunk_index, c.start_ms, c.end_ms, c.text, c.language,
       s.timestamps_exact,
       COALESCE(1.0 / (%(k)s + v.rank), 0) + COALESCE(1.0 / (%(k)s + t.rank), 0) AS score,
       v.rank, t.rank
FROM chunks c
JOIN sessions s ON s.session_id = c.session_id
LEFT JOIN vector_hits v ON v.id = c.id
LEFT JOIN text_hits t ON t.id = c.id
WHERE v.id IS NOT NULL OR t.id IS NOT NULL
ORDER BY score DESC, c.session_id, c.chunk_index
LIMIT %(limit)s
"""


class MemoryStore:
    """Stores and searches session text (ADR 0040).

    Holds one connection guarded by a lock, like the job store: the server is
    single-user and a pool would add a moving part for no gain. Audio never
    reaches this store.
    """

    def __init__(
        self,
        embedder: Embedder,
        dsn: str | None = None,
        demo_mode: bool | None = None,
        connection: Any | None = None,
    ) -> None:
        self._embedder = embedder
        self._connection = connection if connection is not None else connect(dsn)
        self._lock = threading.Lock()
        self._demo_mode = demo_mode if demo_mode is not None else _demo_mode_from_environment()

    @property
    def embedding_model(self) -> str:
        return self._embedder.model

    @property
    def demo_mode(self) -> bool:
        return self._demo_mode

    def upsert_session(self, record: SessionRecord, chunks: Sequence[Chunk]) -> int:
        """Replaces a session and its chunks in one transaction; returns the chunk count.

        Embeddings are produced before the transaction opens, so a call to the
        embedding host never holds a database transaction open.
        """
        if not self._demo_mode:
            raise DemoModeRequired(
                f"Indexing is refused unless the server runs with {DEMO_MODE_VARIABLE}=1 (ADR 0040).",
            )
        vectors = self._embedder.embed_documents([chunk.text for chunk in chunks]) if chunks else ()
        if len(vectors) != len(chunks):
            raise MemoryError_(f"Embedder returned {len(vectors)} vectors for {len(chunks)} chunks")
        with self._lock:
            try:
                with self._connection.cursor() as cursor:
                    cursor.execute(
                        "SELECT 1 FROM deleted_sessions WHERE session_id = %s", (record.session_id,),
                    )
                    if cursor.fetchone() is not None:
                        raise SessionDeleted(
                            f"Session {record.session_id} was deleted and is not indexed again.",
                        )
                    cursor.execute(
                        _UPSERT_SESSION,
                        (
                            record.session_id,
                            record.recorded_at,
                            record.duration_ms,
                            record.incomplete,
                            record.language,
                            record.timestamps_exact,
                            record.summary,
                            None if record.action_items is None else json.dumps(record.action_items),
                            None if record.tags is None else list(record.tags),
                            record.is_test_data,
                        ),
                    )
                    # Replace rather than merge: a re-run must not leave stale chunks
                    # behind, which would show up twice in search.
                    cursor.execute("DELETE FROM chunks WHERE session_id = %s", (record.session_id,))
                    for chunk, vector in zip(chunks, vectors):
                        cursor.execute(
                            _INSERT_CHUNK,
                            (
                                record.session_id,
                                chunk.index,
                                chunk.start_ms,
                                chunk.end_ms,
                                chunk.text,
                                record.language,
                                _as_vector(vector),
                                self._embedder.model,
                            ),
                        )
                self._connection.commit()
            except Exception:
                self._connection.rollback()
                raise
        return len(chunks)

    def delete_session(self, session_id: str) -> bool:
        """Removes a session and records a tombstone; returns whether a row was removed.

        Always allowed, including outside demo mode: deletion must never depend on
        configuration. The caller answers `204` either way, because the absence of
        the data is the intended end state (ADR 0040).
        """
        with self._lock:
            try:
                with self._connection.cursor() as cursor:
                    cursor.execute("DELETE FROM sessions WHERE session_id = %s", (session_id,))
                    removed = cursor.rowcount > 0
                    cursor.execute(
                        "INSERT INTO deleted_sessions (session_id) VALUES (%s) ON CONFLICT DO NOTHING",
                        (session_id,),
                    )
                self._connection.commit()
            except Exception:
                self._connection.rollback()
                raise
        return removed

    def is_deleted(self, session_id: str) -> bool:
        with self._lock:
            with self._connection.cursor() as cursor:
                cursor.execute("SELECT 1 FROM deleted_sessions WHERE session_id = %s", (session_id,))
                found = cursor.fetchone() is not None
            self._connection.rollback()
        return found

    def indexed_model(self) -> str | None:
        """Returns the single embedding model present in the corpus, or None when empty."""
        with self._lock:
            with self._connection.cursor() as cursor:
                cursor.execute("SELECT DISTINCT embedding_model FROM chunks")
                models = sorted(str(row[0]) for row in cursor.fetchall())
            self._connection.rollback()
        if not models:
            return None
        if len(models) > 1:
            raise MixedEmbeddingModels(
                f"The corpus holds chunks from several models: {', '.join(models)}. Re-index it.",
            )
        return models[0]

    def search(
        self,
        query: str,
        limit: int = DEFAULT_LIMIT,
        candidates: int = DEFAULT_CANDIDATES,
        rrf_k: int = RRF_K,
        max_distance: float | None = None,
    ) -> tuple[SearchHit, ...]:
        """Hybrid search: vector similarity fused with full-text by reciprocal rank.

        Full-text carries names, numbers and exact tokens, including Slovak typed
        without diacritics; the vector side carries meaning and inflected forms.

        `max_distance` caps cosine distance on the vector side. Without it the
        nearest-neighbour branch returns candidates however unrelated they are,
        so a search never comes back empty and a caller cannot tell "nothing
        relevant" from "here are the least bad rows". The cutoff that suits the
        real embedding model has to be measured; until then the caller decides.
        """
        if limit < 1 or candidates < 1:
            raise ValueError("Limit and candidate count must be positive")
        if max_distance is not None and not 0 <= max_distance <= MAX_COSINE_DISTANCE:
            raise ValueError(f"Cosine distance must be within [0, {MAX_COSINE_DISTANCE}]")
        indexed = self.indexed_model()
        if indexed is None:
            return ()
        ensure_same_model(indexed, self._embedder.model)
        vector = _as_vector(self._embedder.embed_query(query))
        with self._lock:
            with self._connection.cursor() as cursor:
                cursor.execute(
                    _SEARCH,
                    {
                        "vector": vector,
                        "query": query,
                        "candidates": candidates,
                        "limit": limit,
                        "k": rrf_k,
                        "max_distance": MAX_COSINE_DISTANCE if max_distance is None else max_distance,
                    },
                )
                rows = cursor.fetchall()
            self._connection.rollback()
        return tuple(
            SearchHit(
                session_id=str(row[0]),
                chunk_index=int(row[1]),
                start_ms=int(row[2]),
                end_ms=int(row[3]),
                text=str(row[4]),
                language=None if row[5] is None else str(row[5]),
                timestamps_exact=bool(row[6]),
                score=float(row[7]),
                vector_rank=None if row[8] is None else int(row[8]),
                text_rank=None if row[9] is None else int(row[9]),
            )
            for row in rows
        )

    def close(self) -> None:
        with self._lock:
            self._connection.close()


def _as_vector(values: Sequence[float]) -> str:
    """Renders a vector in pgvector's text form, cast to `vector` in the statement."""
    return "[" + ",".join(repr(float(value)) for value in values) + "]"


def _demo_mode_from_environment() -> bool:
    return os.environ.get(DEMO_MODE_VARIABLE, "").strip() == "1"
