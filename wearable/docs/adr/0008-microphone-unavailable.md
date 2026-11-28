# ADR 0008: Microphone unavailability and recording start refusal

- Status: accepted
- Scope: watch recording lifecycle

## Context

The user may not grant the microphone permission, may revoke it during a session, or may run into a prohibition on starting the recording service. Hidden attempts to resume capture are unpredictable and violate the user's expectations about when the microphone is active.

## Decision

- If the permission is missing or the service start is refused, do not start recording; show the reason in the watch UI.
- If the permission is revoked or microphone access is lost during recording, stop the session, release audio resources, keep the already completed segments and mark the session as incomplete with a visible stop reason.
- Do not start recording automatically after the permission is restored, after a process restart or when the app returns to the screen. Only the user starts a new session after the cause is resolved.

## Consequences

- Completed segments of an incomplete session keep the synchronization and deletion rules of ADR 0002 and ADR 0005. Do not present the missing part as successfully recorded.
- The active recording notification is removed on stop; the message with the reason remains available in the UI, even if system notifications are disabled.
- The specific mechanism for detecting microphone loss depends on the platform audio API and is defined during implementation.

## Verification

- When the permission is denied or the service start is prohibited, the microphone is not captured and the UI shows the reason.
- When access is lost in the middle of a 10-second segment, previously completed segments are available for synchronization, the session is marked incomplete, and resources are released.
- Restoring the permission does not by itself start a new recording.
