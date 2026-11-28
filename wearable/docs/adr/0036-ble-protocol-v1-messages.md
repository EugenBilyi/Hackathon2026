# ADR 0036: BLE protocol v1 message types

- Status: accepted (byte layout depends on MTU verification)
- Scope: shared BLE contract between the watch and the phone

## Context

The earlier idea of a single-byte Sequence ID does not define the boundaries of a 10-second file, its integrity, or an application-level storage acknowledgment. At the minimum MTU, session metadata and SHA-256 cannot be sent in a single notification.

## Decision

- Introduce version 1 with three message types: fragmentable metadata, a file chunk, and a segment ACK. Metadata carries the session identifier, number, size, and integrity check of the segment; a metadata variant signals session completion and its incompleteness. The ACK includes the session UUID and the segment number, so it cannot acknowledge a same-numbered segment of another session.
- A file chunk carries a byte offset that makes it possible to detect a missing, repeated, or out-of-order chunk. After a chunk is lost, do not continue assembling the file as complete: repeat the current segment from the beginning per ADR 0028.
- An ACK confirms only a stored whole segment per ADR 0013 and ADR 0035. Reject an unknown version, type, or inconsistent length without deleting the source file on the watch.

## Consequences

- Session completion must be robust to a repeated notification and available after reconnection; otherwise the phone will not know when to build the HTTPS package.
- Metadata may require several notifications; size limits and order checks apply to them as well. The detailed binary layout is defined in `../contracts/ble-v1.md`; characteristic values and the real MTU are verified on the target device pair.
- The shared module `shared/protocol` contains parsing and serialization of these messages but does not manage files, the microphone, or the server.

## Verification

- At the minimum negotiated MTU, metadata and the file are transferred without exceeding the characteristic value size.
- A lost chunk, a wrong version, and a repeated completion message do not create a false ACK or a second session.
- Parsing the same bytes on the watch and on the phone gives identical results for all v1 types.
