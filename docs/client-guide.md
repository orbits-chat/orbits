# Client guide

For people building orbits clients (web/PWA, Android, iOS, desktop). It describes what every client has to do,
whatever the platform. The protocol itself is the `.proto` files in [`proto/orbits/v1`](../proto/orbits/v1); the header
comment of each file lists its REST routes and rules. Design reasons are in [design.md](design.md) (cited as D1-D12).
The official web/desktop, Android and iOS clients
live in their own repositories, each with a platform guide that builds on this one. The admin console is in this
repository (`/admin`, [admin-console.md](admin-console.md)).

A working reference for most of this is the protocol demo page,
[`server/src/main/resources/demo/index.html`](../server/src/main/resources/demo/index.html) (`ORBITS_DEMO=true`,
then `/demo/`). For E2EE see [`examples/e2ee`](../examples/e2ee); for agents, [`examples/agent`](../examples/agent).

## 1. Schema and code generation

- Generate code from `proto/orbits/v1/*.proto` with the platform's protobuf library (section 1 of each platform
  guide). Pin the schema to a server release: copy `proto/` at a tag, or use a git submodule. Do not hand-write
  message classes.
- **Compatibility rules (D3):** fields are only ever added within `orbits.v1`. Clients must ignore unknown fields,
  tolerate unknown enum values (treat them as "unspecified" and skip what they cannot show), and skip unknown `oneof`
  cases (an `Event` body or a `ServerFrame` you do not know is not an error). A breaking change would be `orbits.v2`.
- `protocol_version` in `Auth` is `1`.

## 2. Transports

| Transport | Use | Encoding |
|---|---|---|
| WebSocket `wss://<host>/v1/ws` | Everything live: messages, sync, typing, presence, E2EE | Binary frames carrying one `ClientFrame`/`ServerFrame` each. With subprotocol `orbits.v1.json`: text frames in protobuf JSON |
| REST `https://<host>/v1/...` | Accounts, workspaces, members, uploads, push registration, settings | Body and response are the proto messages: `application/x-protobuf`, or JSON when the request's `Content-Type` or `Accept` is `application/json` |
| `POST /v1/rpc` | Any WebSocket op over HTTP (body `ClientFrame`, answer `ServerFrame`), except presence subscriptions and streaming | as REST |

Use **binary protobuf** in production clients. JSON is there for debugging, scripts and the admin console. If you use
JSON, these are the protobuf JSON rules:

- Field names are lowerCamelCase (`conversationId`). The server accepts snake_case too.
- `int64`/`uint64` are **strings** (`"seq": "42"`). Never parse them into JS numbers that cannot hold 64 bits.
- Enums are names (`"kind": "CHANNEL"`). `bytes` are base64.
- **Fields with default values are left out**: a missing number is 0, a missing bool is false, a missing list is
  empty.

REST errors come back as `Error` (code and message) with HTTP 400/401/403/404/409/429/500. On the WebSocket the
response is a `ServerFrame` with `error`.

The REST route lists live in the header comments of `auth.proto` (accounts, workspaces, members, uploads, bots),
`notify.proto` (push, settings), `admin.proto`, `app.proto` and `bot.proto`.

## 3. Accounts, sessions, devices

- `POST /v1/auth/signup` or `/v1/auth/login` returns `AuthResult{token, user, device_id}`. **Each login creates a
  device.** Store the token and device id in the platform's secure storage, and reuse them on every launch. Logging in
  again on every start would create a device each time and send the user a "new sign-in" notice (D1).
- Signup needs an invite code unless the server allows open signup. The very first account becomes server admin.
- On the official server use the hosted signup page, including for invites. Only after an explicit choice does it send `acceptedAgreement: "terms:v1,acceptable-use:v1"`. The server records this version pair at account creation (`users.created_at`); existing accounts, login and joining workspaces never require it. Independent servers ignore the field.
  Email is required; with mail configured the server sends a verification link (`Me.email_verified`).
- Send the token as `Authorization: Bearer <token>` on REST, and in `Auth{token, protocol_version: 1}` as the first
  WebSocket frame. The token decides the device; `Ready.device_id` confirms which one (`Auth.device_id` may be 0).
- A session stops working after 30 days unused (the server's `ORBITS_SESSION_IDLE_DAYS`), on logout, when the password
  changes or is reset (other devices), when the device is removed (`DELETE /v1/devices/{id}`), or when the account is
  suspended or deleted. Then every call answers `UNAUTHENTICATED` / HTTP 401. **Drop the local session and show
  sign-in.** Do not retry.
- `POST /v1/auth/logout` revokes this device and its push registration. Wipe local data on logout, or at least the
  token and keys.
- `GET /v1/me` returns the user, email and server scopes. `GET /v1/workspaces` returns the workspaces with **your
  scopes in each**. Use the scopes to show or hide actions; the server enforces them anyway (D10).
- Show **Create workspace** below the workspace list (and when the list is empty) if `Me.open_workspace_creation`
  is true or `Me.scopes` includes `server:admin`. Submit `POST /v1/workspaces` with `CreateWorkspace`, then refresh
  the list and select the new workspace. An absent creation flag means false. The creator can opt in to listing and
  open participation, and add a description (up to 500 UTF-8 bytes) and a small JPEG avatar. A workspace admin can
  later change these fields via `PUT /v1/workspaces/{id}`.
- Signed-in users can browse `GET /v1/workspaces/discover?query=&after_id=`, starting at `after_id=0` and using
  `next_after_id` for more results. It exposes only the name, description, avatar, ID, and join policy of listed
  workspaces, not their member or channel lists. For a listed workspace that allows open participation, use
  `POST /v1/workspaces/{id}/join`; all other workspaces require an invite. Unlisting a workspace disables open
  participation without removing any members.
- To remove someone else's message, send `Redact` with a non-blank `moderation_reason` (up to 240 characters).
  The conversation member must hold `messages:moderate` (directly or by admin role) and the workspace's effective
  `moderator_deletion_enabled` must be true. The reason is visible to all conversation members, including in E2EE.
- Password reset by mail: `POST /v1/auth/password-reset` always answers Ok. The link opens the server's own
  `/reset-password` page, so clients need no screen for it.
- Account deletion: `DELETE /v1/me` with the password (`DeleteAccount`).
- Language: send the app's UI language as `SignupRequest.locale` and with `PUT /v1/me {locale}` when the user changes
  it (`en`, `ko`, `ja`, `de`). Pushes and mail then arrive in that language ([i18n.md](i18n.md)).

### Personal blocks

- `Me.public_server` allows adding personal blocks. `GET /v1/me/blocks` lists only your blocked users.
  `PUT /v1/me/blocks/{user_id}` adds a user from a shared workspace (no body); `DELETE` removes a block. Both return
  `BlockedUsers`. Existing blocks stay effective, listable and removable if the server is switched to private.
- A block in either direction makes new and existing one-to-one DMs unavailable for posting. Existing history is
  retained. Shared channels and groups are unchanged server-side; don't render messages, previews or search hits
  from blocked senders in these conversations. Keep processing their timeline events and MLS state normally and
  keep a content-free placeholder for a hidden root when it anchors visible replies.

## 4. The WebSocket connection

```
connect wss://host/v1/ws           (binary; or subprotocol "orbits.v1.json")
→ ClientFrame{req_id: 1, auth: {token, protocol_version: 1}}
← ServerFrame{req_id: 1, ready: {user, device_id, server_time}}     or the socket closes with 1008
→ Sync / ListConversations / SubscribePresence / ...                (section 6)
← pushes with req_id 0, responses with your req_id
```

- **One socket per account** covers every workspace (D10). Events carry `conversation_id`, conversations carry
  `workspace_id`.
- `Ready.server_time` is the server clock in unix ms. Keep the offset to show times and expire typing correctly.
- The server sends WebSocket pings every 30 s and drops a connection silent for 60 s. Clients may also send the
  `Ping` op as an app-level check (answered with `Pong`), e.g. when the network changes.
- **Close codes:**

  | Code | Reason text | What to do |
  |---|---|---|
  | 1008 (policy) | `unauthenticated`, `session revoked`, `password reset`, `account suspended`, `account deleted` | The session is gone: back to sign-in, no reconnect |
  | 1013 (try again later) | `client too slow` | Your outbound queue overflowed. Reconnect and sync |
  | anything else, or network loss | | Reconnect with backoff |

- **Reconnect** with exponential backoff and jitter (e.g. 0.5 s doubling to 30 s, ±30 %), reset after a healthy
  minute. Reconnect at once when the network comes back or the app returns to the foreground.
- **Mobile:** do not hold the socket in the background. Close it after the app leaves the foreground (iOS gives you
  seconds anyway), and let push notifications cover the gap (section 12). Reconnect and sync on return.

## 5. Requests and responses

- `req_id` is chosen by the client, unique per connection (a counter). The response echoes it. Keep a map of pending
  requests with a timeout (e.g. 15 s). When the socket drops, fail them all, and retry the ones that are safe to retry
  (section 8).
- `req_id = 0` is fire-and-forget: no response, not even an error. Use it for `Typing`, `StreamDelta` and, if you like,
  `MarkRead`.
- Pushes always have `req_id = 0`. A response you no longer wait for (timed out) can be ignored.
- Error codes:

  | Code | Meaning | Client behaviour |
  |---|---|---|
  | `UNAUTHENTICATED` | Session invalid | Sign-in screen |
  | `FORBIDDEN` | Missing scope | Explain; refresh scopes (`GET /v1/workspaces`) |
  | `NOT_FOUND` | Gone, or you lost access | Drop it from local state |
  | `INVALID` | Bad input; `message` says what | Show the message; do not retry unchanged |
  | `RATE_LIMITED` | Token bucket empty (section 16) | Back off (1-2 s) and retry |
  | `EPOCH_CONFLICT` | E2EE: another commit won | Apply the winning commit, retry (section 13) |
  | `INTERNAL` | Server bug | Retry later; report |

## 6. Local state and startup

Keep a local database (SQLite/Room/Core Data/IndexedDB). Minimum per account:

- workspaces (with your scopes), and for each workspace the members you have seen (user, profile);
- conversations (`Conversation` from `ListConversations`, including your `last_read_seq`, `unread_count`,
  `mention_count`);
- events per conversation keyed by `(conversation_id, seq)`, and per conversation the **highest seq you hold without
  gaps** (the sync cursor);
- an outbox of unsent messages (section 8).

Startup and every reconnect:

1. Connect and `Auth` (section 4).
2. `GET /v1/workspaces` (REST) when the app starts, and again after `WorkspaceMemberJoined`, `WorkspaceRemoved` or a
   scopes-changed push affecting you.
3. `ListConversations{workspace_id: 0}`: conversations ordered by latest activity. Page with `next_cursor` until you
   reach conversations whose `last_seq` equals what you already hold. Their unread counts and `last_message` previews
   are the sidebar.
4. `Sync` with a cursor `{conversation_id, last_seq}` for each conversation that moved (`Conversation.last_seq` greater
   than your cursor), or for every cached one. The answer is `Events`, possibly in several frames. If `has_more` is
   set, send `Sync` again with the new cursors. If a conversation is far behind (hundreds of events), skip the
   middle: load the newest page with `GetHistory{before_seq: 0}` and remember the hole, then fill it with
   `GetHistory{before_seq}` when the user scrolls up.
5. Send outbox entries (section 8), `SubscribePresence` for the visible users, `SetPresence`.

**Live events** arrive as `ServerFrame.events` with `req_id 0`, possibly out of `seq` order (D4), and include your own
messages from your other devices and this one.

- Upsert by `(conversation_id, seq)`: a duplicate is harmless.
- If `seq` is greater than your cursor + 1, you have a gap: `Sync` that conversation, or wait briefly first, because an
  earlier event may still be in flight.
- Bump the conversation's `last_seq`, `last_activity_at` and preview, and the unread count for others' top-level
  messages.

## 7. Events and how to show them

Every persistent thing is an `Event` in a conversation's timeline (`timeline.proto`, D4). Fold them into a view:

| Event body | Meaning | Fold |
|---|---|---|
| `plain.message` (`MessagePosted`) | A message | New message keyed by its `seq`. `thread_root_seq != 0`: a reply in that thread (show a reply count under the root, not in the main timeline). `reply_to_seq`: an inline quote. `stream_id`: the final form of an agent stream (section 14) |
| `plain.edit` (`MessageEdited`) | Edit by the sender | Replace the content of `target_seq`; the edit with the highest seq wins. Mark it as edited |
| `plain.delete` (`MessageDeleted`) | Author deletion | Apply only when the event author is the target author. Hide the target unless it anchors a thread. Plain conversations also wipe the target and its edits on the server |
| `redacted` with `moderation_reason` | Moderator removal | Keep a moderator removal marker and display the reason as text. An appended event has `target_seq`; apply it to the existing message, rather than showing a duplicate row. History includes the reason on the wiped original |
| `plain.reaction` | Reaction | Per `(sender, emoji)` on `target_seq` the latest event wins; `removed` takes it off |
| `plain.action` (`ActionInvoked`) | Someone clicked a bot's button or select | Usually not shown; bots react to it |
| `ciphertext` | E2EE | Decrypt; the plaintext is a serialized `Plain`, then fold as above (section 13) |
| `mls_commit` | E2EE group change | Apply to the MLS group, in seq order; not shown |
| `redacted` | Content wiped | "Message deleted" |
| `membership` | Joined, left, removed | A system line ("Minji joined", "Alice removed Bob") |

- Edits, deletes and reactions can arrive for a target you have not loaded (older history). Keep them by
  `target_seq` and apply them when the target shows up.
- Showing names: in workspace context use the member's `Profile.display_name`, falling back to
  `User.display_name`, then `handle`. Cache members per workspace; `ProfileUpdated` pushes changes. Deleted accounts
  show as "Deleted user" with a `deleted-<id>` handle.
- **Text** is UTF-8 with "lightweight markdown": render bold, italics, code, code blocks and links at most. **Never
  render HTML** from messages, and only make `http(s)` and `mailto` links clickable. `POST /v1/link-preview`
  accepts `LinkPreviewRequest{conversation_id,url}` from a member of a non-E2EE conversation. It returns a title
  and optional raster image bytes, not markup. Never request a preview for a link in decrypted content.
- **Mentions** (`Content.mentions`) pin a user id, channel id (`#channel`), or broadcast target (`@channel`, `@here`)
  to a UTF-8 byte range (`offset`, `length`). Convert from byte offsets when rendering and to them when sending.
  Use the current display name where available so renames show. A channel link opens a joined channel without
  notifying its members; render the stored label as text when the target is not available to the viewer.
- `Membership` events and `ConversationRemoved` change who is in a conversation. `Conversation.member_ids` is filled
  only for conversations of up to 50 members; page bigger ones with `ListConversationMembers`.
- Threads in plain conversations: `GetThread{root_seq}` returns the root, its replies and everything targeting them.
  To jump to a message (a search hit, a notification, a quote), use `GetHistory{around_seq}` and continue with
  `before_seq` / newer pages (`has_newer`).

## 8. Sending

```
Send{conversation_id, client_msg_id: random uint64, plain: {message: {content: {text, mentions, attachments}}}}
→ SendResult{conversation_id, seq, created_at}
```

- Make `client_msg_id` a random 64-bit number **stored in the outbox before the first attempt**. Retrying with the
  same id, even after a reconnect, returns the original result instead of posting twice (the server dedups per
  device, D4). Never reuse an id for a different message.
- Show the message as pending at once. On `SendResult` give it its `seq`. The live echo of your own message also
  arrives as an event: match it by `client_msg_id` and `sender_device_id`.
- Retry `INTERNAL` and network failures with backoff. Mark the message failed on `INVALID`/`FORBIDDEN`/`NOT_FOUND`
  (e.g. archived conversation, text over 16 KiB) and let the user retry or delete it.
- Edit: `plain.edit{target_seq, content}` (sender only, text and mentions; attachments cannot change). Delete:
  `plain.delete{target_seq}`. React: `plain.reaction{target_seq, emoji, removed}`. All are `Send`s with their own
  `client_msg_id`.
- Replies in a thread: `MessagePosted.thread_root_seq` = the root's seq (roots must be top level, no nesting).
- Mentions: the user picks someone from the member search
  (`GET /v1/workspaces/{id}/members?query=` matches the start of a handle or of any word of a name). Insert the name
  you show and record the user id with the UTF-8 byte range. The server rejects mentions of non-members.
- **DMs:** `CreateConversation{kind: DM, member_ids: [them]}` is "open the DM with them": it returns the existing DM
  of that pair (per e2ee setting) while both are in it, and creates one otherwise.

## 9. Attachments

Files never go over the WebSocket (D6):

1. `POST /v1/uploads` with `CreateUpload{name, mime, size}` (exact byte size) → `UploadTicket{upload_id, url,
   headers}`.
2. `PUT` the exact bytes to `url` with exactly `headers`. This goes straight to the object store, not the orbits
   server.
3. Send a message with `Attachment{upload_id}`. The server fills in name, mime and size from its record. An upload
   binds to the first conversation it is sent to.
4. To show or download: `GET /v1/uploads/{id}` → a short-lived `FileUrl`. Cache the **bytes** by upload id, never the
   URL (it expires).

The client provides media metadata itself (`width`, `height`, `duration_ms`, `blurhash`, `sha256`), and a thumbnail
as a second upload (`thumbnail_upload_id`). The server never transcodes. Avatars are uploads too
(`UpdateProfile.avatar_upload_id`).

E2EE conversations: encrypt the file with a random AES-256-GCM key and nonce, upload the ciphertext, put the key in
`Attachment.key` (inside the encrypted message), and list the upload ids in `Send.upload_ids` so the server can bind
them (section 13).

## 10. Read state

- `MarkRead{conversation_id, seq}` when the user has **actually seen** the newest message: the conversation is on
  screen, the app is in the foreground, and the bottom is visible. Debounce (~1 s) and only move forward.
- Your other devices receive `ReadState{unread_count}` and should update their unread count and badge, and clear
  notifications for that conversation. The server also sends a silent `READ` push to devices that are not connected.
- At 50 or more members, coalesce personal read marks for 10 seconds and try to flush the latest visible position on leaving or backgrounding. Never advance past unseen messages.
- Read receipts: in conversations with fewer than 50 members, `Conversation.member_last_read_seq` and `ReadState` pushes for
  other members tell you how far each member has read (D5). Bigger conversations have none.
- `unread_count` counts others' top-level messages after your read mark. `mention_count` counts unread messages that
  mention you (plain conversations).
- Threads (plain conversations): when the user has seen a thread's newest reply, send
  `MarkRead{conversation_id, seq, thread_root_seq}`. The conversation's read mark does not move; mentions in that
  thread up to `seq` leave `mention_count` and the badge. Your devices receive `ThreadReadState{mention_count, badge}`,
  and devices that are not connected get a silent `READ` push whose `thread_root_seq` names the thread. Do not clear
  the whole conversation's notifications for such a push.
- Badge: use the server's count instead of adding up `unread_count`, because the user picks what it means
  (notify.proto `BadgeMode`). It comes with `GET /v1/notifications/badge` on start, `ReadState.badge` and
  `ThreadReadState.badge` on your own reads, and every push.
- Private channels are named `GROUP`s: invite-only, never listed by `ListChannels` or joinable, and may start with only
  the creator. Members invite with `AddMembers`; removing someone else needs `channels:manage`.
- "My chat": `CreateConversation{kind: GROUP}` with no name and no `member_ids` returns the caller's self chat
  (`Conversation.self_chat`), one per workspace and e2ee setting. It takes no members, name or archiving.
- Any conversation may start with `member_ids`: offer initial members when creating public or private channels.
- Message style is per member and per conversation: show `Conversation.message_style` (unspecified = your default),
  change it with `SetMessageStyle`, and apply `MessageStyleChanged` from your other devices. Keep it when merging a
  `ConversationUpdated`, whose viewer fields are not filled in.
- Joining a workspace: offer a notification preset and save it with `PUT /v1/notification-settings`
  `workspace_defaults{workspace_id: level}` right after the join succeeds: `ALL` (every message), `MENTIONS`
  (mentions and DMs, the default), `DMS_ONLY` (DMs and groups only) or `NOTHING` (mute).

## 11. Typing and presence

- **Typing:** `Typing{conversation_id, kind: TYPING, thread_root_seq}` with `req_id 0`, at most every ~3 s while the
  user types. Send `STOPPED` when they send or clear the box. Received typing expires after 6 s without a repeat.
  Agents also send `THINKING`, `TOOL_USE` and `UPLOADING`.
- **Presence:** send `SetPresence{ONLINE}` on the WebSocket while focused and visible, even when reading without input.
  Send `AWAY` on blur or background. Any online session wins across devices. The server does not
  push to a user who is connected and ONLINE (notifications.md 2.1). A client that never sets AWAY keeps its user
  from getting pushes on their phone.
- Presence is a subscription: `SubscribePresence{user_ids}` (at most 500) replaces the set this connection gets
  `Presence` pushes for, and answers with their current status. Subscribe to the users on screen (the open
  conversation's members, the visible DM list), not the whole workspace. Subscribe again after every reconnect.

## 12. Notifications

Read [notifications.md](notifications.md) for what is sent when. What clients do:

**Register** this device once you are signed in, and again whenever the platform hands you a new push token or
endpoint (an idempotent `PUT`):

```
PUT /v1/devices/current/push  PushRegistration{channel, address, app_id, gateway_url, p256dh, auth}
```

| Platform | `channel` | `address` | `app_id` | Keys |
|---|---|---|---|---|
| Browser / PWA | `WEB_PUSH` | the subscription's `endpoint` | — | the subscription's `p256dh` and `auth` |
| Android without Google services | `UNIFIED_PUSH` | the distributor's endpoint URL | — | generate them (below) |
| Android with Google services | `FCM` | the FCM registration token | the package name | generate them |
| iOS / macOS | `APNS` | the device token, hex | the bundle id | generate them |

- For APNs and FCM the server hands the push to a **push gateway** that holds the app's Apple/Firebase credentials.
  iOS may register an FCM token for its bundle ID when authenticated `GET /v1/push/ios-fcm?app_id=<bundle-id>` returns `Ok`.
  A `404` means use direct APNs. The server advertises only bundle IDs explicitly enabled by its operator.
  Android keeps using `FCM` with the package name, independently of that check. When iOS and Android use an identical ID
  in the same Firebase project, one gateway entry supports both apps; Firebase selects the payload using the token.
  `gateway_url` empty means the server's default; only gateways the server admin listed are accepted. Custom app
  builds need their own gateway ([notifications.md](notifications.md) section 4).
- **Keys** (RFC 8291): generate a P-256 key pair and 16 random bytes of auth secret per device, keep the private key
  in secure storage reachable by the code that shows notifications, and send the uncompressed public key (65 bytes,
  starting 0x04) as `p256dh` and the secret as `auth`. With keys, pushes carry previews encrypted so that neither the
  relay nor Apple or Google can read them. Without keys you only get content-free pushes. Browsers do all of this
  themselves.
- Logging out or removing the device drops its registration on the server. `DELETE /v1/devices/current/push` turns
  pushes off for this device only.

**Receive.** The payload is the JSON form of `PushPayload` (notify.proto; lowerCamelCase, int64 as strings, defaults
left out):

| Transport | What arrives | Decode |
|---|---|---|
| Web Push | the browser decrypts | `event.data.json()` |
| UnifiedPush | the raw RFC 8291 body (with keys), or plain JSON (without) | decrypt, then JSON |
| FCM (Android) | data message: `p` = base64 RFC 8291 body, or `d` = base64 content-free JSON | base64, decrypt `p`, then JSON |
| FCM (iOS) | APNs envelope below, in FCM HTTP v1 `message.apns.payload` on the gateway | same as APNs |
| APNs | `{"aps": {...}, "p": base64 ...}` or `"d"`; visible pushes carry `mutable-content: 1` | in the Notification Service Extension: base64, decrypt `p`, JSON |

The decryption (RFC 8291 with RFC 8188 `aes128gcm`, a single record of up to 4096 bytes) is about 30 lines. The
server's reference implementation is `WebPushCrypto.decrypt` in
[`WebPush.kt`](../server/src/main/kotlin/me/startupme/orbits/WebPush.kt), and `WebPushCryptoTest` contains the RFC 8291
test vector. Test your port against it.

**Show.** By `kind`:

| Kind | Show |
|---|---|
| `MESSAGE`, `MENTION`, `THREAD_REPLY`, `REACTION`, `ACTION_REQUIRED`, `ADDED_TO_CONVERSATION`, `APP_INSTALLED`, `NEW_DEVICE` | A notification with `title`/`body`; if they are empty (previews off, no keys, E2EE), a generic "New message". Group by `collapse_key` (tag, thread identifier, notification channel group). Set the badge to `badge`. `high_priority` for mentions and action requests |
| `e2ee = true` | The payload has no content. Fetch and decrypt the event `(conversation_id, seq)` to show it (e.g. `POST /v1/rpc` with `GetHistory{around_seq}`), or show "New encrypted message" |
| `RETRACT` (silent) | Remove shown notifications of `conversation_id` up to `seq` (`seq` 0 = all) |
| `READ` (silent) | Read on another device: remove that conversation's notifications, set the badge |
| `SCOPES_CHANGED` (silent) | Refresh `GET /v1/workspaces` next time the app runs |

Tapping a notification opens `workspace_id` / `conversation_id` at `seq` (`GetHistory{around_seq}`).

**Settings:** `GET`/`PUT /v1/notification-settings` (badge mode, hide previews, pause, do-not-disturb with an IANA
time zone, reactions, email digest, levels per workspace and per conversation). Put the user's time zone in
`dnd.time_zone`.

## 13. End-to-end encrypted conversations

Build plain messaging first. E2EE is the hardest part of a client. The server is only a delivery service (D7); MLS
(RFC 9420) runs entirely in the client.

- **Library.** Use a maintained MLS implementation, such as OpenMLS or mls-rs (Rust, bound to Kotlin/Swift, or WASM
  for the web), or ts-mls for JavaScript (used in `examples/e2ee`). Never implement MLS yourself. All clients must use
  the same cipher suite: `MLS_128_DHKEMX25519_AES128GCM_SHA256_Ed25519` (0x0001), as in the demo.
- **Devices are members.** Each device keeps its own MLS state, and a user with three devices is three leaves.
- **KeyPackages:** each device uploads some (`UploadKeyPackages`, e.g. 50) plus a `last_resort` one, and tops them up
  when they run low. Others claim one per device with `ClaimKeyPackages` (one is consumed per claim).
- **Creating:** `CreateConversation{e2ee: true}`. The creator makes the MLS group (group id
  `orbits-conversation-<id>`), claims KeyPackages for every member's devices, and builds a Commit and Welcome. Then
  `SubmitCommit{commit: {epoch, commit}, welcome, welcome_device_ids}`.
- **Epochs:** the server accepts exactly one commit per epoch. On `EPOCH_CONFLICT`, apply the winning commit from
  the timeline and build yours again on the new epoch. Apply `mls_commit` events **in seq order**, before decrypting
  ciphertexts of the next epoch. Send ciphertext only for the conversation's current `mls_epoch`.
- **Welcomes:** `MlsWelcome` arrives live and after every `Auth` until you `AckWelcomes`. Join the group, persist the
  state, then acknowledge.
- **Sending:** encrypt a serialized `Plain` as an MLS application message, then send `Send{ciphertext: {epoch,
  mls_message}, counts_as_unread: true for top-level messages, upload_ids}`. `counts_as_unread` keeps unread counts
  exact; it is the one bit of metadata the server learns per event.
- **Devices** ([e2ee-devices.md](e2ee-devices.md)). Each device has one identity (signature) key for life:
  `PublishIdentityKey` once, and use that key in every KeyPackage (`generateKeyPackageWithKey` in ts-mls). Use the
  credential `u:<user_id>:d:<device_id>`. `ListUserDevices` shows anyone's devices and keys without consuming
  KeyPackages; call it after `Auth` to catch up. `DeviceAdded`, `DeviceRemoved` and `JoinRequested` tell you when a
  device must be added or removed; a device that is not in a group sends `RequestJoin`. Before adding, check that
  the claimed KeyPackage's signature key is the one `ListUserDevices` lists for that device.
- **Membership is your job.** When someone leaves or is removed (`Membership` event), a device is removed
  (`DeviceRemoved`) or asks to join (`JoinRequested`), a remaining member must commit the change. Rule: a device of
  the same user if one is online, otherwise the online member with the lowest user id; races end in
  `EPOCH_CONFLICT`. Adding someone (`AddMembers`) changes the server membership; a member must also commit the
  MLS Add for their devices. E2EE channels cannot be joined with `JoinChannel`.
- **Identity:** the demo accepts any credential. A real client must bind MLS credentials to orbits users and let users
  verify each other (safety numbers or key transparency). Otherwise the server could insert a device.
- **Storage:** MLS is forward secret: an old message cannot be decrypted again. Persist the group state atomically
  with the last processed seq, and keep decrypted plaintext in an encrypted local store. A new device cannot read
  history from before it joined.
- What the server cannot do here: search, link previews, thread indexing (`GetThread`), mention counts, and pushes
  with previews. Clients find threads and mentions in decrypted events.
- Typing, presence, read marks and membership stay visible to the server by design.

## 14. Bots and AI agents in the UI

- Bot users have `User.is_bot`. Show a "bot" or "app" tag.
- **Streaming replies (D8):** `StreamStart{conversation_id, stream_id, sender_id}` → `StreamDelta{text}`* → a normal
  `MessagePosted` event with the same `stream_id`. Show a live bubble keyed by `(conversation_id, stream_id)`, append
  deltas, and replace it with the stored message when that event arrives. `StreamCancel` with `user_id 0` means the
  agent died: mark the bubble as interrupted. A user can stop generation by sending `StreamCancel{conversation_id,
  stream_id}`; show a Stop button while streaming.
- Clients that connect mid-stream just see the final message.
- **Blocks:** `Content.blocks` holds buttons and selects (bots only). Render them under the message. A click sends
  `Send{plain: {action: {target_seq, action_id, value}}}`. The server checks the action exists. Bots edit the message
  to change or remove the blocks.
- Agent typing kinds: `THINKING` ("thinking…"), `TOOL_USE` ("using tools…").

## 15. Search

`GET /v1/search?query=` ([search.md](search.md)) searches the caller's plain conversations, newest first, with
filters for workspace, conversation, sender and time. Words match by prefix (accent-insensitive, with common English
and German endings dropped, compound parts found), and Korean/Japanese/Chinese text matches anywhere inside a word. Each hit has the event as sent and its current `content` (`edited`). Highlight matches yourself.
Open a hit with `GetHistory{around_seq}`. E2EE conversations are not in the results: search your local decrypted
store for them and merge. If the server answers `INVALID` with "search is off", hide the search box.

## 16. Limits

Per account, per server node (D11): **10 writes/s** (burst 30: sends, edits, conversation changes), **50 ephemeral
ops/s** (burst 200: typing, stream deltas, read marks), **30 other calls/s** (burst 100, REST included). Over that:
`RATE_LIMITED` (HTTP 429). Other limits: text 16 KiB, WebSocket frame 256 KiB, `SubscribePresence` 500 users, upload
size per server (`ORBITS_MAX_UPLOAD_MB`, 100 MB by default).

Do not poll. Everything that changes is pushed on the socket.

## 17. Security checklist

- TLS only (`https`/`wss`), except `localhost` in development.
- Tokens, push keys and MLS state in secure storage (Keychain, Android Keystore-backed storage, IndexedDB with
  non-extractable keys where possible). Never log tokens or message content.
- Treat everything from the server and other users as untrusted: no HTML rendering, link scheme allowlist, size
  limits on images you decode.
- Do not persist presigned URLs. Do not put tokens in URLs.
- Sign-out wipes the local database (or at least the tokens, keys and E2EE state).

## 18. Build order for a new client

1. Codegen, sign-in (login/signup with invite code), secure token storage, `GET /v1/me` and `/v1/workspaces`.
2. WebSocket with `Auth`, reconnect and backoff, request map, `ListConversations` sidebar.
3. Timeline: `GetHistory`, live events, folding (section 7), `Sync` after reconnect, gap detection.
4. Sending with an outbox and idempotent retry; edits, deletes, reactions, replies, threads.
5. Read marks, unread badges, typing, presence (with AWAY on background).
6. Members, profiles, mention autocomplete, channels browse/join, conversation management.
7. Attachments (upload, thumbnails, download cache).
8. Push notifications with keys, settings screen; search.
9. Bots: streaming, blocks.
10. E2EE.
