# ADR 0033: Resource limits for ZIP upload

- Status: accepted (initial limits, to be verified by measurements)
- Scope: HTTPS session upload to the server

## Context

ADR 0029 chooses a ZIP package that the server parses in memory without audio files on disk. Without limits on size, entry count, and uncompressed content, a single request could consume all available memory.

## Decision

- Limit a single request to 16 MiB (16 777 216 bytes) of incoming ZIP, 16 MiB of total uncompressed content, and 256 archive entries, including `manifest.json`.
- Check the limits before calling the STT and without extracting to disk; do not trust `Content-Length` alone or the sizes declared inside the ZIP. If exceeded, reject without `202 Accepted` and leave the audio on the phone.
- After measuring real thirty-minute sessions, revise the numbers in a separate decision if the target Opus settings do not fit within these limits.

## Consequences

- The estimate of about 3.6 MB of audio and 180 ten-second segments leaves headroom below the limits, but this is not a guarantee given variable bitrate and overhead data.
- Limiting a single request does not replace limiting the number of concurrently read requests and background jobs; that is determined before deployment.
- The phone must explain an upload rejection, not delete local material, and allow a retry after the limits change or the package is fixed.

## Verification

- An archive with a valid 256 entries within both limits is accepted; exceeding any single limit is rejected before the STT is started.
- For a compressed ZIP with a small size that expands to more than 16 MiB, the server stops reading before memory is exhausted.
- After a rejection, the server does not keep the audio, and the phone continues to keep the source segments.
