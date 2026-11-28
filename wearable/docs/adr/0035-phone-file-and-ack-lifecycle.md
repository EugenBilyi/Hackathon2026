# ADR 0035: Phone stores the segment before ACK

- Status: accepted
- Scope: local BLE receiving and the phone queue

## Context

An ACK allows the watch to delete the source segment (ADR 0013). Writing the file and updating the registry on the phone do not form a single transaction: the app may terminate between these operations or after them, but before the ACK is sent.

## Decision

- Receive bytes into a temporary file in the phone's internal storage, verify the size and SHA-256, persist the finished file, then record its identity and state in the local SQLite registry. Do not store audio bytes in SQLite.
- Send the ACK only after integrity is confirmed and the file has been persisted together with its record. If there is any uncertainty, do not acknowledge, so that the watch can repeat the segment.
- On restart, reconcile the file queue and the registry before receiving, acknowledging, and uploading to the server. Repeating an identical segment does not create a second copy; matching identifiers with different hashes are treated as an error and are not silently overwritten.

## Consequences

- Between persisting the file and SQLite, files without a record may remain, and between SQLite and the ACK, safe retransmissions may happen. Reconciliation on startup recovers only verifiable data.
- We need limits on temporary file sizes, counting them against the 500 MB quota, and releasing file descriptors and GATT callbacks when receiving stops.
- The concrete mechanism for reliably syncing the file and publishing its name is chosen during implementation on the target Android, but it does not change the condition for issuing the ACK.

## Verification

- Forced termination before writing, after the file, after the registry, and before the ACK does not lead to the loss of the only acknowledged copy.
- After recovery, an identical repeat gets an ACK without a second file; a content conflict is not acknowledged.
- A segment with an incorrect size or hash is not sent to the server and is not acknowledged to the watch.
