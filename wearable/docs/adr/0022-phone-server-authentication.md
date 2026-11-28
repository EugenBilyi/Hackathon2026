# ADR 0022: Phone authorization on the server

- Status: accepted (method of initial token issuance is open)
- Scope: phone and server HTTPS API

## Context

HTTPS protects the channel but does not decide who is allowed to upload audio or read jobs and transcripts. For a single-user MVP, a full account system is overkill. Keys for external STT/LLM services must not be placed in the mobile app.

## Decision

- During setup, issue the phone a dedicated, cryptographically random, revocable access token for our server. Store it only in the app's protected private data, never in source code, builds, backups, or logs.
- Check the token on upload, on status/result reads, and on result-storage confirmation. Send it only over HTTPS; on revocation, immediately deny operations until a new one is issued.
- Store keys for external AI services exclusively in the server configuration. They will be provided later and are not required for local tests with provider stubs.

## Consequences

- If the token is lost or revoked, the phone keeps the audio and can resume uploading after a new setup; the server does not disclose private results to an unauthorized request.
- A secure method for the initial transfer of the token to the phone, plus revocation and rotation, are required. These details are decided separately, before deploying the external API.
- A token on an unlocked or compromised phone can be stolen; this is not end-to-end encryption and does not replace restricting access to the server.

## Verification

- Without a token or with a revoked token, upload, result retrieval, and confirmation are rejected without disclosing data.
- After the token is replaced, previously stored segments can be uploaded without creating a duplicate visible result.
- Tokens and provider keys are absent from the phone's code, build, and logs.
