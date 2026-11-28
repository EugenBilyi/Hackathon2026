# ADR 0027: Segment finalization and crash recovery

- Status: accepted (write method depends on the muxer)
- Scope: local audio segments on the watch

## Context

If the process stops in the middle of a ten-second segment, the Ogg/Opus container may be left unfinished. Transferring a corrupted file as finished would distort the transcript and allow the only usable copy on the watch to be deleted.

## Decision

- While a segment is being recorded, keep it in a temporary file. When it ends, close it, verify integrity and decoding, ensure it is persisted, and only then publish it as a file ready for transfer.
- On the next start, check any remaining temporary files. If a verifiable part can be recovered, save it as a shortened segment with its actual duration. Mark an unrecoverable span as a gap in an incomplete session; do not acknowledge corrupted content or present it as complete.
- Count temporary files and recovered parts against the watch quota; do not modify previously completed segments because of a failure to recover the current one.

## Consequences

- Loss of not-yet-persisted bytes on a sudden power-off is possible; the system does not promise to recover the entire content of the current segment.
- The concrete operations for persisting, atomically publishing the file, and recovering Ogg/Opus are determined after choosing a compatible muxer. Do not introduce a homemade container parser for a rare crash case without proven necessity.
- Corrupted temporary data stays under quota control and is available for explicit deletion if recovery is impossible.

## Verification

- Forcibly terminate the process during recording: completed files decode, and the temporary one is not offered to the phone as finished.
- When recovery is possible, the shortened segment has its actual duration; an unrecoverable interval is visible as a gap.
- Restarting and re-checking do not create duplicate files or an uncontrollably growing temporary queue.
