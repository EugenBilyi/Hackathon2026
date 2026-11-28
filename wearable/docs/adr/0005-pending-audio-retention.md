# ADR 0005: Retention of unacknowledged audio

- Status: accepted
- Scope: watch and phone queues

## Context

During a prolonged absence of the phone or internet, a retention time limit could delete the only copy of a recording before it is processed. The quota and stopping when full were already accepted in ADR 0001 and ADR 0002.

## Decision

- Do not delete audio awaiting acknowledged transfer or processing based on age. The rules for automatic deletion after acknowledgement remain in force per ADR 0002.
- Give the user explicit deletion of recordings awaiting synchronization, with a warning that a copy that does not exist elsewhere cannot be recovered or transcribed.
- When space runs out, stop recording or receiving with a notification; do not replace this behavior with deletion of the oldest unacknowledged data.

## Consequences

- The queue may stay occupied indefinitely without a connection. The user must see how much space pending recordings take up and be able to free it deliberately.
- Deletion logic must take into account where else an acknowledged copy exists, so that a missing network or repeated delivery does not hide the loss of the only copy.
- The retention policy for text results and the data retention policy of external providers require separate decisions.

## Verification

- A recording remains in the queue after a long period without a connection and is transferred once the connection is restored.
- When the quota fills up, unacknowledged segments are kept and recording stops with a notification.
- Manually deleting a pending recording requires an explicit action and warns that it can no longer be synchronized when no other copy exists.
