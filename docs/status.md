# Status

Where the project stands. Decisions live in [design.md](design.md) (D1-D12), notifications in
[notifications.md](notifications.md), load test numbers in [loadtest.md](loadtest.md).

## Done

| Area | What works | Design | Verified by |
|---|---|---|---|
| Wire protocol | Protobuf over WebSocket, JSON subprotocol, REST with the same messages, `POST /v1/rpc`, fire-and-forget (`req_id 0`) | D3 | all tests, demo |
| Timeline | Per-conversation `seq`, idempotent sends, sync after reconnect, history, jump to a message, threads | D4, D11 | `MessagingTest`, `ConversationTest` |
| Messenger features | Edits, deletes (wipe + file removal), reactions, threads, typing, subscription-based presence, read receipts (conversations with fewer than 50 members) | D5, D6 | `MessengerTest`, demo |
| Attachments | Presigned S3 upload/download (SeaweedFS bundled), server-owned metadata, binding to one event | D6 | `MessengerTest` |
| Accounts | Signup (first account is server admin, invites after that), login, sessions with idle expiry, devices, logout, rate limits, password change, admin reset | D10 | `AccountTest`, `ConversationTest` |
| Workspaces and scopes | Many workspaces per server, server and workspace scopes with presets, invites (list, revoke), member management, rename, delete (by name), join/leave/rename pushes | D10 | `AccountTest`, `AdminTest` |
| Profiles and mentions | Per-workspace profiles (name, title, avatar), member search by handle or any word of a name, mentions pinned to user ids, mention counts | D10 | `ConversationTest`, `NotifierTest`, demo |
| Conversations | One DM per pair (per e2ee setting), create, add/remove/leave (membership events), rename, topic, archive, delete, public channel browse/join, sidebar list (activity order, paging, unread counts, previews) | D11 | `ConversationTest`, `ConversationListTest` |
| E2EE | MLS delivery service: KeyPackages, commit ordering per epoch, Welcome mailbox, epoch-checked ciphertext, Redact, encrypted attachments, encrypted streams, exact unread counts via the sender's hint; devices with identity keys, device added/removed pushes, join requests ([e2ee-devices.md](e2ee-devices.md)) | D7 | `E2eeTest`, `E2eeDevicesTest`, `examples/e2ee` (real MLS clients, a device joining and being removed; no plaintext in a DB dump) |
| Workspace agents | [Server-owned DM assistant with on-demand workspace search, separate highlights, independent external answers and summaries, approved personal agents](admin-console.md#workspace-agents), external runners, read-only MCP and REST tools, channel and DM permissions, optional main-timeline replies, participation, scheduled posts and follow-ups, bounded one-hop delegation, independent server switches | D8, D10 | `AgentTest`, `WorkspaceChatTest`, `WorkspaceBriefTest`, `ServerLlmTest`, runtime E2E |
| Bots and streaming | Bot accounts, streaming replies with Stop, THINKING/TOOL_USE, buttons/selects with verified actions, signed webhooks (SSRF guard) | D8 | `BotTest`, `examples/agent`, demo |
| Third-party apps | OAuth 2.0 install with PKCE, consent screen, per-workspace installation bots, uninstall/reinstall, app updates, webhook delivery log (7 days) | D8 | `OAuthTest`, `AdminTest`, `examples/oauth-app` |
| Marketplace | Manifests, signed self-registration, global/server/workspace catalogs, install policy, console screens ([marketplace.md](marketplace.md)) | D8, D9 | `MarketplaceTest`, a browser run with a fake app and index |
| Server administration | Users (search, paging, suspend, delete), workspaces, apps (list, suspend, delete), stats; account deletion by the owner (messages stay as "Deleted user") | D10 | `AdminTest` |
| Admin console | `/admin/` in the server image: server admins (stats, users, workspaces), workspace admins (members and scopes, invites, bots and webhook log, apps, rename/delete), and for every account the developer section (app registration, install-link builder, installations, webhook test and log, API reference from the built-in protos); strict CSP | D8, D9, D10 | `AdminTest`, browser runs of every screen, including a full install through the generated link and PKCE |
| Client guides | Platform-neutral [client-guide.md](client-guide.md); PWA, Android and iOS guides in their repositories (the iOS push decryption snippet passes the RFC 8291 vector) | | |
| Search | Messages of the caller's plain conversations: Korean, Japanese and Chinese by bigrams; English, German and other scripts by word prefix with accent folding, compound tails and dropped endings; messages and edits indexed asynchronously, deletes and redactions remove tokens synchronously, filters and paging, backfill, switchable (`ORBITS_SEARCH`) | D13 | `SearchTest`, `SearchTextTest`, EXPLAIN on 200k messages ([search.md](search.md)) |
| Outbox | Pushes, mail, webhooks and eligible notification decisions are jobs written in the event's transaction; at least once, with backoff, across restarts and nodes (`FOR UPDATE SKIP LOCKED` with a lease); fan-out into pushes is atomic | D12 | `OutboxTest`, all notification and webhook tests, load test |
| Languages | English, Korean, Japanese, German: console, consent and reset pages (browser language or picker), pushes and mail in the recipient's account language (`Me.locale`); one catalog for server and pages, checked for completeness | | `I18nTest`, `NotifierTest`, browser runs in each language |
| Security hardening | A replayed OAuth code revokes the token it issued; webhook and push hosts are resolved through a guard that drops private addresses for the connect itself (no DNS-rebinding window); no workspace loses its last admin while people remain (leave, removal, demotion, account deletion); the console shares the browser's session instead of signing in a new device each time; every notification trigger is queued in its own transaction | D8, D10, D12 | `SecurityTest`, `OAuthTest`, `NotifierTest` |
| API limits | Token buckets per account for WebSocket ops and REST | D11 | `ConversationTest` |
| Notifications | Push registration and settings, decisions for the whole catalogue, Web Push/UnifiedPush with RFC 8291 + VAPID (matches the RFC test vector), mail through SMTP or 11 mail APIs with fallback and customizable templates (verification, password reset, security notices, digest), push-gateway role for APNs/FCM | D12 | `NotificationTest`, `NotifierTest`, `WebPushCryptoTest`, `WebPushDeliveryTest`, `MailTest`, `MailProviderTest`, `MailTemplateTest`, `PushGatewayTest` |
| Self-hosting | One image + PostgreSQL + SeaweedFS via `scripts/setup.sh` (random secrets) and `docker compose up -d`; refuses default passwords; `/metrics`; backup and restore scripts; [operations.md](operations.md) | D2 | `scripts/test.sh`, `MetricsTest`, a wipe-and-restore run |
| CI and releases | GitHub Actions: buf lint, `buf breaking` on pull requests, the test suite; multi-arch images to GHCR (`edge` from main, versions and `latest` from tags) and GitHub releases from `CHANGELOG.md` | | [releasing.md](releasing.md) |
| Scale | ORB-28: 1,000 concurrent sockets, ~33 sends/s, six isolated runs; ACK and delivery P50 <100 ms, P99 still variable. Not a production capacity guarantee | D2 | `scripts/loadtest.sh`, [loadtest.md](loadtest.md) |

Tests: 119 tests (`./scripts/test.sh`) against real PostgreSQL and SeaweedFS.

## Next

1. An official public push gateway.
2. Channel moderation in the console.
3. Web demo with E2EE (ts-mls in the browser).
4. Tail latency under bursts: isolate DB wait and WAL sync, host pressure, GC and the co-located generator before scaling past the tested workload.
5. E2EE device lifecycle requested by the PWA: device list with identity keys, device added/removed pushes, join
   requests ([e2ee-devices.md](e2ee-devices.md)).

## Known limits

Marked in code as `shortcut:` with what would replace them.

| Where | Limit | Replace when |
|---|---|---|
| Rate limits, presence, webhook, stream and notification state (incl. the gateway's token caches) | In process, per node | Running more than one node (Postgres `LISTEN/NOTIFY` or a shared store, D2) |
| Webhooks | Targets are cached per node | Several nodes (reload targets per job) |
| Sync | One query per conversation cursor | Users in very many conversations make sync slow (LATERAL join) |
| Search | A query sorts all its matches: words found in most messages slow down as history grows (76 ms at 200k messages); no ranking | Tens of millions of messages (search newest partitions first) or relevance needs (external engine behind `Search`) |
| Members search | No index | Workspaces beyond a few thousand members (trigram index) |
| Unread counts | Counted per request from the read mark | Conversations with tens of thousands of unread events (counter column) |
| E2EE | Server membership and MLS membership are not reconciled by the server; the demo accepts any credential | Clients must commit removals and verify identities |
