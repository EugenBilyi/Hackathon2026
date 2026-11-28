# ADR 0021: Retention period for an unclaimed result

- Status: accepted; partially superseded by ADR 0038 (pending its acceptance)
- Scope: server transcription text and analysis result

## Context

ADR 0020 allows temporary storage of plaintext on the server while the phone is unavailable. Indefinite storage of the result contradicts the chosen approach to privacy. The phone keeps the source audio until it receives the result.

## Decision

- After the phone confirms durable storage of the result, immediately delete the server copy of the plaintext. The confirmation is sent only after the result has been saved locally on the phone.
- If no confirmation arrives, delete the unclaimed text no later than 24 hours after the result became ready. If the phone returns later, repeat processing from the audio stored on it.
- Expiry of the result does not delete the audio on the phone and does not mean a successful transcription. The retry uses the same session identity and does not create a duplicate visible result.

## Consequences

- Re-transcription after expiry may require paying the external STT provider again.
- The retention period for technical job metadata and the cleanup mechanism are chosen during implementation, but the result text must not remain in them after the stated period. Backups, traces, and logs must not become a hidden store of plaintext.
- Deleting a logical record does not guarantee physical erasure of storage blocks or of data retained by external providers. Their retention policies are checked separately before connecting real services.

## Verification

- After the phone confirms storage, the server no longer returns the plaintext of the result.
- A result without confirmation becomes unavailable no later than 24 hours after it is ready; the phone keeps the audio and can get a new result by reprocessing.
- Losing the confirmation after local storage does not delete the result from the phone and does not lead to two results appearing in the user interface.
