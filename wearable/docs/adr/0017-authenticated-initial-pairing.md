# ADR 0017: Code confirmation during initial pairing

- Status: accepted (device capabilities require verification)
- Scope: initial pairing of the watch and phone

## Context

ADR 0016 requires a shared secret to be transferred when the apps are bonded. Encrypted pairing that is not confirmed by the user does not by itself rule out device spoofing during this initial exchange.

## Decision

- Initially pair the watch and phone only with confirmation of a matching code on the screens of both devices. The user must confirm the match before the app secret is transferred.
- Do not consider a plain connection or pairing without code verification sufficient for transferring the secret and real audio.
- If such verification is unavailable on the target device pair, do not complete app bonding and continue local recording within the quota. An alternative method of initial trusted exchange requires a new joint decision.

## Consequences

- Before testing with real conversations, the available pairing mode on the Galaxy Watch 4 and the chosen phone must be verified. Its availability is not assumed from the Android version.
- Re-bonding with a new secret also requires a user-confirmed trusted initial exchange. The secret is not shown to the user and is not written to logs.
- This decision protects the bonding procedure when the trusted channel is confirmed, but does not make cloud audio processing end-to-end encrypted.

## Verification

- Pairing with a matching code on the two devices allows the apps to be bonded and the HMAC check to pass.
- Declining confirmation, or being unable to show and confirm a matching code, does not lead to transfer of the secret or audio.
- After pairing is reset, previously recorded audio remains on the watch and is not sent until a new confirmed bonding.
