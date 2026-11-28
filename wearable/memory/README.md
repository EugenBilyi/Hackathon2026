# Session memory

Searchable memory of past recordings for the stage 5 demo (ADR 0041): a PostgreSQL database with pgvector, the `wearable_memory` Python package, its migrations, demo data and tests. It is a separate project so the MVP backend's code stays free of it. The full reference, including the HTTP API, is [`docs/contracts/memory-v1.md`](../docs/contracts/memory-v1.md).

## Layout

| Path | Holds |
|---|---|
| `wearable_memory/` | The package: store, search, chunking, embeddings, HTTP router, indexing, CLI tools |
| `migrations/` | Schema, applied in file name order by `wearable-memory-migrate` |
| `seeds/demo-sessions.json` | Invented demo conversations and the questions they must answer |
| `tests/` | Tests of this package alone; database tests skip without `WEARABLE_MEMORY_DSN` |
| `docker-compose.yml`, `.env.example` | The database; copy `.env.example` to `.env` (not committed) |

## How it connects to the backend

The dependency points one way: the backend uses this package; this package imports nothing from the backend. The only backend file that touches it is `backend/wearable_backend/memory_link.py`, which mounts the memory endpoints and indexes each completed job. Without this package installed, the backend runs as the plain MVP and the memory endpoints do not exist.

## Start

```sh
cd wearable/memory
cp .env.example .env              # set MEMORY_DB_PASSWORD and the same password inside WEARABLE_MEMORY_DSN
docker compose up -d              # pgvector/pgvector:pg17, bound to 127.0.0.1 only
pip install -e . -e ../backend    # this package, its commands, and the backend that mounts it
set -a; . ./.env; set +a
wearable-memory-migrate           # --list shows state without applying
wearable-memory-seed              # demo sessions; needs MEMORY_DEMO_MODE=1
```

Then run the backend as usual with the same environment.

`wearable-memory-migrate` applies every `migrations/*.sql` not yet recorded, each in its own transaction, and is safe to repeat. An applied migration whose SQL changed is refused: add a new file instead of editing one that has run. Comment-only edits are ignored.

## Indexing gate

`MEMORY_DEMO_MODE=1` is required before anything is written to memory, by the seed or by a completed job: without it the store refuses to index, so a server started by accident cannot quietly accumulate conversation text. Deletion and search are never gated, because deletion must not depend on configuration.

Embeddings come from `WEARABLE_EMBEDDINGS_BACKEND`. The default, `fake`, produces deterministic vectors with no meaning, enough to exercise the schema and the SQL offline. A corpus indexed that way records the model name `fake-1024`, and searching it with real embeddings is refused rather than answered with noise.

## n8n callback

`POST /jobs/{id}/enrichment` is called by n8n, not the phone, and takes an HMAC signature instead of the phone token: set `WEARABLE_MEMORY_CALLBACK_SECRET` on the backend and the same value in n8n. It must differ from the outgoing webhook secret. The signing scheme is in the contract.

## Tests

```sh
cd wearable/memory
set -a; . ./.env; set +a
pytest -q -rs
```

The database tests empty the memory tables. Reseed afterwards with `wearable-memory-seed --fresh --yes`, or point `WEARABLE_MEMORY_DSN` at a separate database while testing. Integration with the backend is tested in `backend/tests/test_memory_integration.py`.

## Wiping

No backups of this database exist (ADR 0041), so both commands destroy the stored sessions for good.

```sh
wearable-memory-wipe --yes        # drops the schema, container keeps running
docker compose down -v            # removes the container and its volume
```

Run a wipe after the demo. It is also the only way to remove sessions of a phone that was lost, reset or reinstalled, because per-session deletion depends on the phone issuing `DELETE /sessions/{id}`.

## Notes

- `.env` is not committed. The compose file refuses to start without `MEMORY_DB_PASSWORD`.
- The database port is published on `127.0.0.1` only. Do not expose it; the database holds conversation text.
- No backup service is defined here on purpose. A backup would hold text that per-session deletion cannot reach, and adding one needs a new decision.
