# ADR 0010: AudioRecord as the first capture method

- Status: accepted
- Scope: audio capture on the watch

## Context

For the MVP, the transcription result matters, not minimal latency. The documents proposed Oboe with a native C++ layer, but its battery consumption benefit on the target Galaxy Watch 4 has not been measured. An additional JNI bridge and native stream lifecycle management would complicate the first version.

## Decision

- Start capture with Android AudioRecord and reusable buffers. Separately select an implementation of the agreed Opus encoder from ADR 0009 that is supported on the target watch.
- Do not add Oboe/C++ solely on the assumption of energy efficiency. Revisit the capture method if measured problems arise with battery drain, dropouts, stability or an audio mode unsupported on the device.
- Guarantee that reading stops, audio resources are closed and the worker thread terminates when the session ends, the service fails or microphone access is lost.

## Consequences

- Capture and encoding must have bounded queues so that slow disk writes or transfer do not lead to unbounded accumulation in memory.
- For even 20-millisecond frames, AudioRecord input chunks may need to be assembled in a reusable buffer; it must not be assumed that each read returns 320 samples.
- A battery estimate based on baseline standby drain does not replace a measurement of active recording.

## Verification

- On the Galaxy Watch 4, run a 10-minute recording counting dropouts and measuring discharge, heating and data volume.
- Stop recording and revoke the permission: audio resources and the worker thread are released, and subsequent recording is started only by the user.
- A full 30-minute session does not cause unbounded memory growth, and completed segments remain decodable.
