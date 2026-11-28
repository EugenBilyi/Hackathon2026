# ADR 0015: Audio access only for the bonded phone

- Status: accepted (requires on-device verification)
- Scope: BLE GATT watch -> phone

## Context

The watch stores private conversations; an open GATT service cannot be considered an access boundary. Pairing establishes a link with a device but does not prove that commands on that device are sent by our app.

## Decision

- Allow subscribing to audio, reading metadata and writing control acknowledgements only for an explicitly bonded phone over an encrypted BLE connection. Do not send audio to an unbonded device or one that has lost trust.
- Only one phone is bonded at a time. Replacing the phone requires explicit user confirmation of re-bonding on the watch; locally pending audio is not deleted when pairing is lost.
- When a secure connection is unavailable, continue local recording within the previously agreed limits; do not weaken protection to resume synchronization.

## Consequences

- Both apps must check the pairing state and the actual security of the connection before transferring content and on reconnection; a known BLE address alone is not a sufficient check of device identity.
- The authenticated pairing capabilities of the specific watch and phone must be verified. BLE encryption protects the channel but does not by itself prevent access by another app on an already bonded phone; the need for additional app authentication is decided separately.
- A temporary absence of the trusted phone fills the watch's local queue and may lead to the agreed stop when 250 MB is reached.

## Verification

- An unbonded phone does not receive audio and cannot acknowledge segment deletion, even if it sees the BLE service advertisement.
- After pairing is broken, the watch keeps recordings locally; there is no automatic transfer to a new phone.
- Re-bonding requires a user action; after it, previously stored segments can be transferred without loss or duplicates.
