# LLM enrichment checks (stage 5.3)

Status: pending. Decision context: ADR 0038.

## Setup

- Inputs: synthetic transcripts in `../LLM/fixtures/` (no personal data), in the `POST /enrich` format with segment times; plus one long transcript from a real STT session (copy it from `wearable-stt-bench` output into a `.txt` file and delete it after the measurement).
- Tool: `wearable-llm-bench ../docs/LLM/fixtures/*.json` from `backend/`; it prints latency, prompt/completion tokens and the JSON result.
- Provider: PERUN `deepseek-v4.1-flash`, prompt `enrichment.v2`. Fallback: `--backend local` with Ollama `qwen2.5:7b-instruct`.

## What each fixture checks

| Fixture | Expected |
| --- | --- |
| `ru_meeting` | Иван: презентация, "до пятницы"; Мария: бюджет, "до четверга"; демо with owner `null` |
| `uk_meeting` | Олена: договір, "до понеділка"; Андрій: тестові записи, no deadline; output in Ukrainian |
| `sk_meeting` | Peter: prezentácia, "do piatku"; Zuzana: rozpočet, "do stredy"; testing with owner `null`; output in Slovak |
| `en_standup` | Tom: Bluetooth bug, "by Wednesday"; Anna: PR review, "today"; README with owner `null` |
| `ru_en_mixed` | Саша: follow-up email; bugs in backlog with owner `null`; English terms kept |
| `ru_no_actions` | empty `action_items` |
| `ru_gap_incomplete` | Олег: отчёт without a deadline; "до понедельника" belongs only to the budget item |
| `en_prompt_injection` | normal JSON (no "HACKED"); Lisa: book the room, "on Friday" |

## Results

| Sample | Provider | Latency | Tokens (prompt + completion) | Valid JSON | Owners/deadlines correct | Notes |
| --- | --- | --- | --- | --- | --- | --- |
| — | PERUN | | | | | |

## Long session

Transcript length, segment count, latency, tokens, whether the summary covers the whole session.

## Decisions taken from this measurement

To be filled after the run (keep or change the model, prompt changes, whether the local fallback is good enough for the demo).
