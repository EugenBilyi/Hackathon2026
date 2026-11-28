# Wearable

Standalone Wear OS watch, Android phone gateway and FastAPI backend. The agreed behavior and delivery gates are in [the documentation index](docs/README.md) and [the roadmap](docs/ROADMAP.md); device measurements are in [docs/measurements](docs/measurements).

## Current state

| Stage                   | State                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| ----------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 1. Watch recording      | Done. 10-second Ogg/Opus segments, 30-minute limit, 250 MiB queue, crash recovery. Verified with a 30-minute run on SM-R875F (180 segments).                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| 2. BLE delivery         | Bond with numeric comparison, HMAC companion authorization, one segment at a time with SHA-256 check and ACK after durable write, `Finished` marker, session ACK and phone manifest. Frames use the negotiated MTU capped at the 512-byte ATT value limit. GATT server (watch) and client (phone) live in `connectedDevice` foreground services; the watch holds a wakelock only while sending. The watch journals ACKed segments, resumes after reconnect and resends a segment if its ACK is missing for 10 s. Verified on device: 30-minute session (180 segments) in ~2 min with the watch screen off, resume after the phone app was killed mid-transfer, duplicate re-send. Phone queue overflow verified by test. Not yet verified: phone screen locked, watch low storage. |
| 3. Server with fake STT | Asynchronous jobs (`queued` → `processing` → `completed`/`failed`, `interrupted` after restart), admin-issued QR tokens stored as hashes, revocation. Phone stores the token with an Android Keystore key, accepts the QR setup link, retries via WorkManager and re-uploads after `404`/`interrupted`. Verified end to end on devices against a LAN backend: watch → phone → HTTPS → transcript, audio deleted on both devices, "Transcript ready" shown on the watch. |
| 4. Local STT            | Faster-Whisper adapter verified end to end on devices with `tiny` (works, but many words wrong). Now: whole-session transcription, `large-v3-turbo` by default, language detection restricted to en/uk/ru/sk, no temporary audio files, remote adapter for a GPU STT server (ADR 0039). Model comparison in `docs/measurements/stt.md`. |

Data lifecycle: the watch deletes a recording once the phone confirms the whole session (session ACK). The phone deletes session audio once the transcript is saved locally and the server acknowledged it, keeping the manifest and transcript; it then sends `TranscriptReady` and the watch shows a notification. Transcripts stay on the phone until the user deletes them.

## Android

Requires JDK 17 and Android SDK platform 36. The Gradle wrapper uses Gradle 8.13, Android Gradle Plugin 8.13.1 and Kotlin 2.2.10; the UI uses Jetpack Compose (BOM 2025.08.00, Material 3 on the phone, Wear Compose 1.4.1 on the watch). Gradle runs with a 3 GB heap (`gradle.properties`); less fails in D8 dex merging.

```sh
./gradlew :watch:assembleDebug :phone:assembleDebug
./gradlew :shared:protocol:testDebugUnitTest :watch:testDebugUnitTest
./gradlew :watch:lintDebug :phone:lintDebug
```

Wireless adb to the watch is cut whenever the watch roams between access points or loses its gateway (Wear OS then restarts wireless debugging on a new port). On a multi-AP venue network, put the watch and the laptop on one access point, e.g. the phone's hotspot; see `docs/measurements/ui.md`.

APKs: `watch/build/outputs/apk/debug/watch-debug.apk` and `phone/build/outputs/apk/debug/phone-debug.apk`. Phone queue and server config tests are instrumented and need a connected phone:

```sh
adb install -r phone/build/outputs/apk/debug/phone-debug.apk
adb install -r phone/build/outputs/apk/androidTest/debug/phone-debug-androidTest.apk
adb shell am instrument -w dev.wearable.phone.test/androidx.test.runner.AndroidJUnitRunner
```

First launch: the phone app opens a setup wizard — allow Bluetooth, open Wearable on the watch, tap **Find watch** and **Pair with watch**, confirm the same code on both devices (the secure companion handshake follows automatically), then scan the server's setup QR or enter it manually, and pick the spoken language (choose Slovenčina for Slovak, which Whisper does not detect reliably). After that, tap the record button on the watch; with **Auto-send** on (default), the recording goes to the phone after Stop and is transcribed without further steps. The phone reconnects to the watch by itself (ADR 0043). UI description: `docs/ux/ui-design.md`.

## n8n orchestration scaffold

Configuration for one n8n server (`demo`), signed webhook client, inactive workflow skeletons and setup instructions are in [n8n/README.md](n8n/README.md). Automatic transcript delivery, LLM/RAG processing and callbacks are not wired yet.

## Backend

Requires Python 3.11 (the tested version; newer system Pythons may lack CTranslate2/PyAV wheels). The virtual environment lives in `backend/.venv`; recreate it if the system Python is upgraded.

```sh
cd backend
python3.11 -m venv .venv
.venv/bin/python -m pip install -e '.[dev]'
.venv/bin/python -m pytest tests -q
```

Issue a phone token (the QR is printed once; only its SHA-256 is stored):

```sh
cd backend
.venv/bin/wearable-admin issue --server https://your-host.example
.venv/bin/wearable-admin list
.venv/bin/wearable-admin revoke 1
```

Scan the QR with the phone camera; it opens the app and asks to confirm the server. For local development, run the API behind HTTPS with a certificate that matches the host the phone will connect to (for example, an IP or hostname on the LAN). With a self-signed certificate, Android rejects it unless you explicitly trust it in the app.

```sh
cd backend
.venv/bin/uvicorn --factory wearable_backend.main:app --host 0.0.0.0 --port 8443 \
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

The server stores job state and short-lived transcripts in `backend/data/jobs.db`. Uploaded audio is processed only in memory: ffmpeg decodes each Ogg/Opus segment through pipes, and no audio file is written on the backend (ADR 0020, ADR 0039).

### PERUN LLM integration

Transcript enrichment (summary, action items, topics) lives in `wearable_backend.llm` inside the backend (ADR 0038). Copy `backend/.env.example` to `backend/.env` and set `PERUN_API_KEY`; `.env` is ignored by Git and only the backend holds the key.

| Variable | Default | Meaning |
| --- | --- | --- |
| `WEARABLE_LLM_BACKEND` | `perun` | `perun` or `local` (demo fallback: Ollama, llama.cpp or another OpenAI-compatible server) |
| `PERUN_API_KEY` | — | required for `perun` |
| `PERUN_MODEL` / `PERUN_BASE_URL` | `deepseek-v4.1-flash` / `https://api.telit-hackathon2026.com/v1` | PERUN model and endpoint |
| `LOCAL_LLM_MODEL` / `LOCAL_LLM_BASE_URL` | `qwen2.5:7b-instruct` / `http://127.0.0.1:11434/v1` | local model and endpoint (`https://` or loopback only) |
| `PERUN_TIMEOUT_SECONDS` / `LOCAL_LLM_TIMEOUT_SECONDS` | `300` | request timeout |

With a phone token, `POST /enrich` takes the transcript and optional segment times, gaps and language, and returns validated JSON:

```sh
curl -k https://127.0.0.1:8443/enrich -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
    -d @../docs/LLM/fixtures/ru_meeting.json
```

(`-k` only for a local self-signed certificate.) `502` means the provider failed or returned invalid JSON, `503` means missing configuration. To check models and prompts without the server or a token (prints latency, tokens and the JSON):

```sh
.venv/bin/wearable-llm-bench ../docs/LLM/fixtures/*.json
.venv/bin/wearable-llm-bench --backend local ../docs/LLM/fixtures/*.json   # after: ollama pull qwen2.5:7b-instruct
```

See [LLM enrichment contract](docs/contracts/llm-enrichment-v1.md) for the complete endpoint contract,
request fields, examples and error handling.

### Speech-to-text

Install `ffmpeg` on the backend host (Ubuntu/Debian: `sudo apt install ffmpeg`). PyAV is pinned to `av>=11,<16` because newer releases break Faster-Whisper's `metadata_errors` argument. Settings (environment variables):

| Variable | Default | Meaning |
| --- | --- | --- |
| `WEARABLE_STT_BACKEND` | `fake` | `fake` (test text), `faster-whisper` (local), `remote` (our GPU STT server) |
| `WEARABLE_STT_MODEL` | `large-v3-turbo` | Whisper model (`small`, `medium`, `large-v3`, …) or the model name sent to the remote server |
| `WEARABLE_STT_DEVICE` / `WEARABLE_STT_COMPUTE_TYPE` | `auto` / `default` | int8 on CPU, float16 on CUDA |
| `WEARABLE_STT_LANGUAGES` | `en,uk,ru,sk` | languages allowed for detection; `any` for no restriction |
| `WEARABLE_STT_LANGUAGE` | — | force one language, e.g. `uk` |
| `WEARABLE_STT_MULTILINGUAL` | `0` | `1` detects language per segment (mixed-language conversations) |
| `X-Speech-Language` header | — | sent by the phone's **Language** setting; overrides detection for that upload |
| `WEARABLE_STT_PROMPT` | — | names and terms that help recognition |
| `WEARABLE_STT_URL` / `WEARABLE_STT_API_KEY` | — | remote server base URL (`https://` or loopback tunnel) and its key |
| `WEARABLE_ENRICHMENT` / `WEARABLE_ENRICHMENT_TIMEOUT` | `off` / `45` | automatic summary after STT: `auto` (PERUN or the local LLM from `backend/.env`), `fake` (test data, no network); the phone shows the transcript first and the summary when ready (ADR 0044) |

The model is downloaded from Hugging Face on first start (`large-v3-turbo` ≈ 1.6 GB). From the backend directory:

```sh
WEARABLE_STT_BACKEND=faster-whisper OMP_NUM_THREADS=4 \
    .venv/bin/uvicorn --factory wearable_backend.main:app \
    --host 0.0.0.0 --port 8443 --ssl-keyfile certs/server.key --ssl-certfile certs/server.crt
```

Compare models on recordings (session ZIPs or any audio file); with `--references DIR` holding `<name>.txt`, it prints WER:

```sh
.venv/bin/wearable-stt-bench --model small --languages en,uk,ru,sk recordings/*.ogg --references recordings/
```

The phone can reach the laptop over USB when there is no shared Wi-Fi: `adb reverse tcp:8443 tcp:8443`, issue the token for `https://127.0.0.1:8443`, and include `IP:127.0.0.1` in the server certificate's subjectAltName.

Without `WEARABLE_STT_BACKEND`, the backend uses the fake adapter. On failure, the backend logs the exception under `Transcription failed for job ...`; logs contain duration, speed, language and model, never transcript text. Backend tests run with `.venv/bin/python -m pytest tests -q` from the backend directory.
