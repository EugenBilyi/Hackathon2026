# ADR 0001: Session limit and storage overflow

- Status: accepted
- Scope: watch app MVP

## Context

The watch must keep recording without the phone and without internet access. Measured standby battery drain after disabling unnecessary services is roughly 20–25% per day; drain while recording is not yet known. The amount of free storage varies, even though the device's nominal capacity is 16 GB.

## Decision

- A single recording session lasts at most 30 minutes. When the limit is reached, recording ends and the user is notified that it has stopped.
- Before estimating battery life, a separate 10-minute recording measurement is run on the target watch. Its results may justify revising the limit through a new ADR; the measurement itself does not shorten the current MVP limit.
- When the queue allocated for unsynchronized recordings fills up, recording stops with a notification. Unacknowledged data is not deleted automatically to free space.
- The absence of the phone or internet does not by itself stop recording: data is temporarily stored locally until synchronization resumes, as long as space is available.

## Consequences

- Observable states are needed for "recording stopped at the limit" and "recording stopped due to insufficient space".
- The system must check both its own quota and the space actually available on the device before and during recording.
- The numeric queue quota, segment format, transfer acknowledgement conditions and retention period will be defined in separate decisions; this ADR presupposes none of them.

## Verification

- Recording stops automatically no later than 30 minutes after it starts, including without the phone and network.
- When the queue fills up, recording stops with a notification; already stored unacknowledged data remains available for later synchronization.
- The 10-minute measurement on the target device records the starting and ending charge, temperature, free space and connection conditions.
