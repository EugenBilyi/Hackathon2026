# ADR 0002: Offline queue and delivery acknowledgements

- Status: accepted
- Scope: watch, phone, server

## Context

A session must continue without the phone or internet. The watch's nominal 16 GB of memory is not the same as the app's free space; losing the connection during transfer must not lead to deleting the only copy of a recording.

## Decision

- The initial quota for unsynchronized recordings on the watch is 250 MB, including segments whose transfer has not yet been acknowledged. Recording stops with a notification when the quota is reached or when the space actually available runs out.
- A recording is kept on the watch until it is transferred to the phone. The watch deletes a segment only after confirmation that the phone has durably stored it locally; receiving the bytes over BLE is not sufficient confirmation.
- The phone keeps receiving and storing data locally without internet. It deletes its own copy only after confirmed processing by the server and storage of the result the user needs.
- When the connection drops, synchronization resumes without skipping unacknowledged segments. Repeated delivery is allowed; creating a result again for the same segment is not.

## Consequences

- Until acknowledgement, a transfer takes up space on both devices at once. Free space checks, a bounded queue on the phone and notifications when recording or receiving cannot continue are needed.
- Clients need stable session and segment identifiers and acknowledgement tracking that survives process restarts.
- The segment format, its duration, the atomic storage method, the retention period and the specific acknowledgement mechanism will be defined before the transport is implemented. These details are not approved by this decision.
- The stated 10–15% packet loss during transfer is acceptable only as a transient transport problem: the primary stored copy must allow retransmission.

## Verification

- Without the phone, the watch records a session and later transfers it in full.
- Disabling internet does not stop receiving on the phone; once the network is restored, the session is processed once.
- If BLE drops before acknowledgement, the watch keeps the segment, retransmits it after the connection resumes, and deletes it only after storage is acknowledged.
- When 250 MB is filled or free space is exhausted, recording stops with a notification and does not delete unacknowledged data.
