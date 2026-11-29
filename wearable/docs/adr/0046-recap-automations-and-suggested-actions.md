# ADR 0046: Recap, automation suggestions and suggested actions over session memory

- Status: accepted for the demo; device check in `measurements/ui.md`
- Scope: enrichment prompt v3, recording time, memory reads, `POST /recap`, `POST /automations`, `GET /sessions/{id}`, demo seed, phone Recap tab and actions
- Builds on: ADR 0043 (session memory), ADR 0044 (automatic enrichment), ADR 0038 (PERUN)

## Context

Memory (ADR 0043) stores searchable text, but nothing turned it into something a user reads: a recap of the day or week, the things that keep repeating, or a next step in another app. The demo needs three scenarios on top of it:

1. **Recap** of a period, shown when asked and automatically for the current day.
2. **Automations**: meetings and tasks that repeat (every Monday briefing, a parts order every second Wednesday) offered as one recurring calendar entry.
3. **A choice of action** per recording, chosen by its content: a meeting goes to the calendar, tasks to a to-do app, a shopping or parts list is shared as a list.

There is no live user data to build this on, and real conversations must not be indexed (ADR 0043), so the demo needs an invented but coherent history that later recordings extend.

## Decision

### Recording time

- The phone sends `X-Recorded-At` with the upload: the manifest's arrival time minus the audio length, ISO 8601 with UTC offset. The manifest has no wall-clock time; the arrival happens right after the watch stops, while the upload may come hours later when offline. The server rejects values without offset or outside −60 days…+1 day (400) and falls back to upload time minus audio for older phones.
- The time goes to the enrichment request ("Recorded at: … (weekday)") and to memory's `recorded_at`, so "tomorrow at 10" resolves to a date and recaps group by the real day.

### Suggested actions (enrichment prompt v3)

- `Enrichment` gains `suggested_actions` (0–3, at most 5 kept): `calendar_event` (resolved start, optional end, optional RFC 5545 `rrule` only when the speakers say it repeats), `todo` (items, optional resolved `due`), `list` (items with quantities). Each has a title, location and one-sentence reason in the recording's language.
- Validation is per entry: an unusable action (calendar event without start, empty list, malformed date or rule) is dropped, never the whole enrichment. Stored results from v2 parse with an empty list. A day without time is a date-only start, shown as an all-day event.
- The phone never acts by itself: each action is a button; the calendar opens its own new-event screen (`ACTION_INSERT` with title, times, location, description, `RRULE`), to-do and list go through the share sheet. No OAuth, no server-side account. n8n can become one more target behind the same buttons later.

### Recap and automations

- The backend writes its own enrichment (summary, action items, topics) into memory right after indexing; the n8n callback is no longer needed for it. Indexing still runs after enrichment, so it never delays the summary the phone waits for.
- `POST /recap {period: today|week, timezone, language}` reads sessions of the period from memory (week = the last 7 days including today; a calendar week is empty on Mondays), sends compact digests (summary, tasks, topics; transcript excerpts for small periods) to the LLM with prompt `recap.v1` and returns headline, highlights, decisions, open items, upcoming events and the source recordings. Cited session ids are checked against the input; invented ones are dropped.
- `POST /automations {timezone, language}` sends 70 days of digests with prompt `automations.v1`. Each suggestion must cite ≥ 3 recordings, and the server verifies the rule with `python-dateutil`: anchored at the first cited recording, at least 75 % of cited recordings must fall on days the rule produces (exact day, so a Tuesday rule cannot pass for Monday meetings). A time far from the recordings' median is replaced by the median. The response adds the next occurrence.
- `language` is the phone's locale; the answer is written in it, names and quotes stay as spoken. Results are cached in memory of the process per set of sessions, so reopening the screen costs no LLM call.
- `GET /sessions/{id}` (phone token) returns one memory session for a read-only view, because recaps cite recordings that exist only on the server (demo data).
- Deleting a recording on the phone queues `DELETE /sessions/{id}`; the sync worker sends it until the server confirms (204, or 404 when the server has no memory).

### Demo data

- `memory/seeds/field-technician.json`: 33 invented recordings over six weeks of a heating technician in Košice (Russian voice notes, Ukrainian dispatcher, Slovak boss and clients, English supplier), with planted patterns (Monday 7:45 briefing, Friday 16:00 report, parts order every second Wednesday, Hotel Dunaj maintenance every second Thursday) and storylines across recordings. Generated once by `backend/tools/generate_field_seed.py` through PERUN: the LLM writes timed transcripts from a scenario plan, then the backend's own enrichment v3 adds summaries and actions with the recording time.
- `wearable-memory-seed --file seeds/field-technician.json --shift-to-this-week` moves all sessions by whole weeks so the newest falls within the last 7 days; weekdays and times, and therefore the patterns, survive. Live recordings in demo mode join the same memory and appear in recaps next to the seed.

## Consequences

- Recap and automations send session digests to the LLM provider, a wider data path than single-transcript enrichment; this is acceptable for test data in demo mode only (ADR 0043 still applies).
- Quality depends on the LLM. The automation check limits invented patterns but cannot add missing ones; a pattern with fewer than three recordings is never offered.
- The cache lives in the server process; a restart costs one LLM call per screen.
- Action buttons depend on apps installed on the phone; without a calendar app the phone says so.
- Phones before this change keep working: they send no recording time and ignore new fields.

## Verification

- Backend tests (`tests/test_insights.py`): period bounds, recap citation filtering, cache and answer language, rule verification (accepts the real pattern, rejects wrong weekday, too little evidence, wrong interval, malformed rule), median time, suggested-action validation and v2 compatibility, strict schema, `X-Recorded-At` validation. Memory tests: `sessions_between`, `get_session`, week shift, field seed validity. All memory tests also pass against PostgreSQL.
- Phone instrumented tests (`InsightsParsingTest`): suggested actions, recap and automation parsing, memory session mapping, start-time parsing, list text, recording time.
- Devices and PERUN (`measurements/ui.md`): seeded memory, recap of the last 7 days, four verified automations, recurring calendar entry prefilled, server-only recording view.
