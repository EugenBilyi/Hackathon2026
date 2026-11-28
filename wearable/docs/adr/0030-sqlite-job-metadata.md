# ADR 0030: SQLite for jobs in the single-user MVP

- Status: accepted; partially superseded by ADR 0040 (pending its acceptance)
- Scope: persistent server metadata

## Context

The server must survive a restart for tokens, job statuses, and results, but audio can be re-obtained from the phone (ADR 0020). Vector memory and PostgreSQL/pgvector are not part of the MVP result (ADR 0024).

## Decision

- Use SQLite for the token verifier, job status, and the temporary text result. Do not write audio bytes or files to the database, and do not use SQLite as a queue of raw speech.
- On server startup, mark jobs interrupted during processing as requiring a re-upload from the phone. A finished result remains available until the phone confirms it or until the deletion deadline from ADR 0021.
- Keep a durable link between the job and the session identifier so that repeated requests do not produce two visible results.

## Consequences

- For a single user there is no need to deploy a separate DBMS; if pgvector is needed later, migration is discussed as a standalone decision.
- SQLite, its journal, and backups may contain temporary plaintext. Access to the DB files is restricted; the deletion policy must account for remnants in auxiliary files and rule out long-lived copies. Logical deletion does not guarantee physical erasure on an SSD.
- Asynchronous processing, the job count limit, and failure after a restart must be verified without assuming that server working memory survives a process stop.

## Verification

- After a restart, a finished result is available until deletion per ADR 0021, and interrupted processing correctly requests a re-upload.
- A repeated request with the same session identifier does not create a second visible result.
- The SQLite files, its journal, and backups contain no audio bytes; the token verifier does not reveal the plaintext token.
