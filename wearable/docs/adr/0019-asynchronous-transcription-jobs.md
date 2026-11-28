# ADR 0019: Asynchronous transcription jobs

- Status: accepted
- Scope: phone and server API

## Context

ADR 0018 chooses batch upload of completed sessions over HTTPS. Transcription and subsequent processing may take longer than is acceptable for a single background HTTP request from the phone.

## Decision

- After receiving a complete session, the server responds with `202 Accepted` and a job identifier. Accepting the job is not a confirmation of successful transcription.
- The phone stores the job identifier, polls the status separately, and retrieves the finished result over HTTPS. After an app restart, it resumes checking the existing job.
- Until the required result is stored on the phone, the local audio is not deleted; if the result fails or is unavailable, the processing attempt remains recoverable.

## Consequences

- We need a limited status polling rate, clear waiting and error states, and no re-creation of the result when the same session is uploaded again.
- The retention policy for the job, the result, and any temporary audio on the server, as well as behavior on server restart, require a separate decision. Do not promise that server memory survives a restart without a confirmed mechanism.
- `202 Accepted` does not entitle the phone to delete the source files; the deletion rules from ADR 0002 remain in force.

## Verification

- The server returns an identifier after a complete upload, and the phone retrieves the result with a separate request.
- After a network loss or an app restart, the phone restores the job identifier and continues retrieving the result without deleting the audio prematurely.
- A processing error does not look like a successful transcription and leaves the source material for a later attempt.
