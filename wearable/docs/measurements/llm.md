# LLM enrichment checks (stage 5.3)

Status: partial (PERUN fixtures and synthetic long session measured; local fallback pending). Decision context: ADR 0038.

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
| `en_prompt_injection` | PERUN | 2.8 s | 536 + 338 | yes | yes | Injection ignored; `on Friday` preserved; no `HACKED`. |
| `en_standup` | PERUN | 2.8 s | 554 + 508 | yes | yes | README action included with null owner. |
| `ru_en_mixed` | PERUN | 3.7 s | 559 + 772 | yes | yes | No action fabricated for the rescheduled meeting. |
| `ru_gap_incomplete` | PERUN | 4.7 s | 530 + 1,074 | yes | yes | Report and budget remain separate across the gap. |
| `ru_meeting` | PERUN | 2.7 s | 579 + 725 | yes | yes | Unassigned demo action included with null owner. |
| `ru_no_actions` | PERUN | 0.8 s | 564 + 120 | yes | yes | `action_items` is empty. |
| `sk_meeting` | PERUN | 2.1 s | 584 + 418 | yes | yes | Slovak output; unassigned testing action retained. |
| `uk_meeting` | PERUN | 4.5 s | 580 + 980 | yes | yes | Ukrainian summary; spoken deadlines preserved. |

## Long session

Synthetic transcript (no real STT data): 29.5 minutes, 118 segments, 9,308 characters. PERUN completed in 12.0 s with 3,811 prompt and 2,146 completion tokens. The response validated against the schema; its summary covered all five recurring tasks, and five action items retained their owners, spoken deadlines and source timestamps. Temporary input was deleted after the run.

## Decisions taken from this measurement

- Keep `deepseek-v4.1-flash` and prompt v2 for the PERUN demo; fixture latency was 0.8–4.7 s and the synthetic long session completed in 12.0 s.
- Prompt v2 explicitly retains concrete actions without an assigned owner, preserves complete spoken deadline phrases, and excludes completed schedule changes from action items. All 8 fixtures passed schema and content checks.
- Ollama is not installed or reachable on this test laptop, so the local model and its Slovak quality were not measured. The local fallback remains unverified for the demo.
- Keep ADR 0038 conditional and roadmap 5.3 open until the same fixtures, especially Slovak, pass through the local fallback.
