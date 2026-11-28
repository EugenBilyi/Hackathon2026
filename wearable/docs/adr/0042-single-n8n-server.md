# ADR 0042: One n8n server profile

- Status: accepted
- Date: 2026-11-28
- Scope: n8n configuration and setup documentation
- Supersedes: the local/demo example topology in ADRs 0040 and 0041

## Context

The project uses one n8n server. Two configured profiles added unnecessary setup work and suggested that two instances were required.

## Decision

- Keep only `demo` in [servers.json](../../n8n/servers.json) and [servers.example.json](../../n8n/servers.example.json). Keep this name to preserve existing commands and `N8N_DEMO_*` settings.
- Remove `N8N_LOCAL_*` entries from the local `.env` and [.env.example](../../n8n/.env.example). Preserve demo addresses and its generated webhook secret.
- Move the literal API key found in JSON into the ignored `.env`; restore `api_key_env` to the variable name `N8N_DEMO_API_KEY` in both JSON files. Never record the key in this ADR or other tracked documentation.
- Update the setup guide and project README to describe one server. The reusable client continues to select a named profile; changing its API is unnecessary.

## Consequences

- Users configure only `N8N_DEMO_*` values and use `--server demo`.
- The environment-loading and secret-storage rules of ADR 0041 remain in effect.
- No workflow, network request or server deployment is performed by this configuration cleanup.

## Verification

- Both JSON files contain only `demo`, URL references and credential variable names.
- The local `.env` remains ignored, contains no local-profile entries, and retains the demo credentials without displaying them.
- The environment template contains only demo entries. Existing focused client tests remain applicable.

## Local credential setup follow-up

- At the user's request, filled the empty `N8N_DEMO_WEBHOOK_SECRET` entry in the ignored local `.env` with 32 cryptographically random bytes encoded as Base64. Preserved all other settings and verified the saved value without printing it.
- This follows the secret-generation decision in ADR 0040 and the loading rules in ADR 0041. Receiver provisioning and HMAC verification in n8n remain pending; generating the local secret does not configure the remote server.
