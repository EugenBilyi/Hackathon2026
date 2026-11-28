# ADR 0028: One segment at a time over BLE

- Status: accepted
- Scope: Ogg/Opus transfer from the watch to the phone

## Context

ADR 0013 requires acknowledgment of a durably stored segment, and ADR 0014 uses BLE notifications with a variable chunk size. Tracking acknowledgments for each chunk would complicate the implementation and the state after a disconnect, even though one segment contains only about 10 seconds of audio.

## Decision

- Transfer one finished segment at a time. First send the metadata: session identifier, segment number, length, and integrity check; then the file chunks that fit into the negotiated MTU.
- The phone acknowledges only a complete segment, after verifying length and integrity and durably storing it per ADR 0013. Partial notifications do not confirm successful storage of the file.
- On a disconnect mid-segment, discard the incomplete receive; after the app re-checks, repeat the current segment from the beginning. Do not keep long-lived per-chunk position state.

## Consequences

- On a disconnect, at most the data of the current segment is retransmitted, and previously acknowledged segments are not repeated without reason.
- Send and receive buffers are limited to one segment and are counted against quotas; with a small MTU, more notifications and more time may be needed.
- The exact binary layout, protocol version, and the way metadata is transferred at the minimum MTU are determined before implementation. They must not violate the already adopted integrity and acknowledgment rule.

## Verification

- A disconnect at any point in the file does not result in an ACK; after reconnecting, only the unacknowledged segment is repeated.
- An incorrect length or integrity check prevents acknowledgment and deletion of the source file on the watch.
- With different negotiated MTUs and reconnection after a restart, completed files are neither lost nor duplicated.
