# ADR 0014: Device roles and BLE GATT channels

- Status: accepted (requires on-device verification)
- Scope: watch and phone

## Context

ADR 0013 requires repeated delivery of unacknowledged segments and a reverse ACK. The phone may be unavailable or go to the background, and the ATT packet size depends on the MTU negotiated by the connection.

## Decision

- The watch acts as the GATT peripheral and the phone as the GATT client. Chunks of stored audio segments are transferred through a characteristic with notifications after the client subscribes.
- To acknowledge a durably stored segment, the phone writes a control characteristic on the watch. Receiving an individual notification does not mean that the whole file is stored and can be deleted on the watch.
- The chunk size is computed from the negotiated MTU minus ATT overhead and our own header. 244 bytes must not be assumed to be a fixed payload; a connection with a small MTU must also work.

## Consequences

- Before sending, a GATT connection must be established, characteristics discovered and notifications enabled. On disconnect, the watch keeps unacknowledged files, and the phone continues recovery per the rules of ADR 0013.
- The chunk format, numbering, integrity check and ACK format are defined in a separate protocol version. A low-level BLE transfer acknowledgement must not be confused with the application ACK for a stored segment.
- Background connectivity and power consumption on specific Wear OS and Android devices must be measured; reliability is not guaranteed by the choice of GATT roles alone.

## Verification

- On the target watch and phone, a segment is transferred at different MTUs, including the minimum supported one, without exceeding the characteristic value size.
- If the connection drops before the ACK, the watch keeps the file and transfers it after reconnecting; an acknowledgement through the control characteristic deletes only the corresponding segment.
- With the screen locked and the phone in the background, reconnection success, delivery speed and battery impact are measured.
