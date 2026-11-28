# Session memory contract, version 1

Session memory stores searchable text from past recordings so the demo can answer questions about earlier conversations. It is a PostgreSQL database with pgvector, three HTTP endpoints mounted on the backend, and three command-line tools. The code lives in its own project, `wearable/memory` (package `wearable_memory`), separate from the MVP backend. Source of the decision: ADR 0041. Scope: the stage 5 demo pipeline, test recordings only.

Memory never holds audio. It holds session metadata, summaries, action items, tags, and transcript text split into chunks with embeddings.

## At a glance

| Part | Where |
|---|---|
| Project | `wearable/memory`: package `wearable_memory`, migrations, seeds, tests, compose |
| Database | `pgvector/pgvector:pg17`, started by `memory/docker-compose.yml`, published on `127.0.0.1:5433` only |
| Schema | `memory/migrations/*.sql`, applied by `wearable-memory-migrate` |
| HTTP endpoints | `POST /jobs/{session_id}/enrichment`, `POST /ask`, `DELETE /sessions/{session_id}`; mounted by `backend/wearable_backend/memory_link.py` |
| Python API | `wearable_memory.store.MemoryStore` |
| Demo data | `memory/seeds/demo-sessions.json`, loaded by `wearable-memory-seed` |
| Full wipe | `wearable-memory-wipe --yes` or `docker compose down -v` |

## Quick start

From an empty machine to a working `/ask`, using the fake embedder (no GPU, no external service):

```sh
cd wearable/memory
cp .env.example .env              # set MEMORY_DB_PASSWORD, and the same password inside WEARABLE_MEMORY_DSN
docker compose up -d              # wait until `docker compose ps` shows (healthy)
pip install -e . -e ../backend    # this package with its three commands, and the backend
set -a; . ./.env; set +a          # or export the variables another way
wearable-memory-migrate           # Applied 001_memory.sql, Applied 002_query_stopwords.sql
wearable-memory-seed              # Seeded 5 of 5 session(s) with embedding model fake-1024.
```

Then start the backend as usual (see `wearable/README.md`) with the same environment.

Memory is optional for the backend. Without the `wearable-memory` package installed, the memory endpoints are not mounted (`404`) and completed jobs are not indexed; the MVP is otherwise unchanged. With the package installed but `WEARABLE_MEMORY_DSN` unset, the endpoints answer `503` and jobs complete without indexing.

## Configuration

| Variable | Read by | Meaning |
|---|---|---|
| `MEMORY_DB_NAME`, `MEMORY_DB_USER`, `MEMORY_DB_PORT` | compose | Database name, user and host port. Defaults: `wearable_memory`, `wearable`, `5433`. |
| `MEMORY_DB_PASSWORD` | compose | Required; compose refuses to start without it. |
| `WEARABLE_MEMORY_DSN` | backend, all tools, tests | `postgresql://USER:PASSWORD@127.0.0.1:PORT/NAME`. Without it the memory endpoints answer `503` and the database tests are skipped. |
| `MEMORY_DEMO_MODE` | backend, seed | Must be exactly `1` for anything to be written to memory. Search and delete ignore it. |
| `WEARABLE_EMBEDDINGS_BACKEND` | backend, seed | `fake` (default) or `http`. |
| `WEARABLE_EMBEDDINGS_URL` | `http` backend | Base URL of an OpenAI-compatible server; the client calls `{URL}/v1/embeddings`. |
| `WEARABLE_EMBEDDINGS_MODEL` | `http` backend | Default `bge-m3`. The model must return 1024 dimensions or every request is refused. |
| `WEARABLE_EMBEDDINGS_API_KEY` | `http` backend | Optional; sent as `Authorization: Bearer`. |
| `WEARABLE_MEMORY_CALLBACK_SECRET` | backend | The secret n8n signs enrichment callbacks with. Must differ from the outgoing webhook secret (`N8N_DEMO_WEBHOOK_SECRET`). Without it the callback answers `503`. Read on every request, so rotating it needs no restart. |

`memory/.env` is not committed. `memory/.env.example` lists every variable.

## Who writes what

A session goes through four calls. Each has one owner.

1. **Register and index** (backend, automatically, right after a job reaches `completed`): the job's transcript is chunked, embedded and stored together with the session row, in one transaction, so a session never appears in search without its text. **This is the only path that creates a session.** It writes what the backend knows and never touches the summary, action items or tags, so a re-uploaded recording that completes again cannot wipe n8n's work. Details below.
2. **Enrich** (n8n, after the LLM step): `POST /jobs/{session_id}/enrichment` attaches summary, action items, tags and optionally transcript segments. The backend chunks and embeds the segments itself. Enrichment never creates a session: an unregistered identifier is refused with `404`.
3. **Ask** (phone): `POST /ask` returns the best-matching chunks.
4. **Delete** (phone, when the user deletes a transcript): `DELETE /sessions/{session_id}` removes the session and its chunks and records a tombstone. A tombstoned session can never be registered or enriched again, so neither a late n8n callback nor a later re-upload of the same recording brings it back.

### What a completed job writes

The backend calls `wearable_memory.indexing.index_completed_session` after the job's result is stored. By then the phone can already fetch its transcript, so indexing can neither delay nor fail it: any error is logged by class name and the job stays `completed`.

| Field | Value | Source |
|---|---|---|
| `session_id` | the job's identifier | manifest |
| `incomplete` | the manifest's flag | manifest |
| `duration_ms` | end of the last segment | manifest |
| `recorded_at` | the moment the job completed | server clock. The manifest carries no wall-clock time, so this is an upper bound on when the recording was made, not the recording time itself. |
| `language` | the language the user chose on the phone (`X-Speech-Language`), else STT's detection; null when STT detected it per segment for a conversation that switches languages | STT result (ADR 0039) |
| `timestamps_exact` | `true` | STT reports timed segments, and chunk bounds fall on them |
| `is_test_data` | `true` | the policy of demo mode, the only mode that indexes; not a judgement about the audio |
| chunks | STT's timed segments, chunked and embedded; gaps of an incomplete recording carry no text and are skipped | STT result |

Nothing is written, and nothing fails, when the server is not in demo mode, when `WEARABLE_MEMORY_DSN` is unset or the database is down, or when the session was deleted.

`index_completed_session` also accepts a plain string, for an STT adapter that reports no timings. The text is then spread over the manifest's segments by duration and stored with `timestamps_exact: false`. The backend's current STT always reports timings.

## HTTP API

### Common rules

- `/ask` and `DELETE /sessions/{session_id}` are phone endpoints: they require `Authorization: Bearer <token>`, the same token the phone uses for `/jobs`. A missing or revoked token is `401`.
- The enrichment callback is a server-to-server endpoint: it requires an HMAC signature instead (see below), and the phone token does not open it.
- Request and response bodies are JSON in UTF-8.
- Session identifiers are UUIDs. The server normalises them to lowercase with hyphens.
- Error bodies are `{"detail": "<short reason>"}`. They never contain transcript text.

| Status | Meaning | Client should |
|---|---|---|
| `401` | Phone endpoints: missing or revoked token. Callback: missing, invalid or stale signature | Phone: get a new token. n8n: check the secret and the clock; do not retry blindly |
| `403` | Enrichment on a server without `MEMORY_DEMO_MODE=1` | Stop; fix server configuration |
| `404` | Enrichment for an unregistered session or a non-UUID | Not retry blindly; the session must be registered first |
| `409` | Enrichment for a deleted session | Drop the enrichment; the user deleted it |
| `422` | Request fails validation (limits below) | Fix the request |
| `500` | Corpus built with another embedding model (`detail` says re-index), or an unexpected failure | Not retry; tell the operator |
| `503` | Memory database not configured or unreachable, embedding service down, or (callback) no callback secret configured. Carries `Retry-After: 30` except for the missing secret | Retry later; for the missing secret, configure the server |

### `POST /jobs/{session_id}/enrichment`

Called by n8n. Replaces the session's summary, action items, tags and chunks; calling it again with the same body is safe and produces the same state.

**Authentication.** The request is signed with HMAC-SHA256, the same scheme the backend uses for its own webhooks to n8n (`wearable_backend/orchestration/n8n.py`), so n8n needs one signing step for both directions:

```
X-Wearable-Timestamp: <unix time in seconds>
X-Wearable-Signature: sha256=<hex of HMAC-SHA256(WEARABLE_MEMORY_CALLBACK_SECRET, timestamp + "." + body)>
```

The signature covers the exact body bytes as sent. A timestamp more than 300 seconds from the server's clock is refused, so a captured request goes stale; a replay within that window is harmless, because enrichment replaces state and the same body gives the same result.

The callback secret must be a different one from the outgoing webhook secret. The signature covers the timestamp and the body but not the URL, so with one shared secret a captured backend-to-n8n webhook, which also carries `segments`, could be replayed against this endpoint and overwrite a session's summary.

In Python, the reference implementation is `wearable_memory.signing.sign(secret, timestamp, body)`:

```python
import hashlib, hmac, json, time
body = json.dumps(payload).encode("utf-8")
timestamp = str(int(time.time()))
signature = "sha256=" + hmac.new(secret.encode(), timestamp.encode() + b"." + body, hashlib.sha256).hexdigest()
```

| Field | Type | Limits |
|---|---|---|
| `summary` | string or null | up to 20 000 characters |
| `action_items` | array of objects or null | free-form objects, for example `{"task", "owner", "due"}` |
| `tags` | array of strings or null | up to 50 |
| `timestamps_exact` | boolean or null | `true` when segment timings came from STT; null keeps the value set at registration |
| `segments` | array or absent | up to 5 000; each `{start_ms, end_ms, text}`, `0 ≤ start_ms ≤ end_ms ≤ 1 800 000`, `text` up to 10 000 characters |

`summary`, `action_items` and `tags` are replaced, not merged: omitting one writes null. `segments` is different, so that a summary-only callback cannot wipe the searchable text:

- `segments` absent: existing chunks stay as they are.
- `segments: []`: existing chunks are removed.
- `segments: [...]`: existing chunks are replaced by chunks built from these segments.

The response's `chunks` is the number of chunks the session holds after the call.

```http
POST /jobs/5eed0000-0000-4000-8000-000000000003/enrichment
Content-Type: application/json
X-Wearable-Timestamp: 1764340000
X-Wearable-Signature: sha256=<computed as above>

{"summary": "Standup moves to Thursday.", "tags": ["standup"],
 "segments": [{"start_ms": 0, "end_ms": 10000, "text": "Standup moved to Thursday"}]}
```

```json
{"session_id": "5eed0000-0000-4000-8000-000000000003", "chunks": 1}
```

Statuses: `200`, `401`, `403`, `404`, `409`, `422`, `500`, `503`.

### `POST /ask`

Called by the phone. Embeds the question, runs hybrid search, returns chunks. No LLM is involved in version 1; generating an answer from the chunks is the n8n "ask" flow's job.

| Field | Type | Limits |
|---|---|---|
| `question` | string | 1 to 2 000 characters. Sent in the body, never the URL, so it stays out of access and proxy logs. |
| `limit` | integer | 1 to 20, default 5 |
| `max_distance` | number or null | 0 to 2, cosine distance cutoff for the vector side; null means no cutoff (see Search) |

```json
{"question": "Koľko eur doniesol Lubomir Skoda?", "limit": 2}
```

```json
{
  "found": true,
  "count": 2,
  "hits": [
    {
      "session_id": "5eed0000-0000-4000-8000-000000000001",
      "start_ms": 0,
      "end_ms": 58000,
      "text": "Ahoj, takže Ľubomír Škoda dnes doniesol zmluvu na dodávku serverov. …",
      "timestamps_exact": true,
      "score": 0.0328
    }
  ]
}
```

Nothing found is always exactly `{"found": false, "count": 0, "hits": []}` with status `200`, including when `max_distance` removed every candidate.

`timestamps_exact: false` means the times were approximated from the recording's segment boundaries. The interface may show such a time as approximate or not at all, but must not offer it as a precise jump-to point (ADR 0041).

`score` is a reciprocal-rank-fusion value, useful only for ordering within one response. Do not compare scores across questions or show them as a percentage.

Statuses: `200`, `401`, `422`, `500`, `503`.

### `DELETE /sessions/{session_id}`

Called by the phone after the user deletes a transcript. Returns `204` every time: for a session that existed, for one already deleted, for one never seen, and for an identifier that is not a UUID. Absence of the data is the intended end state.

The exception is `503`, when the memory database is unreachable. The phone must keep the delete queued and retry until it gets `204`. A `204` without the tombstone written would let the phone forget a deletion the server never made. An unexpected server failure is `500`; treat it like `503` and retry.

Statuses: `204`, `401`, `500`, `503`.

## Search

`/ask` and `MemoryStore.search` combine two rankings by reciprocal rank fusion (`1 / (60 + rank)` per side, summed):

- **Vector side**: cosine distance between the question's embedding and each chunk's, through an HNSW index. Carries meaning and inflected forms.
- **Full-text side**: carries names, numbers and exact tokens.

Behaviour to know:

- **Four languages, one configuration.** English, Russian, Slovak and Ukrainian, the languages STT supports (ADR 0039), share the `multi` configuration: lowercase plus diacritic folding, no stemming. `Lubomir Skoda` finds `Ľubomír Škoda`; Ukrainian `ї`, `є`, `ґ` are kept as they are on both sides, so they match. PostgreSQL has no Slovak or Ukrainian stemmer or dictionary, so per-language configurations were not an option (ADR 0041).
- **No stemming means inflected forms differ.** `zmluva` does not match `zmluvu` on the full-text side; the vector side has to carry it.
- **Any matching term counts.** The question's terms are joined with OR, and chunks matching more terms rank higher. With AND, one inflected word would discard a chunk whose names matched exactly. Quoted phrases (`"standup moved"`) stay phrases.
- **Stop words are removed from the question, not the index.** English and Russian function words (`the`, `на`, `с`) are dropped while parsing the question (`multi_query`, migration 002). Without that, they matched nearly every chunk and could push an unrelated session to the top. PostgreSQL has no Slovak or Ukrainian stop-word list: Slovak function words still count, and so do Ukrainian ones except those shared with Russian (`на`, `про`).
- **Without `max_distance` the vector side always returns candidates**, however unrelated, so a search without a cutoff is rarely empty. Pass `max_distance` to make "nothing relevant" possible. The right value depends on the real embedding model and has not been measured yet.
- **A full-text match outranks a vector-only match while the corpus fits the candidate window.** With at most `candidates` (50) chunks, every chunk gets a vector rank, and at the default constants any chunk matching a question word then outranks any chunk matched by vectors alone. That is why fake embeddings are harmless for the demo: every seed question finds its session first with fake vectors. In a larger corpus a text-matched chunk can fall outside the vector window, and with fake embeddings random vector noise can then outrank it.
- **One model per corpus.** Every chunk records its embedding model. A search with a different model is refused with `500` and a re-index hint rather than answered with meaningless distances. The fake embedder's model is `fake-1024`, deliberately not a real name.

## Database schema

Created by `001_memory.sql` and `002_query_stopwords.sql`.

`sessions`, one row per recording:

| Column | Type | Notes |
|---|---|---|
| `session_id` | uuid, primary key | Same identifier as the job and the manifest |
| `recorded_at` | timestamptz | Required |
| `duration_ms` | integer ≥ 0 | Required |
| `incomplete` | boolean | Required; `true` for an interrupted recording |
| `language` | text | Detected once per recording by STT |
| `timestamps_exact` | boolean | Required, no default |
| `summary`, `action_items` (jsonb), `tags` (text[]) | | Written by enrichment |
| `is_test_data` | boolean | Required, no default: an unmarked row is an error |
| `created_at` | timestamptz | Default `now()` |

`chunks`, many per session:

| Column | Type | Notes |
|---|---|---|
| `id` | bigserial | |
| `session_id` | uuid | `REFERENCES sessions ON DELETE CASCADE`: deleting a session removes its chunks |
| `chunk_index` | integer ≥ 0 | Unique per session |
| `start_ms`, `end_ms` | integer | `end_ms ≥ start_ms`; always on a segment boundary |
| `text` | text | |
| `language` | text | Copy of the session's value |
| `embedding` | vector(1024) | HNSW index, cosine operator class |
| `embedding_model` | text | Required |
| `tsv` | tsvector | Generated from `text` with `multi`; GIN index |

`deleted_sessions`: `session_id` (primary key) and `deleted_at`. Identifiers only, never content.

`schema_migrations`: applied file names and checksums.

Text search: `multi` (index; `simple` plus `unaccent`), `multi_query` (questions; `multi` plus English and Russian stop words). Dictionaries `multi_stop_en`, `multi_stop_ru`.

## Python API

For code that uses memory directly (`from wearable_memory.store import MemoryStore`). One connection guarded by a lock; safe to share across request threads.

| Method | Does | Raises |
|---|---|---|
| `MemoryStore(embedder, dsn=None, demo_mode=None)` | Connects; `demo_mode=None` reads `MEMORY_DEMO_MODE` | `MemoryNotConfigured` |
| `register_session(record)` | Creates or refreshes metadata | `DemoModeRequired`, `SessionDeleted` |
| `apply_enrichment(session_id, chunks, *, summary, action_items, tags, timestamps_exact)` | Replaces enrichment; replaces chunks unless `chunks=None`; returns the chunk count afterwards | `DemoModeRequired`, `SessionDeleted`, `SessionNotRegistered`, `EmbeddingError` |
| `upsert_session(record, chunks)` | Writes a whole session in one call. Seeding and tests only | as above |
| `delete_session(session_id)` | Deletes and tombstones; returns whether a row existed | — |
| `is_deleted(session_id)` | Tombstone check | — |
| `search(query, limit=5, candidates=50, rrf_k=60, max_distance=None)` | Hybrid search; returns `SearchHit` tuples | `EmbeddingModelMismatch`, `MixedEmbeddingModels`, `EmbeddingError` |
| `close()` | Closes the connection | — |

Chunks come from `wearable_memory.chunking.chunk_transcript(transcript)`, which takes a `wearable_memory.transcript.Transcript`. Embeddings are produced before any transaction opens, so a slow embedding host never holds the database.

## Command-line tools

All read `WEARABLE_MEMORY_DSN` or take `--dsn`. Each also runs as `python -m wearable_memory.<name>` if the console script is not installed yet.

| Command | Does |
|---|---|
| `wearable-memory-migrate` | Applies pending migrations in file name order, each in its own transaction. Safe to repeat. `--list` shows state. Refuses an applied file whose SQL changed; comment-only edits are ignored. |
| `wearable-memory-seed` | Loads the demo sessions through `register_session` and `apply_enrichment`. Requires `MEMORY_DEMO_MODE=1`. Safe to repeat. A session deleted earlier is skipped, not revived. `--fresh --yes` empties memory first, tombstones included, and refuses if any session is not test data. `--file` loads another seed file. |
| `wearable-memory-wipe --yes` | Drops every memory table and text search object. Run `wearable-memory-migrate` afterwards to recreate the schema. |

## Demo data

`memory/seeds/demo-sessions.json` holds invented conversations: Slovak, Russian, English and mixed Slovak/English, one interrupted recording, one with approximate timings. Every identifier starts with `5eed`.

The `questions` array lists demo questions and the session each must find first. A test checks every one of them against the database with fake embeddings, so editing the seed file cannot silently break the demo. To add a session, append it to `sessions` (timezone offset required on `recorded_at`, segments in order without overlap), add a question for it, and run `pytest tests/test_seed.py` in `wearable/memory`.

## Privacy rules

From ADR 0041; each is enforced in code or configuration, not only stated.

- Test recordings only. Indexing needs `MEMORY_DEMO_MODE=1`, and every row must state `is_test_data` explicitly.
- No transcript text, chunk text, summary or question in any log. The backend logs identifiers, counts and exception class names. Unexpected database errors are logged without their message, because a PostgreSQL constraint error carries the failing row, which here is conversation text. A test drives success and refusal paths and fails on any leak.
- No backups of the memory database. A backup would hold text that per-session deletion cannot reach.
- The database port is bound to `127.0.0.1`.
- Transcript text does travel to the embedding host when `WEARABLE_EMBEDDINGS_BACKEND=http`. That host must be reached through a tunnel or an authenticated TLS proxy and must not persist requests. The client never writes submitted text into logs or error messages.
- After the demo, wipe. A wipe is also the only way to remove sessions of a phone that was lost or reinstalled, since per-session deletion depends on the phone.

## Testing

```sh
cd wearable/memory                # the package on its own
set -a; . ./.env; set +a
pytest -q -rs

cd ../backend                     # backend, including its integration with memory
pytest -q -rs
```

Without `WEARABLE_MEMORY_DSN` the database tests are skipped with a pointer to `memory/README.md`; the rest still run. Without the `wearable-memory` package installed, the backend's memory integration tests are skipped.

**The database tests empty the memory tables.** Running them against the demo database destroys the seeded data. Reseed afterwards with `wearable-memory-seed --fresh --yes`, or point `WEARABLE_MEMORY_DSN` at a separate database while testing.

## Troubleshooting

| Symptom | Cause | Fix |
|---|---|---|
| Memory endpoints answer `503` with `Memory is not available` | `WEARABLE_MEMORY_DSN` unset, or the database is down | Export the variable; `docker compose ps` should show `(healthy)` |
| Enrichment answers `401` | Signature missing or wrong, secret differs between n8n and the backend, the body was re-serialised after signing, or the clocks differ by more than 300 s | Sign the exact bytes you send; compare secrets; check NTP |
| Enrichment answers `503` with `Callbacks are not configured on this server` | `WEARABLE_MEMORY_CALLBACK_SECRET` is unset | Set it on the backend and the same value in n8n |
| Enrichment answers `403` | Server started without `MEMORY_DEMO_MODE=1` | Restart the backend with it set |
| Enrichment answers `404` for a real session | The session was never indexed: its job has not completed yet, or completed while the server was not in demo mode or memory was unavailable | Wait for `completed`; check `MEMORY_DEMO_MODE=1` and the backend log line `Memory indexing for job …` |
| `/ask` answers `500` with a re-index hint | The corpus was built with another embedding model, for example seeded with `fake` and queried with `http` | `wearable-memory-seed --fresh --yes` with the model you will query with |
| `/ask` always returns hits, even for nonsense | No `max_distance` | Pass `max_distance` |
| `wearable-memory-migrate` says a file changed after it was applied | An applied migration's SQL was edited | Add a new migration instead. A demo database can be reset with `wearable-memory-wipe --yes` and migrated again. Databases migrated before the first ADR renumbering (0038 → 0040) need this once; later renumberings only touched comments, which the check ignores. |
| `wearable-memory-seed: command not found` | The memory package is not installed | `pip install -e .` in `wearable/memory`, or `python -m wearable_memory.seed` |
| Seed prints `skipped: deleted earlier, not revived` | That session was deleted; its tombstone blocks it | `wearable-memory-seed --fresh --yes` |
| Demo data vanished | The test suite ran against the demo database | Reseed |

## Open issues

- **A job that completed while memory was off is never indexed later.** Indexing happens once, at completion. Re-uploading the recording indexes it.
- **`max_distance` is not calibrated** for `bge-m3`; a measurement on the seed set is planned (`docs/measurements/rag.md`).
- **Slovak and Ukrainian function words are not filtered** from questions; PostgreSQL ships no stop-word list for either.

## Versioning

This is version 1. Adding an optional request field or a response field is compatible. Removing or renaming a field, changing a status code's meaning, or changing the embedding dimension is a new version, with a new ADR when it changes what is stored or for how long.
