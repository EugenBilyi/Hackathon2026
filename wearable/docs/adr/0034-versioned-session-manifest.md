# ADR 0034: Versioned session manifest

- Status: accepted
- Scope: phone-server ZIP upload contract

## Context

Individual Ogg/Opus segments must preserve the original timeline even when there is a gap caused by a recording failure. The ZIP file list does not define timing, session completeness, or content integrity.

## Decision

- Send a version 1 `manifest.json` with `version`, `session_id`, `incomplete`, and a `segments` list. For each segment, send `index`, `file`, `start_ms`, `duration_ms`, `sha256`.
- Before STT processing, verify the version, uniqueness, ordering, continuity of a complete session and explicitly marked gaps of an incomplete one, and the correspondence of names, files, and hashes. Do not accept arbitrary or absolute paths.
- Pin down the exact schema and constraints in `../contracts/session-manifest-v1.md`; changing incompatible fields requires a new version and tests for both clients.

## Consequences

- The phone and the server use one contract and test packages, even though Kotlin and Python do not share a single executable module.
- SHA-256 detects file corruption but does not replace HTTPS authorization; marked time gaps do not become recovered audio.
- Excess or invalid data is rejected without starting the STT; the phone keeps the source segments.

## Verification

- A complete session without gaps passes validation, and an incomplete session with a gap preserves it in the result.
- Changing a file, hash, order, version, or path leads to rejection before STT processing.
- Repeating the same session with the same identifier does not create a second visible result.
