# ADR 0024: MVP result — a transcript on the phone

- Status: accepted
- Scope: user-facing result and MVP boundaries

## Context

The main goal of the first stage is to validate recording without the phone, reliable synchronization, and getting text back. Summaries, LLMs, and vector memory add new providers, storage requirements, and privacy risks that are not needed to validate the basic scenario.

## Decision

- A successful MVP result is the full available transcript of a completed session, stored locally and readable in the phone app.
- If a recording ended prematurely, explicitly show that the session is incomplete and do not hide the missing parts. When connected to the watch, notify it that the result is ready; reading the text on the watch is not required.
- Leave summary generation, LLM integration, and the vector store for the next stage, after end-to-end transcription has been validated.

## Consequences

- The MVP needs only one real STT provider; LLM keys and a vector database are not required for launch.
- The server deletes its temporary copy of the result per ADR 0021; the retention period of the transcript on the phone and user-initiated deletion are decided separately.
- The ready notification on the watch must not be the only way to access the text: without a connection, the transcript remains available on the phone.

## Verification

- The phone shows the text of a fully processed session without depending on an LLM or a vector DB.
- For a prematurely stopped session, the text is available with an incompleteness marker.
- Lack of a connection to the watch does not prevent storing and reading the transcript on the phone.
