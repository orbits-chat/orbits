# Changelog

All notable changes. Versions follow [Semantic Versioning](https://semver.org); how releases are made and what an
upgrade may change: [docs/releasing.md](docs/releasing.md).

## [Unreleased]

## [0.8.0] - 2026-12-25

- Message style (ORB-50): `SetMessageStyle{conversation_id, style}` stores each member's own `MessageStyle` (`LIST` or
  `BUBBLES`; unspecified = the client's default) for a conversation. It comes back as the viewer field
  `Conversation.message_style`, and all of the member's devices get `MessageStyleChanged`; other members are not
  affected. Flyway V30 adds `members.message_style`.

## [0.7.0] - 2026-12-24

- Thread read state: `MarkRead.thread_root_seq` reads one thread without moving the conversation's read mark.
  Mentions in a read thread leave `mention_count` and the badge, the reader's devices get `ThreadReadState`, other
  devices a silent `READ` push naming the thread, and delayed thread-reply pushes already read are dropped.
- The badge is available from `GET /v1/notifications/badge` and in `ReadState.badge` for the reader's own devices.
- Private channels: a named `GROUP` may be created with only its creator and invite members later. Groups stay
  unlisted, unjoinable and readable only by members.
- Self chat: a `GROUP` created with neither a name nor members is the caller's own chat (`Conversation.self_chat`),
  one per workspace and e2ee setting; it takes no members or name.
- `NotificationLevel.DMS_ONLY` as a workspace default: DMs and groups notify, channels never. Clients offer it with
  all messages, mentions and DMs, and mute as a preset when joining a workspace.
- Flyway V29 adds `thread_reads`. Older clients keep working; they just do not send thread reads.

## [0.6.1] - 2026-12-21

- The workspace app catalog marks installed apps and offers an Open app settings button for apps that declare a
  `settings_url` in their manifest. Refresh previously registered manifests to expose the button without reinstalling.
- App consent can optionally add the bot to an active, unencrypted channel the approving admin has joined. The bot
  can read existing messages in that channel.
- Flyway V27 and V28 store the selected channel and single-use settings codes. Back up the database before upgrading.

## [0.6.0] - 2026-12-21

- "Send feedback": `POST /v1/feedback` (auth.proto `SendFeedback`) keeps feedback with its signed-in sender and relays
  it through the outbox to `ORBITS_FEEDBACK_URL` with `ORBITS_FEEDBACK_TOKEN`. Off unless configured; `Me.feedback_enabled`
  tells clients. Five per account at once, then one a minute.
- Flyway V26 adds the `feedback` table.

## [0.5.1] - 2026-12-21

- Mentioning a bot (an installed app) in a channel or group it is not in adds it to the conversation before the
  message is stored, so the bot sees the mention. Before, such mentions were silently lost and apps looked broken.
  Not in DMs or E2EE conversations; bots mentioning bots add nobody.

## [0.5.0] - 2026-12-21

- The admin console can mark the server as public, independently of sign-up and workspace visibility. It defaults off.
- On a public server, users can personally block people they share a workspace with. Either direction of a block
  disables new one-to-one DMs and posting to existing DMs, including E2EE. Pushes from blocked senders are skipped.
  Shared conversation history is retained; conforming clients hide blocked senders locally. Users can list or remove
  existing blocks even if the server stops being public.
- Flyway V25 adds server policy and personal block storage. Back up the database before upgrading.

## [0.4.0] - 2026-12-19

- Encrypted message alerts can authorize clients to show a recent preview already opened on that device.
  The server sends only permission, never MLS message content. Server-wide or recipient preview settings still apply,
  including preferences changed while a push is queued. Clients without this feature keep their existing behavior.
- No database migration or push credential changes are required.

## [0.3.0] - 2026-12-18

- FCM message alerts no longer wait or rely on online presence alone; already-read messages are still dropped.
- Encrypted push previews carry separate workspace, conversation and sender names for clients that can display them.
  One-to-one plaintext DMs can offer a quick reply and a locally cached avatar; channel and group alerts do not.
  Plaintext thread alerts include a thread target. Older clients and content-free delivery still work.
- `/health` keeps its `ok` body and also reports the serving version in `X-Orbits-Version` for rollout checks.
- No database migration or push credential changes are required.

## [0.2.1] - 2026-12-18

- Push gateways can relay iOS alerts and silent updates through FCM while preserving Android data messages, including
  when both apps share one app ID and Firebase project. Duplicate gateway entries now fail at startup instead of
  silently overwriting each other.
- iOS FCM is opt-in per bundle via `ORBITS_IOS_FCM_APPS` on the core and `fcmApns` on the gateway. Existing direct APNs
  and Android-only FCM configurations need no changes. No database migration is required.

## [0.2.0] - 2026-12-18

Server and web now share the 0.2.0 version.

- Link previews read pages up to `</head>` (max 2 MiB) and send a User-Agent, so YouTube and similar sites preview.
  No database migration is required.

## [0.1.7] - 2026-12-18

- The admin console creates and edits workspaces with all their settings: description, photo, directory listing and
  who can join, so server admins can create public workspaces there. The server's workspace list shows which
  workspaces are listed and open to join (`AdminWorkspace.listed`, `open_join`). No database migration is required.

## [0.1.6] - 2026-12-18

- Added `ORBITS_TRUSTED_HOSTS`: hostnames the server reaches even when they resolve to private addresses (split DNS),
  such as the host of your apps. Other private destinations stay blocked. No database migration is required.

## [0.1.5] - 2026-12-18

- Added `#channel` mentions for joined channels. These links do not notify members, unlike `@channel`.
- Added title and thumbnail previews for public HTTP(S) URLs in non-encrypted conversations. The server blocks
  private destinations and does not accept preview requests for encrypted conversations.
- No database migration is required.

## [0.1.4] - 2026-12-17

- Workspace administrators can set a description, avatar, directory visibility and join policy at creation or later.
- Signed-in users can search listed workspaces and join without an invite when the workspace permits it. Existing
  workspaces remain unlisted and invite-only. Non-members see only directory metadata, not workspace contents.
- Migration V24 adds workspace directory settings. Deploy the server before the updated web client.

## [0.1.2] - 2026-12-17

- Administrator scopes no longer allow silent deletion of another author’s message. Moderator removal requires an
  enabled server/workspace policy and a reason visible in the conversation. Workspace opt-in is off by default.
  Clients should use `Redact` with `moderation_reason`, not `Send.plain.delete`, for moderator removal.
- Migration V23 adds the workspace moderation setting. Update the server and web client together.

## [0.1.1] - 2026-12-16

- Workspace admins and other members with `members:invite` can email workspace invitations through the configured
  mail provider. Link-only invites still work without mail configuration.
- `GET /v1/me` exposes `open_workspace_creation` so clients can show workspace creation when the server allows it.
  The default remains server-admin only.
- No database migration or configuration change is required to upgrade.

## [0.1.0] - 2026-12-16

The first public release of orbits.

### Marketplace
- App manifests, apps registering themselves on any server with a signed `POST /oauth/register`, catalogs at three
  levels (global index, server, workspace) and `ORBITS_APP_POLICY`; console: Server › Apps › Marketplace and a
  workspace's available apps.
- Reject reused signed app registration requests without rotating the existing client secret.
- Compose profile `apps`: the first-party apps ([orbits-apps](https://github.com/orbits-chat/orbits-apps)) next to
  the server, offered with `ORBITS_SERVER_APPS`.

### Examples
- `examples/llm-bridge`: an OAuth app that adds any OpenAI-compatible model (OpenAI, Claude, OpenRouter, Ollama,
  vLLM) to workspaces as a streaming agent with Stop, thread replies and conversation context.

### Messaging
- Timeline with per-conversation `seq`, idempotent sends, sync after reconnect, history, jump to a message, threads.
- DMs (one per pair), groups, public channels (browse, join), rename, topic, archive, delete, membership events.
- Edits, deletes, reactions, mentions pinned to user ids, typing, subscription-based presence, read state and read
  receipts (up to 50 members), unread and mention counts, sidebar list.
- Attachments through presigned S3 URLs (SeaweedFS bundled), server-owned metadata.
- Search in core: Korean, Japanese and Chinese by bigrams; English, German and other scripts by word prefix with
  accent folding, compound tails and dropped endings. Switchable, backfills.

### Encryption
- Per-conversation end-to-end encryption with MLS (RFC 9420): the server is the delivery service (KeyPackages, one
  commit per epoch, Welcome mailbox, ciphertext, redaction, encrypted attachments and agent streams).
- E2EE devices: identity keys, `ListUserDevices`, `DeviceAdded` / `DeviceRemoved` pushes, join requests.

### Bots, agents, apps
- Bot accounts, streaming replies with Stop, THINKING/TOOL_USE, buttons and selects, signed webhooks.
- OAuth 2.0 app installation with PKCE and a consent screen; app updates, installations, webhook test and log.

### Accounts and administration
- Global accounts, many workspaces per server, server and workspace scopes, invites, per-workspace profiles.
- Email verification, password reset, security notices, digest; SMTP or 11 mail APIs with a fallback provider.
- Admin console at `/admin/` for server and workspace admins, with a developer section and API reference.
- Server administration: users (suspend, delete), workspaces, apps (suspend, delete), stats; account deletion.

### Notifications
- Web Push and UnifiedPush with RFC 8291 encryption and VAPID; APNs and FCM through the `push-gateway` role.
- Per-user settings (levels, do-not-disturb, pause, badge mode, previews); message pushes wait and are dropped if
  read meanwhile.
- Outbox: pushes, mail, webhooks and notification decisions are written in the transaction that causes them and
  delivered at least once with retries.

### Licensing
- The server is AGPL-3.0-only; the protocol (`proto/`) and the examples are Apache-2.0. Contributions need the
  [CLA](CLA.md). `/source` points users at the running code (`ORBITS_SOURCE_URL`).

### Operations
- One image + PostgreSQL + S3-compatible store; `scripts/setup.sh` generates secrets; refuses default passwords.
- `/metrics` for Prometheus, backup and restore scripts, load test (10,000 connections on one node).
- Languages: English, Korean, Japanese, German for the console, pages, pushes and mail.
