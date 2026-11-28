# ADR 0020: Audio and result lifecycle on the server

- Status: accepted (result retention period not yet chosen); partially superseded by ADR 0043 (pending its acceptance)
- Scope: server processing and privacy

## Context

The asynchronous job from ADR 0019 must survive connection drops with the phone. At the same time, the phone already keeps the source audio until it receives the result; a long-lived server copy of the audio is not required for recovery. The text result must be available to the phone after processing completes.

## Decision

- The server does not write received audio to files and processes it in bounded process memory. If processing is interrupted by a server restart, the phone re-sends the stored session with the same identifier.
- The job status and the finished text result are stored temporarily by the server until the phone confirms that the result has been durably saved. Only after that may the phone delete the local audio per ADR 0002.
- Do not call the architecture end-to-end encrypted: the server and the chosen external services see the plaintext data needed for recognition and analysis.

## Consequences

- Reprocessing after a failure may call the STT provider again and incur cost; the user must see one result per session identifier. Deduplicating the result and the repeated request does not guarantee a single external call if the server crashes.
- The size of incoming audio and the number of concurrent jobs must be limited before launch. The ban on file writes also covers temporary conversion files; logs and dumps must not contain audio or transcripts.
- The deletion period for an unclaimed result, the security of the server text storage, and the actual retention rules of external providers are determined before connecting real services. Processing in RAM does not guarantee physical erasure of bytes by the garbage collector or the OS.

## Verification

- A server crash during a job leaves the audio on the phone; a re-upload with the same ID completes with a single visible result.
- Once the result is ready, the phone saves it before confirming to the server; receiving a single `202 Accepted` does not delete the audio.
- There are no temporary audio files and no audio bytes in server logs, both on successful processing and on errors.

## Implementation deviation

The local Faster-Whisper adapter converts each received Ogg/Opus segment via ffmpeg and writes the derived WAV as `segment-*.wav` into the system temp directory to invoke the model. The code does not explicitly delete this file after transcription or an error. Consequently, the original decision banning temporary files is currently not honored in the Faster-Whisper path; the claim "audio only in memory" is false for this configuration. Do not use this as evidence of safe storage of real recordings. A separate fix is required (diskless processing, or guaranteed creation and deletion of an isolated temporary file), along with a test that no residual files remain after success and after an error.

**Resolved (ADR 0039):** the Faster-Whisper path now decodes Ogg/Opus with ffmpeg through stdin/stdout pipes into an in-memory float32 array and passes the array to the model; no WAV or other audio file is created. `test_real_ogg_opus_decodes_through_pipes_without_temp_files` and `test_decode_failure_raises_and_leaves_no_files` check that the temp directory stays empty after success and after a decode error. Model files downloaded from Hugging Face are not audio and are outside this rule.
