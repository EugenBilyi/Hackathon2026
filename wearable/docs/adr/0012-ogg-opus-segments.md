# ADR 0012: Self-contained Ogg/Opus segments

- Status: accepted (requires on-device verification)
- Scope: file format of the watch and phone queues

## Context

ADR 0003 fixes ten-second segments, and ADR 0009 fixes the Opus codec. For deferred synchronization and diagnostics, a standard container that can be decoded on its own is more convenient than a custom file format without ready-made verification tools.

## Decision

- Store each completed segment as a self-contained Ogg/Opus file, including the last shortened segment of a session.
- On the target watch, verify that the chosen packaging method produces decodable files and preserves speech continuity at the boundaries when creating consecutive segments.
- Do not declare a partially written file complete until its integrity is checked. Recovery after a crash must not mask audio gaps.

## Consequences

- The container adds overhead beyond the estimated Opus bitrate; the actual size counts toward the quotas of ADR 0002 and ADR 0006.
- Muxer capabilities and Opus metadata requirements differ depending on the encoder implementation; both variants from ADR 0011 must be checked for correct decoding and segment joining.
- The specific muxer and the algorithm for safe file writing/recovery are chosen after on-device verification, without writing a custom Ogg implementation from scratch.

## Verification

- Each segment of a 30-minute session decodes on its own, including the last short segment.
- Comparison with the original test signal detects loss or duplication of speech at the boundaries of adjacent files.
- After the process is interrupted, previously completed files are usable for synchronization; an incomplete file is not confirmed as finished.
