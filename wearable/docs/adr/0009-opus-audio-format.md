# ADR 0009: Audio encoding for the MVP

- Status: accepted
- Scope: watch, segment storage, transport and decoding

## Context

Uncompressed mono PCM at 16 kHz, 16 bit requires about 256 kbps, which increases the load on transfer and the local queue. For the MVP, preserving the transcription result matters, while low latency is not a requirement.

## Decision

- Encode audio as Opus with a 16 kHz sample rate and one channel, 20 ms frames and a target bitrate of 16 kbps.
- Treat the bitrate as a target, not a guarantee of each frame's size: store and transmit the actual length of each encoded frame. Do not rely on the "40 bytes per frame" assumption when packing BLE packets.
- During measurements, check not only space and battery, but also intelligibility, transcription quality and decoding integrity after the connection is restored.

## Consequences

- At the target bitrate, a ten-second segment contains about 20 KB of audio, and a thirty-minute session about 3.6 MB; overhead and bitrate fluctuations increase the actual size.
- The sample rate and channel count apply to the content delivered to the decoder: with unsupported microphone parameters, correct adaptation or an explicit error is required, not a mislabeled audio stream.
- The capture API on the watch, the codec implementation, the file container, transfer framing and format support by the STT provider require separate verification and selection. This decision does not prescribe NDK or Oboe.

## Verification

- For 20-millisecond frames, the decoder restores the timeline and duration of a ten-second segment, including frames of different sizes.
- After a synchronization drop and repeated delivery, decoding creates no duplicates or gaps in completed segments.
- On the target watch, energy consumption, occupied space and transcription quality of test speech are measured.
