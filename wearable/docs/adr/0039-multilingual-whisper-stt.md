# ADR 0038: Multilingual Whisper STT for the demo (en, uk, ru, sk)

- Status: accepted for the demo; quality figures in `measurements/stt.md`
- Scope: server-side transcription (roadmap stage 5.1)
- Supersedes: the `tiny`/per-segment defaults in ADR 0026 "Local candidate implementation"; closes the temp-WAV deviation in ADR 0020

## Context

The first end-to-end runs with Faster-Whisper `tiny` worked but misrecognized many words. Three causes: `tiny` is the weakest Whisper model; every 10-second Ogg segment was transcribed separately, so words on segment boundaries were cut and the model lost context; and language was auto-detected on each short piece, which with Whisper easily flips between Ukrainian and Russian or Slovak and Czech. The demo needs English, Ukrainian, Russian and Slovak, possibly mixed within one conversation. The supercomputer will provide a GPU later; the laptop has CPU only.

Options considered:

| Option | Languages | Where it runs | Notes |
| --- | --- | --- | --- |
| Whisper `large-v3-turbo` (faster-whisper) | 99, all four | CPU int8 (laptop), GPU float16 | Default. Near `large-v3` quality on high-resource languages, several times faster. |
| Whisper `large-v3` | 99 | GPU | Best Whisper quality, notably for Slovak; slower. Same adapter, change the model name. |
| Whisper `small`/`medium` | 99 | CPU | Offline fallback when nothing better is available. |
| NVIDIA Canary-1B-v2 / Parakeet-TDT-0.6B-v3 (NeMo) | 25 European incl. en, uk, ru, sk | GPU | Strong European WER and very fast; needs NeMo serving. Candidate for the supercomputer behind the remote adapter. To be verified there. |
| Cloud APIs (Deepgram, others) | varies | external | Audio leaves our infrastructure; needs the provider checks from ADR 0026. Not used. |
| GigaAM | Russian only | GPU/CPU | Does not cover the language set. |

## Decision

- Keep one `SpeechToText` interface with three implementations: fake, local Faster-Whisper, and a remote client for an OpenAI-compatible `/v1/audio/transcriptions` endpoint that we operate (vLLM, speaches/faster-whisper-server, or a NeMo wrapper on the supercomputer).
- Configuration through `WEARABLE_STT_*` variables; default model `large-v3-turbo`, `device=auto`, `compute_type=default` (int8 on CPU, float16 on CUDA).
- Decode all segments of a session with ffmpeg through pipes into one 16 kHz float32 array in memory, place them on the session timeline (silence for missing time) and transcribe once, with Silero VAD and beam size 5. Gaps in an incomplete recording are marked `[gap]` in the text.
- Language: forced with `WEARABLE_STT_LANGUAGE`; otherwise Whisper's language detection over the first 3 windows of speech, restricted to `WEARABLE_STT_LANGUAGES` (default `en,uk,ru,sk`); `WEARABLE_STT_MULTILINGUAL=1` detects the language per segment for code-switching conversations (unrestricted by the allowed list, Whisper limitation).
- The phone may send the user's chosen language with the upload (`X-Speech-Language`, ISO 639-1); it overrides detection and `WEARABLE_STT_LANGUAGE`. Measurement showed Whisper's detection labels Slovak from a native East-Slavic speaker as Ukrainian, so a user choice is required for Slovak. The setting is global on the phone and applies at upload time, not per recording on the watch.
- `compute_type=default` resolves to int8 on CPU and float16 on CUDA.
- `SpeechToText.transcribe()` returns a `Transcript`: `segments` of `TranscriptSegment(start_ms, end_ms, text)` on the session timeline (the manifest's `start_ms` clock), `gaps_ms` where recording time is missing, `language`, `language_probability` and `audio_ms`; `Transcript.text` is the plain text with `[gap]` markers. The job store keeps only `text` (HTTP contract to the phone unchanged); segments are the input for chunking and citations in the RAG DB (roadmap 5.4).
- Optional `WEARABLE_STT_PROMPT` with names and domain terms to bias recognition.
- The remote adapter sends a 16 kHz WAV built in memory, only to `https://` or to a loopback `http://` tunnel; the endpoint is ours, not a third-party provider.

## Consequences

- No audio is written to disk on the backend: the ADR 0020 temp-WAV deviation is closed for the local path. The remote path sends audio to our own GPU host, which must follow the same rule (no persistent audio, no audio in logs).
- A 30-minute session is held as about 115 MB of float32 per running job; with 4 concurrent jobs this is bounded by the existing 30-minute session limit.
- `large-v3-turbo` needs about 1.6 GB on disk and roughly 1–2 GB RAM in int8; the first start downloads it from Hugging Face. On the laptop CPU in int8 it runs at about 0.4–0.8× real time (a 30-minute session takes 12–25 minutes), acceptable for short demo recordings; long sessions need the GPU host.
- Logs contain session id, duration, speed, language and model, never transcript text.
- Speaker diarization and owner identification are not part of this decision; roadmap 5.1b is deferred (GDPR biometric data).
- The watch Opus bitrate stays at 16 kbit/s; raising it is deferred until measurements show a need.

## Verification

- Unit tests (`backend/tests/test_stt.py`): whole-session single call, allowed-language selection, forced and per-segment language, gap marking, real Ogg/Opus decoding without temp files, decode error without files, remote request format, URL restrictions, WER helper.
- `wearable-stt-bench` compares models on recordings; results and the chosen default go to `measurements/stt.md`.
- End to end: sessions recorded on the watch in each of the four languages arrive on the phone as transcripts with the expected language in the backend log.
