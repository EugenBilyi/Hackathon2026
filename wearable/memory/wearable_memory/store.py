from __future__ import annotations

import dataclasses
import json
import os
import threading
from dataclasses import dataclass
from datetime import datetime
from typing import Any, Sequence

from wearable_memory.chunking import Chunk
from wearable_memory.database import connect
from wearable_memory.embeddings import Embedder, ensure_same_model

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


class SessionNotRegistered(MemoryError_):
    """Raised when enrichment arrives for a session the backend never registered."""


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
class SessionDigest:
    """A session as recap and the phone's read-only view see it: metadata, enrichment, text."""

    session_id: str
    recorded_at: datetime
    duration_ms: int
    language: str | None
    summary: str | None
    action_items: Any | None
    tags: tuple[str, ...]
    is_test_data: bool
    # Transcript text in chunk order; in `sessions_between` cut to `excerpt_chars`.
    text: str
    # (start_ms, end_ms, text) per chunk; filled by `get_session` only.
    chunks: tuple[tuple[int, int, str], ...] = ()


@dataclass(frozen=True)
class SearchHit:
    session_id: str
    chunk_index: int
    start_ms: int
    end_ms: int
    text: str
    language: str | None
    # False means the timings were approximated; ADR 0043 forbids showing those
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

_REGISTER_SESSION = """
INSERT INTO sessions (session_id, recorded_at, duration_ms, incomplete, language,
                      timestamps_exact, is_test_data)
VALUES (%s, %s, %s, %s, %s, %s, %s)
ON CONFLICT (session_id) DO UPDATE SET
    recorded_at = excluded.recorded_at,
    duration_ms = excluded.duration_ms,
    incomplete = excluded.incomplete,
    language = excluded.language,
    timestamps_exact = excluded.timestamps_exact,
    is_test_data = excluded.is_test_data
"""

_APPLY_ENRICHMENT = """
UPDATE sessions SET
    summary = %s,
    action_items = %s::jsonb,
    tags = %s,
    timestamps_exact = COALESCE(%s, timestamps_exact)
WHERE session_id = %s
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
    --
    -- The query is parsed with `multi_query`, not the index configuration: it
    -- drops English and Russian stop words, which would otherwise match nearly
    -- every chunk and earn unrelated sessions a full-text rank (migration 002).
    -- Its lexemes for other words are identical to `multi`, so the index holds.
    SELECT replace(websearch_to_tsquery('multi_query', %(query)s)::text, '&', '|')::tsquery AS tsq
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
    """Stores and searches session text (ADR 0043).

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
        self._demo_mode = demo_mode if demo_mode is not None else demo_mode_enabled()

    @property
    def embedding_model(self) -> str:
        return self._embedder.model

    @property
    def demo_mode(self) -> bool:
        return self._demo_mode

    def register_session(self, record: SessionRecord, chunks: Sequence[Chunk] | None = None) -> None:
        """Creates or refreshes a session row from manifest and STT metadata.

        This is the only path that creates a session for the live pipeline: the
        backend calls it when a job reaches `completed`, before n8n is notified.
        It writes the metadata the backend owns and never touches the summary,
        action items or tags, so a re-run of the job cannot wipe n8n's work.

        With `chunks`, the transcript's chunks are replaced in the same
        transaction, so a session never appears in search without its text or
        with half of it. Without them, existing chunks are left alone.
        """
        self._require_demo_mode()
        vectors = self._embed(chunks) if chunks is not None else ()
        with self._lock:
            try:
                with self._connection.cursor() as cursor:
                    _refuse_if_deleted(cursor, record.session_id)
                    cursor.execute(
                        _REGISTER_SESSION,
                        (
                            record.session_id,
                            record.recorded_at,
                            record.duration_ms,
                            record.incomplete,
                            record.language,
                            record.timestamps_exact,
                            record.is_test_data,
                        ),
                    )
                    if chunks is not None:
                        self._replace_chunks(cursor, record.session_id, record.language, chunks, vectors)
                self._connection.commit()
            except Exception:
                self._connection.rollback()
                raise

    def apply_enrichment(
        self,
        session_id: str,
        chunks: Sequence[Chunk] | None,
        *,
        summary: str | None = None,
        action_items: Any | None = None,
        tags: Sequence[str] | None = None,
        timestamps_exact: bool | None = None,
    ) -> int:
        """Attaches enrichment and chunks to a registered session.

        Returns the number of chunks the session holds afterwards. `chunks=None`
        updates the enrichment fields and leaves existing chunks untouched; an
        empty sequence clears them.

        Never creates a session (ADR 0043): this path is reachable from n8n, so a
        callback for an unknown identifier is refused rather than allowed to
        conjure a session from nothing. A tombstoned identifier is refused before
        the missing-row check, so a late callback after a delete reads as a
        conflict, not as an unknown session. Chunks copy the session's language.
        """
        self._require_demo_mode()
        vectors = self._embed(chunks) if chunks is not None else ()
        with self._lock:
            try:
                with self._connection.cursor() as cursor:
                    _refuse_if_deleted(cursor, session_id)
                    cursor.execute(
                        "SELECT language FROM sessions WHERE session_id = %s FOR UPDATE", (session_id,),
                    )
                    row = cursor.fetchone()
                    if row is None:
                        raise SessionNotRegistered(
                            f"Session {session_id} is not registered; enrichment never creates one.",
                        )
                    cursor.execute(
                        _APPLY_ENRICHMENT,
                        (
                            summary,
                            None if action_items is None else json.dumps(action_items),
                            None if tags is None else list(tags),
                            timestamps_exact,
                            session_id,
                        ),
                    )
                    if chunks is not None:
                        self._replace_chunks(cursor, session_id, row[0], chunks, vectors)
                    cursor.execute("SELECT count(*) FROM chunks WHERE session_id = %s", (session_id,))
                    stored = int(cursor.fetchone()[0])
                self._connection.commit()
            except Exception:
                self._connection.rollback()
                raise
        return stored

    def upsert_session(self, record: SessionRecord, chunks: Sequence[Chunk]) -> int:
        """Writes a whole session in one transaction; returns the chunk count.

        For seeding and tests only. The live pipeline splits this in two:
        `register_session` from the backend, `apply_enrichment` from n8n.
        """
        self._require_demo_mode()
        vectors = self._embed(chunks)
        with self._lock:
            try:
                with self._connection.cursor() as cursor:
                    _refuse_if_deleted(cursor, record.session_id)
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
                    self._replace_chunks(cursor, record.session_id, record.language, chunks, vectors)
                self._connection.commit()
            except Exception:
                self._connection.rollback()
                raise
        return len(chunks)

    def _require_demo_mode(self) -> None:
        if not self._demo_mode:
            raise DemoModeRequired(
                f"Indexing is refused unless the server runs with {DEMO_MODE_VARIABLE}=1 (ADR 0043).",
            )

    def _embed(self, chunks: Sequence[Chunk]) -> tuple[Sequence[float], ...]:
        """Embeds before any transaction opens, so the embedding host never holds one open."""
        vectors = self._embedder.embed_documents([chunk.text for chunk in chunks]) if chunks else ()
        if len(vectors) != len(chunks):
            raise MemoryError_(f"Embedder returned {len(vectors)} vectors for {len(chunks)} chunks")
        return tuple(vectors)

    def _replace_chunks(
        self,
        cursor: Any,
        session_id: str,
        language: str | None,
        chunks: Sequence[Chunk],
        vectors: Sequence[Sequence[float]],
    ) -> None:
        # Replace rather than merge: a re-run must not leave stale chunks behind,
        # which would show up twice in search.
        cursor.execute("DELETE FROM chunks WHERE session_id = %s", (session_id,))
        for chunk, vector in zip(chunks, vectors):
            cursor.execute(
                _INSERT_CHUNK,
                (
                    session_id,
                    chunk.index,
                    chunk.start_ms,
                    chunk.end_ms,
                    chunk.text,
                    language,
                    _as_vector(vector),
                    self._embedder.model,
                ),
            )

    def delete_session(self, session_id: str) -> bool:
        """Removes a session and records a tombstone; returns whether a row was removed.

        Always allowed, including outside demo mode: deletion must never depend on
        configuration. The caller answers `204` either way, because the absence of
        the data is the intended end state (ADR 0043).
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

    def sessions_between(
        self, start: datetime, end: datetime, excerpt_chars: int = 1_200, limit: int = 200,
    ) -> tuple[SessionDigest, ...]:
        """Sessions recorded in [start, end), oldest first, each with a text excerpt (recap, automations)."""
        with self._lock:
            with self._connection.cursor() as cursor:
                cursor.execute(_SESSIONS_BETWEEN, {"start": start, "end": end, "limit": limit, "chars": excerpt_chars})
                rows = cursor.fetchall()
            self._connection.rollback()
        return tuple(_digest(row) for row in rows)

    def get_session(self, session_id: str) -> SessionDigest | None:
        """One session with all its chunks, for the phone's read-only view; None when unknown."""
        with self._lock:
            with self._connection.cursor() as cursor:
                cursor.execute(_SESSION_BY_ID, {"session_id": session_id, "chars": 1_000_000})
                row = cursor.fetchone()
                chunks: list[tuple[int, int, str]] = []
                if row is not None:
                    cursor.execute(
                        "SELECT start_ms, end_ms, text FROM chunks WHERE session_id = %s ORDER BY chunk_index",
                        (session_id,),
                    )
                    chunks = [(int(a), int(b), str(c)) for a, b, c in cursor.fetchall()]
            self._connection.rollback()
        if row is None:
            return None
        return dataclasses.replace(_digest(row), chunks=tuple(chunks))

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


_DIGEST_COLUMNS = """
    s.session_id, s.recorded_at, s.duration_ms, s.language, s.summary, s.action_items, s.tags, s.is_test_data,
    left(coalesce((SELECT string_agg(c.text, ' ' ORDER BY c.chunk_index) FROM chunks c
                   WHERE c.session_id = s.session_id), ''), %(chars)s)
"""

_SESSIONS_BETWEEN = f"""
SELECT {_DIGEST_COLUMNS}
FROM sessions s
WHERE s.recorded_at >= %(start)s AND s.recorded_at < %(end)s
ORDER BY s.recorded_at
LIMIT %(limit)s
"""

_SESSION_BY_ID = f"""
SELECT {_DIGEST_COLUMNS}
FROM sessions s
WHERE s.session_id = %(session_id)s
"""


def _digest(row: Sequence[Any]) -> SessionDigest:
    items = row[5]
    if isinstance(items, str):
        items = json.loads(items)
    return SessionDigest(
        session_id=str(row[0]),
        recorded_at=row[1],
        duration_ms=int(row[2]),
        language=None if row[3] is None else str(row[3]),
        summary=None if row[4] is None else str(row[4]),
        action_items=items,
        tags=tuple(row[6] or ()),
        is_test_data=bool(row[7]),
        text=str(row[8] or ""),
    )


def _refuse_if_deleted(cursor: Any, session_id: str) -> None:
    cursor.execute("SELECT 1 FROM deleted_sessions WHERE session_id = %s", (session_id,))
    if cursor.fetchone() is not None:
        raise SessionDeleted(f"Session {session_id} was deleted and is not indexed again.")


def _as_vector(values: Sequence[float]) -> str:
    """Renders a vector in pgvector's text form, cast to `vector` in the statement."""
    return "[" + ",".join(repr(float(value)) for value in values) + "]"


def demo_mode_enabled() -> bool:
    """True only when MEMORY_DEMO_MODE is exactly 1; anything else keeps indexing off."""
    return os.environ.get(DEMO_MODE_VARIABLE, "").strip() == "1"
