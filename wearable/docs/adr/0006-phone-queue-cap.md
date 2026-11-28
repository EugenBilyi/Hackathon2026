# ADR 0006: Phone queue quota

- Status: accepted
- Scope: phone local storage and acknowledgements to the watch

## Context

The phone receives segments when there is no internet. Without a quota, its queue could take up all available space. The watch already stores unacknowledged segments within 250 MB (ADR 0002).

## Decision

- The initial quota of the local audio queue on the phone is 500 MB. Before receiving and acknowledging a segment, check both the quota and the space actually free.
- If a segment cannot be stored durably, the phone does not send a storage acknowledgement and notifies the user about insufficient space. The watch keeps its copy and can retry the transfer later.
- When the watch queue fills up, the previously accepted behavior applies: recording stops with a notification, and unacknowledged data is not evicted.

## Consequences

- Insufficient space on the phone must not turn into a false transfer acknowledgement or irreversible loss of audio.
- The phone quota does not increase the watch quota. After the network is restored, space is freed according to the confirmed processing rules of ADR 0002; retention of unacknowledged data is not time-limited per ADR 0005.
- The specific rejection protocol, atomic write method and free space reserve are defined before the transport is implemented.

## Verification

- When the 500 MB queue is full or free space is insufficient, the phone does not acknowledge a new segment; the watch keeps it for retransmission.
- After space is freed, the segment is delivered once from the result's point of view and does not remain wrongly marked as acknowledged on the watch.
- If the watch queue then fills up, recording stops with a notification without automatic deletion of audio.
