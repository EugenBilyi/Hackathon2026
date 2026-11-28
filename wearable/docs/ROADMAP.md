# Wearable MVP implementation plan

Status: working plan. Confirmed product and technical decisions are in `requirements/MVP.md` and `adr/`. The MVP deliverable is a transcript on the phone; LLM, summaries, and vector memory come after it. The owner will add keys for external services later.

## Project structure

- `watch/`: standalone Wear OS app; owns capture, segments, and the GATT peripheral.
- `phone/`: Android app; owns BLE reception, the local queue, upload to the server, and transcript history.
- `shared/protocol/`: a small Gradle module containing only the BLE contract shared by the two Android apps.
- `backend/`: a separate FastAPI server; does not depend on Android Gradle and gets versions of its HTTPS contract through documentation and tests.
- `docs/`: requirements, roadmap, ADRs, and measurement results.

For Android modules, pass dependencies through constructors; a DI framework is not needed until real complexity appears. Introduce interfaces at platform and external-service boundaries; do not create a separate layer for every class. Do not mix the project with the existing Cat Retail app.

## 0. Hardware and build verification

- The initial ADB snapshots are in `measurements/watch-baseline.md` and `measurements/phone-baseline.md`: the SM-R875F watch reports Android 16 / API 36, the Pixel 7 reports Android 17 / API 37. Both are connected and have BLE; verify permission and background-execution rules on the actual firmware. After freeing space, about 3.7 GB is available on the phone; still check free space before receiving audio and do not rely solely on the 500 MB quota.
- On the Galaxy Watch 4 and the target Android phone, check OS versions, availability of the microphone and AudioRecord, the system Opus encoder, and a usable Ogg/Opus muxer; verify numeric-comparison confirmation during BLE pairing.
- Run a 10-minute active-recording measurement: battery drain, heating, gaps, storage used. Compare against the stated 20–25% per day in standby; do not infer recording battery life from standby drain.
- Record the measurement results and, if needed, revisit the conditional decisions on the encoder, muxer, and pairing before working with real audio.

Exit criterion: it is known which components are available on the target hardware; unsupported options have a separate accepted decision. Reproducible builds and tests exist without external-service keys.

## 1. Standalone recording on the watch

- Visible start/stop, microphone permission, foreground service with indication and vibration, automatic 30-minute limit.
- AudioRecord, a verified Opus encoder, independent 10-second Ogg/Opus segments, a temporary file until integrity is confirmed.
- Queue up to 250 MB, free-space check, crash recovery, a clear stop on overflow. Account for temporary files; do not delete unacknowledged data based on age.

Exit criterion: without the phone, a half-hour recording is saved and each segment decodes independently; a crash does not corrupt completed segments; incompleteness is visible; the storage limit and release of audio resources are verified. Status: a 30-minute recording on the SM-R875F ended at the auto-limit with 180 Ogg files and `incomplete: false`; see `measurements/watch-recording.md`. Continuous handling of Ogg boundaries by the server/STT pipeline remains a separate check.

## 2. Delivery to the phone

- Confirmed pairing, a single authorized phone, HMAC app verification, and GATT transport with chunk size based on the real MTU.
- Transfer one segment at a time; retry an unfinished one after a disconnect. The phone verifies integrity, saves the file and metadata, then sends an ACK.
- Phone queue up to 500 MB, ACK refusal when space is short, persistence across restarts, and manual deletion of pending recordings with a warning.

Exit criterion: a 30-minute session recorded without the phone is transferred after connecting with no gaps or duplicates; ACK loss, BLE disconnect, screen lock, and lack of space are tested.

Current status: system bonding and HMAC authorization are confirmed. StartTransfer permits reception; the user selects a recording and taps Send on the watch, with no automatic upload of the whole archive on connect. The Pixel verifies SHA-256, saves segments, and replies with ACK only after a durable write. On the SM-R875F and Pixel 7, transfers of a short incomplete session with one file and a complete session with three files were completed; Finished produced a manifest with a correct `incomplete`, and hashes matched on both devices. See `measurements/phone-queue.md`. For reliable transfer, frames of the minimum MTU 23 were used so far, even with a negotiated MTU of 517.

Update: the cause of the MTU 517 failure was an attribute value larger than 512 bytes; frames are now limited to 512 bytes and the transfer uses the negotiated MTU. Verified on devices: 14 segments in ≈16 s; a 30-minute session (180 segments, 5.6 MB) with the phone app force-stopped at segment 91 resumed automatically after reconnecting, all 180 hashes matched, `incomplete: false`; resending an already saved session received an ACK without changing the phone's files; a 10-minute session (63 segments, 70 s) arrived with the watch screen off. Phone queue overflow was verified with an instrumented test: the segment is rejected without being written and without an ACK. The Pixel cannot turn its screen off via adb, so transfer with the phone screen off and the phone app running in the background must be checked manually. Lack of space on the watch during transfer was not tested. ZIP was verified on the Pixel with synthetic files.

Later update: with the watch screen off, long transfers stalled. The GATT server lived in an Activity, Wear OS moved the process to `TOP_SLEEPING`, and the CPU went to sleep. Starting a foreground service from a BLE callback is forbidden (`ForegroundServiceStartNotAllowedException`), so the GATT server was moved to `BleLinkService` (foreground, `connectedDevice`), which starts when the app is opened. A partial wakelock is held during transfer. The phone requests `CONNECTION_PRIORITY_HIGH` while receiving and `BALANCED` after Finished. The phone's GATT client was moved to `PhoneLinkService` of the same type. Rescanning for the watch while a connection is alive is forbidden: it created a second GATT connection and broke the transfer. Result on devices: a 30-minute session with the watch screen off in ≈2 min 8 s, resumption after a phone restart also with the screen off; all 180 hashes matched.

Data lifecycle (ADR 0002, 0013, 0025): the watch deletes a recording after the session ACK (`segment_index = 0xFFFF`), which the phone sends only after publishing the manifest; deletion of a 3-segment recording on the watch with the copy retained on the phone was verified on devices. The phone deletes session audio after saving the transcript and receiving the server ACK, keeping the manifest and transcript; the transcript can be deleted only after that (instrumented test). After that, the phone sends TranscriptReady and the watch shows a notification (verified on device). Recordings transferred before this version remain on the watch until resent. Reception with the phone screen locked still needs to be checked manually.

## 3. Server without external keys

- Batch HTTPS upload of a ZIP with a manifest, bounded in-memory validation with no server-side audio files. A revocable token is issued by an admin command via QR; the server stores a verification value.
- SQLite for job state and the temporary result, `202 Accepted`, status query, and confirmation that the result was saved; a test STT adapter.
- After a restart, an interrupted job requires re-upload from the phone; finished text is deleted on confirmation or after 24 hours.

Current status: a real short session with 3 Ogg files went through the path watch -> Pixel -> local HTTPS fake-STT -> transcript on the Pixel. The phone re-verified the ZIP, performed POST `/jobs`, GET of the result, saved the text in SQLite, and then sent POST `/ack`. On the server the result after ACK is `null`, the audio remained on the phone, and the text is visible after restarting the app; see `measurements/phone-queue.md`. The server was reachable only on localhost via ADB reverse, the certificate was pinned only in an isolated instrumented test, and the temporary server/key/DB were deleted. A regular app needs a trusted HTTPS certificate.

Update: implemented `wearable-admin issue/revoke/list` (QR in the terminal, only the token's SHA-256 in SQLite; the environment variable with the plaintext token was removed), the `SpeechToText` interface with a fake adapter, background processing `queued` → `processing` → `completed`/`failed` with a limit of 4 active jobs (`503` + `Retry-After` beyond it), marking jobs `interrupted` on server start, and protection of transitions from a stale worker. Backend tests cover scenarios 21–25, 32, 38: 14 tests pass. The phone stores the address and a token encrypted with an Android Keystore key (AES-GCM), accepts a `wearable://setup` link from the QR after explicit host confirmation, first queries the status and re-uploads on `404`/`interrupted`/`failed`/`expired`, records a confirmed ACK in SQLite v4, and retries sync via WorkManager when a network is available; `401` stops retries until a new QR. The phone instrumented tests (`ServerConfigStoreTest`, retry after job loss) are built but were not run: the Pixel was not connected.

Exit criterion: a local session goes all the way to a transcript on the phone without real STT; disconnects and re-uploads do not produce a second visible result and do not delete audio prematurely.

Update: the owner set up the backend on a separate machine (`https://192.168.0.205:8443`, certificate from a local `MyLocalRootCA` installed on the Pixel as a user CA) and issued a token via QR. Two sessions (1 and 3 segments) went through the whole path: WorkManager ran 4 tasks on the first attempt, transcripts were saved and acknowledged, audio on the phone and recordings on the watch were deleted, and the watch was notified. After reinstalling the phone app, a 30-minute session (180 segments) was re-verified: BLE with the watch screen off ≈100 s, deletion on the watch after the session ACK, upload via `BackendSync` (404 → POST 202 → GET 200 → ACK 204), deletion of audio on the phone while keeping the manifest and transcript, and a "Transcript ready" notification on the watch. Trust in user CAs is restricted to debug builds (`debug-overrides`). Stage 3 is closed; only reception with the phone screen locked awaits manual verification.

Update: added a local Faster-Whisper adapter (default `tiny`, CPU, `int8`), selected via `WEARABLE_STT_BACKEND=faster-whisper`. Each Ogg/Opus segment is converted by `ffmpeg` to 16 kHz mono WAV before processing. The installed pair `faster-whisper 1.2.1` + `av 19.0.1` crashed in `av.open(..., metadata_errors=...)`; the backend now pins PyAV to `av>=11,<16`, and `av 15.1.0` passed the `faster_whisper.audio.decode_audio` check. Backend tests: 16 passed. This confirms decoding and the test adapter, but does not replace re-verifying actual transcription of a new session from the phone. `JobRunner` now logs the traceback of the original error. Known deviation from ADR 0020: the converted WAV is written to the system temp directory and is currently not explicitly deleted; do not treat server-side audio processing as RAM-only until this deviation is fixed or closed.

## Further work plan

1. Close out the remainder of stage 2: reception with the phone screen locked (manual), lack of space on the watch during transfer, BLE failure mid-segment with a subsequent retry. Automatic sending of completed recordings on connect instead of manual Send, with a setting.
2. Phone UI for the MVP: a list of sessions with date and duration, transcript view, deletion of a single transcript and of the whole history (ADR 0025), explicit deletion of pending recordings with a warning (ADR 0005), sync status, and a clear error for a revoked token.
3. Server operations: persistent running (systemd or launchd), a trusted certificate for a permanent address (public CA or a CA profile with a limited lifetime), backups of tokens only, log rotation without transcript text. Keep CA private keys outside the project.
4. Stage 4: re-verify a real session through local Faster-Whisper on the phone, including normal and incomplete recordings, errors, and audio retention on failure. Separately, before connecting any external STT, decide on the provider, languages, cost, and retention policy; do not treat local Faster-Whisper as confirmation of those external conditions.
5. MVP trials: daily watch battery drain in standby and while recording, a series of real sessions, scenarios from `requirements/MVP.md` not yet covered by tests; final measurements in `docs/measurements`.
6. After the MVP (separate agreement): summaries and LLM, long-term memory, PostgreSQL/pgvector.

## 4. Real transcription and MVP trials

- The local Faster-Whisper candidate is implemented, but a full result on a new real session from the phone still needs to be confirmed after the PyAV compatibility fix. The current conversion uses temporary WAV files; this is a deviation from ADR 0020.
- Before connecting an external STT, verify the chosen provider's batch compatibility, languages, cost, and retention terms; do not send real conversations externally until this check. If needed, convert the audio format without persistent storage.
- Test normal and interrupted sessions, manual deletion of phone history, provider failure, network loss, 30-minute recordings, and battery drain metrics.

Exit criterion: the full transcript is available on the phone, an incomplete recording is marked, and the watch can show readiness; the server holds no persistent audio or indefinitely retained plaintext. Measurements on real devices are attached to the documentation.

## After the MVP

Agree separately on summaries/LLM, long-term memory, and PostgreSQL/pgvector; do not add them for the sake of the first transcription. When a trade-off changes, update the requirements with a new ADR including consequences and verification. Group code by lifecycle owner (capture, local queue, BLE, HTTP, processing); introduce an interface only at a platform or external-service boundary. Every buffer, callback, connection, and file must have an owner, a limit, and a release point.

## Open checks before the corresponding stage

- On device: AudioRecord, MediaCodec/Opus, Ogg muxer, pairing with code verification, background BLE, and battery life.
- During implementation: BLE protocol version and binary layout, atomic file saving with bookkeeping, `manifest.json` schema, ZIP size limit, and purging temporary text from SQLite.
- For local STT: a successful new session on the phone and either fixing or formally accepting the temporary-WAV deviation from ADR 0020.
- Before external STT: provider suitability and retention policy, cost, and configuration of server secrets.
