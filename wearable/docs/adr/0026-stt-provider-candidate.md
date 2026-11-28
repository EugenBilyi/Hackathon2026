# ADR 0026: STT candidate for batch transcription

- Status: conditionally accepted (compatibility and policy need verification)
- Scope: MVP server-side transcription

## Context

The original architecture documents proposed Deepgram for streaming transcription. The MVP uses completed sessions and HTTPS, so streaming WebSocket capabilities are not by themselves a reason for the choice. Requirements for Russian and English, Ogg/Opus, and data retention need to be verified for batch mode.

## Decision

- Consider Deepgram the first candidate for the single real STT provider of the MVP. Isolate calls to it behind a server adapter; the phone and the watch do not depend on its API.
- Until a key is provided, verify the queue, jobs, and transcript display with a test adapter, without sending real speech to an external service.
- Before using real recordings, verify actual support for both languages, the ability to process the chosen audio format or convert it in memory on the server, and the provider's data retention/deletion terms. If it is incompatible or the policy is unacceptable, make a new provider decision.

## Consequences

- The provider key is stored only on the server and is entered by the project owner later. Retention limits on our server must not be presented as the policy of the external STT service.
- For batch mode, there is no need to create a WebSocket between the phone, the server, and the STT merely because it was proposed in early documents.
- The adapter is needed as the boundary between the external service and the test implementation, but additional layers of provider abstraction are not required for a single vendor.

## Verification

- With the test adapter, a completed session goes from the phone to a finished local transcript without external service keys.
- Before connecting the real provider, languages, format, cost, and data retention policy are verified in the chosen configuration.
- An STT failure leaves the audio on the phone for a retry and shows an error, not an empty successful transcription.

## Local candidate implementation

Instead of connecting the external Deepgram service, a local Faster-Whisper adapter was implemented, selected via `WEARABLE_STT_BACKEND=faster-whisper`. Defaults: the `tiny` model, CPU, `int8`; no external service key is needed and audio is not sent to a third-party STT. For each Ogg/Opus segment, `ffmpeg` produces a 16 kHz mono WAV, which is passed to Faster-Whisper. For reproducibility, the backend pins PyAV with the dependency `av>=11,<16`: `faster-whisper 1.2.1` with `av 19.0.1` crashed because of the `metadata_errors` argument in `av.open`; `av 15.1.0` passed the decoding check.

**Verified:** the backend suite of 16 tests passes, and `faster_whisper.audio.decode_audio` decoded WAV with PyAV 15.1.0. **Not confirmed:** successful transcription of a new session from the phone after the dependency update. On error, `JobRunner` writes a traceback to the log, the job remains failed, and a re-upload must not look like an empty finished result.

There is a known deviation from ADR 0020: the WAV is created in the system temp directory and the adapter does not yet delete it explicitly. Do not consider the requirement "audio is not written to disk" confirmed; restrict access to the temp directory and close this deviation before using sensitive recordings.

**Update (ADR 0038):** the first device runs with `tiny` worked end to end but misrecognized many words. The local adapter now transcribes the whole session at once with `large-v3-turbo` by default, restricts language detection to en/uk/ru/sk, and writes no temporary audio; a remote adapter for our own GPU STT server was added. Deepgram stays unused: no audio is sent to a third-party provider.
