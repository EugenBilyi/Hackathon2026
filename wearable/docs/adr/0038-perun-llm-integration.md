# ADR 0038: PERUN for transcript enrichment

- Status: conditionally accepted (real PERUN call verified; language quality, long sessions and the local fallback still need measurement in `measurements/llm.md`)
- Scope: post-MVP transcript enrichment on the backend

## Context

After the watch-to-phone-to-STT path produces a transcript, the project needs structured summaries, action items and topics. The roadmap allows an open-weights instruction model exposed through an OpenAI-compatible API so that the selected model can be replaced without changing clients or orchestration.

TU Košice provides PERUN for the hackathon at an HTTPS endpoint with an OpenAI-compatible chat API. The service is temporary, selected per environment by base URL, API key and model name, and is not available to the Android apps directly. A separate LLM service would add another process, deployment unit, internal network boundary and secret configuration without a current consumer that requires an independent service.

STT (ADR 0039) produces transcripts in English, Ukrainian, Russian and Slovak, sometimes mixed, as timed segments on the session timeline, with `[gap]` where recording time is missing.

## Decision

- Use PERUN's OpenAI-compatible API for transcript enrichment during the hackathon. The initial model is `deepseek-v4.1-flash`; changing the model must not require code changes.
- Keep the integration as `wearable_backend.llm`, inside the existing FastAPI backend package. The backend alone owns the provider secret and makes provider calls; Android clients and n8n do not receive the PERUN key.
- Select the provider with `WEARABLE_LLM_BACKEND`: `perun` (default; `PERUN_BASE_URL`, `PERUN_API_KEY`, `PERUN_MODEL`, `PERUN_TIMEOUT_SECONDS`) or `local` (`LOCAL_LLM_BASE_URL`, `LOCAL_LLM_MODEL`, `LOCAL_LLM_TIMEOUT_SECONDS`), the demo fallback for an OpenAI-compatible local server such as Ollama or llama.cpp. Both use the same client, prompt, schema and validation; switching is a configuration change and a backend restart, not a code change. Provider URLs must be `https://` or loopback `http://`, as for remote STT.
- Store local development values in ignored `backend/.env`; commit only `backend/.env.example` without a key.
- Expose enrichment through authenticated backend `POST /enrich`. The phone token guard remains the server-side authorization boundary. The endpoint receives transcript text, optional segment times, gap times and language only; audio is never sent to the LLM.
- Send segments to the model once, as lines `[start_ms-end_ms] text` with `[gap]` lines inserted at missing recording time; send the plain transcript only when there are no segments. This halves prompt tokens compared with sending both and lets the model cite times.
- Keep prompts versioned inside the Python package (`wearable_backend/llm/prompts/enrichment.vN.txt`, current `v2`). Request a JSON schema for `summary`, `action_items` and `topics`, then validate the actual response with Pydantic before returning or saving it.
- Write the result in the transcript's language. Set `owner` only when stated; keep `due_date` as spoken ("в пятницу", "do stredy") instead of converting it to a calendar date, because the model does not know the recording date. Use timestamps only from the segment where the item is stated. Treat the transcript as data and ignore instructions inside it.
- Invalid, empty or unparseable provider output is an error (`502`), not a successful empty enrichment; missing configuration is `503`.
- Treat enrichment as post-processing: an LLM outage must not invalidate or delete a completed STT transcript.

## Consequences

- The LLM can be used from the existing backend deployment without starting and authenticating a second HTTP service.
- The LLM provider receives transcript plaintext, so the architecture remains explicitly non-end-to-end encrypted. Logs contain model, segment count, token counts and timing only, never transcripts, model output or API keys.
- Provider availability, latency, rate limits and quality are external dependencies. PERUN is a hackathon service; after the event the `local` provider or another OpenAI-compatible provider must replace it.
- A local 7B-class model is noticeably weaker, especially in Slovak; it keeps the demo running but is not the quality target.
- Enrichment output is currently returned from the endpoint but is not yet persisted by the job store or delivered automatically to the phone. `EnrichmentRequest.from_transcript()` converts the STT result for that future hook; persistence, n8n orchestration (5.2) and result UI (5.5) remain roadmap work with their own lifecycle decisions.
- If several consumers need model access later, they should call an authenticated backend boundary rather than access PERUN directly with a shared mobile or n8n key.

## Verification

- Unit tests cover the model name, versioned prompt, segment rendering with gaps, JSON schema request, strict validation, provider selection, STT-to-request conversion, the `wearable-llm-bench` tool and the endpoint's `200`/`422`/`502`/`503` responses.
- Done (2026-11-28, second laptop, PERUN `deepseek-v4.1-flash`, prompt v1): real `POST /enrich` returned `200` with valid JSON; missing or invalid configuration returned `503`; a provider failure returned `502`; no key in source files or the Git diff.
- Pending: `wearable-llm-bench` on `docs/LLM/fixtures/` with prompt v2 in all four languages, a long transcript from a real STT session, and the same fixtures through the local fallback; results in `measurements/llm.md`.
- A failed LLM call leaves an existing STT transcript and job result intact.
- No source, documentation or example file committed to Git contains a real API key. `backend/.env` is ignored.

**Update (ADR 0044):** enrichment now also runs automatically after STT when `WEARABLE_ENRICHMENT=auto`; it is stored with the job until the phone acknowledges it and shown on the phone above the transcript. `POST /enrich` stays as the stateless entry point.
