# UI design: phone and watch (stage 5.5)

Status: first iteration implemented on 2026-11-28 with Jetpack Compose (Material 3 on the phone, Compose for Wear OS on the watch). Interface language: English. Product name: Wearable.

## Principles

1. **One tap to capture.** Recording is the only action that must be fast; everything after Stop happens by itself (auto-send on the watch, auto-reconnect and auto-upload on the phone, ADR 0045).
2. **Always say where a recording is.** Each recording has one visible state: on the watch (waiting / sending), on the phone (transcribing / waiting for server / needs a server), ready, or partly recorded.
3. **Problems come with the fix.** Every warning (watch not set up, server offline, access revoked) links to the action that resolves it.
4. **Privacy is visible.** The app says when audio was deleted and that only text stays; deleting untranscribed audio asks for confirmation and says it cannot be undone (ADR 0005, 0025).
5. **One product.** Phone and watch use the same teal brand and the same words. Red means only "recording" or "destructive".

## Watch

Round screen, dark theme, swipe right to go back.

| Screen | Content |
| --- | --- |
| **Home** | Status line on top (dot + text): Recording / Sending 4/12 / Phone connected / 2 waiting for phone / Phone not nearby / Bluetooth unavailable. Large round button in the centre: teal mic to start, red stop while recording. Below: elapsed time while recording, otherwise "Tap to record". An arc along the screen edge shows recording time against the 30-minute limit (red) or transfer progress (teal). Bottom: recordings chip with the number waiting, settings button. |
| **Recordings** | Only recordings still on the watch (sent ones are deleted after the phone confirms them). Each chip: "Today 14:32" and "2:15 · waiting for phone / queued / sending 40% / incomplete". Empty state explains that sent recordings are on the phone. |
| **Recording** | Duration, Send to phone (disabled with a reason when the phone is not connected), Delete with a confirmation that says the recording has not reached the phone. |
| **Settings** | Auto-send toggle (default on), phone link status, version. |

Feedback: vibration on start and stop (unchanged), a notification if recording stopped for a reason other than the user (limit, error), "Transcript ready" notification from the phone.

## Phone

Bottom navigation with three tabs; light and dark themes with brand colors.

### Setup wizard (first launch, or Settings → Set up a watch)

1. **Welcome** — what the product does in three lines; Allow Bluetooth.
2. **Watch** — one screen that follows the link state: Find watch → Looking for your watch → Watch found: Pair with watch → Confirm the code (system dialog on both devices) → Securing the connection (automatic) → Watch connected. If the secure handshake fails, a Connect securely button repeats it.
3. **Server** — Scan setup QR (Google code scanner, no camera permission), Enter manually, or Skip for now. A scanned or opened setup link always asks "Use this server?" with the host name.
4. **Done** — how to record, plus the spoken-language choice (Auto / English / Українська / Русский / Slovenčina) with the note that Slovak must be chosen manually.

Existing installs with a watch and a server skip the wizard.

### Conversations

- Status chips on top: watch (connected / receiving / not nearby / finish setup), server (ready / offline / access revoked / no server), spoken language. Tapping a chip opens Settings.
- A "Receiving a recording" card with progress while segments arrive from the watch.
- Conversations grouped by day (Today, Yesterday, date). Card: time and duration on the left; title = first sentence of the transcript (until LLM titles exist), two-line preview, state badge when not ready.
- Pull to refresh uploads pending recordings immediately.
- Empty state tells the user what to do on the watch.

### Conversation

- Date and time in the top bar; Copy and Share; menu with Send again (pending only) and Delete conversation.
- Duration, number of parts, state badge.
- Pending: a card that explains the state (transcribing / waiting for server / needs a server) with Retry now.
- Ready: selectable transcript text; `[gap]` from the server is shown as an italic "[missing audio]" note, with an explanation card for partly recorded sessions; a note that audio was deleted from the phone.

### Summary (ADR 0044)

- When the backend enriches transcripts, the conversation card shows the summary instead of the transcript opening, plus "2 action items · topic, topic".
- The conversation screen shows, above the transcript: a summary card, action items (text; owner · deadline · "at 1:23" when spoken) and topic chips. While the LLM works: "Preparing a summary and action items…"; if it failed: a quiet note, the transcript stays. Copy and share put the summary and action items before the transcript.

### Ask

- Search across all transcripts on the phone: all words must match, case- and accent-insensitive (Slovak `á` = `a`, Russian `ё` = `е`), snippet around the first match with highlighted words and a match count; tap opens the conversation.
- An intro card says that asking questions in natural language comes with conversation memory (RAG, stage 5.4). The screen and navigation stay; only the result source changes when RAG is ready.

### Settings

Watch (status, Allow / Reconnect, set up a watch), Transcription (spoken language), Server (host and health, scan setup QR, enter manually), Data (delete all conversations with confirmation), About (version, BLE protocol) and the last low-level link status for troubleshooting.

## Not in this iteration

- The watch "Summary ready" notification with the first action item (needs text in the BLE `TranscriptReady` message, i.e. a protocol change).
- Natural-language answers in Ask (needs RAG, 5.4).
- Localization other than English.
- Speaker labels (5.1b deferred).
