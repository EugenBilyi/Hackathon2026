# Standalone recording checks on the watch

Device: SM-R875F, Android 16 / API 36. The `dev.wearable.watch` build was installed via ADB. Audio files stayed in the watch's internal storage and were not copied to the computer. Source of the numbers: `run-as dev.wearable.watch`, `dumpsys battery`, `dumpsys activity services` and the `WatchAudio` log.

## Short checks

- Using the visible button and the system `RECORD_AUDIO` permission, an Ogg/Opus segment was produced: `session.json` reported 7.22 seconds, about 24 KiB on disk. After a manual stop the foreground service is not active.
- A 10.38-second recording produced two self-contained files (`000000.ogg` and `000001.ogg`). A check with Android `MediaExtractor` reported no errors; this is not yet an assessment of speech recognition.
- A forced `am force-stop` in the middle of a recording left `000000.partial`. On the next launch the app recovered 5.337 seconds into `.ogg` and saved `session.json` with `incomplete: true`.
- After `POST_NOTIFICATIONS` was granted through the system dialog, a 12.2-second recording produced two Ogg files, status `Stopped`, `incomplete: false`. Both the microphone and notification permissions were granted by the user through the UI.

## Ten-minute measurement

Power: AC/USB/wireless disconnected; charge 45%, charge counter 165600 (units from `dumpsys battery`), temperature 28.5 °C. Started from the visible UI, `FOREGROUND_SERVICE_TYPE_MICROPHONE`, with no audio transport connected to the phone.

Intermediate check about 5 minutes in: charge 44%, charge counter 159480, temperature 29.8 °C, watch queue about 833 KiB including earlier tests. Foreground service active, no `WatchAudio` warnings.

At the ten-minute mark: charge 42%, charge counter 154440, temperature 31.2 °C, power disconnected; the service remained in the foreground. That is a change of 3 percentage points over 10 minutes with ADB connected over the network, but it is not a measurement of 24-hour battery life.

About 11 min 18 s after the start, the stream stopped with an `IOException`, before the scheduled 30-minute stop. The separate session takes about 1.5 MB: 46 Ogg segments, with `duration_ms: 459977` and `incomplete: true` saved in `session.json`. Over roughly 11 minutes 18 seconds of real time only about 7 minutes 40 seconds of audio were recorded, so the test **did not meet the continuous-capture criterion**, despite the successful short recordings. At a check shortly afterwards the charge was still 42%, charge counter 153000, temperature 31.7 °C.

Working hypothesis: waiting up to 10 ms on each `MediaCodec.dequeueOutputBuffer` call prevented capture at 50 frames/s. In the new build the normal path is non-blocking. Verify this with a separate recording by comparing `duration_ms` to real time before repeating the ten-minute measurement. The cause of the `IOException` itself has not yet been established; on the next failure, save its diagnostic message without audio data.

## Repeat after removing the encoder wait

Confirmed foreground service start, then a stop via a command from the app's own UID after a failed ADB tap, about 2 min 18 s later. Session `d7e34cfb-8bf8-4a83-889c-de03d5bde812` finished without warnings: 14 Ogg segments, `duration_ms: 138900`, `incomplete: false`, about 480 KiB on disk. The service is gone after completion. The duration being close to the elapsed time supports the blocking-wait hypothesis, but this does not replace repeating the ten-minute test after the changes.

`MediaExtractor` reported approximately 9 977 ms for each of the 13 full ten-second files. Possible Opus delay/pre-skip at Ogg file boundaries remains an open risk: check the continuity of the decoded signal at the joins before claiming that audio is transferred losslessly. The original recording stays on the watch only.

Additional check with a temporary packet counter: a full file contains 500 Opus packets, even though the last timestamp from `MediaExtractor` is 9 957 833 µs. Therefore the `duration_ms` field for new sessions is computed from the number of saved 20-ms packets rather than from the container's last timestamp; earlier test files were not rewritten.

After an explicit rebuild and installation of the new APK, session `65581889-7b7d-4319-a273-e6d6e8ec331b` finished with `incomplete: false`: two full segments with `duration_ms: 10000` and a final one of `2700` ms; `22720` ms in total, no `WatchAudio` errors, foreground service removed. The fact that 500 packets are saved does not prove there is no audible join after independent Ogg decoding: this check is still required before STT.

## Repeat battery measurement with the fixed encoder

Session `e525e425-72d5-4716-b07b-030955de2b84`, 35%, charge counter 131760, 27.1 °C, power disconnected. Recording was started with the visible button on the installed build with non-blocking encoder reads and local Ogg/Opus segments. This is a new measurement: data from the first run, which lost real time, must not be mixed with it.

Intermediate check about 3 min 16 s in: 34%, charge counter 125280, 27.2 °C, 19 completed segments, foreground service active, no `WatchAudio` warnings. Screen in the `Dozing` state, `PARTIAL_WAKE_LOCK` held. Process PSS grew from about 43 to 51 MB over the first ~3.5 minutes; the memory trend is still to be assessed.

Check about 6 min 10 s in: 33%, charge counter 121320, 27.1 °C, 36 completed segments, PSS about 51 MB; service active, no warnings. This has not yet crossed the 46-segment threshold at which the first failed run broke off.

About 7 min 57 s in, 47 segments had been created without warnings and with the microphone service active. The old failure threshold has been passed; this does not yet amount to a full assessment of long-term stability.

At 8 minutes 30 seconds after the start, 51 segments were saved, charge 32%, charge counter 118080, temperature 27.1 °C, PSS about 50 MB. No continuous memory growth after the first minutes; recording was still running, the final result was still pending.

After the full 10 minutes: 32%, charge counter 115920, 27.1 °C, power disconnected, 60 completed segments. The change of 3 percentage points over 10 minutes applies only to this test with ADB active; do not extrapolate it to a full day. Before the stop, PSS remained around 50 MB, with no continued growth after the first minutes.

After a manual Stop: `session.json` contains 63 segments, `duration_ms: 627020`, `incomplete: false`, status `Stopped`, session size about 2 MB. The service and the foreground notification were removed, and there were no `WatchAudio` warnings. The next battery snapshot after completion: 31%, charge counter 114480, 26.7 °C; it was taken after the ten-minute mark and does not replace the ten-minute value.

Instrumented tests were run directly on the watch after the recording was closed: the order and SHA-256 of all segments match the local metadata; two adjacent full Ogg files each decode independently to 9 995 ms of PCM. 500 twenty-millisecond Opus packets are saved per segment (10 000 ms by input time). The ~5 ms per-file difference under independent decoding remains an open question for continuous server-side processing; checking the joins on a real STT pipeline and a 30-minute recording have not been done yet.

## Thirty-minute auto-limit

Started at 29%, charge counter 114480 and 26.0 °C; power disconnected. About 32 minutes later the foreground service was already gone, 180 Ogg files were saved, and there were no `WatchAudio` errors. Final session `6890b04f-328b-42f4-b504-69fb7158d7b5`: `segment_count: 180`, `duration_ms: 1799620`, `incomplete: false`, `status: 30-minute limit reached`, first segment 10 000 ms, last 9 600 ms, size about 5.6 MB.

After completion: 19%, charge counter 70200, 25.9 °C; process PSS about 50.6 MB. The drop from 29% to 19% occurred with ADB active and without BLE transfer, so it reflects only this particular test and is not an estimate of daily battery life. Nevertheless, the auto-limit, the 180 files, metadata persistence and release of the foreground service were confirmed on the target device.

## GATT discovery after recording

After the 30-minute session was closed, updated APKs were installed on the watch and the Pixel 7. The watch registered a GATT server and started advertising; the Pixel obtained the system BLE permission via the visible button, discovered the service and showed `Watch service discovered`. The watch's Bluetooth stack confirmed an LE connection with the Pixel in the peripheral role and a negotiated MTU of 517. In this check no audio, metadata, data or ACK were transferred: control frames remain intentionally rejected until secure pairing and HMAC are in place.

An attempt at a system bond via the visible `Pair watch` button failed: the Pixel went to `BOND_BONDING`, then `BOND_NONE` with HCI reason 105; the numeric-comparison UI did not appear on either the Pixel or the watch. The Pixel's system list already contains the Galaxy Watch4 as a paired device, but GATT discovery uses the current LE/RPA address, and `createBond()` for it was not confirmed. This blocks issuing the shared HMAC secret; control/audio remain disabled. A separate check/configuration of the user's system pairing is needed before further implementation of E2E pairing.
