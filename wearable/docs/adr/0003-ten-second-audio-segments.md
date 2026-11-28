# ADR 0003: Ten-second audio segments

- Status: accepted
- Scope: watch recording and deferred synchronization

## Context

At the MVP stage a session lasts up to 30 minutes but must continue without the phone and internet. Transferring the whole session as a single file would complicate resending after a connection drop and recovery after the process terminates.

## Decision

- Compressed audio is stored in segments of 10 seconds. The last segment may be shorter on a normal stop.
- Completed segments remain available after a process restart and are transferred independently. After a crash, an incomplete segment must not be marked complete or acknowledged for deletion without checking its integrity.
- Deletion rules and the quota are defined by ADR 0002; this decision does not change transfer acknowledgements.

## Consequences

- At an approximate bitrate of 16 kbps, one segment takes about 20 KB of audio data, and a 30-minute session contains about 180 segments, not counting overhead. This is an estimate, not an approval of the bitrate or storage format.
- A session identifier and segment order are needed so that gaps can be detected during synchronization and transfers can be retried without reprocessing.
- Before recording is implemented, the following must be decided separately: the compression and file format, how a segment is finalized and verified, recovery of an incomplete segment after a crash, and the retention period.

## Verification

- A completed 30-minute recording is split into 10-second segments; the last segment of a short session has its actual duration.
- After the process is forcibly terminated while a segment is being recorded, all previously completed segments are usable for synchronization, and the incompleteness of the last one is not hidden.
- Retransmitting a segment after a connection drop does not create a duplicate result.
