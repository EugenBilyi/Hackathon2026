# Wearable documentation

- [MVP requirements](requirements/MVP.md): agreed rules, checks, and open questions.
- [Implementation plan](ROADMAP.md): stages and exit criteria.
- [n8n orchestration](../n8n/README.md): server connection scaffold, workflow templates, and where to obtain configuration and secrets.
- [Session manifest contract v1](contracts/session-manifest-v1.md): fields and ZIP validation.
- [BLE contract v1](contracts/ble-v1.md): metadata/data/ACK frames and MTU limits.
- [Session memory contract v1](contracts/memory-v1.md): connection, HTTP API, search behaviour, schema, tools and privacy rules for the demo memory (ADR 0040).
- [Watch ADB baseline snapshot](measurements/watch-baseline.md): actual OS version, battery level, and free space.
- [Phone ADB baseline snapshot](measurements/phone-baseline.md): Pixel 7 API, BLE, and storage headroom.
- [Watch recording trials](measurements/watch-recording.md): segmentation, recovery, and battery measurement.
- [Phone queue checks](measurements/phone-queue.md): temporary file, SHA‑256, SQLite, and segment limit.
- [UI device checks](measurements/ui.md): what was verified on the Pixel 7 and Galaxy Watch4, and what is left.
- [UI design](ux/ui-design.md): phone and watch screens, flows and UX principles (stage 5.5).
- [LLM enrichment checks](measurements/llm.md): PERUN and local fallback on fixture transcripts.
- [LLM enrichment contract v1](contracts/llm-enrichment-v1.md): `/enrich` request, response and error guide.
- [Supercomputer (PERUN) plan](deployment/supercomputer.md): what PERUN provides (LLM, embeddings), STT options, and questions for the organizers.
- [STT model comparison](measurements/stt.md): speed, language detection and quality of Whisper models on watch recordings.

## Architecture decisions

ADR records capture the decision context, consequences, and verification. A conditional decision does not mean it has been confirmed to work on the device or that an external provider's terms have been accepted; the status and checks are given inside each record. New decisions are added with the next numbers, without retroactively replacing an already accepted trade-off.

### Recording and storage

- [0001: session limit and queue overflow](adr/0001-mvp-session-and-storage-overflow.md)
- [0002: offline queue and acknowledgements](adr/0002-offline-queue-and-acknowledgements.md)
- [0003: ten-second segments](adr/0003-ten-second-audio-segments.md)
- [0004: local audio protection](adr/0004-local-audio-storage-protection.md)
- [0005: retention of unacknowledged audio](adr/0005-pending-audio-retention.md)
- [0006: phone quota](adr/0006-phone-queue-cap.md)
- [0007: visible recording controls](adr/0007-visible-recording-controls.md)
- [0008: loss of microphone access](adr/0008-microphone-unavailable.md)
- [0009: Opus format](adr/0009-opus-audio-format.md)
- [0010: capture via AudioRecord](adr/0010-audiorecord-first-capture.md)
- [0011: Opus encoder selection](adr/0011-opus-encoder-selection.md)
- [0012: Ogg/Opus segments](adr/0012-ogg-opus-segments.md)
- [0027: crash recovery](adr/0027-crash-safe-watch-segments.md)

### Delivery and trust

- [0013: redelivery and ACK](adr/0013-at-least-once-watch-transfer.md)
- [0014: BLE GATT roles](adr/0014-ble-gatt-topology.md)
- [0015: bonded phone access](adr/0015-bonded-phone-ble-access.md)
- [0016: phone app verification](adr/0016-companion-app-authentication.md)
- [0017: pairing code confirmation](adr/0017-authenticated-initial-pairing.md)
- [0028: one segment at a time](adr/0028-single-segment-ble-transfer.md)

For local development the server HTTPS certificate may be self-signed, but Android will accept it only after explicit trust via `networkSecurityConfig` and installed user/system CAs. The phone connects using the computer's real IP on the local network, not `0.0.0.0` or `127.0.0.1`. In the project this is configured via `android:networkSecurityConfig="@xml/network_security_config"` and trust in `system`/`user` trust anchors.

### Server and result

- [0018: batch HTTPS upload](adr/0018-https-batch-upload.md)
- [0019: asynchronous jobs](adr/0019-asynchronous-transcription-jobs.md)
- [0020: server audio and text lifecycle](adr/0020-server-audio-and-result-lifecycle.md)
- [0021: deletion of unclaimed text](adr/0021-unclaimed-result-expiry.md)
- [0022: phone authentication](adr/0022-phone-server-authentication.md)
- [0023: token via admin QR](adr/0023-admin-issued-qr-token.md)
- [0024: MVP result](adr/0024-mvp-transcript-only.md)
- [0025: transcript retention on the phone](adr/0025-local-transcript-retention.md)
- [0026: STT candidate](adr/0026-stt-provider-candidate.md)
- [0029: ZIP upload format](adr/0029-zip-session-upload.md)
- [0030: SQLite for jobs](adr/0030-sqlite-job-metadata.md)
- [0031: incomplete recording vs. STT failure](adr/0031-incomplete-recording-vs-stt-failure.md)
- [0032: project and module boundaries](adr/0032-project-boundaries.md)
- [0033: ZIP resource limits](adr/0033-zip-upload-limits.md)
- [0034: versioned manifest](adr/0034-versioned-session-manifest.md)
- [0035: saving the segment before ACK](adr/0035-phone-file-and-ack-lifecycle.md)
- [0036: BLE v1 message types](adr/0036-ble-protocol-v1-messages.md)
- [0037: idempotent result ACK](adr/0037-idempotent-result-ack.md)
- [0038: PERUN LLM integration](adr/0038-perun-llm-integration.md)
- [0039: multilingual Whisper STT (en, uk, ru, sk)](adr/0039-multilingual-whisper-stt.md)
- [0040: isolated n8n orchestration scaffold](adr/0040-n8n-orchestration-scaffold.md)
- [0041: tracked n8n configuration and local .env](adr/0041-n8n-env-configuration.md)
- [0042: single n8n server profile](adr/0042-single-n8n-server.md)
- [0043: server-side session memory](adr/0043-server-side-session-memory.md)
- [0044: automatic enrichment after STT, delivered with the job result](adr/0044-automatic-enrichment-after-stt.md)
- [0045: automatic sending from the watch and reconnection on the phone](adr/0045-auto-send-and-reconnect.md)
- [0046: recap, automation suggestions and suggested actions over session memory](adr/0046-recap-automations-and-suggested-actions.md)
- [0047: prefilled shopping carts from products named in conversations](adr/0047-prefilled-carts-from-conversations.md)
