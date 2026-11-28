# LLM enrichment contract v1

`POST /enrich` turns a transcript into a short summary, action items and topics. The
FastAPI backend calls PERUN or a local compatible model; clients do not need or receive
the provider API key.

## Before the request

1. Copy `backend/.env.example` to `backend/.env`.
2. Leave `WEARABLE_LLM_BACKEND=perun` for PERUN and set `PERUN_API_KEY`.
3. Install and start the backend from `wearable/backend/`:

```sh
.venv/bin/python -m pip install -e '.[dev]'
.venv/bin/uvicorn --factory wearable_backend.main:app --host 127.0.0.1 --port 8443
```

On Windows use `.venv\Scripts\python` and `.venv\Scripts\uvicorn`.

The examples below use `http://127.0.0.1:8443`. A phone normally connects to the
same backend over HTTPS with the project's certificate setup.

## Authorization

All endpoints except `/health` require:

```http
Authorization: Bearer <phone-token>
```

Create a phone token from `wearable/backend/`:

```sh
.venv/bin/wearable-admin issue --server https://your-host.example
```

The command prints a one-time QR setup link. The phone stores its plaintext token;
the server stores only a hash, so the token cannot later be recovered from the
database. For a curl request, use that valid phone token or the token supplied to
your test client. Never put it in Git or a public URL.

## Check the backend

```sh
curl http://127.0.0.1:8443/health
```

Expected:

```json
{"status":"ok"}
```

`/health` checks the FastAPI backend, not whether PERUN can currently answer.

## Enrich a transcript

The smallest useful request contains only `transcript`:

```sh
curl -i http://127.0.0.1:8443/enrich \
  -H 'Authorization: Bearer YOUR_PHONE_TOKEN' \
  -H 'Content-Type: application/json' \
  -d '{
    "transcript": "Иван отправит презентацию в пятницу.",
    "language": "ru"
  }'
```

For source timestamps, send the STT segments too:

```sh
curl -i http://127.0.0.1:8443/enrich \
  -H 'Authorization: Bearer YOUR_PHONE_TOKEN' \
  -H 'Content-Type: application/json' \
  -d @../docs/LLM/fixtures/ru_meeting.json
```

### Request fields

| Field | Required | Meaning |
| --- | --- | --- |
| `transcript` | yes | Complete text. It must be non-empty and at most 1,000,000 characters. |
| `language` | no | Recognized language, such as `en`, `uk`, `ru` or `sk`. |
| `segments` | no | Up to 2,000 phrases with `start_ms`, `end_ms` and `text`. Prefer this when STT times exist. |
| `gaps_ms` | no | Millisecond positions where incomplete recording time is missing; the model sees `[gap]` there. |

When segments are present, they are sent once with their timestamps instead of
sending the full transcript a second time. Times must be milliseconds from the
start of the session, and `end_ms` must not be earlier than `start_ms`.

### Successful response

```json
{
  "summary": "Иван отправит презентацию клиенту в пятницу; Мария проверит бюджет до четверга.",
  "action_items": [
    {
      "text": "Отправить презентацию клиенту",
      "owner": "Иван",
      "due_date": "в пятницу",
      "start_ms": 3000,
      "end_ms": 7000
    }
  ],
  "topics": ["презентация", "бюджет", "демо"]
}
```

Nullable fields:

- `owner` is `null` when the speaker did not state who owns the task.
- `due_date` is `null` when no deadline was stated. It is kept as spoken rather
  than converted to a calendar date.
- `start_ms` and `end_ms` are `null` when source segments were not supplied.

The response may contain fewer or no action items. `action_items: []` is valid.

## Errors

| HTTP status | Meaning | What to do |
| --- | --- | --- |
| `200` | Enrichment is valid. | Use the returned JSON. |
| `401` | Phone token is missing, wrong or revoked. | Provision/use an active token. |
| `422` | Request JSON violates the contract. | Check field names, text and timestamps. |
| `503` | Backend LLM settings are missing or invalid. | Check `backend/.env`. For PERUN, `PERUN_API_KEY` is required. |
| `502` | Provider failed, timed out, or returned empty/invalid JSON. | Retry later or switch to the local fallback. Keep the original transcript. |

## PERUN and local fallback

PERUN is the default:

```text
WEARABLE_LLM_BACKEND=perun
PERUN_MODEL=deepseek-v4.1-flash
```

To use an OpenAI-compatible local server such as Ollama:

```text
WEARABLE_LLM_BACKEND=local
LOCAL_LLM_BASE_URL=http://127.0.0.1:11434/v1
LOCAL_LLM_MODEL=qwen2.5:7b-instruct
```

The endpoint, request, prompt, schema and response do not change. Restart the
backend after changing `.env`. The local model may be less accurate, especially
for Slovak, but it keeps the demo working if PERUN is unavailable.

## Test without the server

`wearable-llm-bench` calls the selected provider directly and prints latency,
token counts and validated JSON:

```sh
.venv/bin/wearable-llm-bench ../docs/LLM/fixtures/*.json
.venv/bin/wearable-llm-bench --backend local ../docs/LLM/fixtures/*.json
```

The fixtures in [fixtures/](../LLM/fixtures/) are synthetic and contain no private
recordings. Quality results and known limitations belong in
[measurements/llm.md](../measurements/llm.md).

## Automatic enrichment in job results (ADR 0044)

With `WEARABLE_ENRICHMENT=auto` (or `fake`) the backend runs the same enrichment
after STT. `GET /jobs/{id}` then carries it next to the transcript:

```json
{
  "job_id": "…",
  "status": "completed",
  "incomplete": false,
  "result": "transcript text",
  "enrichment_status": "completed",
  "enrichment": {"summary": "…", "action_items": [], "topics": []}
}
```

`enrichment_status`: `pending` (transcript ready, LLM running), `completed`,
`failed`, `skipped` (no speech), `disabled` (off or no provider). `enrichment`
is the object from "Successful response" above, or `null`. Clients acknowledge
the job only when the status is not `pending`; the ACK deletes both fields.

## What this endpoint does not do

- It does not accept audio.
- It does not store anything: `/enrich` is stateless; stored enrichment exists
  only in job results (above) until the phone acknowledges them.

Only transcript text and segment timestamps go to the LLM provider; the backend
remains responsible for phone authorization and keeps the provider key private.
