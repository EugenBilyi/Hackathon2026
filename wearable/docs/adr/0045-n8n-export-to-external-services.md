# ADR 0045: Exporting action items and meetings to external services through n8n

- Status: Proposed (demo instance, synthetic payloads). Becomes Accepted when all items in Verification are checked.
- Date: 2026-11-29
- Amends: 0040, 0041, 0042
- Scope: hosted n8n instance, `export` workflow contract, secret storage, deduplication and privacy rules

## Context

ADR 0040–0042 created an n8n scaffold: a signed webhook client, tracked configuration, and workflow skeletons that stop with a TODO error. Nothing on the receiving side verified a signature and no instance was deployed, so no real request could be processed.

ADR 0044 (PERUN enrichment) gives the phone a structured summary: `summary`, `topics` and `action_items` with `text`, `owner`, `due_date` and `start_ms`. A 47-second recording yields up to nine separate items, all currently readable only on the phone.

The stage goal is a button on the phone that sends the selected items, the whole list, or a meeting to a service the user already has. That requires a receiver that is reachable over HTTPS from the backend, verifies that the request was produced by our backend and not by whoever learned the URL, rejects malformed requests before touching a third-party API, and does not send the same items twice when the phone retries.

Telegram was considered as the smallest first step (only a bot token is needed) and dropped: it is a messenger, not a task store, and the demo needs items to land where a user would actually keep them. The chosen targets are Google Tasks, Google Calendar and Slack.

## Decision

### Hosting

- Use the existing **n8n Cloud** instance `https://yahorkrylou.app.n8n.cloud/` instead of self-hosting. It provides a public HTTPS address, TLS and backups without operating a reverse proxy. A local n8n is not usable for the demo: the backend must reach the webhook from a machine that is not the laptop, and Docker on the development machine hangs.
- The address is instance configuration, not a repo constant: it is written to `N8N_DEMO_BASE_URL` and `N8N_DEMO_EXPORT_WEBHOOK_URL` in the ignored `n8n/.env`. The tracked [servers.json](../../n8n/servers.json) keeps only `${N8N_DEMO_EXPORT_WEBHOOK_URL}`, and [.env.example](../../n8n/.env.example) gains the same blank key. Clients select the URL by flow name through `N8nServer.export_webhook_url`.
- Webhook path `wearable-export` under `/webhook/`. Production URLs only become live a few seconds after activation; a 404 immediately after activation means "not registered yet", not "wrong address".

### Workflow `n8n/flows/export.json`

Ten nodes: Webhook → Verify signature → Validate schema → Deduplicate → Route by target → (Google Tasks | Google Calendar | Slack) → Build response → Respond. The flow ships **inactive** and is imported manually, matching the existing skeletons.

- **Webhook** uses `responseMode: responseNode` and `options.rawBody: true`. Raw body is mandatory: the signature covers the bytes as sent, and a re-serialised JSON object would produce a different digest whenever key order, spacing or escaping changes.
- **Verify signature** is a Code node that computes `HMAC-SHA256(secret, ASCII(unix_seconds) + "." + rawBody)`, compares with `crypto.timingSafeEqual` after an explicit length check, and rejects `|now − timestamp| > 300` seconds. Rejections are answered from the node itself, so an unauthenticated request never reaches schema parsing or a service node.
- **Validate schema** enforces the request contract: required `event_id`, `target` in `todo|calendar|slack`, `kind` in `list|tasks|event`, the cross rule `calendar ⇔ kind === 'event'`, 1–100 items for non-event kinds, `event.end > event.start`, and length bounds on every text field. The failing field name is returned as `detail`; the payload itself is never echoed, because it contains user text.
- **Deduplicate** keys `$getWorkflowStaticData('global')` by `'e:' + event_id`. It writes a reservation **before** any external call, so a concurrent replay cannot send twice; a replay with a settled result returns the stored status and body without calling the service again; a replay that arrives while the first call is still in flight gets `409 in_progress`; reserved-but-never-settled entries expire after two minutes; all entries expire after 24 hours. Failed sends are settled too, so a retry of a failed send is answered from the record instead of hammering the service.
- **Route by target** is a single Switch on `action` rather than one per target, so the "respond now" path (0) and the three service branches (1–3) are decided in one place.
- Service nodes run with `onError: continueRegularOutput`, which replaces a failed item's JSON with exactly `{error: "<message>"}` and leaves siblings intact. **Build response** treats a single-key `{error: string}` object as a failure, so the first rejection is visible without aborting the remaining items.
- **Build response** reads `target` and `event_id` back from the routing node (`$('Deduplicate')`), because service nodes replace item JSON with their own payload. It returns `link` from the first non-empty `htmlLink` in the results and `null` otherwise.
- **Respond** returns `respondWith: json` with `statusCode = $json.statusCode`; `enableStreaming` stays `false` (streaming bypasses the custom status code).

### Response contract

| Status | Body | Meaning |
| --- | --- | --- |
| 200 | `{"status":"sent","target":"…","link":"…"\|null}` | Delivered. `link` is a permalink when the service returns one, otherwise `null`. |
| 400 | `{"status":"error","error":"invalid_schema","detail":"items[1].text"}` | Schema rejected. `detail` names the field, never its value. |
| 401 | `{"status":"error","error":"signature_missing\|signature_malformed\|signature_mismatch\|timestamp_invalid\|timestamp_expired"}` | Request not authentic. |
| 409 | `{"status":"error","error":"in_progress"}` | Identical `event_id` is still being sent. |
| 500 | `{"status":"error","error":"upstream_failed","target":"…"}` | Service rejected or did not answer. No upstream message is returned. |

`link` is `null` for `todo` and `slack`: the Google Tasks create response carries no permalink, and Slack deliberately posts without `includeLinkToWorkflow`, see Privacy.

**Deviation: `502` is replaced by `500`.** The specification asks for `502` when the external service fails. On the hosted instance Cloudflare intercepts responses generated with status `502` and `504` and replaces the body with its own HTML error page, which would break the "error type without content" rule. 400, 401, 409, 424, 500 and 503 pass through unchanged. `500 upstream_failed` therefore carries the same information, and the `error` field distinguishes upstream failure from `secret_not_configured` and `upstream_no_result`.

### Secrets

- The HMAC secret and the destination identifiers live in **n8n Variables** (`$vars`), not in the repo: `WEARABLE_WEBHOOK_SECRET`, `WEARABLE_GOOGLE_TASK_LIST_ID`, `WEARABLE_GOOGLE_CALENDAR_ID`, `WEARABLE_SLACK_CHANNEL_ID`. They are readable by the workflow, editable without a re-import, and are not exported inside the flow JSON.
- `$vars.MISSING_KEY` returns `undefined` instead of throwing, so the verifier asserts `typeof secret === 'string' && secret.length >= 16` and answers `500 secret_not_configured`. A flow imported into an instance without variables fails closed and loudly instead of accepting requests signed with an empty key.
- OAuth tokens are stored only in **n8n Credentials** and are never written to the repository, the payload example or the documentation. The exported flow therefore contains no credential values, only node-side credential references.
- Activation requires every node to have a credential: the API rejects activation of a flow whose service nodes are unconfigured. A fresh import is therefore inactive by construction, which is the desired state until someone connects their own accounts.

### Privacy

- `saveDataSuccessExecution: "none"`, `saveDataErrorExecution: "none"`, `saveManualExecutions: false`, `saveExecutionProgress: false`. Nothing about a request — text, summary, owner, event times — is persisted by the workflow run.
- The committed payload example and all verification traffic are synthetic; no real recording is used.
- The flow writes no log entries of its own. Any logging added later may record only `event_id`, `target`, the item count and the time — never `text`, `title`, `summary`, `owner` or `event`.
- Slack posts with `includeLinkToWorkflow: false`; the default would append a workflow permalink to every message and expose the workflow id in a third-party service.
- Instance-level retention is separate from these settings and must be configured on the host: execution pruning (`EXECUTIONS_DATA_PRUNE`, `EXECUTIONS_DATA_MAX_AGE`) and the retention of Variables/static data. The flow settings only prevent new payloads from being stored.

## Consequences

- The backend needs one new URL (`export_webhook_url`) and no new dependency; `N8nClient.send("export", …)` produces the same signature as for the other flows.
- Deduplication state is per workflow and per instance and is **lost when the flow is re-imported** (import replaces the workflow and drops its static data). After a re-import, a replay of a recent `event_id` will send again. This is acceptable for the demo and is documented in the [n8n guide](../../n8n/README.md); a durable dedup store is out of scope.
- Static data is written even when execution data saving is disabled, so dedup works while the payload is not stored. This was verified on the instance, not assumed.
- `todo` fans out to one Google Tasks call per item. A partial failure returns `500 upstream_failed` for the whole request even though earlier items exist in the task list; the stored result makes a retry safe, but it does not repair the partial state.
- Google credentials can never ship in the repository, so the imported flow is not runnable until someone connects their own accounts and fills the four variables.
- The instance is a personal n8n Cloud workspace used for the demo. The export flow is left imported and **inactive**, and the placeholder credentials used for the activation test were deleted. The four Variables stay configured (shared HMAC secret and destination identifiers), so attaching real credentials is the only remaining setup step.

## Verification

Verified against the live instance `https://yahorkrylou.app.n8n.cloud/` with synthetic payloads from `n8n/payloads/export.example.json`:

- Bad signature → `401 signature_mismatch`; one-hour-old timestamp → `401 timestamp_expired`; missing headers → `401 signature_missing`; unknown `target` → `400 invalid_schema` with `detail: "target"`.
- Stubbed service nodes (temporary probe workflow, deleted afterwards): `200 {"status":"sent","target":"todo","link":null}`, identical replay returning the same body, and the same for `calendar` and `slack`.
- With placeholder credentials: `500 upstream_failed`; replaying the same `event_id` returned the identical stored body without a second call; a new `event_id` produced a fresh attempt.
- `GET /api/v1/executions` returned zero stored executions after all of the above.
- Cleanup: the placeholder credentials used to test activation were deleted and the flow was deactivated; the instance now holds only the imported inactive flow and the four Variables used by it.

Still to confirm before this record becomes Accepted:

- [ ] Connect real Google Tasks, Google Calendar and Slack credentials and send one synthetic payload to each.
- [ ] Configure `EXECUTIONS_DATA_PRUNE` / `EXECUTIONS_DATA_MAX_AGE` on the host and confirm the instance setting.
- [ ] Confirm the phone-side button sends the selected items with a stable `event_id` across retries.
