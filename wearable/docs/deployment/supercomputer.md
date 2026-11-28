# What runs on the supercomputer (PERUN)

Status: plan, 2026-11-28. The supercomputer is PERUN (TU Košice), provided for the hackathon as a hosted OpenAI-compatible API (`docs/LLM/instruction.md`, ADR 0038). We do not deploy LLM or embedding servers ourselves; the open question is speech-to-text. Roadmap: stages 5.1, 5.3 and 5.4.

## Split of responsibilities

| Component | Where | Notes |
| --- | --- | --- |
| FastAPI backend (jobs, phone tokens, ZIP validation, `/enrich`) | backend host (laptop now, VM later) | Stable HTTPS endpoint for the phone; the only holder of the PERUN key (ADR 0038). |
| n8n | backend host | Calls backend endpoints such as `POST /enrich`; never receives the PERUN key. |
| PostgreSQL + pgvector | backend host | Persistent data; stores `Transcript.segments` and vectors (5.4). |
| **LLM** (summary, action items, topics, RAG answers) | **PERUN API** | `deepseek-v4.1-flash` by default (`PERUN_MODEL`); `gpt-oss-120b` is faster and noted for good Slovak. Already integrated in `wearable_backend.llm`. |
| **Embeddings** | **PERUN API** | `bge-m3` (1024 dimensions, multilingual) or `qwen3-embedding-4b` via `/v1/embeddings`. The dimension fixes the pgvector column; agree on it before the first insert. |
| **STT** | **open**: backend CPU now, a GPU server later | PERUN does not list a speech-to-text model. See below. |

```
phone ──HTTPS──▶ backend host (FastAPI, n8n, Postgres)
                   ├─ STT: local faster-whisper (CPU)  ──or──▶ our GPU STT server /v1/audio/transcriptions
                   └─ HTTPS + PERUN key ──▶ api.telit-hackathon2026.com/v1
                                              ├─ /chat/completions  (deepseek-v4.1-flash, gpt-oss-120b, …)
                                              └─ /embeddings        (bge-m3, qwen3-embedding-4b)
```

Only transcript text and segment timestamps go to PERUN; audio never does (ADR 0038). Audio goes only to our own STT (ADR 0039).

## Speech-to-text: options

The backend already supports a remote STT server through an OpenAI-compatible `POST /v1/audio/transcriptions` (`WEARABLE_STT_BACKEND=remote`, `WEARABLE_STT_URL`, `WEARABLE_STT_MODEL`, `WEARABLE_STT_API_KEY`). The response must include `segments` with `start`, `end`, `text`; otherwise the transcript loses its timestamps.

1. **Local CPU (current, works).** `large-v3-turbo` int8 on the laptop: near verbatim for en/uk/ru, Slovak with the phone's language setting; about 0.4–0.8× real time, so a 30-minute session takes 12–25 minutes (`measurements/stt.md`). Enough for short demo recordings.
2. **Ask the PERUN organizers to serve a Whisper model** on the same API (`/v1/audio/transcriptions`), for example `whisper-large-v3-turbo` through vLLM. Then only environment variables change. This sends audio to PERUN, which needs the data-policy check below.
3. **Our own GPU STT server** on any machine with an NVIDIA GPU (a team member's PC, a cloud VM, or a PERUN node if they allow user jobs): speaches (faster-whisper with the OpenAI API) or vLLM serving Whisper; optionally NVIDIA Canary-1B-v2 / Parakeet-TDT-0.6B-v3 behind a small FastAPI wrapper. About 3–6 GB of GPU memory; reachable from the backend over an SSH tunnel (`http://127.0.0.1:9000` is allowed for loopback tunnels).

## Questions for the PERUN organizers

1. Can they add a speech-to-text model (Whisper `large-v3-turbo` or `large-v3`) to the API, or allow us to run one GPU service on PERUN for the demo?
2. Data policy: transcripts (and, with option 2 or 3 on PERUN, audio) are personal data. Is anything logged or retained by the platform, and for how long?
3. Rate and token limits of our team budget for a 30-minute transcript enrichment and for embedding all chunks; whether models can be kept awake during the presentation slot.
4. Is the service available on the demo day until the end of the presentations?

## What we prepare

- [x] Backend: remote STT adapter, PERUN enrichment component (`wearable_backend.llm`) with a local fallback, `.env.example` with LLM settings, `wearable-llm-bench`.
- [ ] Add `WEARABLE_STT_*` remote settings to `backend/.env.example` once an STT server exists.
- [ ] Embedding client for 5.4 through the backend (same key ownership as `/enrich`), model and dimension agreed with the database work.
- [ ] Smoke test script: `/health`, one transcription, one `/enrich`, one embedding.
- [ ] If a GPU STT server becomes available: `wearable-stt-bench --backend remote` on test recordings in en, uk, ru and sk; results added to `measurements/stt.md`.
