# ADR 0025: Transcript retention on the phone

- Status: accepted; partially superseded by ADR 0038 (pending its acceptance)
- Scope: finished user-facing results

## Context

ADR 0024 defines a transcript on the phone as the MVP result. The server deletes the temporary text per ADR 0021; only the phone keeps the history available to the user. Automatic age-based deletion would prevent returning to old recordings and hinder future development of the memory feature.

## Decision

- Store finished transcripts locally in the phone app's internal storage, with no automatic deletion period and no system backup.
- Allow the user to delete an individual finished transcript or the entire history. Deleting text must not affect audio awaiting transfer or processing.
- Do not send the finished history to the server for long-term storage within the MVP; delete the server's temporary copy according to the previously adopted rule.

## Consequences

- If the phone is lost or reset, transcripts are not recoverable without a separate export. An unlocked or compromised phone may expose the local history.
- Unlimited retention requires explicit history management in the UI and correct cleanup of related local records; logical deletion does not guarantee physical erasure of storage blocks.
- Exporting and syncing history across devices remain outside the MVP and will require a separate privacy decision.

## Verification

- A received transcript is readable after an app restart and without a network; age alone does not delete it.
- Deleting one record keeps the others, and clearing the entire history does not delete pending audio segments.
- Transcript text is not included in system backups or app logs.
