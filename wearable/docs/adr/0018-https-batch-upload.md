# ADR 0018: Batch upload of a completed session over HTTPS

- Status: accepted
- Scope: phone -> server

## Context

For the MVP, transcription latency does not matter, but recording must continue without internet. Audio is already stored on the phone in ten-second segments. A persistent WebSocket would require maintaining a background connection and handling its drops for the sake of partial results that are not needed yet.

## Decision

- After a session ends, the phone uploads it to the server as a batch over HTTPS when the network is available. A persistent WebSocket connection and partial transcriptions are not part of the MVP.
- The phone keeps the segments until confirmed processing by the server and storage of the result the user needs. If the upload is interrupted, it retries without deleting the only copy.
- Retransmitting a session must not create a second result; use a stable session identity at the phone-server boundary.

## Consequences

- The transcription and summary appear after recording ends and the connection is restored, not in real time.
- The specific batch transfer format for segments, the way the result is retrieved and the behavior during long processing require a separate decision. Do not keep an HTTP request open indefinitely without need.
- The recognition provider may require a different audio format; conversion, if needed, belongs to the server adapter, not to the BLE transport.

## Verification

- A session recorded without internet is uploaded once the network appears and is transcribed without partial WebSocket messages.
- An interrupted upload and a retried request do not lose audio and do not create a duplicate result for a single session.
- The phone deletes local audio only after a confirmed result and fulfillment of the rules of ADR 0002.
