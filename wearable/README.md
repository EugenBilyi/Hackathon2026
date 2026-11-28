# Wearable

Standalone Wear OS watch, Android phone gateway and FastAPI backend. The agreed behavior and delivery gates are in [the documentation index](docs/README.md) and [the roadmap](docs/ROADMAP.md); device measurements are in [docs/measurements](docs/measurements).

## Current state

| Stage                   | State                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| ----------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 1. Watch recording      | Done. 10-second Ogg/Opus segments, 30-minute limit, 250 MiB queue, crash recovery. Verified with a 30-minute run on SM-R875F (180 segments).                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| 2. BLE delivery         | Bond with numeric comparison, HMAC companion authorization, one segment at a time with SHA-256 check and ACK after durable write, `Finished` marker, session ACK and phone manifest. Frames use the negotiated MTU capped at the 512-byte ATT value limit. GATT server (watch) and client (phone) live in `connectedDevice` foreground services; the watch holds a wakelock only while sending. The watch journals ACKed segments, resumes after reconnect and resends a segment if its ACK is missing for 10 s. Verified on device: 30-minute session (180 segments) in ~2 min with the watch screen off, resume after the phone app was killed mid-transfer, duplicate re-send. Phone queue overflow verified by test. Not yet verified: phone screen locked, watch low storage. |
| 3. Server with fake STT | Asynchronous jobs (`queued` → `processing` → `completed`/`failed`, `interrupted` after restart), admin-issued QR tokens stored as hashes, revocation. Phone stores the token with an Android Keystore key, accepts the QR setup link, retries via WorkManager and re-uploads after `404`/`interrupted`. Verified end to end on devices against a LAN backend: watch → phone → HTTPS → transcript, audio deleted on both devices, "Transcript ready" shown on the watch. |
| 4. Local STT            | Faster-Whisper CPU adapter is implemented and selected with `WEARABLE_STT_BACKEND=faster-whisper`; actual phone-session transcription still needs re-verification after the PyAV compatibility fix. No external STT provider is called.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     |

Data lifecycle: the watch deletes a recording once the phone confirms the whole session (session ACK). The phone deletes session audio once the transcript is saved locally and the server acknowledged it, keeping the manifest and transcript; it then sends `TranscriptReady` and the watch shows a notification. Transcripts stay on the phone until the user deletes them.

## Android

Requires JDK 17 and Android SDK platform 36. The Gradle wrapper uses Gradle 8.13, Android Gradle Plugin 8.13.1 and Kotlin 2.2.10.

```sh
./gradlew :watch:assembleDebug :phone:assembleDebug
./gradlew :shared:protocol:testDebugUnitTest :watch:testDebugUnitTest
./gradlew :watch:lintDebug :phone:lintDebug
```

APKs: `watch/build/outputs/apk/debug/watch-debug.apk` and `phone/build/outputs/apk/debug/phone-debug.apk`. Phone queue and server config tests are instrumented and need a connected phone:

```sh
adb install -r phone/build/outputs/apk/debug/phone-debug.apk
adb install -r phone/build/outputs/apk/androidTest/debug/phone-debug-androidTest.apk
adb shell am instrument -w dev.wearable.phone.test/androidx.test.runner.AndroidJUnitRunner
```

Pairing: open both apps, tap **Find watch**, then **Pair watch** and confirm the same code on both devices, then **Provision companion**. On the watch, open stored recordings, pick one and choose **Send**.

## Backend

Requires Python 3.11 or newer.

```sh
python3 -m venv .venv
.venv/bin/python -m pip install -e './backend[dev]'
.venv/bin/python -m pytest backend/tests -q
```

Issue a phone token (the QR is printed once; only its SHA-256 is stored):

```sh
cd backend
../.venv/bin/wearable-admin issue --server https://your-host.example
../.venv/bin/wearable-admin list
../.venv/bin/wearable-admin revoke 1
```

Scan the QR with the phone camera; it opens the app and asks to confirm the server. For local development, run the API behind HTTPS with a certificate that matches the host the phone will connect to (for example, an IP or hostname on the LAN). With a self-signed certificate, Android rejects it unless you explicitly trust it in the app.

```sh
cd backend
../.venv/bin/uvicorn --factory wearable_backend.main:app --host 0.0.0.0 --port 8443 \
  --ssl-keyfile certs/server.key --ssl-certfile certs/server.crt
```

For the Android app, the manifest references `@xml/network_security_config`. Release builds trust only system CAs; debug builds additionally trust user-installed CAs, so a local root CA installed on the phone works for development:

```xml
<network-security-config>
    <base-config cleartextTrafficPermitted="false">
        <trust-anchors>
            <certificates src="system" />
        </trust-anchors>
    </base-config>
    <debug-overrides>
        <trust-anchors>
            <certificates src="user" />
        </trust-anchors>
    </debug-overrides>
</network-security-config>
```

Keep the local root CA private key (`backend/certs/rootCA.key`) local and exclude it from archives: a phone that trusts that CA accepts any certificate it signs. The `backend/certs/` directory is ignored by Git. The phone must connect to the backend by an actual LAN address such as `https://192.168.0.205:8443`, not `0.0.0.0` or `127.0.0.1`.

The server stores job state and short-lived transcripts in `backend/data/jobs.db`. The uploaded archive is processed in memory, but the Faster-Whisper adapter currently writes each converted WAV segment to the operating system's temporary directory and does not explicitly remove it; see ADR 0020 for this known deviation from the no-audio-files policy. Restrict and clean that directory when testing real recordings. The local Faster-Whisper path needs no third-party service key and does not send audio to a remote STT provider.

### PERUN LLM integration

Transcript enrichment is isolated in the backend's `wearable_backend.llm` component. It uses
PERUN's OpenAI-compatible API for a summary, action items and topics, validates the structured
response, and keeps the API key in the ignored `backend/.env` file.

Copy `backend/.env.example` to `backend/.env`, set `PERUN_API_KEY`, and run the existing backend.
After authentication, clients can call `POST /enrich` with a transcript and segment timestamps.
The component returns validated JSON containing `summary`, `action_items` and `topics`.

### Local Faster-Whisper

The backend dependency set pins PyAV to `av>=11,<16`; newer PyAV releases currently break Faster-Whisper's `metadata_errors` argument. Install `ffmpeg` on the backend host (for Ubuntu/Debian: `sudo apt install ffmpeg`). The adapter converts each Ogg/Opus segment to 16 kHz mono PCM WAV with ffmpeg before transcription. The default model configuration is `tiny`, CPU, `int8`; the model may be downloaded on first startup.

From the backend directory, select the real local adapter when starting Uvicorn:

```sh
WEARABLE_STT_BACKEND=faster-whisper OMP_NUM_THREADS=4 MKL_NUM_THREADS=4 \
    ../.venv/bin/uvicorn --factory wearable_backend.main:app \
    --host 0.0.0.0 --port 8443 --ssl-keyfile certs/server.key --ssl-certfile certs/server.crt
```

Without `WEARABLE_STT_BACKEND=faster-whisper`, the backend uses the fake STT adapter and returns a test transcript. On failure, the backend logs the exception and traceback under `Transcription failed for job ...`; inspect that traceback rather than treating the generic job status as the root cause. Backend tests run with `../.venv/bin/python -m pytest tests -q` from this directory.
