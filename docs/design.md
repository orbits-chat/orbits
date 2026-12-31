# Design decisions

Status: draft, step 0. Each decision is numbered so code and PRs can cite it (`D3`).

## Goals

- Open-source, **self-hosting first** messaging backend.
- Slack-level features: DMs, groups, channels, threads, reactions, edits, attachments, read state, typing, presence.
- Per-channel end-to-end encryption.
- Bots and AI agents as first-class, real-time participants.
- Target: 10k concurrent connections on a single node.
- Clients: web, mobile, desktop.

## D1. Language and stack

Kotlin on JDK 21. Base package: `me.startupme.orbits`.

| Area | Choice |
|---|---|
| Server | Ktor (Netty engine) + WebSocket plugin, coroutines throughout |
| DB | pgjdbc + HikariCP, called on a bounded IO dispatcher |
| SQL | jOOQ (open-source edition, code generated from Flyway migrations) |
| Migrations | Flyway |
| Object storage | AWS SDK v2 S3 client (presigned URLs) |
| Protobuf | `protobuf-kotlin` |
| Build | Gradle (Kotlin DSL), Docker multi-stage |

jOOQ classes are generated from the Flyway SQL by jOOQ's DDL parser (simulated on H2), so the build needs no database. Limit: indexed columns must be types H2 can index (`varchar`, not `text`/`bytea`). Switch to generating from a real PostgreSQL if Postgres-only DDL is ever needed.

Not R2DBC: DB concurrency is capped by the pool size anyway, so a non-blocking driver buys little, and Flyway and the tooling are JDBC-based. If one is ever needed, prefer the Vert.x PG client.
No DI framework: plain constructor injection.

## D2. Deployment: one server + PostgreSQL + S3-compatible store

- A single `orbits` server (one JVM process, one image) runs gateway, API and core. It is a modular monolith with internal packages, not services.
- Required dependencies: PostgreSQL and an S3-compatible object store. Nothing else.
- Attachments go through the S3 API only (one code path). `docker-compose.yml` bundles a self-hosted S3-compatible server; AWS S3, R2, GCS (S3 mode) etc. work by changing the endpoint.
- SQL migrations ship inside the server and run on start.
- Bundled S3 store: SeaweedFS (Apache-2.0, actively maintained). Not MinIO: the community repo was archived in 2026 and ships source-only. The core uses only presigned PUT/GET, so any S3-compatible store can replace it.
- Fan-out goes through an in-process hub. Each broadcast shares serialized bytes per codec, but each socket gets a separate transport frame. `orbits_append_seconds` tracks DB entry wait, sequence update, post-numbering time to commit, and cumulative time through commit and publication (not client receipt).
- HA/multi-node (later, if needed): fan-out via Postgres `LISTEN/NOTIFY` behind the same hub interface. No NATS/Redis/Kafka until measured.
- We ship a `docker-compose.yml` (orbits + postgres + S3-compatible store).
- Builds run in Docker (multi-stage `Dockerfile`); a local JDK/Gradle is optional.

## D3. Wire protocol

- Protobuf over WebSocket, binary frames. Schema lives in `proto/`.
- JSON mode (protobuf canonical JSON) is available via the `orbits.v1.json` WS subprotocol, for debugging and quick integrations.
- One WS frame carries one `ClientFrame` or `ServerFrame`.
- Requests carry a client-chosen `req_id`. The response echoes it. Server pushes use `req_id = 0`. A request with `req_id = 0` is fire-and-forget: no response, not even an error (used for typing and stream deltas).
- The first frame must be `Auth`. The server replies with `Ready` or closes.
- REST (`/v1/...`) is used for login, accounts, uploads and bots. It uses the same protobuf messages (protobuf or JSON body). `POST /v1/rpc` runs any WebSocket op over HTTP except those that need a live connection (presence subscription, streaming).
- Versioning: the proto package is `orbits.v1`. Fields are only ever added. A breaking change means `v2`.

## D4. Timeline model: everything persistent is an Event with a per-conversation `seq`

- The server assigns a strictly increasing `seq` per conversation. `seq` is the order, the cursor and the sync key.
- Messages, edits, deletes, reactions, membership changes and agent actions are all `Event`s.
- Edits, deletes and reactions reference their target by its `seq`.
- Idempotency: clients send `client_msg_id` (random uint64). The server dedups on `(device_id, client_msg_id)` and returns the original result on retry.
- Delivery is at-least-once with dedup. On reconnect the client sends `Sync{conversation_id, last_seq}` and receives the gap.
- Live pushes are sent after commit and may arrive out of `seq` order; the sender's own devices get them too. A client that sees a gap sends `Sync`. A client that cannot keep up (outbound buffer full) is disconnected and syncs on reconnect.
- IDs are int64 (Postgres identity), so small values encode as short varints. Timestamps are unix milliseconds.

## D5. Ephemeral signals are never stored

- Typing, presence and agent "thinking" are ephemeral: fanned out to currently connected members only.
- Typing goes to the conversation's other members. The server drops a device's repeats within 2.5s per conversation; clients expire it after 6s.
- Presence is **subscription-based**: a connection subscribes to up to 500 users who share a workspace with it and gets their changes. A connect does not broadcast to a whole 10k-member workspace. Status: OFFLINE without sessions, ONLINE if any session is active, otherwise AWAY.
- Ordinary `MarkRead` requests share a bounded in-memory queue (1,024 slots). One worker collects up to 128 requests after a 100 ms window, advances the highest requested position per user and conversation subject to membership and the conversation tail, and computes badges once per affected user. A socket can send messages while its read waits; subsequent non-send operations wait for the read. Only committed advances generate receipts. A crash can lose pending, unacknowledged marks; sending the same position again is safe. Thread reads remain separate.
- **Read state** is one watermark per (user, conversation): `last_read_seq`. It is stored, but as a single row per (user, conversation), never per message. Read receipts (other members' watermarks, as `ReadState` pushes and `Conversation.member_last_read_seq`) exist only in conversations with fewer than 50 members; the reader's own devices always get them. Broadcasting in a big channel is O(members²): the load test measured 3.1M pushes in 30s for one 1,000-member channel.

## D6. Attachments are uploaded out of band

- `POST /v1/uploads` returns an upload id and a presigned S3 PUT URL. The client PUTs the bytes directly to the store, then references the upload id in a message. Downloads use short-lived presigned GET URLs.
- No binary goes over the WS.
- Image and video metadata (size, duration, blurhash, thumbnail upload id) is supplied by the client inside the message content.
- The server never transcodes. That keeps the server simple and works the same for E2EE.
- Before accepting a message, the server checks with a HEAD that each upload is complete. It overwrites name/mime/size from its own record. An upload binds to the first conversation it is sent to; members of that conversation can then get download URLs.
- Deleting a message (plain conversations) wipes it and its edits (`Redacted`) and deletes its files.

## D7. E2EE: per-channel, MLS (RFC 9420), server is an opaque Delivery Service

Status: implemented (server). Demo with two real MLS clients (ts-mls): [examples/e2ee](../examples/e2ee).

- `Conversation.e2ee` is set at creation and **cannot be changed**. Toggling it would leave mixed history and create downgrade attacks.
- E2EE conversations store `Ciphertext{epoch, mls_message}` in place of `Plain`. The decrypted bytes are a serialized `Plain`, so **the same schema is used inside and outside encryption** and every feature (edits, reactions, threads, attachments, agent blocks) works in both modes.
- The server does not link an MLS library. Its job:
  - store and hand out KeyPackages per signed-in device, one per claim, then a reusable last-resort one; only to users who share a workspace with the claimer;
  - accept exactly one Commit per (conversation, epoch). The first one wins; others get `EPOCH_CONFLICT` and the client retries on the new epoch. Commits are timeline events, so members apply them in `seq` order;
  - keep each Welcome in the addressed device's mailbox (devices of conversation members only), push it live and after every Auth until the device acknowledges it;
  - store and fan out ciphertexts, accepting only the conversation's current epoch so nobody sends what members who moved on cannot decrypt;
  - `Redact`: wipe the sender's stored ciphertext and delete its uploads. Moderators use `Redact` with a visible reason when workspace/server policy allows it. Encrypted attachments are bound through `Send.upload_ids`, the only attachment metadata the server sees;
  - relay agent streams as one MLS ciphertext per delta.
- Attachments in E2EE channels: the client encrypts the file with a random key (AES-256-GCM). The key and real metadata travel inside the encrypted `Plain`. The server sees an opaque blob.
- **What the server can still see (accepted leak)**: membership, sender, timestamps, sizes, typing, presence, read watermarks, and one bit per event: whether the sender marked it as a top-level message (`Send.counts_as_unread`), which keeps unread counts exact without decrypting. Mention targets are not revealed.
- **What does not work in E2EE channels**: server-side search, server-side link previews, and bots/agents that are not MLS members.
- Devices are first-class (`device_id` in `Auth`), because MLS members are devices.
- Not enforced by the server (it cannot read MLS): that MLS group membership matches conversation membership. Clients must commit removals when a member leaves or a device is revoked, and must verify credentials (the demo's `unsafeTestingAuthenticationService` accepts anything).
- Client-side MLS is a client SDK concern. The suggested route is OpenMLS (Rust): WASM for web, native bindings for mobile/desktop. It is out of scope for this repo.

## D8. Bots and AI agents are ordinary clients

Status: implemented. Example agent: [examples/agent](../examples/agent).


- A bot is a user with `is_bot = true` that belongs to one workspace, created by its admins. It authenticates with a bot token (a session that never idles out) on the same WS, REST, or `POST /v1/rpc`, and/or receives events by webhook (HMAC-signed, private addresses refused unless `ORBITS_WEBHOOK_ALLOW_PRIVATE`).
- Agent-specific protocol:
  - streaming replies: `StreamStart` → `StreamDelta`* → `StreamEnd`. Deltas are ephemeral; only `StreamEnd` creates a persisted `MessagePosted` (tagged with `stream_id`). Clients that join mid-stream just see the final message. A stream belongs to its WebSocket and dies with it (or after 5 idle minutes); members then get `StreamCancel` with `user_id = 0`.
  - `StreamCancel`: a user stops generation.
  - `Typing.kind`: `THINKING`, `TOOL_USE` as well as `TYPING`.
  - interactive `Block`s (buttons, selects) in message content, bots only. A click produces an `ActionInvoked` timeline event, delivered like any other event, so it is encrypted in E2EE channels. The server accepts only actions the message (after its latest edit) offers; bots edit the message to change its blocks.
- In E2EE channels an agent must join the MLS group as a device. Its membership is visible to everyone. Stream deltas are encrypted too (`StreamDelta.ciphertext`).
- Third-party apps: OAuth 2.0 authorization code with optional PKCE (S256), see `app.proto`. Any account registers an app (exact-match redirect URIs, https or localhost; requested workspace scopes). A workspace admin approves on the server's consent screen `/oauth/authorize` (never framed); the app exchanges the single-use, 10-minute code at `/oauth/token` (RFC 6749 form body, client secret or Basic). Installing creates the app's bot in that workspace; the access token is that bot's token. Reinstalling keeps the bot and replaces scopes and token; uninstalling or deleting the app revokes it. Example: [examples/oauth-app](../examples/oauth-app).
- MCP and A2A are possible later as adapters on top of this API. They are not part of the core protocol.

## D9. Extension services

Add-on features (workflows, integrations, AI agents, ...) may be built as separate services, typically Kotlin + Spring MVC on virtual threads. The core stays a single server.

- **Public API only.** Extension services use the same WS events, REST and webhooks as third-party apps. They never read or write the core database. They are first-party third-party apps.
- **Optional.** The core alone is a complete messenger. Extensions are switched on separately (e.g. compose profiles).
- **Own their data.** A service that needs derived data (e.g. a search index) builds it from events into its own store.
- **E2EE applies.** Extensions cannot read E2EE channels unless they join the MLS group as a member (D7).
- **Shared schema.** Extensions consume the `proto/` module from the same Gradle build.
- Consequence for the core: service accounts, scopes and webhooks (step 4) must be complete and stable, since they are the only integration surface.
- No external event bus (Kafka etc.) until measured; WS subscription and webhooks suffice.
- Exception to the deployment, not to the rule: the **admin console** ships inside the server image at `/admin`
  (static files, public API only), so it always matches the API version and self-hosters get it without deploying
  anything ([admin-console.md](admin-console.md)).

## D10. Accounts, workspaces and scopes

Status: implemented, except mail (verification, reset by mail) and SSO.

**Accounts are global, workspaces are many** (Discord-style, not Slack's account-per-workspace).

- One account per person per server: `handle` (unique per server), `email` (unique, required), password and/or SSO identities. Public signup without an explicit handle assigns a random adjective, animal and four digits (e.g. `brilliant_numbat_2345`), independent of the email and display name.
- A server hosts many workspaces. A user joins workspaces as a workspace member.
- Per-workspace profiles are **core** (revised: first planned as an extension service, but mentions depend on them). Each membership has a profile: display name, title, avatar. An empty profile name falls back to the account's global `display_name`. Profile changes are pushed (`ProfileUpdated`) to the workspace.
- Mentions are pinned to user ids with a UTF-8 byte range (`Mention`), so renames and duplicate names do not break them. Clients find whom to mention with the member search, which matches the start of the handle or the start of any word of the profile name or global name (`@kim` finds "Minji Kim"). The server checks that mentioned users belong to the workspace.
- Avatars are uploads marked as avatars: readable by everyone who shares a workspace with the owner, never attachable to messages.
- Conversations belong to exactly one workspace. Everyone in a conversation must be a member of that workspace. DMs are per workspace.
- One WebSocket per account covers every workspace. Events already carry `conversation_id`, and `Conversation` gains `workspace_id`.

**Email**

- Required at signup, stored lowercased, unique.
- If SMTP is configured: verification mail, and password reset by mail.
- Without SMTP: the email stays unverified and a server admin resets passwords. Self-hosting still works without a mail server.
- An email is shown only to its owner and to admins, never to other members.
- SSO account linking (later) only ever matches **verified** emails, so a fake email cannot take over an account.

**Scopes: what an account may do**

- Scopes are plain strings, granted explicitly. Roles are only presets that expand into scopes, so a single scope can be granted or revoked on its own.
- Two levels:
  - **server scopes**, held by the account: `server:admin`, which manages users, workspaces and server settings and implies every other scope.
  - **workspace scopes**, held per workspace membership: `workspace:admin`, `members:invite`, `members:remove`, `channels:create`, `channels:manage`, `messages:moderate`.
- Presets:
  - `member` = `channels:create`
  - `admin` = all workspace scopes
- The first account on a server gets `server:admin`. A workspace's creator gets `workspace:admin` in it.
- Bots and apps (D8, D9) use the same scope strings. A token never carries more than its owner was granted.
- Every operation states the scope it needs and is checked in one place.

**Joining**

- New accounts: the first signup is always allowed. After that, signup needs an invite, unless the server allows open signup.
- Workspaces: a member with `members:invite` creates invite links (expiry, max uses). Accepting one makes you a workspace member; an existing account just joins.
- Creating workspaces: `server:admin` only by default. A server setting can allow every account to create workspaces.

**SSO (later)**: OIDC only. An `identities(provider, subject, user_id)` table plus `/v1/auth/oidc/{provider}/start` and `/callback`. It ends in the same session issuing as password login. SAML through an OIDC bridge such as Keycloak.

## D11. Conversation lifecycle and API limits

- Membership changes (add, join, leave, remove) are timeline events (`Membership`, with the actor) so history shows them; the affected user gets `ConversationRemoved` when they lose access.
- GROUP is invite-only and serves as a private channel (a named GROUP may start with only its creator); CHANNEL is public within its workspace (browse with `ListChannels`, `JoinChannel`), except E2EE channels, which members add people to through MLS.
- Rename and archive: any member of a GROUP, `channels:manage` for a CHANNEL; topic: any member. Archived conversations refuse new events. Delete (`channels:manage`) removes events and files.
- Threads are indexed for plain conversations (`GetThread`); `GetHistory.around_seq` jumps to a message.
- `ListConversations` is the sidebar: optionally one workspace, most recently active first (`last_activity_at`, bumped by every event), keyset-paged. For the caller it adds `unread_count` (others' top-level messages after the read mark; in E2EE conversations the sender's `counts_as_unread` hint decides) and `last_message` for previews. Deleted messages stop counting and drop out of previews. The reader's own devices get the remaining `unread_count` in their `ReadState` push, so reading on one device fixes the badge on the others; `ConversationUpdated` stays viewer-independent (it is not what changes unread counts, and personalizing it would cost one count per member).
- Only conversations of up to 50 members carry `member_ids` (peer receipts require fewer than 50), in lists and in `ConversationUpdated` pushes; bigger ones page members with `ListConversationMembers`. The 1,000-user load test's connect p99 went from 636 to 410 ms with this.
- Every account (people and bots) has token-bucket limits: 10 writes/s (burst 30), 50 ephemeral ops/s (typing, deltas, read marks), 30 other calls/s including REST. Per node for now.

## D12. Notifications

Designed in [notifications.md](notifications.md): the catalogue (messages, agents, conversations, security, silent sync, email), suppression while active, per-user settings including the badge meaning, content-free pushes for E2EE and previews for plain conversations, every payload encrypted to the device (RFC 8291), Web Push/UnifiedPush/SMTP first, APNs/FCM through a `push-gateway` role of the same binary.

## D13. Search lives in core, on PostgreSQL

Designed in [search.md](search.md). Search needs core's membership for access checks and must not lag behind
deletes, so it runs in core (not as a D9 extension). New messages and edits are indexed after commit;
deletes and redactions remove tokens in the event transaction. CJK text is indexed as
bigrams and other scripts as words (accent-folded, compound tails, query endings dropped for English and German), as
tokens made by the server, so no locale or extension is involved. It can be
switched off (`ORBITS_SEARCH=false`) and backfills when switched on. E2EE conversations are never indexed.

## Build order

0. **(done)** This document + `proto/`.
1. **(done)** Core: auth, conversations, send/ack/sync over WS, Postgres, in-process hub. Integration tests + a load test with 10k connections (results: [loadtest.md](loadtest.md)).
1.5. **(done, except SMTP mail)** Accounts (D10): session lifetime (logout, device list/revoke, expiry), login rate limit, email, workspaces, scopes, invites.
2. **(done)** Messenger features: uploads, reactions, edits/deletes, threads, read state, typing, presence. Plus: X-Forwarded-For opt-in, demo toggle, hourly cleanup of idle sessions and expired invites.
3. **(done, server side)** E2EE delivery service: devices, KeyPackages, commit ordering, welcome delivery.
4. **(done)** Bot/agent/extension surface (incl. OAuth app install): bot and service accounts with scopes, streaming, blocks/actions, webhooks, REST bot API (D8, D9).
4.5. **(done)** Public API P0: conversation management, public channels, per-workspace profiles and mention search, threads, jump-to-message, API rate limits (D10, D11).
4.6. P1 notifications: see the build order in [notifications.md](notifications.md).
5. Hardening: rate limits, metrics, backups doc, optional multi-node via LISTEN/NOTIFY.
