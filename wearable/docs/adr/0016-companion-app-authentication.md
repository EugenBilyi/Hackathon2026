# ADR 0016: Verifying the phone app before synchronization

- Status: accepted (initial bonding requires on-device verification)
- Scope: access to GATT audio and control commands

## Context

ADR 0015 allows access only to the bonded phone over an encrypted BLE channel. However, pairing applies to the device: another app on the same phone could try to access the watch's GATT service.

## Decision

- During user-confirmed app bonding, generate a cryptographically random shared secret. Transfer it only over the secure connection of the bonded phone and store it in the private data of both apps, without backup and without writing it to logs.
- Before each synchronization, the watch presents a new random challenge, and the phone responds with an HMAC using the shared secret. The watch verifies the response before granting access to audio and ACKs. Do not accept a replay of an old response; limit the authorization to the current connection.
- On re-bonding, the old secret becomes invalid and a new one is created. If verification is impossible, continue local recording but do not send audio.

## Consequences

- A small exchange of control messages and per-connection authorization state are added. Use a standard cryptographic HMAC implementation; do not develop a custom algorithm.
- The protection of the initial secret transfer and the secure pairing capabilities must be verified on the target devices before real audio is transferred. If the initial exchange can be intercepted, a single subsequent HMAC does not eliminate that risk.
- Access through a compromised app or an unlocked phone is not ruled out by this decision. HMAC is not end-to-end encryption of audio and does not replace checking the security of the BLE channel.

## Verification

- Another app on the bonded phone without the secret cannot obtain audio or acknowledge a segment.
- A replayed response from a previous connection and a response with the old secret after re-bonding are rejected.
- After the connection is lost, a new synchronization requires a new verification, while pending segments on the watch remain stored.
