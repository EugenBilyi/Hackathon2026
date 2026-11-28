# ADR 0043: Automatic sending from the watch and automatic reconnection on the phone

- Status: accepted for the demo (stage 5.5); device verification in `measurements/ui.md`
- Scope: watch transfer start, phone BLE connection lifecycle
- Changes: the manual-only Send flow of stage 2 ("the user selects a recording and taps Send on the watch")

## Context

Until now a recording reached the phone only if the user opened the recordings list on the watch and tapped Send, and the phone connected to the watch only after the user tapped Find watch. For a wearable that should capture conversations with one tap, this made the main flow depend on two hidden manual steps on two devices. The transfer protocol already resumes an interrupted session after reconnect (ADR 0013, 0028); only the start of a transfer and the connection itself were manual.

## Decision

- Watch: a setting **Auto-send** (default on). When the phone is authorized and no transfer is active, the watch picks the oldest recording whose metadata describes all segments and sends it. Triggers: the phone's `StartTransfer` after authorization, the end of a recording, the session ACK of the previous recording, and turning the setting on. Manual Send stays available for a specific recording. No BLE protocol change: the phone already sends `StartTransfer` after every authorization.
- Recording still blocks transfer (ADR 0028); a recording made while the phone is away waits and goes on the next connection.
- Deleting a recording on the watch clears its transfer journal entry and any pending ACK wait, so auto-send moves on instead of stalling on a missing session.
- Phone: once a watch has been authorized on this phone (a companion secret exists), the phone scans for it whenever there is no GATT connection: when the app or the link service starts, when the app returns to the foreground, and 3 s after a disconnect. It never scans while a connection exists (stage 2 found that a second scan created a second GATT connection and broke the transfer). Scanning uses the existing service-UUID filter and low-power mode.
- A restarted watch app (crash, system kill, reinstall) inherits the LE link, because the system keeps it, but has lost its authorization; the phone sees no disconnect and both sides wait forever (found on devices, `measurements/ui.md`). Three layers handle it: the watch drops links inherited from a previous process when its GATT service comes up; the phone re-discovers and re-authorizes on `onServiceChanged`; and, independent of both, the phone sends `StartTransfer` every 30 s while idle — the watch rejects it from an unknown phone, and the phone then closes the link and reconnects from scratch. The keepalive also restarts auto-send for anything still waiting.
- First setup on the phone: after the system bond completes, the phone provisions the companion secret automatically, so the user confirms the pairing code and nothing else.

## Consequences

- The happy path is: tap record on the watch, tap stop, the recording appears on the phone and turns into text, with no other step.
- Background scanning costs some phone battery while the watch is away; Android may downgrade long scans to opportunistic mode, so reconnection can be slower when the app has been in the background for a long time. Opening the app restarts the scan.
- A user who wants to keep recordings on the watch until later turns Auto-send off on the watch.
- Watch storage is freed sooner, because recordings leave the watch as soon as the phone confirms them (ADR 0002).

## Verification

- Record on the watch with the phone connected: after Stop, the recording transfers without touching either device and disappears from the watch list after the session ACK.
- Record two sessions with Bluetooth off on the phone, turn it on: the phone reconnects by itself and both sessions transfer one after another, oldest first.
- Turn Auto-send off: nothing transfers until Send is tapped for a recording.
- Delete a waiting recording while another is queued: the next one is sent.
- Restart the watch app while the phone stays connected: within about 30 s both sides show connected again and a waiting recording is sent.
