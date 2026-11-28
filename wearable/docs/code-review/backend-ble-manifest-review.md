# Code Review: Backend ZIP Upload, BLE, GATT, and Android Manifests

**Ready for Production**: No
**Critical Issues**: 0

## Resolution

Fixed in `backend/wearable_backend/main.py`. The server first rejects an oversized `Content-Length`, then reads `request.stream()` into a buffer limited to 16 MiB and returns `413` on overflow. The test `test_rejects_oversized_upload_before_zip_parsing` passes.

## Medium Findings

### MEDIUM - Unbounded request buffering enables authenticated memory-exhaustion denial of service

`backend/wearable_backend/main.py:34` calls `await request.body()` before `validate_session_archive()` applies `MAX_ARCHIVE_BYTES`. An authenticated client can send a request body far larger than 16 MiB (including a chunked request without a trustworthy `Content-Length`), causing the ASGI application to buffer it in memory before rejection. Concurrent oversized uploads can exhaust worker memory and deny service.

**Minimal fix:** Reject an over-limit `Content-Length` when present, then consume `request.stream()` incrementally into a bounded buffer, raising HTTP 413 as soon as the accumulated size exceeds `MAX_ARCHIVE_BYTES`. Pass only the bounded bytes to `validate_session_archive()`. Add a test for a chunked or iterator-backed body that exceeds the limit.

## Reviewed Without Findings

- SQLite statements use bound parameters; no SQL injection path was identified.
- ZIP entry names, count, expanded size, manifest shape, and segment hashes are validated before persistence.
- The GATT control callback rejects every control-characteristic write until pairing; no current remote recording/control path exists.
- The phone ignores received audio data and the watch does not notify it; no current BLE audio-disclosure path exists.
- The microphone service is non-exported, launcher activities are the only exported components, backups are disabled, and phone cleartext traffic is disabled.
