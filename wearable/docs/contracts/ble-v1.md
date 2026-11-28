# BLE protocol v1

The contract defines the value of the GATT characteristics, not the ATT header. The value size is limited to $MTU - 3$. At the minimum supported MTU of 23, 20 bytes are available. An unknown version, type or size, or a broken fragment order, is rejected without an ACK and without deleting the file on the watch.

All numbers are big-endian. `uint16` and `uint32` are unsigned; a UUID is transmitted as two `int64` values in standard UUID order.

| Type            | Direction        | Value structure                                                                          |
| --------------- | ---------------- | ---------------------------------------------------------------------------------------- |
| `0x01` Metadata | watch -> phone   | `version:uint8`, `type:uint8`, `offset:uint16`, `total:uint16`, `payload:byte[]`         |
| `0x02` Data     | watch -> phone   | `version:uint8`, `type:uint8`, `segment_index:uint16`, `offset:uint32`, `payload:byte[]` |
| `0x03` ACK      | phone -> watch   | `version:uint8`, `type:uint8`, `session_uuid:16 bytes`, `segment_index:uint16`           |

## Metadata payload

After reassembly of fragments of at most 128 bytes, the payload starts with one kind byte:

- `0x01` Segment: `session_uuid:16`, `segment_index:uint16`, `size:uint32`, `duration_ms:uint32`, `sha256:32`.
- `0x02` Finished: `session_uuid:16`, `incomplete:uint8` (`0` or `1`), `segment_count:uint16`.
- `0x03` AuthChallenge: `nonce:16`. The phone responds with HMAC-SHA256 only after a system bond.

The control characteristic accepts `version:uint8`, then `type:uint8`: `0x10` Provision + 32 bytes of secret, `0x11` AuthResponse + 32 bytes of HMAC-SHA256, `0x12` StartTransfer with no payload, `0x13` TranscriptReady + `session_uuid:16 bytes`. Provision and AuthResponse require an encrypted bonded GATT connection; StartTransfer is accepted only after HMAC verification. The phone sends StartTransfer after the callback for a successful AuthResponse write, so that segments do not arrive before the receiver is authorized. Segments are sent only after a recording is explicitly selected on the watch; connecting does not upload the queue automatically. ACK (`0x03` in the common table) uses a separate format and is accepted only on an authorized connection.

The phone accepts exactly one segment at a time. New metadata with `offset = 0` starts a new metadata reassembly; a missing or reordered fragment resets the reassembly. For data parts, the phone checks the offset sequence and the declared length before checking SHA-256 and saving to disk.

After all segments are ACKed, the watch sends Finished and waits for a session ACK: a regular ACK with `segment_index = 0xFFFF`. The phone sends it only after publishing the manifest (or if the session has already been released after the server). Only after the session ACK does the watch delete the recording directory and the transfer log (ADR 0002, 0013); if no ACK arrives within 10 s, Finished is repeated. Segments of a session already released on the phone are acknowledged without being saved again.

After saving the transcript and receiving the server ACK, the phone sends TranscriptReady on an authorized connection; the watch shows a "Transcript ready" notification. Unsent notifications are retried after the next StartTransfer. The phone performs writes to the control characteristic strictly one at a time through a queue.

An ACK is sent only after the phone has durably saved the whole segment and its metadata. A repeated ACK for the same `(session_uuid, segment_index)` pair is allowed; an ACK from another session with the same index does not acknowledge the file.

A single metadata Segment declares a file of at most 256 KiB. The phone assembles only one such file at a time, requires strictly increasing offsets starting from zero, and checks SHA-256 before writing the finished copy and sending the ACK. An offset, size or hash error resets the incomplete reception without an ACK.

The value size is `min(MTU − 3, 512)`: ATT limits an attribute value to 512 bytes regardless of MTU. The earlier failure at MTU 517 was caused by 514-byte frames; with the 512 limit, transfer works on the SM-R875F and Pixel 7 (504 bytes of audio per frame).

Transfer is resumable. The watch stores the selected session and the indices of acknowledged segments in a persistent log; after reconnecting and StartTransfer it continues from the first unacknowledged segment. If no ACK arrives within 10 s after the last frame, the segment is resent, at most 3 attempts in a row, after which the transfer is paused until the next StartTransfer. The phone re-acknowledges an already saved identical segment without rewriting the file. Segments acknowledged by the phone are, for now, also kept on the watch: deleting them before a complete server session is formed would break the local manifest.
