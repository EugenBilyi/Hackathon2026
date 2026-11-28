# ADR 0040: Isolated n8n orchestration scaffold

- Status: accepted for scaffold; production integration pending
- Date: 2026-11-28
- Scope: n8n connections, webhook contract, workflow templates, documentation and tests

Configuration update: [ADR 0041](0041-n8n-env-configuration.md) supersedes the decisions to ignore servers.json and read only process environment. Those statements below are historical.

## Context

Stage 5.2 of the [roadmap](../ROADMAP.md) calls for transcript enrichment and memory queries through n8n. Server addresses, credentials and downstream services are not available yet. Preparing these connections must not make transcript delivery depend on n8n or imply that enrichment is implemented. All changes in this scaffold are recorded here; setup instructions remain in the [n8n guide](../../n8n/README.md).

## Decision

- Keep configuration examples, synthetic payloads and exported workflow skeletons in a separate [n8n directory](../../n8n/). Keep the optional Python adapter in [backend orchestration](../../backend/wearable_backend/orchestration/), without wiring it into the STT runner or adding dependencies.
- Describe multiple named servers (`local`, `demo`, or additional entries) in [servers.example.json](../../n8n/servers.example.json). Store API and webhook URLs separately because their hosts can differ. Set a finite positive timeout per server.
- Store only environment variable names in server configuration. Document the required variables in [.env.example](../../n8n/.env.example); the client reads the process environment and does not load dotenv files. Exclude local `servers.json` and secret env files via [n8n/.gitignore](../../n8n/.gitignore) and [wearable/.gitignore](../../.gitignore). The pre-existing backend key template is not overwritten or automatically loaded.
- Implement a read-only connection check with `GET /api/v1/workflows?limit=1` and `X-N8N-API-KEY`. This checks Public API access, not webhook readiness. API keys are not attached to webhook requests.
- Send webhooks only on an explicit client call, over HTTPS with certificate verification, a timeout and no redirects. Reject URLs containing embedded credentials, query strings or fragments. Propagate network and HTTP errors; automatic retries and failover are not part of the scaffold.
- Sign the exact UTF-8 JSON body with HMAC-SHA256 over `ASCII(timestamp) + b'.' + body`. Use `X-Wearable-Timestamp` and `X-Wearable-Signature: sha256=<hex>`. Use a separate shared webhook secret per server. Receiver-side raw-body verification, constant-time comparison and a ±300-second timestamp window are requirements for subsequent integration, not implemented features of these workflows.
- Provide synthetic [transcript](../../n8n/payloads/transcript.example.json) and [ask](../../n8n/payloads/ask.example.json) requests. Transcript events include a stable event ID, job ID, incomplete flag, text and audio-segment timestamps; no audio. Segment timestamps do not claim text alignment. Ask session IDs are not a substitute for backend authorization.
- Provide inactive [process-transcript](../../n8n/flows/process-transcript.json) and [ask](../../n8n/flows/ask.json) workflow skeletons. Each stops with an explicit TODO error after its webhook. Disable saving execution data in template settings. Do not activate for real data before implementing authentication, validation and processing.
- Link setup documentation from the [project README](../../README.md) and [documentation index](../README.md). Document where to obtain n8n URLs, API keys, shared secrets, TLS/VPN settings, LLM/embedding configuration, database credentials and the future callback contract.
- In the [client tests](../../backend/tests/test_n8n.py), capture `Request.data` in a local variable and assert that it is `bytes` before JSON decoding or HMAC concatenation. The standard-library annotation allows other buffer/iterable types and `None`; the runtime assertion both verifies this client's byte-body contract and narrows the type for static analysis without casts or ignored diagnostics.

## Consequences

- On explicit request, generate the demo webhook secret locally with a cryptographic random-number generator (32 bytes, Base64 encoded) and persist it as `N8N_DEMO_WEBHOOK_SECRET` in the Git-ignored [n8n/.env](../../n8n/.env). Do not print its value or overwrite an existing secret. This prepares local credentials only: the client still reads process environment, and receiver-side provisioning and signature verification remain pending.

- Initialize the local working [servers.json](../../n8n/servers.json) from the tracked example when it is absent, preserving any existing local configuration. This workspace now has that copy with placeholder addresses; real URLs still need to be supplied. The working file remains ignored by Git and must be initialized separately in other checkouts.

- Connections can be prepared and checked independently for multiple n8n instances. Existing watch, phone and STT behavior is unchanged.
- This is not an operational enrichment pipeline: no deployment, receiver HMAC verification, durable delivery queue, deduplication, LLM/RAG processing or enrichment callback has been implemented.
- Future automatic delivery must use a separate worker with a durable outbox and bounded retries; n8n failure must not turn a completed transcript into a failed job. Receiver deduplication uses the stable event ID, while each delivery attempt gets a fresh timestamp/signature.
- Long-term transcript storage requires a separate retention decision before changing ADRs 0020, 0021 and 0025. Existing data-lifecycle decisions remain in force.
- HTTPS-only connections require TLS termination or a trusted HTTPS endpoint even for local development. Template execution settings alone do not establish the installation's full logging/retention policy.

## Verification

- Eight focused tests cover exact Unicode body signing, missing configuration/secrets, unsafe URL rejection, independent server selection, redirect refusal and API key/timeout usage.
- The byte assertion additionally fails if the client stops producing a byte body, while allowing JSON decoding and concatenation to type-check.
- Configuration, workflow and payload files parse as JSON. Import/execution against a real n8n instance is not verified; server addresses and credentials are still required.
- No real webhook delivery or external service calls are performed by these tests.
