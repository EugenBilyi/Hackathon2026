# ADR 0044: Automatic enrichment after STT, delivered with the job result

- Status: accepted for the demo; device check in `measurements/ui.md`
- Scope: backend job runner and store, `GET /jobs/{id}`, phone sync and UI
- Builds on: ADR 0038 (PERUN enrichment component), ADR 0019/0020/0037 (job lifecycle and ACK), ADR 0039 (`Transcript`)
- Changes: roadmap 5.2 — summaries no longer go through n8n; n8n keeps RAG and Ask

## Context

ADR 0038 added `POST /enrich`, but nothing called it: the transcript reached the phone without a summary. The phone acknowledges a job as soon as it saves the transcript, and the ACK deletes the result on the server (ADR 0020, 0037). Enrichment therefore has to be finished and stored with the job before the phone acknowledges it.

Running enrichment before publishing the transcript would delay the transcript by the LLM time: 1–12 s normally (`measurements/llm.md`), but with the current client settings (5 retries × 300 s) up to about 30 minutes when PERUN is down. That contradicts ADR 0038: an LLM outage must not hold back the transcript.

## Decision

- The worker publishes the transcript first: status `completed` with `enrichment_status = "pending"`. It then calls the LLM in the same worker and moves the status to a final value:
  - `completed` — validated summary, action items and topics are stored with the job;
  - `failed` — provider error, timeout or invalid output (the transcript is unaffected);
  - `skipped` — no speech in the transcript (the request schema needs text);
  - `disabled` — automatic enrichment is off or no provider is configured.
- `GET /jobs/{id}` adds `enrichment_status` and `enrichment` (the `/enrich` response object or `null`). Older phones ignore the new fields.
- While the server answers but is still transcribing or summarizing, the phone polls every 8 s; exponential backoff (from 30 s) is kept only for network and server errors. The phone saves and shows the transcript on the first `completed` poll, keeps polling while the enrichment status is `pending`, saves the enrichment, and only then acknowledges the job and releases its audio. A job the server no longer knows (expired, lost) ends with `failed` on the phone.
- The ACK and the 24-hour expiry delete the enrichment together with the transcript. A late enrichment for an acknowledged job is dropped. On server start, `pending` becomes `failed`, because the previous process will not finish it.
- `WEARABLE_ENRICHMENT` = `off` (default) | `auto` | `fake`. `auto` uses the ADR 0038 provider (PERUN or `WEARABLE_LLM_BACKEND=local`); without a key the status is `disabled`, not `failed`. `fake` returns deterministic test data without network, for demos and device checks. Automatic calls use `WEARABLE_ENRICHMENT_TIMEOUT` (45 s) and no retries; `POST /enrich` keeps its own settings.
- Default `off`: every transcript leaves our infrastructure only when the operator turns this on deliberately (ADR 0038 is still conditional).

## Consequences

- The user sees the text as before; the summary follows a few seconds later on the same screen.
- Audio stays on the phone a little longer (until enrichment finishes, at most about 45 s plus one poll).
- A server restart during enrichment leaves the transcript usable and the summary missing (`failed`); re-running it would need the transcript again, which the server deliberately keeps only until the ACK.
- Summaries are produced inside the backend. n8n (roadmap 5.2) is no longer needed for them; it keeps embeddings, RAG and Ask, and can read summaries later from the RAG store.
- Logs carry job id, duration, counts and error types, never transcript or summary text.

## Verification

- Backend tests (`tests/test_enrichment.py`): pending then completed; LLM failure and invalid JSON keep the transcript; no speech → skipped; no provider → disabled; ACK and expiry delete enrichment; late enrichment after ACK dropped; restart turns pending into failed and keeps completed; a completed job is not reprocessed; configuration defaults and short timeout without retries.
- Phone instrumented test: transcript saved and visible while pending, no ACK and audio kept; ACK and audio release only after the final status.
- Devices: with `WEARABLE_ENRICHMENT=fake`, a recording shows the transcript, then "Summarizing…", then the summary; with `auto` and a PERUN key, a real summary with action items.
