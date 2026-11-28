# ADR 0038: PERUN for transcript enrichment

- Status: conditionally accepted (real API and Russian-language quality still need verification)
- Scope: post-MVP transcript enrichment on the backend

## Context

After the watch-to-phone-to-STT path produces a transcript, the project needs structured summaries, action items and topics. The roadmap allows an open-weights instruction model exposed through an OpenAI-compatible API so that the selected model can be replaced without changing clients or orchestration.

TU Košice provides PERUN for the hackathon at an HTTPS endpoint with an OpenAI-compatible chat API. The service is temporary, selected per environment by base URL, API key and model name, and is not available to the Android apps directly. A separate LLM service would add another process, deployment unit, internal network boundary and secret configuration without a current consumer that requires an independent service.

## Decision

- Use PERUN's OpenAI-compatible API for transcript enrichment during the hackathon. The initial model is `deepseek-v4.1-flash`; changing the model must not require code changes.
- Keep the integration as `wearable_backend.llm`, inside the existing FastAPI backend package. The backend alone owns the provider secret and makes provider calls; Android clients and n8n do not receive the PERUN key.
- Read `PERUN_BASE_URL`, `PERUN_API_KEY`, `PERUN_MODEL` and `PERUN_TIMEOUT_SECONDS` from the backend environment. Store local development values in ignored `backend/.env`; commit only `backend/.env.example` without a key.
- Expose enrichment through authenticated backend `POST /enrich`. The phone token guard remains the server-side authorization boundary. The endpoint receives transcript text and segment timestamps only; audio is never sent to PERUN.
- Keep provider access behind `EnrichmentProvider` and use the OpenAI client with the PERUN base URL, bounded retries and a configurable timeout. The model name is not prefixed with `perun/`, because that prefix belongs to editor tooling rather than the chat-completions API.
- Keep prompts versioned inside the Python package at `wearable_backend.llm.prompts`. Request a JSON schema for `summary`, `action_items` and `topics`, then validate the actual response with Pydantic before returning or saving it.
- Use fields `owner` and `due_date` only when explicitly stated by the source transcript. Use timestamps only for supported source passages. Invalid, empty or unparseable provider output is an error, not a successful empty enrichment.
- Treat enrichment as post-processing: an LLM outage must not invalidate or delete a completed STT transcript.
- Prepare an OpenAI-compatible local fallback for later demo use. It must implement the same enrichment contract so that only environment configuration changes, rather than application code, are required.

## Consequences

- The LLM can be used from the existing backend deployment without starting and authenticating a second HTTP service.
- PERUN receives transcript plaintext, so the architecture remains explicitly non-end-to-end encrypted. Logs, errors and request diagnostics must not contain transcripts or API keys.
- Provider availability, latency, rate limits and quality outside the local fake tests are external dependencies. PERUN is a hackathon service; production or post-hackathon deployment requires a replacement provider or a self-hosted compatible model.
- Enrichment output is currently returned from the endpoint but is not yet persisted by the job store or delivered automatically to the phone. Persistence, n8n orchestration and result UI remain roadmap work and require their own lifecycle decisions.
- If several consumers need model access later, they should call an authenticated backend boundary rather than access PERUN directly with a shared mobile or n8n key.

## Verification

- Unit tests cover the exact OpenAI model name, versioned system prompt, JSON schema request, strict Pydantic validation and authenticated FastAPI endpoint.
- A real `POST /enrich` succeeds against PERUN with a Russian transcript containing explicit owners and dates, and returns source-consistent JSON.
- Missing or invalid `PERUN_API_KEY` produces `503`; provider failure or invalid provider output produces `502` and never looks like a successful empty result.
- A failed LLM call leaves an existing STT transcript and job result intact.
- No source, documentation or example file committed to Git contains a real API key. `backend/.env` is ignored.
- Before demo sign-off, test a representative 30-minute transcript for Russian quality, token limits, latency and the requested model's current availability.
