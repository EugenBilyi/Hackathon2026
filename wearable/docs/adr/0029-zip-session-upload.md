# ADR 0029: ZIP package of a completed session

- Status: accepted (limits and manifest schema to be refined before implementation)
- Scope: batch HTTPS request from the phone to the server

## Context

The phone stores Ogg/Opus segments and, after the session ends, sends them in a single HTTPS request (ADR 0018). A homemade binary format for a set of files would increase the risk of parsing errors; at the same time, the server must not write audio to disk (ADR 0020).

## Decision

- Send a standard ZIP without recompressing the audio: inside it, `manifest.json` with the session identifier and an ordered list of segments, followed by the individual Ogg/Opus files.
- Create the ZIP as a stream during transfer from the phone, without saving a second copy of the archive. The server parses the request in bounded memory and checks the size of the incoming and uncompressed content, the file list, and the manifest before queuing a job.
- Do not extract file names from the ZIP into the server file system, and do not use on-disk temporary files for audio. Reject a corrupted or unsuitable archive without acknowledging processing.

## Consequences

- The archive size limit, entry count, and manifest schema must match real measurements of a 30-minute recording and rule out archives with deceptive sizes, extra paths, or duplicate names.
- Memory and the number of concurrent jobs on the server are limited before reading the whole request; streaming upload by the phone does not mean streaming ZIP reading without buffering on the server.
- The third-party STT may expect a different audio representation. Conversion, if needed, is done inside the server adapter without writing raw speech to disk.

## Verification

- A multi-segment session is transferred and processed in the correct order without creating a temporary audio file on the server.
- An archive that is too large, corrupted, contains an extra path, or has duplicate names is rejected before the STT is called.
- Repeating the same session after a disconnect does not create a second user-facing result and does not delete audio from the phone before acknowledgment.
