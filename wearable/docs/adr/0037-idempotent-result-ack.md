# ADR 0037: Acknowledging the stored result

- Status: accepted
- Scope: completing a job between the phone and the server

## Context

The phone must not delete the last copy of the audio before the transcript is durably stored. The network connection may drop after the text is deleted on the server but before the phone receives the response; a repeated transcription in that case is unnecessary.

## Decision

- After storing the result locally, the phone performs an authorized `POST /jobs/{id}/ack`. The server deletes the temporary plaintext and responds with `204 No Content`.
- Repeating the ACK for the same known job returns `204` even after the text has been deleted; for this, a non-sensitive acknowledged/deleted status may be kept without the transcript. Do not treat an unknown ID as a successful acknowledgment.
- The phone deletes the audio only after `204`. If the response is lost, it keeps both the audio and the transcript and repeats the ACK once the connection is restored, without running the STT again.

## Consequences

- The server SQLite keeps a minimal job status for idempotency, but no plaintext after the ACK. The retention period for the technical status can be decided during implementation, separately from the 24-hour text limit.
- Client state forbids an ACK without a successful result previously stored on the phone; an STT error or a partial response does not entitle the client to send an ACK.
- For a job whose text delivery period has expired, the phone may acknowledge a result already stored locally; if there is no local result, the audio must be uploaded again.

## Verification

- After acknowledgment, the server does not return the text, and the phone deletes the audio only after the `204` response.
- A lost first response and a repeated ACK yield `204` without re-running the STT.
- An unknown ID, an unauthorized call, and an attempt to acknowledge an unsuccessful job do not delete the available result.
