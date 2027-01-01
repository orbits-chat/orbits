# Configuration

Everything is an environment variable, normally in `.env` (written by `scripts/setup.sh`; `docker compose` reads it).
The server refuses to start with the old development passwords unless `ORBITS_INSECURE_DEFAULTS=true`.

| Env | Default | |
|---|---|---|
| `ORBITS_DB_URL` / `_USER` / `_PASSWORD` | `jdbc:postgresql://localhost:5432/orbits`, `orbits`, `orbits` | |
| `ORBITS_PORT` | `8080` | |
| `ORBITS_OPEN_SIGNUP` | `false` | allow signup without invite |
| `ORBITS_OPEN_WORKSPACE_CREATION` | `false` | allow non-admin accounts to create workspaces; on public servers every creator must also have verified email |
| `ORBITS_MODERATOR_DELETION` | `workspace` | `off`: disable in all workspaces; `workspace`: let each workspace opt in (default off); `on`: enable in all workspaces and prevent overrides |
| `ORBITS_SESSION_IDLE_DAYS` | `30` | unused sessions stop working after this |
| `ORBITS_S3_ACCESS_KEY` / `_SECRET_KEY` | required | object storage credentials |
| `ORBITS_S3_BUCKET` / `_REGION` | `orbits`, `us-east-1` | created on start if missing |
| `ORBITS_S3_ENDPOINT` | AWS S3 | e.g. `http://seaweedfs:8333` |
| `ORBITS_S3_PUBLIC_ENDPOINT` | `ORBITS_S3_ENDPOINT` | the storage host as clients reach it (presigned URLs) |
| `ORBITS_MAX_UPLOAD_MB` | `100` | |
| `ORBITS_TRUST_PROXY` | `false` | take client IPs from `X-Forwarded-For`; only behind your own proxy |
| `ORBITS_DEMO` | `false` | serve the protocol demo page at `/demo/` |
| `ORBITS_DEFAULT_LOCALE` | `en` | language of mail and notifications for accounts without one: `en`, `ko`, `ja`, `de` ([docs/i18n.md](docs/i18n.md)) |
| `ORBITS_SOURCE_URL` | this repository | where `/source` (linked from the console) sends people: the AGPL asks a server to offer its source to its users, so point it at your fork if you run modified code |
| `ORBITS_APP_POLICY` | `approved` | who may install which app: `approved` (offered by a server admin, a workspace's own, a developer's own), `verified` (also verified apps from the global index), `open` (anything); see [marketplace.md](marketplace.md) |
| `ORBITS_MARKETPLACE_URL` | `https://apps.orbits-chat.team/catalog.json` | the global app index; empty = none (air-gapped) |
| `ORBITS_SERVER_APPS` | none | manifest URLs offered on this server at start (self-hosted apps), comma-separated |
| `ORBITS_SEARCH` | `true` | message search ([docs/search.md](docs/search.md)); `false` stops indexing, and turning it on again backfills |
| `ORBITS_APPS_IMAGE`, `ORBITS_APPS_LLM_BASE_URL`, `ORBITS_APPS_LLM_API_KEY`, `ORBITS_APPS_LLM_MODEL`, `ORBITS_APPS_ALLOW_PRIVATE` | edge image, none, false | the compose `apps` profile (first-party apps); see [marketplace.md](marketplace.md) |
| `ORBITS_LLM_ENCRYPTION_KEY` | none | 32 random bytes in Base64, identical on every core. Wraps the provider key and generated summaries for the optional [server LLM](admin-console.md#optional-external-summaries-v48); not a provider token. Without it only local workspace search and highlights work. [DM answers](admin-console.md#workspace-questions-v49) require a function-calling model and can use two requests per question. Automatic summaries have a separate opt-in and use no tools. Store separately from the database and keep stable across restarts. |
| `ORBITS_WEBHOOK_ALLOW_PRIVATE` | `false` | allow bot webhooks to private/loopback addresses |
| `ORBITS_TRUSTED_HOSTS` | none | comma-separated hostnames reached even when they resolve to private addresses (split DNS), e.g. your apps' host; narrower than `ORBITS_WEBHOOK_ALLOW_PRIVATE` |
| `ORBITS_DB_POOL` | `20` | |
| `ORBITS_METRICS_TOKEN` | off | enables `/metrics` (Prometheus, Bearer token) |
| `ORBITS_FEEDBACK_URL` | off | turns on "Send feedback" in clients (`POST /v1/feedback`): new submissions are stored without account or workspace IDs and POSTed as `{text, meta: {feedback_id, client, version}}`. The random UUID is stable across retries (429/5xx); deduplicate on it. Authentication is still required. Free text can contain personal data. V38 does not erase legacy rows; the body fits the orbits dev console's `/api/vocs`. An operator setting, so private addresses are allowed |
| `ORBITS_FEEDBACK_TOKEN` | none | sent to `ORBITS_FEEDBACK_URL` as `Authorization: Bearer` |
| `ORBITS_PWA_LATEST_VERSION` | off | fallback PWA version (`MAJOR.MINOR.PATCH`, e.g. `0.9.4`) until a webhook announcement has been saved. `GET /v1/pwa/version` serves the announced version (or fallback) without authentication or caching: plain-text version by default, or `{ "version": "0.9.4", "notes": "…" }` with `Accept: application/json` (empty notes are omitted). Returns `204` if neither exists. This is independent of the server image version |
| `ORBITS_PWA_RELEASE_TOKEN` | off | dedicated Bearer secret for `POST /v1/webhooks/pwa-release` with JSON `{ "version": "0.9.4", "notes": "…" }`. Notes are optional public plain text, limited to 500 UTF-16 code units. Use the same secret in the Dev Console, over HTTPS or a trusted private network. Announce only after the matching bundle is live. Duplicate or older announcements leave the stored version and notes unchanged, except that the same version may fill missing notes; for a deliberate rollback, an operator must clear the singleton `pwa_release` row and set or unset the fallback accordingly |
| `ORBITS_INSECURE_DEFAULTS` | `false` | allow the old development passwords (throwaway setups only) |
| `ORBITS_PUBLIC_URL` | `http://localhost:8080` | how people reach the server (links in mails). Only `https://web.orbits-chat.team` requires the official signup agreement, independent of public signup settings. |
| `ORBITS_MAIL_PROVIDER`, `ORBITS_MAIL_FROM`, ... | off | mail via SMTP or 11 mail APIs, fallback provider, custom templates: see [docs/mail.md](docs/mail.md) |
| `ORBITS_DIGEST_DELAY_MINUTES` | `60` | |
| `ORBITS_PUSH_PREVIEWS` | `true` | previews in pushes for plain conversations |
| `ORBITS_PUSH_DELAY_SECONDS` | `10` | message pushes wait this long and are dropped if read meanwhile |
| `ORBITS_RETENTION_BOTS` | none | comma-separated user ids of support bots that may erase, with a plain `Redact`, other people's messages in the threads they started and in groups whose first message is theirs. For expiring support inquiries; grants nothing elsewhere |
| `ORBITS_REPORT_CHANNEL_ID` / `ORBITS_REPORT_BOT_TOKEN` | unset | Legacy server-wide fallback until the first console save (including Off). Prefer `/admin/#/server/reports` for all reports and `/admin/#/ws/{id}/settings` for that workspace’s message reports. Choose a named private non-E2EE channel you belong to, invite a dedicated local bot and enter its token. Only the token hash is stored. Re-save after rotation. Only the receipt number and console URL are posted; no delivery backfill after changing destinations. Profile reports without conversation context go only to the server. Workspace admins see up to 100 recent receipt statuses, not evidence or identities. Server admins review all workspaces except cases against themselves. |
| `ORBITS_VAPID_SUBJECT` | `mailto:admin@localhost` | contact sent to Web Push services |
| `ORBITS_ROLES` | `core` | `core`, `push-gateway`, or `core,push-gateway` (one image, see docs/notifications.md) |
| `ORBITS_PUSH_GATEWAYS` | none | gateways core may use for APNs/FCM: `https://push.example.org=<this server's key>,...`; first is the default |
| `ORBITS_GATEWAY_KEYS` | none | push-gateway role: keys of the servers it accepts, comma-separated |
| `ORBITS_GATEWAY_APPS` | none | push-gateway role: JSON file with APNs/FCM app credentials (`GatewayApps` in proto/orbits/v1/gateway.proto); set `fcmApns: true` for FCM entries used by iOS as well; this keeps Android data delivery enabled |
| `ORBITS_IOS_FCM_APPS` | none | core role: comma-separated iOS bundle IDs whose default gateway is ready for iOS FCM; leave empty until configured |

Mail settings in detail: [mail.md](mail.md). Push gateway roles: [notifications.md](notifications.md) section 4.
Languages: [i18n.md](i18n.md). Search: [search.md](search.md). Running in production: [operations.md](operations.md).
