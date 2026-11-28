# ADR 0013: Acknowledged delivery of segments from the watch

- Status: accepted
- Scope: watch -> phone transfer

## Context

The BLE connection may drop before an acknowledgement is sent or received. The watch cannot distinguish a segment that was not stored on the phone from a stored segment whose acknowledgement was lost. Deleting a file on the watch after a single receipt of BLE bytes is unsafe.

## Decision

- Use at-least-once delivery: the watch resends an unacknowledged segment after the connection is restored.
- A segment's identity is defined by the pair "session identifier, segment number". The phone checks the file's completeness and integrity; a repeat of the same identity does not create a second record or a second result. If the identity matches but the content differs, the new file must not be silently accepted.
- The phone acknowledges a segment to the watch only after storing the complete file and a durable record of it. If the ACK is lost, the phone acknowledges the already stored segment again. The watch deletes its copy only after receiving the ACK.

## Consequences

- Acknowledgement state survives process restarts. After a crash while storing the file and metadata, the phone must reconcile them before issuing an ACK; the specific atomic write method is defined during implementation.
- The transfer requires a reverse control channel from the phone to the watch, but the exact BLE acknowledgement format and the way the Ogg/Opus file is fragmented have not yet been approved.
- The phone does not issue an ACK when space is insufficient (ADR 0006); the deletion rules for the received copy are defined by ADR 0002 and ADR 0005.

## Verification

- If the connection drops after the phone has stored the file but before the ACK, repeated delivery does not create a duplicate, and the acknowledgement lets the watch delete the original file.
- If the connection drops while the file is being stored, the phone does not acknowledge the incomplete segment; after repeated delivery it stores and acknowledges the complete file.
- After a phone restart, the stored segment and its acknowledgement status are restored without reprocessing.
