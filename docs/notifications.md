# Notifications

Status: implemented (steps 1-5) (API: [notify.proto](../proto/orbits/v1/notify.proto)). Referenced from [design.md](design.md) as D12.

This document covers every notification the service sends, on any platform. A connected client already gets
everything live over its WebSocket. Notifications are for the devices and people that are *not* looking.

## 1. Catalogue

### A. Messages

| # | Notification | Trigger | Recipients | Default |
|---|---|---|---|---|
| A1 | **DM / group message** | New top-level message in a DM or GROUP | Members except the sender | On |
| A2 | **Mention** | A `Mention` of the user in a message | The mentioned user | On |
| A3 | **@channel / @here** | `Mention.channel` pushes to every member; `Mention.here` reaches only members online, so connected clients show it and nothing is pushed | Channel members | On; who may use them in big channels is a separate policy |
| A4 | **Thread reply** | New reply in a thread the user started or replied to | Thread participants | On |
| A5 | Channel message | Any top-level message in a channel, without a mention | Members who set the channel to "all messages" | Off |
| A6 | Reaction to my message | `Reaction` targeting the user's message | Its author | Off |
| A7 | Mentioned by an edit | An edit adds a mention that was not there | Newly mentioned users | On (same as A2) |
| A8 | Keyword alert | A message contains a keyword the user registered | That user | P2 |

### B. Bots and agents

| # | Notification | Trigger | Default |
|---|---|---|---|
| B1 | Agent answer finished | `StreamEnd` (once, never per delta) | Follows A1/A2 |
| B2 | **Action required** | A bot message with blocks (buttons, selects) sent to the user in a DM, or mentioning them | On, high priority |

### C. Conversations and workspaces

| # | Notification | Recipients | Default |
|---|---|---|---|
| C1 | Added to a conversation | The added user | On |
| C2 | App or bot installed in a workspace | Workspace admins | On |
| C3 | My scopes changed | That user | On, silent |

### D. Account and security (cannot be turned off)

| # | Notification | Channels |
|---|---|---|
| D1 | Sign-in from a new device | Push to the user's other devices, and email |
| D2 | Password changed, reset by an admin, or sessions revoked | Email (the other devices are signed out by the change, so they cannot be pushed) |
| D3 | Email verification, password reset link | Email only (SMTP) |

### E. Silent sync pushes (nothing is shown)

| # | Purpose |
|---|---|
| E1 | **Retract**: a message was deleted or the user lost access to the conversation, so remove the notification already shown |
| E2 | **Read elsewhere**: the user read the conversation on another device, so clear its notifications and update the badge |

### F. Email fallback (optional, per user)

| # | Notification |
|---|---|
| F1 | Digest of DMs and mentions still unread after a delay (e.g. one hour) while the user is offline |

## 2. Policies that apply to every notification

### 2.1 Suppression while active
Web Push, UnifiedPush and APNs conversation alerts are suppressed while the user is connected on any device with
presence ONLINE. Silent kinds (E1, E2) and D1 are not suppressed by presence.

Non-FCM message pushes (A1-A6, B2) **wait `ORBITS_PUSH_DELAY_SECONDS`** (default 10). When the wait is over the push is dropped
if the user has read through the message or is active again; otherwise it goes out with a freshly computed badge.
FCM on Android does not wait or check presence: unread alerts go out immediately as high-priority, non-collapsible
messages, and the app suppresses messages already read or visible. Account, membership and silent pushes go at once.

### 2.2 User settings
- Per conversation: all messages, mentions only (DMs: all), or nothing.
- Per workspace: the default for its conversations, offered as a preset when joining: all messages (`ALL`), mentions
  and DMs (`MENTIONS`), DMs only (`DMS_ONLY`: DMs and groups notify for every message, channels never, not even for
  mentions) or mute (`NOTHING`). `DMS_ONLY` is a workspace default only; conversation overrides still win.
- Do-not-disturb schedule and "pause for N hours". D-category notifications ignore these.
- Hide previews on my devices.
- **Badge meaning**, chosen by the user:
  - *DMs and mentions* (default): unread DMs/group messages plus unread mentions. A mention inside a thread stops
    counting once that thread is read (`MarkRead.thread_root_seq`), even if the channel is not.
  - *All unread*: the sum of `unread_count` over all conversations.
  - Clients read the count from `GET /v1/notifications/badge`, `ReadState.badge`, `ThreadReadState.badge` and pushes.
  - A delayed thread-reply push is dropped when its thread was read past it in the meantime.

### 2.3 Grouping
One collapse/thread key per conversation, so a burst of messages is one stacked notification. E1/E2 refer to the
same key.

### 2.4 Content
- **E2EE conversations: content-free.** The push carries `conversation_id`, `seq` and the event's sender. The device
  wakes up, decrypts locally and decides itself whether to show it, applying mention detection and the user's settings
  after decryption. The server cannot see mentions in E2EE conversations and does not get hints for them (D7).
  To bound the cost, E2EE pushes go to DMs and groups of up to 50 members. Bigger E2EE channels rely on the WebSocket
  while connected. `allow_local_encrypted_preview` permits a device to use a recent preview it already decrypted,
  but only when server and recipient previews are both allowed through delivery and the envelope is encrypted to that
  device. Clients that implement this field use a generic alert when it is missing or false; the server still never
  supplies MLS text or an attachment name.
- **Plain conversations: with a preview** (sender name, conversation name, the first ~200 characters).
- An admin setting turns previews off server-wide. Users can hide previews on their devices (2.2).
- Encrypted push envelopes include `conversation_kind` so clients need not infer it from the title. Plain posted thread
  replies include `thread_root_seq` for navigation. Only preview-enabled plaintext 1:1 DM posts carry `reply_target_seq`
  and, when set, `sender_avatar_upload_id` (a local cache key, not a URL). Older or content-free payloads do not enable
  DM-only actions.

### 2.5 Payloads are encrypted to the device
A preview must not be readable by the push relay, Apple or Google. Every push payload is encrypted to the receiving
device with **RFC 8291 (Web Push message encryption, aes128gcm, ECDH P-256 + auth secret)**, on every channel:

- When registering for pushes, a device sends its P-256 public key and a 16-byte auth secret, which is exactly what a
  Web Push subscription already contains.
- The server encrypts the payload (`conversation_id`, `seq`, kind, optional preview) for that device. Relays and
  vendors only carry ciphertext.
- **Devices that register no key still get notifications**, just without content ("New message in orbits"). Previews
  are the reward for implementing decryption, so the simplest client still works.

Client cost per platform:

| Platform | Extra work | Effort |
|---|---|---|
| Web Push | None: the browser decrypts RFC 8291 itself and the service worker gets plaintext | None |
| Android (FCM and UnifiedPush) | Decrypt the data message (e.g. Google Tink's Web Push hybrid decrypt) and build the notification; the same code for both channels | Low |
| iOS (APNs) | Decrypt in the Notification Service Extension (CryptoKit, ~80 lines) with the key in a shared App Group keychain. The extension is needed anyway for content-free and E2EE pushes | Low to medium |

The repository will ship decryption snippets per platform and test vectors. The hard part on iOS is decrypting
E2EE (MLS) inside the extension, and that is needed for E2EE whatever the push format.

## 3. Delivery channels

| Channel | Reaches | Self-hosting | Order |
|---|---|---|---|
| WebSocket | Connected clients | Already there | (exists) |
| **Web Push** (VAPID, RFC 8030/8291/8292) | Browsers, desktop PWAs | Works with the server alone | 1 |
| **UnifiedPush** | Android without Google services, self-hosters | Open protocol, same encryption as Web Push | 1 |
| Email (SMTP) | D1, D2, D3, F1 | Optional SMTP settings | 1 |
| APNs | iOS, macOS | Needs the app's Apple key, so goes through a push gateway | 2 |
| FCM | Android with Google services; optionally iOS via FCM → APNs | Needs the app's Firebase project, so goes through a push gateway | 2 |

## 4. Push gateway: a role of the same binary

A self-hosted server cannot hold the APNs/FCM credentials of the official mobile apps. Matrix (Sygnal) and
Mattermost (push proxy) solve this with a relay, and so do we, as a module of this repository (modulith):

- **One binary, one image, roles chosen at start**: `ORBITS_ROLES=core` (default), `push-gateway`, or
  `core,push-gateway`.

| Roles | Who | What happens |
|---|---|---|
| `core` | A typical self-hoster using the official apps | Sends APNs/FCM pushes to `ORBITS_PUSH_GATEWAY_URL`, e.g. the project's public gateway |
| `core,push-gateway` | Someone shipping their own app builds | Uses their own APNs/FCM keys in-process |
| `push-gateway` | The project, operating the public gateway | Relays pushes from many servers to APNs/FCM |

- **Boundary**: core and gateway talk only through the gateway's HTTP API, even inside one process, so splitting them
  never changes behaviour. The gateway never touches the core database.
- **What the gateway sees**: device push tokens and RFC 8291 ciphertext. It stores nothing beyond its
  configuration, and logs no payloads.
- **Because it serves many servers**: servers authenticate to it (registered server keys), it rate-limits per server
  and per device token, and it reports invalid tokens back so servers can drop them.
- Web Push and UnifiedPush never need the gateway: the core sends to the endpoint the device registered.
- **Push registrations live in core, not in the gateway.** Core owns the device lifecycle (signing a device out drops
  its registration in the same transaction), decides who gets what, and encrypts payloads; the gateway must stay
  stateless and never see plaintext. Core stores the platform address as an opaque string with the channel (send
  directly for Web Push/UnifiedPush, hand to a gateway for APNs/FCM), and per device an `app_id` and optional
  `gateway_url`, so official-app users and custom-build users can share one server.
- Push endpoints and gateway URLs get the same SSRF guard as webhooks (`ORBITS_WEBHOOK_ALLOW_PRIVATE` to allow private
  addresses on your own network).

## 4.5 Delivery guarantees

All outgoing work goes through the outbox (`Outbox.kt`, table `outbox`). An eligible event's transaction queues a
NOTIFY job unless no member has a push registration at event insertion. Membership events bypass that shortcut
because they can target departing users. Up to four notification decisions run concurrently, separately from
external delivery. Queued decisions survive a crash after commit. The
worker turns it into one PUSH job per device and removes the NOTIFY job in the same transaction, so pushes are
neither lost nor doubled by a crash. PUSH, MAIL and WEBHOOK jobs are delivered at least once with exponential backoff
(2 s, 8 s, 32 s, ... at most hourly; pushes 5 attempts, mail 6, webhooks 8), and then dropped
(`orbits_outbox_dropped_total`). Mail is queued in the transaction that issues its token, so a rolled-back signup
sends nothing. Workers claim jobs with `FOR UPDATE SKIP LOCKED` under a 5-minute lease: several nodes can share the
table, and a job whose worker died runs again when its lease ends.

## 5. Build order (P1)

1. **(done)** Device push registration API (endpoint/token, channel, optional P-256 key + auth secret) and notification
   settings API (per conversation, per workspace, DND, previews, badge meaning).
2. **(done)** Notification decision in core (`Notifier`): catalogue A-E, suppression while active, levels (conversation
   override, then workspace default, then ALL for DMs/groups and MENTIONS for channels), pause, DND, previews
   (`ORBITS_PUSH_PREVIEWS`), collapse keys, badge count in the user's mode. Runs after commit, off the request path;
   users without a push registration cost one query. Output: `PushPayload` (notify.proto) to a `PushDispatcher`.
   Mentions are indexed (`event_mentions`), which also gives `Conversation.mention_count`.
3. **(done)** Web Push and UnifiedPush senders (`PushDelivery`) with RFC 8291 encryption and VAPID (JDK crypto only,
   verified byte for byte against the RFC 8291 example in `WebPushCryptoTest`). The VAPID key pair is generated on
   first start and stored (`server_keys`); browsers fetch it from `GET /v1/push/vapid-public-key`. Headers: `TTL`,
   `Urgency` (high for mentions and action requests), `Topic` from the collapse key. 404/410 unregister the
   endpoint. Without device keys: Web Push sends an empty push, UnifiedPush a content-free JSON payload. The
   encrypted payload is the JSON form of `PushPayload`. p256dh is checked to be on P-256 at registration.
4. **(done)** Mail (SMTP or 11 mail APIs with a fallback provider and customizable templates, see [mail.md](mail.md); `ORBITS_PUBLIC_URL` for links): verification link at signup (24 h, single use,
   resend API), password reset by mail (always answers the same, one hour, single use, signs out every device and
   marks the address verified, `/reset-password` page), D1/D2 notices to verified addresses, and the F1 digest
   (every 5 minutes; unread DMs/group messages and channel mentions older than `ORBITS_DIGEST_DELAY_MINUTES`, counts and
   conversation names only). Without SMTP all of this is off.
5. **(done)** `push-gateway` role (`ORBITS_ROLES`): APNs with token auth (ES256 provider token, reused ~50 min) and
   FCM HTTP v1 (service-account JWT exchanged for an access token), servers authenticated by key
   (`ORBITS_GATEWAY_KEYS`), rate limits per server and per device token, results DELIVERED / INVALID_TOKEN (core
   unregisters the device) / RETRY_LATER / REJECTED. App credentials come from a JSON file (`ORBITS_GATEWAY_APPS`,
   see `GatewayApps` in gateway.proto; FCM fields match a service account JSON). Encrypted payloads travel as `p`
   (APNs: with `mutable-content` for the Notification Service Extension; FCM Android: a data message), content-free ones
   as `d`. Gateway-only nodes start without a database.
   **Core may only use gateways the admin listed** (`ORBITS_PUSH_GATEWAYS=url=key,...`, the first is the default),
   because the server's gateway key is sent along: a device can pick one of them, never an arbitrary URL.
   For Android, register the package in Firebase, register the device token with the core as `FCM` and its package
   name as `app_id`, and configure a matching `FCM` gateway entry with the Firebase `projectId`, `clientEmail`, and
   service-account `privateKey`. Android does not use `ORBITS_IOS_FCM_APPS` or need an APNs key.
   For iOS over FCM, upload the APNs authentication key to the Firebase iOS app and set `fcmApns: true` on the
   matching `FCM` gateway entry. When iOS and Android share an ID, register both in the **same Firebase project**
   and use **one** `FCM` entry for that ID. FCM selects `message.android.data` or `message.apns.payload` for the
   target token; both carry only the existing `p`/`d` envelope. Duplicate entries for the same `(platform, id)` are
   rejected at startup. For iOS, advertise configured bundles in `ORBITS_IOS_FCM_APPS` on the core. Keep a direct
   `APNS` entry for iOS clients that haven't switched. Do not include credential files in Git or app builds.
6. **(done in step 2)** Mention counts per conversation, indexed for plain conversations.
