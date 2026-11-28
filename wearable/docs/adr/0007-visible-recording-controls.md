# ADR 0007: Visible recording controls on the watch

- Status: accepted
- Scope: Wear OS UI and recording lifecycle

## Context

Starting the microphone in the background is restricted by the platform. Externally remapping a hardware button adds a dependency on Key Mapper and does not guarantee a permitted start of the recording service. The user needs to see the recording state and have a way to stop it.

## Decision

- In the MVP, start and stop recording through a visible minimal app UI on the watch. Remapping hardware buttons and Key Mapper are not part of the required scenario.
- During active recording, show a system notification and a recording state accessible to the user. Confirm start and stop with vibration; release the microphone after stopping.
- Implement background continuation of an already started session within the platform rules for a service of type microphone; do not use a hidden screen as a way to bypass start restrictions.

## Consequences

- To start, the user must open the watch UI; the absence of the phone does not affect the availability of this command.
- A microphone permission request and correct service and notification declarations for the target OS version are needed. Behavior when the permission is revoked during recording and when the start is refused still needs to be agreed on.
- Additional ways to start can be added separately without changing the required recording control path.

## Verification

- The user can start and end a session without the phone and without third-party apps; the recording state and notification are available while it runs.
- After stopping, the microphone is released and the active recording notification is removed; start and stop give distinguishable haptic confirmation.
- Starting recording does not depend on Key Mapper configuration or granting it special permissions.
