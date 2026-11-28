# ADR 0039: Tracked n8n server configuration with local environment values

- Status: accepted
- Date: 2026-11-28
- Scope: configuration loading, local credentials, tests and setup documentation
- Supersedes: ADR 0038 decisions to ignore servers.json and read only process environment

## Context

The user requests keeping [servers.json](../../n8n/servers.json) in version control while sourcing instance addresses and secrets from `.env`. The existing local secret and any previously entered URLs must survive this change without being exposed in tracked files or command output.

## Decision

- Remove `servers.json` from [n8n/.gitignore](../../n8n/.gitignore); retain exclusions for `.env` and secret env files. Keep the tracked JSON and its example free of instance-specific values.
- Use whole-value `${VARIABLE_NAME}` references for the three URL fields. Keep `api_key_env` and `webhook_secret_env` as variable names. Timeout and named server definitions remain in JSON.
- During `N8nServer.load`, read only `.env` adjacent to the selected JSON. Overlay process environment, including empty values, without changing `os.environ`. Resolve URL references only for the selected server. Require its base URL; allow empty webhook URLs until used. Resolve credentials on demand from the configuration snapshot; omit that snapshot from dataclass repr.
- Support a deliberately limited literal env format: single-line `KEY=value`, optional enclosing quotes, blank lines and full-line comments. Split at the first equals sign; preserve literal `#`, `=`, backslashes and dollar signs. Reject malformed lines, unmatched quotes and duplicate keys with line numbers but no values. Do not execute shell syntax, expand variables or search parent directories. No new dependencies are needed.
- Missing `.env` is allowed when process variables supply configuration. Direct construction of `N8nServer` remains supported and reads secrets from process environment.
- Preserve existing local URLs in `.env` before replacing their JSON values with references. Preserve the generated shared secret. Add missing local env entries as blanks and update [.env.example](../../n8n/.env.example) and the [setup guide](../../n8n/README.md).

## Consequences

- Checkouts share the same configuration structure; deployments supply their own ignored `.env` or process environment. No manual PowerShell env import is necessary.
- Reload configuration after editing `.env`; loaded clients retain their snapshot. A blank process variable overrides a populated file value and may intentionally cause a missing-value error.
- The receiver-side HMAC verification and orchestration implementation remain pending as described in ADR 0038. This change does not deploy or invoke n8n.
- Historical local-file and process-only statements in ADR 0038 describe the previous design and are superseded by this ADR.

## Verification

- Focused tests cover env-backed URL and secret loading, process precedence, file-relative lookup, missing configuration, optional webhooks, literal secret characters, malformed/duplicate entries and independent configuration snapshots.
- Existing signing and HTTP adapter tests remain applicable. Check that `.env` is ignored and `servers.json` is not, without printing local values.
