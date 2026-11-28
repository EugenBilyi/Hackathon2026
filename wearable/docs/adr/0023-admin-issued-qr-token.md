# ADR 0023: Issuing the server token via an administrative QR code

- Status: accepted
- Scope: initial phone setup and server access

## Context

ADR 0022 chooses a revocable token for a single-user server. A public registration endpoint and a user account system are overkill for the MVP, but the method of delivering the secret to the phone must rule out embedding the token in the APK or source code.

## Decision

- An administrative command in a trusted environment generates a long, cryptographically random token, stores only its verifier on the server, and shows a QR code with the token once at issuance.
- The phone app scans the QR code during setup and stores the token in the app's protected private data. The token is not passed via command arguments, not saved as a separate image, and does not end up in logs or backups.
- If the phone is lost or the QR code is suspected to be exposed, the old token is revoked and then a new one is issued. There is no public self-registration.

## Consequences

- The administrator must run the issuance where the server verifier can be stored safely, and show the QR code without onlookers. The QR code contains a live secret; showing it once does not make the token itself single-use.
- Setting up a new phone will require revoking the old token and a new QR code. The Android token protection method and QR scanning are verified during implementation.
- Showing the token on screen cannot be considered protection against screenshots, video recording, or a compromised workstation.

## Verification

- A new token can be scanned by the phone and used for all protected API methods; the plaintext value is absent from the server storage and the app build.
- After revocation, the old token is rejected and the new one works without losing the phone's local queue.
- The plaintext token is absent from process arguments, logs, QR files, and backups.
