# ADR 0031: Incomplete recording vs. transcription failure

- Status: accepted
- Scope: job state and preservation of source audio

## Context

A recording may end early due to lack of space or loss of the microphone. Separately, the STT provider may process only some of the transferred files or return an error. Conflating these cases would lead to deleting audio on the phone without a proper result.

## Decision

- If not all expected minutes were recorded, transcribe the available usable segments and mark the session and the known gaps as incomplete. Processing success means a complete transcript for exactly all transferred usable segments.
- If the STT skipped part of the transferred audio, returned a partial response instead of a final one, or failed with an error, do not declare the job successful. Show the error and keep the source segments on the phone for a retry.
- Only after a complete successful result, durable storage on the phone, and confirmation to the server, apply the audio deletion rules from ADR 0002.

## Consequences

- The result contract must carry the incompleteness of the source recording and the processing error as separate flags; unnoticed gaps do not turn into "silence".
- The STT completeness criterion for the chosen provider is verified before using real recordings. Empty text for genuine silence and a provider error must not look the same.
- Reprocessing may call the provider again; the visible history for a single session identifier is not duplicated.

## Verification

- An interrupted recording with three usable segments yields a result for three segments with an incomplete-session flag.
- A partial or erroneous STT response does not move the job into a successful state and does not delete the phone's audio.
- After a successful retry response, a single visible transcript appears, and audio deletion happens only through the established acknowledgment sequence.
