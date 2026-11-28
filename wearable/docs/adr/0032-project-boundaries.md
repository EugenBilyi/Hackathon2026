# ADR 0032: Project and module boundaries of the MVP

- Status: accepted
- Scope: source code structure

## Context

The watch, the phone, and the server have different lifecycles and build tools. Adding them to the existing Cat Retail React Native project would complicate isolation and releases of an unrelated product. The shared BLE contract must be identical across the two Android apps.

## Decision

- Place the project separately in `~/Documents/Projects/wearable`: Gradle modules `watch`, `phone`, and a small `shared/protocol` only for the BLE contract; the FastAPI server in a separate `backend` directory, and architecture documentation in `docs`.
- Do not move server business logic into a shared Android module. Version the HTTPS contract through documentation and contract tests at the phone-server boundary.
- For the MVP, wire dependencies through constructors. Use interfaces where the platform, file storage, transport, or STT need to be isolated; do not introduce Koin or another DI framework without measurable benefit.

## Consequences

- The server is built and tested separately from Android; shared requirements and end-to-end scenario checks remain in one project.
- Resource ownership is explicit: capture, buffers, and GATT on the watch; receiving, the queue, and HTTP on the phone; jobs and the STT adapter on the server. Threads, callbacks, and connections are released by their owner on stop.
- New abstractions and GoF patterns are introduced as real needs arise, not for the sake of conforming to a template.

## Verification

- The `shared/protocol` module does not depend on the Android apps and contains no capture, storage, or STT logic.
- `watch` and `phone` build separately and use the same BLE contract version; `backend` is tested without Gradle.
- Closing a session releases the threads, callbacks, BLE connections, and file resources it owns.
