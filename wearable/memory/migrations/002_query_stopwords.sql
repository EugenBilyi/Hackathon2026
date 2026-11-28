-- Migration 002: stop words for parsing search queries only (ADR 0040, contracts/memory-v1.md).
--
-- The index configuration `multi` has no stop words, so a function word in a
-- question ("на", "the", "с") matched every chunk that contained it. Those
-- spurious matches earned a full-text rank, and rank fusion could then put an
-- unrelated session first. `multi_query` drops English and Russian stop words
-- from the query before matching.
--
-- The index is untouched: `multi_query` produces lexemes identical to `multi`
-- for every non-stop word, so stored tsvectors stay valid and nothing has to be
-- re-indexed. Slovak has no stop-word list in PostgreSQL, so Slovak function
-- words still reach the query.
--
-- A `simple` dictionary with ACCEPT = false returns nothing for a stop word and
-- passes any other word on to the next dictionary in the chain.
--
-- CREATE TEXT SEARCH DICTIONARY and CONFIGURATION have no IF NOT EXISTS, so
-- both are guarded to keep this migration repeatable after a wipe.
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_ts_dict WHERE dictname = 'multi_stop_en') THEN
        CREATE TEXT SEARCH DICTIONARY multi_stop_en (
            TEMPLATE = pg_catalog.simple, STOPWORDS = english, ACCEPT = false
        );
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_ts_dict WHERE dictname = 'multi_stop_ru') THEN
        CREATE TEXT SEARCH DICTIONARY multi_stop_ru (
            TEMPLATE = pg_catalog.simple, STOPWORDS = russian, ACCEPT = false
        );
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_ts_config WHERE cfgname = 'multi_query') THEN
        CREATE TEXT SEARCH CONFIGURATION multi_query (COPY = multi);
        ALTER TEXT SEARCH CONFIGURATION multi_query
            ALTER MAPPING FOR asciiword, word, numword, asciihword, hword, numhword,
                              hword_part, hword_asciipart, hword_numpart
            WITH unaccent, multi_stop_en, multi_stop_ru, simple;
    END IF;
END
$$;
