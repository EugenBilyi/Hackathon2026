# UI and auto-send checks on devices (stage 5.5)

Date: 2026-11-28. Devices: Pixel 7 (Android 17), Galaxy Watch4 SM-R875F (Wear OS, API 36). Backend: laptop, `large-v3-turbo` CPU, reached from the phone over `adb reverse`. Design: `../ux/ui-design.md`; decision: ADR 0045.

## Verified

| Check | Result |
| --- | --- |
| Phone conversations list | Status chips (watch, server, language), conversations grouped by day, transcript opening as the card text, state badges. |
| Phone conversation screen | Date and time, duration and parts, "Ready" badge, selectable transcript, copy and share, "audio deleted" note. |
| Phone Ask | Query `baterie` finds the Slovak transcript containing `batérie` (accent-insensitive), highlights the word, shows the snippet; result count uses plurals. |
| Phone Settings | Watch, spoken language with the Slovak hint, server host and health, QR and manual setup, delete all, version. |
| Server health chip | `GET /health` on app open: "Server ready" with the tunnel up; "Server offline" when `adb reverse` had been lost. |
| Phone auto-reconnect | After restarting the phone app and after reinstalling the watch app, the phone found the watch without tapping Find watch. |
| Lost watch key recovery | Watch app reinstalled (key gone): the phone stayed at "Connecting…" and offered **Connect**; one tap re-provisioned the key and both sides showed connected. |
| Watch home screen | Idle: status "Phone connected" / "Phone not nearby", mic button, "Tap to record", recordings count, settings. Recording: red stop button, elapsed time, red arc against the 30-minute limit. |
| **End to end with auto-send** | 13 s recording on the watch → Stop → transferred, uploaded and transcribed with no further taps; the transcript appeared on the phone about 30 s after Stop ("Хорошо, тогда попробуем записывать на часах."). The watch list went to 0 after the session ACK. |

## Found and fixed during the check

- Double "Wearable" title: the activity still had the platform action bar above the Compose top bar. Fixed with a no-action-bar theme (light and night).
- Conversation card cut the first sentence with an ellipsis and continued the preview mid-sentence. Now the card shows the transcript opening unbroken in three lines.
- Server chip said "Server set" until the first sync. Now a health check runs when the app opens.
- Ask tab icon looked like an error (bubble with "!"); replaced with a search icon.
- Watch status line touched the clock at the top of the round screen; content moved down, button 78 dp.
- A watch whose app was reinstalled never answers the phone's handshake; the wizard and Settings now offer **Connect securely** after 8 s instead of waiting forever.
- An empty transcript (silence) would have failed `saveTranscript` and left the session in "Transcribing…" forever; it is now stored as a no-speech marker and shown as "No speech detected".

## Stale link after a watch app restart

The second (4 s) recording was saved on the watch and picked by auto-send, but never sent. Cause: reinstalling the watch app restarted its process; the system kept the LE link, so the phone saw no disconnect and still considered the watch authorized ("Watch connected"), while the new watch process had no subscription and no authorization ("Connecting to phone…"). Neither side made progress.

- Watch fix (dropping inherited links when the GATT service starts) ran on device ("Dropping link inherited from a previous app process") but did not break the link: the phone's client kept it open.
- After the phone app restarted, it reconnected, and the waiting recording arrived 9 s later and was transcribed ("Ну, можно попробовать…").
- Added on the phone: `onServiceChanged` handling and a 30 s idle keepalive (`StartTransfer`); a rejected keepalive restarts the link.
- Verified: watch app force-stopped and reopened at 21:14:51 with the phone untouched; the new process dropped the inherited link (21:14:53) and both sides showed connected again within about a minute (watch "Phone connected" at 21:16). Before the fix the same situation never recovered.

## Automatic enrichment (ADR 0044)

Backend with `WEARABLE_ENRICHMENT=fake`, Faster-Whisper `large-v3-turbo`. A 15.6 s Russian recording on the watch went through auto-send, STT (9.0 s), enrichment and ACK without any tap; the server log shows `Enriched job … 0 action items, 1 topics` before the phone's ACK. On the phone the conversation card shows the summary instead of the transcript opening, with the topic below it; the conversation screen shows the Summary card, the topic chip, a "Transcript" heading and the transcript. The fake provider answers instantly, so the phone never saw `pending` on this run; the pending path (transcript shown, no ACK, audio kept until the summary) is covered by the instrumented test and backend tests. A real PERUN run needs `PERUN_API_KEY` in `backend/.env` and `WEARABLE_ENRICHMENT=auto`.

## Why wireless adb to the watch keeps dropping

Not caused by the app. The watch's logs show two triggers:

- **Roaming between access points.** The venue network `Hackathon2026` has several access points (three BSSIDs seen: `…21`, `…4B`, `…E1`). On a roam Wear OS logs `AdbDebuggingManager: Detected wifi network change. Disabling adbwifi.` and turns wireless debugging off; it comes back on a new port (20:57:40, roam to `…4B`).
- **Weak signal.** The watch is on 2.4 GHz, channel 1 (2412 MHz, 802.11n) at −73 to −85 dBm. At 21:08:00 the gateway stopped answering (`IpReachabilityMonitor … 10.10.0.1 NUD_PROBE`), Wi-Fi reconnected and adb's TLS session was cut (`ADB wifi device disconnected`). The watch's Bluetooth shares the same 2.4 GHz radio.

The watch did not reboot during the checks (uptime from 20:50, boot reason `lpm_powerkey_reboot` = switched on from charging), and it was on a wireless charger with stay-awake on, so power saving was not the cause.

What helps for development (the demo itself does not need Wi-Fi on the watch, only Bluetooth):

1. Connect the watch and the laptop to one access point without roaming, e.g. the Pixel's hotspot (the phone uses mobile data), and keep the watch near it. This removes both triggers.
2. Keep the watch close to an access point of the venue network; a stronger signal makes roams and NUD failures rarer.
3. After a drop, the new port is shown in Developer options → Wireless debugging; pairing is kept, so only `adb connect <ip>:<port>` is needed.



## Not verified yet

- Which of the three restart-recovery layers acted (watch drop, `onServiceChanged`, keepalive); the result was verified, the path was not logged.
- "No speech detected" path on a real silent recording.
- Setup wizard from a clean phone install (the phone kept its pairing; only the watch-side recovery was exercised).
- Auto-send of several queued recordings after the phone comes back into range; Auto-send off.
- Dark theme on the phone.
- Conversation time is when the recording arrived on the phone (manifest file time), not when it was recorded on the watch; a recording that waited on the watch shows the later time. Needs the watch's start time in the session metadata.

Polling fix: a 17 s shopping-list recording was transcribed in 8.7 s, but the phone fetched it about two minutes later. After the "still processing" answer `SyncWorker` used exponential backoff (30 s, 1 min, 2 min, …), meant for an unreachable server. Now the phone polls every 8 s while the server is working and keeps the backoff only for network errors. Separately, a dropped `adb reverse` (USB reconnect) shows up as "Server offline"; restore it with `adb reverse tcp:8443 tcp:8443`. Check after the fix: a 43 s recording (5 segments) was transcribed in 13.8 s; `SyncWorker` ran at 23:54:25, :33 and :41 (8 s apart), the last run fetched the transcript and summary and acknowledged the job, then stopped polling.

Real PERUN run (`WEARABLE_ENRICHMENT=auto`, `deepseek-v4.1-flash`): a 47 s Russian to-do list about car maintenance, 5 segments. STT 13.8 s, enrichment 7.4 s (8 transcript segments, 748 prompt + 1529 completion tokens), result: a summary, 9 action items and 5 topics. The phone polled while `enrichment_status` was `pending` and acknowledged only after the summary arrived. Each list item became a separate action item with no invented owner or deadline. The "at m:ss" marks come from Whisper segment starts, so several items said in the first segment all show `at 0:00`.

## Prefilled carts (ADR 0047)

Date: 2026-11-29. Backend with PERUN `deepseek-v4.1-flash`, `WEARABLE_STORES=all` (Zoologist, Amazon.de, Death Wish Coffee, Allbirds, Mous).

- Links on the sites (built-in browser): `zoologistperfumes.com/cart/43871565348923:2,31110017122363:1` opened checkout with 2 × Toucan Sample and 1 × Bee Travel Spray, $84; the Amazon.de Add to Cart form asked to sign in and kept the items in the return URL. Nothing was entered or bought.
- Live recording 1 (49 s, Russian): H4 bulbs, an air filter for a Honda Accord 2022, "sweet perfume for my wife". Nothing matched the catalogs (correct: none are there, the perfume was not a product); led to the "Find on Amazon.de" search buttons for unmatched products.
- Live recording 2 (13 s, Russian): "Закажи два пробника тукан и дорожный спрей пчелы, на Амазоне пачку тест полосок на 600 и мне капсулы пампкин чай". Enrichment 16.9 s. Carts: Zoologist 2 × Toucan Sample + 1 × Bee Travel Spray, $84.00; Amazon.de 1 × 600 test strips, €10.32 (pack size taken as variant, not quantity). "Pumpkin tea" (the model translated "чай") stayed unmatched; synonyms tea→chai, capsules→pods were added afterwards. "Open cart" on the phone opened the Zoologist checkout in Chrome with $84.00. A to-do action had the title "." from the model; such titles are now replaced by the first item.

