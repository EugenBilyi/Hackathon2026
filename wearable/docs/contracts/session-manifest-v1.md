# `manifest.json` contract, version 1

A ZIP contains exactly one `manifest.json` at the root and the Ogg/Opus files listed in it, also at the root. The phone builds the package; the server validates it before creating an STT job. Source of the decision: ADR 0034.

## Fields

- `version`: the integer `1`. The server rejects an unknown version.
- `session_id`: session UUID; preserved across upload retries.
- `incomplete`: boolean. `true` means that capture was interrupted or the timeline contains a gap; it does not mean an STT error.
- `segments`: a non-empty array in ascending order of `start_ms` and `index`. For each element:
  - `index`: a unique non-negative segment number assigned by the watch; gaps in numbering are allowed only with `incomplete: true`.
  - `file`: strictly a six-digit index name with the `.ogg` extension, for example `000002.ogg`; directories and other paths are not allowed.
  - `start_ms`: a non-negative integer offset from the start of the session in milliseconds.
  - `duration_ms`: a positive integer no greater than 10 000; the last or a recovered segment may be shorter than 10 000.
  - `sha256`: 64 hexadecimal characters, the SHA-256 of the bytes of the corresponding Ogg/Opus file.

Below is the structure of an example. The zero hashes are shown only as placeholders and do not correspond to real files:

```json
{
  "version": 1,
  "session_id": "550e8400-e29b-41d4-a716-446655440000",
  "incomplete": true,
  "segments": [
    {
      "index": 0,
      "file": "000000.ogg",
      "start_ms": 0,
      "duration_ms": 10000,
      "sha256": "0000000000000000000000000000000000000000000000000000000000000000"
    },
    {
      "index": 2,
      "file": "000002.ogg",
      "start_ms": 20000,
      "duration_ms": 10000,
      "sha256": "0000000000000000000000000000000000000000000000000000000000000000"
    }
  ]
}
```

## Validation

- Accept only the listed fields and files; do not accept duplicate JSON keys, duplicate ZIP names, absolute paths, `..`, duplicates or extra entries. Do not extract ZIP contents to disk.
- Verify the actual hash of each file and that its name matches its index. `start_ms` and `duration_ms` must not overlap adjacent segments; the final end must not exceed 1 800 000 ms. For a complete session, the timeline starts at zero, has no gaps, and the indices are consecutive.
- With `incomplete: true`, timeline gaps are allowed but are explicitly preserved in the result status; the server does not stitch adjacent segments together as if there were no gap between them.
- Observe the ADR 0033 limits: 16 MiB of archive, 16 MiB of uncompressed data and 256 ZIP entries including the manifest. A validation failure does not create an STT job and does not delete audio on the phone.
