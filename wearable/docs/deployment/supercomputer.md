# What runs on the supercomputer

Status: plan, 2026-11-28. Nothing is deployed yet; access details and the way services can run there are unknown. Roadmap: stages 5.1, 5.3 and 5.4.

## Split of responsibilities

The supercomputer hosts only stateless GPU inference behind HTTP. Everything that holds state, tokens or talks to the phone stays on the backend host (laptop now, a small VM later):

| Component | Where | Why |
| --- | --- | --- |
| FastAPI backend (jobs, phone tokens, ZIP validation) | backend host | Phone needs a stable HTTPS endpoint; holds secrets and job state. |
| n8n | backend host | Orchestration and webhooks; no GPU. |
| PostgreSQL + pgvector | backend host | Persistent data; HPC nodes are usually not for long-lived databases. |
| **STT server** | **supercomputer** | Whisper/Canary on GPU: 30-minute session in under a minute. |
| **LLM server** | **supercomputer** | Summaries, action items, answers for RAG. |
| **Embedding server** | **supercomputer** (or backend CPU as fallback) | Vectors for pgvector chunks and queries. |

```
phone ──HTTPS──▶ backend host ──SSH tunnel / VPN──▶ supercomputer GPU node
                 (FastAPI, n8n, Postgres)            ├─ :9000 STT  /v1/audio/transcriptions
                                                     ├─ :9001 LLM  /v1/chat/completions
                                                     └─ :9002 Emb  /v1/embeddings
```

All three services expose OpenAI-compatible APIs, so the backend and n8n use one client style and models can be swapped without code changes.

## Services to deploy

### 1. STT (stage 5.1)

- API: `POST /v1/audio/transcriptions`, multipart `file` (16 kHz mono WAV built in memory by the backend), `model`, optional `language` and `prompt`, `response_format=verbose_json`. The response must contain `segments` with `start`, `end`, `text` (seconds); without them the backend falls back to one segment for the whole session and loses timestamps for RAG citations.
- Backend settings: `WEARABLE_STT_BACKEND=remote`, `WEARABLE_STT_URL` (for example `http://127.0.0.1:9000` through the tunnel), `WEARABLE_STT_MODEL`, `WEARABLE_STT_API_KEY`.
- Server options, simplest first:
  1. speaches (formerly faster-whisper-server): faster-whisper with the OpenAI API; same engine as our local adapter, so results are comparable with `measurements/stt.md`.
  2. vLLM serving Whisper (`/v1/audio/transcriptions`); check that `verbose_json` segments are supported in the deployed version.
  3. NVIDIA Canary-1B-v2 or Parakeet-TDT-0.6B-v3 through NeMo, wrapped by a small FastAPI service we write with the same API (about 100 lines).
- Models to compare: `large-v3-turbo` (current default), `large-v3`, Canary-1B-v2, Parakeet-TDT-0.6B-v3.
- The server must not store audio or log request bodies (ADR 0020, ADR 0038).

### 2. LLM (stage 5.3)

- API: `POST /v1/chat/completions` via vLLM, with structured JSON output (guided decoding) for summaries and action items.
- Model: an open-weights instruction model with good Russian, Ukrainian and Slovak; candidates from the Qwen and Llama families in the 30–70B range, quantized if memory requires. Choose after a short test on our transcripts.
- Called only by n8n and the backend; prompts are versioned in the repository.

### 3. Embeddings (stage 5.4)

- API: `POST /v1/embeddings` via vLLM or Hugging Face Text Embeddings Inference.
- Model: `bge-m3` (multilingual, 1024 dimensions) unless the RAG work picks another. The vector dimension fixes the pgvector column, so agree on it with the database work before the first insert.
- Optional later: a reranker (`bge-reranker-v2-m3`) on the same server.

## Resource estimate

Approximate GPU memory for inference (weights plus working memory):

| Service | Model | GPU memory |
| --- | --- | --- |
| STT | Whisper `large-v3-turbo` fp16 | ~3–4 GB |
| STT | Whisper `large-v3` fp16 | ~5–6 GB |
| STT | Canary-1B-v2 / Parakeet-TDT-0.6B-v3 | ~3–5 GB |
| LLM | ~30B, 4-bit or 8-bit | ~20–40 GB |
| LLM | ~70B, 4-bit | ~40–50 GB |
| LLM | ~70B, fp16 | ~150 GB (2× 80 GB) |
| Embeddings | `bge-m3` | ~2 GB |

Minimum for the demo: one 80 GB GPU (STT + a quantized 30B-class LLM + embeddings). Disk for model files: about 30–150 GB depending on the LLM.

## Questions for the supercomputer operators

1. GPU type, count and memory per node available to us.
2. Scheduler (Slurm or other), maximum job length, and whether a long-running HTTP service is allowed (interactive allocation or reservation), or only batch jobs.
3. Containers: Docker, Apptainer/Singularity, or modules only; can images be pulled from Docker Hub/GHCR.
4. Network: SSH to a login node and port forwarding to compute nodes; VPN; any inbound access. Outbound internet for downloading models from Hugging Face, or must files be copied in.
5. Storage quota for model files (see above) and scratch space.
6. Data policy: recordings and transcripts are personal data. May they be processed there; is anything logged or retained by the platform.
7. Availability on the demo day: can a node be reserved for the presentation slot.

If only batch jobs are allowed, the interactive phone flow cannot use the supercomputer directly; plan B is a reserved interactive node during the demo, with local CPU `large-v3-turbo` and a small local LLM as the fallback.

## What we prepare before access

- [ ] Launch scripts or container definitions (Apptainer and Docker) for each service, with ports 9000–9002 and an API key.
- [ ] NeMo wrapper for Canary/Parakeet with the `/v1/audio/transcriptions` contract (only if we evaluate them).
- [ ] SSH tunnel command and backend/n8n environment (`WEARABLE_STT_URL`, LLM and embedding URLs and keys) in a `.env.example`.
- [ ] Smoke test script: health of each endpoint, one transcription, one chat completion, one embedding.
- [ ] Benchmark run with `wearable-stt-bench --backend remote` on test recordings in en, uk, ru and sk; results added to `measurements/stt.md`.
