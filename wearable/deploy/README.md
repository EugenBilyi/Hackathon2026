# Deployment for the demo pipeline

Covers the memory database from ADR 0040. The backend, STT and LLM hosts are not started from here.

## Memory database

```sh
cp .env.example .env          # then set MEMORY_DB_PASSWORD and the password inside WEARABLE_MEMORY_DSN
docker compose up -d          # pgvector/pgvector:pg17, bound to 127.0.0.1 only
cd ../backend && pip install -e .
wearable-memory-migrate       # reads WEARABLE_MEMORY_DSN; --list shows state without applying
wearable-memory-seed          # demo sessions; needs MEMORY_DEMO_MODE=1
```

The full reference, including the HTTP API, is `docs/contracts/memory-v1.md`.

`wearable-memory-migrate` applies every `backend/migrations/*.sql` not yet recorded, in filename order, each in its own transaction. It is safe to run repeatedly. An applied migration whose contents changed is refused: add a new file instead of editing one that has run.

## Indexing gate

`MEMORY_DEMO_MODE=1` is required before anything is written to memory: the store refuses to index
without it, so a server started by accident cannot quietly accumulate conversation text. Deletion
and search are never gated, because deletion must not depend on configuration.

Embeddings come from `WEARABLE_EMBEDDINGS_BACKEND`. The default, `fake`, produces deterministic
vectors with no meaning, which is enough to exercise the schema and the SQL offline. A corpus
indexed that way records the model name `fake-1024`, and searching it with real embeddings is
refused rather than answered with noise.

## Wiping

ADR 0040 keeps no backups of this database, so both commands destroy the stored sessions for good.

```sh
wearable-memory-wipe --yes    # drops the schema, container keeps running
docker compose down -v        # removes the container and its volume
```

Run a wipe after the demo. It is also the only way to remove sessions belonging to a phone that was lost, reset or reinstalled, because per-session deletion depends on the phone issuing `DELETE /sessions/{id}`.

## Notes

- `.env` is not committed. The compose file refuses to start without `MEMORY_DB_PASSWORD`.
- The database port is published on `127.0.0.1` only. Do not expose it; the database holds conversation text.
- No backup service is defined here on purpose. A backup would hold text that per-session deletion cannot reach, and adding one needs a new decision.
