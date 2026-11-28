# ADR 0011: Selecting the Opus encoder implementation

- Status: accepted (conditional implementation choice)
- Scope: audio encoding on the watch

## Context

ADR 0009 defines the Opus format, and ADR 0010 selects AudioRecord for capture. The availability and suitability of the system Opus encoder on the Galaxy Watch 4 have not yet been confirmed. Adding a native library without this check would complicate the build and resource management.

## Decision

- On the target watch, first check the system MediaCodec with the MIME type `audio/opus`: encoder availability, parameter compatibility, actual output of 20-millisecond frames, long recording and subsequent decoding.
- If the system encoder is missing or unsuitable, use libopus in an isolated NDK module for encoding only; keep capture on AudioRecord. The choice is documented by the result of the device test, not by an assumption about Android API support.
- Do not include both variants in the MVP working path at the same time without need: use one verified encoder on the target watch.

## Consequences

- If a JNI bridge is needed, its buffers and the native encoder must have a defined owner and be released however recording ends; the capture boundary is not moved to C++.
- MediaCodec output must not be assumed to automatically match the chosen frame duration: a mismatch requires verification or switching to libopus, not changing the format without a decision.
- The file container and the way frames are packed for transfer require a separate choice independent of the encoder.

## Verification

- On the Galaxy Watch 4, the availability and parameters of MediaCodec `audio/opus` are recorded, and a recorded session decodes and preserves the timeline.
- If the system encoder fails the check, the same test is run with libopus without replacing AudioRecord.
- After stopping and starting again, no encoder instances, threads or buffers from the previous session are retained.
