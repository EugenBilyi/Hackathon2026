-- Migration 001: session memory for the demo pipeline (ADR 0041).
--
-- Holds session metadata, enrichment results and text chunks with embeddings.
-- It never holds audio, in any form, including converted or derived audio.

CREATE EXTENSION IF NOT EXISTS vector;
CREATE EXTENSION IF NOT EXISTS unaccent;

-- One text search configuration for English, Russian and Slovak: `simple` plus
-- `unaccent`, without stemming. PostgreSQL ships no `slovak` configuration or
-- dictionary, and a chunk may mix languages, so a per-language configuration
-- cannot be chosen per row. Morphology is handled by the vector side of the
-- hybrid search; full-text is here for names, numbers and exact tokens, where
-- diacritic folding matters and stemming does not.
--
-- CREATE TEXT SEARCH CONFIGURATION has no IF NOT EXISTS, so guard it explicitly
-- to keep this migration repeatable.
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_ts_config WHERE cfgname = 'multi') THEN
        CREATE TEXT SEARCH CONFIGURATION multi (COPY = simple);
        ALTER TEXT SEARCH CONFIGURATION multi
            ALTER MAPPING FOR asciiword, word, numword, asciihword, hword, numhword,
                              hword_part, hword_asciipart, hword_numpart
            WITH unaccent, simple;
    END IF;
END
$$;

CREATE TABLE IF NOT EXISTS sessions (
    session_id       uuid PRIMARY KEY,
    recorded_at      timestamptz NOT NULL,
    duration_ms      integer NOT NULL CHECK (duration_ms >= 0),
    incomplete       boolean NOT NULL,
    -- Detected once per recording by STT; chunks copy this value.
    language         text,
    -- True only when chunk timestamps came from STT segment timings. The
    -- interface may present a timestamp as an exact citation only when true.
    timestamps_exact boolean NOT NULL,
    summary          text,
    action_items     jsonb,
    tags             text[],
    -- No default on purpose (ADR 0041): an unmarked row must be an error, not
    -- a silent assumption about what was indexed.
    is_test_data     boolean NOT NULL,
    created_at       timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS chunks (
    id              bigserial PRIMARY KEY,
    session_id      uuid NOT NULL REFERENCES sessions(session_id) ON DELETE CASCADE,
    chunk_index     integer NOT NULL CHECK (chunk_index >= 0),
    start_ms        integer NOT NULL CHECK (start_ms >= 0),
    end_ms          integer NOT NULL,
    text            text NOT NULL,
    -- Copy of sessions.language, not a per-chunk detection.
    language        text,
    embedding       vector(1024) NOT NULL,
    -- Searching an index built by another model is refused rather than answered.
    embedding_model text NOT NULL,
    tsv tsvector GENERATED ALWAYS AS (to_tsvector('multi', text)) STORED,
    UNIQUE (session_id, chunk_index),
    CHECK (end_ms >= start_ms)
);

CREATE INDEX IF NOT EXISTS chunks_embedding_hnsw ON chunks
    USING hnsw (embedding vector_cosine_ops) WITH (m = 16, ef_construction = 64);
CREATE INDEX IF NOT EXISTS chunks_tsv_gin ON chunks USING gin (tsv);
CREATE INDEX IF NOT EXISTS chunks_session_id_idx ON chunks (session_id);

-- Tombstone. A deleted session must not come back: not from an enrichment
-- callback that was already in flight, and not from a later legitimate
-- re-upload of the same session under ADR 0021. Holds the identifier and a
-- timestamp only, never content, and is removed by the full wipe.
CREATE TABLE IF NOT EXISTS deleted_sessions (
    session_id uuid PRIMARY KEY,
    deleted_at timestamptz NOT NULL DEFAULT now()
);
