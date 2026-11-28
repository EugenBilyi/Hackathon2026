# ADR 0043: Server-side session memory for the demo pipeline

- Status: Proposed (demo pipeline, test recordings only). Becomes Accepted when all items in Verification are checked.
- Date: 2026-11-28
- Author: StudSK
- Amends: 0020, 0021, 0025, 0030
- Scope: long-term storage and search of transcripts on the server

## Context

ADR 0024 fixed the MVP result as a transcript on the phone. ADR 0020 and 0021 allow the server to hold plaintext only until the phone acknowledges it, and no longer than 24 hours. ADR 0025 makes the phone the only long-term store. ADR 0030 chose SQLite for job metadata and stated that PostgreSQL/pgvector is not part of the MVP and that a migration to it would be a standalone decision. This is that decision.

The stage 5 demo requires asking questions about past conversations. That cannot be served from phone-only storage: cross-session retrieval needs one place to search, the phone holds no embedding model, and the phone deletes session audio once a transcript is saved. So the demo needs text retained on the server past the acknowledgement, which the previously accepted records forbid. The decision below does not reinterpret them; it adds a separate store, used by the demo pipeline after a job reaches `completed`, and leaves the job path under 0020 and 0021 unchanged.

The spoken languages to support are English, Russian and Slovak. This matters for the decision because PostgreSQL's text search support is not symmetric across them.

The system remains single-user: one token authorizes search and delete across all sessions, with no per-session or per-user scoping.

## Decision

### Store

- Run PostgreSQL with the pgvector extension next to the backend, in its own database. The job lifecycle stays in SQLite per ADR 0030; the memory store is a second store with a different purpose and lifetime, not a replacement.
- Two tables. One row per session holds metadata, the summary, action items, tags, the detected language, a `timestamps_exact` flag, and a flag marking the row as test data. One row per chunk holds the chunk text, its `start_ms`/`end_ms` within the session, the embedding, and the name of the model that produced the embedding.
- Audio is never written to this database, in any form, including derived or converted audio. The ban from ADR 0020 on server-side audio files is not relaxed by this record.
- Chunks reference the session with `ON DELETE CASCADE`. Deleting the session row is the one and only deletion primitive; no code path deletes chunks on its own.
- Every chunk row records the embedding model name. Searching an index built by a different model than the query embedding is refused with an error rather than allowed to return quietly degraded results.
- `timestamps_exact` records whether chunk timestamps came from STT segment timings or were approximated from the manifest. The interface may present a timestamp as an exact citation into a recording only when it is true; otherwise the time is shown as approximate or not shown.

### Languages

- Use one text search configuration for all three languages: a copy of `simple` with the `unaccent` filter applied to word tokens, without stemming. Do not use per-language configurations.
- Reasons. PostgreSQL 17 ships no `slovak` text search configuration and no Slovak dictionary or stop-word list, so per-language stemming cannot cover Slovak without adding a hunspell dictionary to the database image and maintaining it. A single chunk may also mix languages, so one configuration cannot be chosen per row reliably even where a stemmer exists.
- Diacritic folding via `unaccent` is required, not optional: Slovak queries are routinely typed without diacritics and must match text that has them.
- Morphology is handled by the vector side of the hybrid search, not by full-text. Full-text is here for names, numbers and exact tokens, which is where stemming contributes least and diacritic folding contributes most.
- The embedding model must cover all three languages. Use `bge-m3` (1024 dimensions). `multilingual-e5-large` is rejected despite equal dimensionality: it requires `query: ` and `passage: ` prefixes, and omitting them degrades results without any error.
- The language is detected once per recording by STT and stored on the session. A `language` column on chunks, if present, is a copy of that session value and not a per-chunk detection; a chunk that mixes languages is not re-detected. The value is kept for filtering and for a possible later stemmed column for English and Russian; it is not used to choose the search configuration.

### Where text travels

- The embedding model and the LLM run on the supercomputer host described in stage 5.3, served behind an OpenAI-compatible API. Transcript text leaves the backend and reaches that host: chunk text for embedding, and transcript text for summarization. This is a deliberate widening of the data path, not an implementation detail.
- Access to that host is only through a VPN or SSH tunnel, or an authenticated reverse proxy with TLS. No public endpoint, and no credentials in the repository.
- The serving host must not persist requests: request-payload logging disabled, no prompt or response archive, no on-disk caching of request bodies. If the host cannot be configured that way, it must not receive transcript text.
- No transcript text, chunk text, summary or question text may appear in the logs of the backend, n8n or the embedding and LLM servers. Identifiers, counts and timings may be logged; content may not. This extends the rule already stated in ADR 0021 that logs must not become a hidden store of plaintext.

### Retention and deletion

- No automatic age-based deletion, consistent with ADR 0025 for transcripts the user can still reach.
- Indexing is gated on demo mode: the server indexes a session only when it runs with `MEMORY_DEMO_MODE=1`. Without it, the enrichment endpoint refuses the request and writes nothing. The test-data column has no default; every inserted session must state its value explicitly, so that an unmarked row is a schema error rather than a silent assumption.
- The memory database has no backups for the demo. The repository has no backup mechanism today, and the roadmap's server-operations item provides for backups of tokens only; adding a backup of this database would create a copy of conversation text that the deletion rule below does not reach. If a backup is ever introduced, it requires a new decision.
- The phone deletes a session from memory with an authorized `DELETE /sessions/{id}`. Deleting a transcript on the phone must enqueue that call and retry it until it succeeds; dropping the call when the phone is offline leaves server-side chunks and summaries behind and is a defect, not an accepted limitation.
- Deletion is idempotent. An unknown or already deleted identifier returns `204`, because absence of the data is the intended end state. This differs deliberately from the acknowledgement in ADR 0037, where an unknown identifier must not be reported as success.
- A delete records the session identifier in a tombstone table. An enrichment callback for a tombstoned identifier is refused with `409`, creates no session row and writes no chunks; the enrichment path never inserts a session that is not already present. Without this, a callback in flight at the moment of deletion, or a later legitimate re-upload of the same session under ADR 0021, would resurrect data the user deleted. The tombstone holds only the identifier and a timestamp, no content, and is kept for the life of the demo database rather than for a short window, because the re-upload path has no time bound.
- ADR 0020 and 0021 continue to govern the job path: the `/jobs` result is still deleted on acknowledgement or after 24 hours. Memory is filled from the enrichment flow after `completed` and has its own lifetime.
- n8n execution data is a second, hidden copy of transcript text. Configure n8n not to persist successful execution payloads and to prune execution data on a short maximum age. An orchestrator that silently archives conversations defeats the deletion rule above.
- Demo data is test recordings only. Real conversations are not indexed under this record. Indexing real recordings requires a new decision covering encryption at rest, access to the database, and backup handling.
- A full wipe is a documented, scripted step, not a manual cleanup: `docker compose down -v` on the memory database removes its volume, and the `wearable-memory-wipe` command drops the schema for the case where the container must keep running. The wipe removes sessions, chunks and tombstones together. Run it after the demo; the demo setup script and the demo checklist both reference it.
- If a phone is lost, reset or reinstalled, its sessions stay in server memory with no client left to delete them: per-session deletion depends entirely on the phone's queued calls. The full wipe is the only remedy, and it is the reason the wipe exists as a procedure rather than an afterthought. Server-side expiry of orphaned sessions is deliberately not added here; it would contradict ADR 0025 for sessions the user can still reach, and deserves its own decision.
- The architecture is still not end-to-end encrypted. The warning in ADR 0020 widens here: plaintext conversation text now sits at rest on the server with no expiry.

## Alternatives considered

- **Keep everything in SQLite with `sqlite-vec` and FTS5.** Attractive because ADR 0030 already chose SQLite and no new service would be needed. Rejected because FTS5 has no `unaccent` equivalent without a custom tokenizer, so diacritic-insensitive Slovak search would have to be written by hand, and `sqlite-vec` has no ANN index comparable to HNSW, making recall and latency harder to reason about for the demo.
- **Phone-only storage, searched on the device.** Keeps ADR 0025 intact and adds no server-side privacy surface. Rejected because the phone would have to run the embedding model locally and the demo's cross-session questions need one searchable place; it also conflicts with the phone deleting session audio and with running the LLM on the supercomputer.
- **A separate vector database (Qdrant, Weaviate or similar).** Better ANN tooling and less SQL to write for retrieval. Rejected because the hybrid search would then span two systems, with full-text and relational session metadata in one and vectors in another, and because it adds a second service to deploy and wipe for a demo that already has pgvector covering both sides in one query.

## Consequences

- The privacy surface grows substantially. A long-lived plaintext corpus and database credentials become assets to protect. Logical deletion does not erase storage blocks, nor data already copied elsewhere.
- Chunk timestamps depend on STT returning per-segment timestamps. `SpeechToText` currently returns a plain string, so either stage 5.1 extends that contract or chunk timestamps are approximations distributed over the manifest segment boundaries, recorded by `timestamps_exact`.
- Changing the embedding model or the text search configuration requires reindexing the whole corpus. The generated `tsvector` column fixes the configuration at the schema level, and `CREATE TEXT SEARCH CONFIGURATION` has no `IF NOT EXISTS`, so the migration needs an explicit existence guard to stay repeatable.
- Without stemming, a query written in an inflected form may miss on the full-text side and depend entirely on vector similarity. This is accepted for the demo, and is the reason the search is hybrid rather than full-text alone.
- Running a DBMS for a single user contradicts the reasoning in ADR 0030. That reasoning still holds for the MVP; this record justifies the cost only for the demo pipeline and does not retroactively add a database to the MVP deliverable.
- A failure in the memory store must not block a transcript. The phone still receives its transcript per stages 1 to 3 if indexing fails; the summary and the ability to search appear later or report a failure.
- The demo-mode gate means a server started without `MEMORY_DEMO_MODE=1` silently has no memory features. The enrichment refusal must be visible in logs and in the phone's sync status, or this looks like a broken flow rather than a configuration choice.

## Verification

- The pgvector image applies the schema; the cosine HNSW index on embeddings and the GIN index on the generated `tsvector` both exist, and deleting a session row removes its chunks.
- Slovak text containing diacritics is found by a query typed without them. A Russian name, an exact number and an English word are each found. A chunk mixing languages tokenizes into all of its words.
- Hybrid search ranks the expected chunk first for a diacritic-free Slovak query, and full-text alone retrieves an exact number that vector similarity does not rank.
- Deleting a transcript on the phone leaves no chunks, summary or tags on the server, including when the phone was offline at the moment of deletion and retried later. A repeated delete returns `204`.
- After a post-processing flow runs, n8n holds no transcript text in its execution data.
- No audio bytes reach the memory database or its logs, on success and on error.
- A query embedding produced by a model other than the one recorded on the chunks is refused rather than answered.
- An enrichment callback that arrives after the session was deleted is refused with `409` and creates neither a session row nor chunks; re-uploading the same session identifier after a delete does not restore it to memory.
- A server started without `MEMORY_DEMO_MODE=1` refuses enrichment and writes nothing to the memory database. Inserting a session without an explicit test-data value fails.
- No backup, dump or snapshot of the memory database exists in the demo setup, and the full-wipe procedure leaves no sessions, chunks or tombstones.
- The logs of the backend, n8n and the embedding and LLM servers contain no transcript text, chunk text, summary or question text after a full pipeline run, including on error paths.

## Checks performed for this decision

The language decision was verified against `pgvector/pgvector:pg17` rather than taken from documentation. `pg_ts_config` lists no `slovak` entry, `to_tsvector('slovak', ...)` fails with `text search configuration "slovak" does not exist`, and the shipped `tsearch_data` directory contains no Slovak dictionary or stop-word file. The chosen configuration, `simple` plus `unaccent`, matched `Ľubomír Škoda` for the query `Lubomir Skoda`, matched a Russian name and an English word, and tokenized a mixed Russian/Slovak/English chunk. The trade-off was measured on the same instance: the `russian` configuration matches a declined form of a name where the unstemmed configuration does not, which is why morphology is assigned to the vector side. The full schema, both indexes, the generated `tsvector` column and the cascade delete were applied and exercised on that instance with placeholder embeddings.

These checks confirm the schema and the language behaviour only, and they predate the demo-mode gate, the tombstone and the `timestamps_exact` column, none of which have been implemented or exercised. Retrieval quality with a real embedding model, deletion driven from the phone, log hygiene on the serving host, and n8n retention are all unverified and remain in the verification list above.

## Notes after implementation and the merge with main

Added on 2026-11-28, after the record was written and after `main` (multilingual STT, PERUN enrichment, the n8n scaffold) was merged into the implementation branch. The decision above is unchanged; these notes record where the implementation and the surrounding project moved since, so that nobody has to reconstruct it from commits.

- **Number.** This record was drafted as 0038 and renumbered to 0040, then 0041, then 0043, each time because `main` took the number for its own records. `main` now numbers PERUN 0038, multilingual STT 0039 and the n8n records 0040 to 0042.
- **Four languages, not three.** STT supports English, Ukrainian, Russian and Slovak (ADR 0039). Ukrainian is handled like Slovak: PostgreSQL has no stemmer and no stop-word list for it, and `multi` indexes it as it is. Checked on the running database: `ї`, `є`, `ґ` are kept on both sides and match.
- **STT now returns timed segments.** The consequence above that `SpeechToText` "currently returns a plain string" no longer holds. A completed job stores STT's segment timings as exact (`timestamps_exact: true`) and the language chosen on the phone or detected by STT. The plain-string path remains only as a fallback for an adapter without timings.
- **Stop words for questions only.** Migration 002 adds `multi_query`, used to parse questions, which drops English and Russian stop words. The index configuration `multi` is unchanged, so the decision of one configuration for the index stands and nothing was re-indexed. Without it, a function word such as `на` matched unrelated chunks, and with fake embeddings, the planned fallback when the embedding host is down, an unrelated session ranked first.
- **Who creates a session.** The backend registers the session and stores its chunks in one transaction when a job reaches `completed`. The enrichment callback only updates a registered session and never creates one, as decided above. An enrichment without `segments` keeps the existing chunks; an explicit empty list clears them.
- **Callback authentication.** The enrichment callback is signed with HMAC-SHA256 by n8n, using the same scheme as the backend's outgoing webhooks but a separate secret (`WEARABLE_MEMORY_CALLBACK_SECRET`), and the phone token does not open it. The signature covers the body but not the URL, so a shared secret would let a captured outgoing webhook be replayed against the callback.
- **Code location.** Session memory is its own project, `wearable/memory`. The backend reaches it only through `wearable_backend/memory_link.py` and runs as the plain MVP without it.

### Verification status

Checked by automated tests against the running database: schema, indexes and cascade delete; diacritic-insensitive matching in all four languages; hybrid ranking; repeated delete answering `204`; enrichment after a delete refused with `409` and writing nothing; indexing refused outside demo mode; no transcript, summary or question text in the backend's logs on success and refusal paths; a search across embedding models refused; no backup service in the demo setup and a wipe leaving no sessions, chunks or tombstones.

Not yet checked, so the status stays Proposed:

- Deletion driven from the phone, including an offline period and a retry. The server side is done; the phone does not call `DELETE /sessions/{id}` yet.
- n8n holding no transcript text in its execution data.
- No transcript text in the logs of n8n and of the embedding and LLM host.
- Retrieval quality with the real embedding model, and the `max_distance` cutoff for it (`docs/measurements/rag.md`).
