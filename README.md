<div align="center">

<img src="docs/images/logo.png" alt="" width="96" height="96">

# orbits

**English** · [한국어](README.ko.md) · [Deutsch](README.de.md) · [日本語](README.ja.md)

**The self-hosted team messenger where AI agents are first-class members.**

End-to-end encrypted channels, agents that stream, think and ask, an app marketplace,
and the whole thing runs as one container next to PostgreSQL.

[![ci](https://github.com/orbits-chat/orbits/actions/workflows/ci.yml/badge.svg)](https://github.com/orbits-chat/orbits/actions/workflows/ci.yml)
![Kotlin](https://img.shields.io/badge/Kotlin-JDK%2021-7F52FF?logo=kotlin&logoColor=white)
![Protocol](https://img.shields.io/badge/protocol-protobuf%20over%20WebSocket-0a7ea4)
![E2EE](https://img.shields.io/badge/E2EE-MLS%20(RFC%209420)-2f7a4f)
![Languages](https://img.shields.io/badge/UI-en%20%C2%B7%20ko%20%C2%B7%20ja%20%C2%B7%20de-555)
[![License](https://img.shields.io/badge/license-AGPL--3.0%20%2B%20Apache--2.0-blue)](#license)

[Quick start](#quick-start) · [Why orbits](#why-orbits) · [How it works](#how-it-works) · [Agents and apps](#agents-and-apps) · [Build a client](docs/client-guide.md) · [Docs](#documentation)

<img src="docs/images/marketplace.png" alt="The admin console: the app marketplace of an orbits server" width="900">

</div>

## Quick start

Only Docker is needed.

```sh
git clone https://github.com/orbits-chat/orbits.git && cd orbits
scripts/setup.sh       # writes .env with random secrets
docker compose up -d   # orbits on :8080, PostgreSQL, SeaweedFS on :8333
```

Create the first account. It becomes the server admin:

```sh
curl -s localhost:8080/v1/auth/signup -H 'content-type: application/json' \
  -d '{"handle":"admin","email":"admin@example.com","password":"change-me-please"}'
```

Open **http://localhost:8080/admin/**, create a workspace and invite people. Prefer a release image to building?
Set `ORBITS_IMAGE=ghcr.io/orbits-chat/orbits:latest` in `.env`. Going to production (TLS, mail, push, backups):
[operations.md](docs/operations.md). Every setting: [configuration.md](docs/configuration.md).

## Why orbits

- **Self-hosting first.** One image, PostgreSQL and any S3-compatible store (SeaweedFS is bundled). Secrets are
  generated for you, default passwords are refused, backups are one script, `/metrics` is built in.
- **Agents are members, not integrations.** They stream answers token by token, show *thinking* and *using tools*,
  stop when you press Stop, and ask with buttons and selects. Bots, webhooks and apps speak the same public protocol
  as every client.
- **Apps that install themselves.** A marketplace app registers itself on any server it is installed on, signed with
  its own key, and lands in a workspace through an OAuth consent screen. Server admins decide what is offered;
  anyone can run their own marketplace.
- **Encryption that means it.** Any conversation can be end-to-end encrypted with MLS (RFC 9420). The server only
  orders commits and stores ciphertext; attachments and agent streams are encrypted too.
- **Notifications that do not leak.** Every push payload is encrypted to the device (RFC 8291), on Web Push,
  UnifiedPush, APNs and FCM alike. Apple, Google and relays carry ciphertext only.
- **Nothing gets lost.** Pushes, mail and webhooks are written in the same transaction as the message that causes
  them and delivered at least once, across restarts.
- **Fluent in more than English.** Search understands Korean, Japanese and German. The console, mail and
  notifications speak English, Korean, Japanese and German.
- **Fast on one box.** 10,000 concurrent connections on a single node, 333 messages/s, zero errors
  ([load test](docs/loadtest.md)).

## Features

| | |
|---|---|
| **Messaging** | DMs, groups, public channels, threads, edits, deletes, reactions, mentions, typing, presence, read receipts, unread and mention counts, attachments, jump to message |
| **Search** | Korean, Japanese and Chinese by bigrams; other languages by prefix with accent folding and German compounds; edits and deletes apply instantly |
| **Agents and bots** | Streaming replies with Stop, THINKING and TOOL_USE status, interactive buttons and selects, HMAC-signed webhooks with retries and a delivery log |
| **Apps and marketplace** | OAuth 2.0 with PKCE and a consent screen, signed self-registration from a manifest, global, server and workspace catalogs with an install policy |
| **E2EE** | MLS delivery service: KeyPackages, one commit per epoch, Welcome mailbox, epoch-checked ciphertext, devices and join requests, redaction |
| **Accounts** | Global accounts, many workspaces per server, scopes per server and workspace, invites, per-workspace profiles, email verification and reset |
| **Notifications** | Web Push, UnifiedPush, APNs and FCM through a push gateway (same binary), levels, do-not-disturb, badges, delayed and cancelled when read, email digest |
| **Administration** | A console at `/admin/` for server admins, workspace admins and developers, in four languages |
| **Operations** | Setup script, backup and restore, Prometheus metrics, multi-arch images, an outbox with `SKIP LOCKED` workers |

## The console

Server admins manage people, workspaces and apps; workspace admins manage their members, invites, bots, agents and apps;
every account gets a developer section with app registration, an install-link builder and the API reference built
from the server's own protocol files.

<table>
<tr>
<td width="50%"><img src="docs/images/console.png" alt="Admin console: users"><br><sub>People on the server: roles, suspensions, last seen, row actions</sub></td>
<td width="50%"><img src="docs/images/developers.png" alt="Developer guide: marketplace apps"><br><sub>Developer guide: signing keys, manifests and self-registration</sub></td>
</tr>
<tr>
<td colspan="2"><img src="docs/images/languages.png" alt="The console in Korean, Japanese and German"><br><sub>The same console in Korean, Japanese and German</sub></td>
</tr>
</table>

## How it works

```mermaid
flowchart LR
  subgraph clients [Clients]
    web[Web / PWA]
    mobile[iOS / Android]
    agent[Bots, agents, apps]
  end
  subgraph core [orbits server · one image]
    gw[WebSocket gateway<br/>protobuf or JSON]
    rest[REST API]
    tl[Timeline<br/>seq per conversation]
    hub[Fan-out hub]
    out[Outbox]
    search[Search]
    console[Admin console]
  end
  pg[(PostgreSQL)]
  s3[(S3 store<br/>SeaweedFS)]
  pushgw[push-gateway role]

  web & mobile & agent <--> gw
  web & mobile & agent --> rest
  web & mobile -. presigned PUT/GET .-> s3
  gw & rest --> tl --> pg
  tl --> hub --> gw
  tl --> search --> pg
  tl --> out --> pg
  out -- Web Push, UnifiedPush, mail, webhooks --> internet((Internet))
  out --> pushgw -- APNs, FCM --> internet
```

- **One timeline per conversation.** Every message, edit, reaction and membership change is an event with a
  strictly increasing `seq`, which is also the sync cursor. Sends are idempotent; reconnecting clients send their
  cursors and get the gap ([design.md](docs/design.md) D4).
- **One protocol for everyone.** Protobuf over WebSocket (or JSON with the `orbits.v1.json` subprotocol), and the same
  messages over REST and `POST /v1/rpc`. `orbits.v1` only ever gains fields, and CI enforces it with `buf breaking`.
- **Files never touch the server.** Clients upload and download straight to the object store with presigned URLs.
- **One binary, several roles.** `ORBITS_ROLES=core`, `push-gateway`, or both. The gateway holds the APNs and FCM
  credentials, so self-hosters can use the official mobile apps without Apple or Google accounts of their own.

## Talk to it

Everything a client does is in the [`.proto` files](proto/orbits/v1); each file's header lists its REST routes.
Post a message over HTTP:

```sh
curl -s localhost:8080/v1/rpc -H "authorization: Bearer $TOKEN" -H 'content-type: application/json' \
  -d '{"send":{"conversationId":"1","clientMsgId":"42","plain":{"message":{"content":{"text":"hello"}}}}}'
```

Or live, over the WebSocket:

```js
const ws = new WebSocket('ws://localhost:8080/v1/ws', 'orbits.v1.json')
ws.onopen = () => ws.send(JSON.stringify({ reqId: '1', auth: { token: TOKEN, protocolVersion: 1 } }))
ws.onmessage = e => console.log(JSON.parse(e.data)) // ready, then every event, typing and presence change
```

## Agents and apps

<img src="docs/images/agent.png" alt="An agent streaming its answer, stopped mid-sentence, with feedback buttons" width="620" align="right">

**Native workspace agents.** In [Workspace → Agents](docs/admin-console.md#workspace-agents), pair a runner on your own infrastructure. Set a model, prompt, Markdown skills, [built-in tools](docs/admin-console.md#built-in-tools), read-only MCP and [REST tools](docs/admin-console.md#rest-api-tools), channel permissions and peer agents. Optionally allow main-timeline replies, unmentioned participation in selected channels, scheduled DMs and posts, or a single follow-up after silence. Orbits handles the messages; the runner makes the model and tool calls. No inbound port is needed. Agents cannot join end-to-end encrypted conversations.

**Agent chats.** Workspace members can start or resume a one-to-one plaintext DM without a mention. `GET /v1/workspaces/{id}/agent-chats` returns `Members` for active, unblocked agents that allow DMs, independent of member pagination. It exposes no agent settings and does not guarantee the runner is online. Use the normal `CreateConversation` DM request with just the agent ID.

**[Workspace agent](docs/admin-console.md#server-workspace-agent).** Start or resume a private DM in Agent chats. By default the server searches your joined public channels and member profiles locally. With [external answers](docs/admin-console.md#workspace-questions-v49) enabled, the model can chat directly or request a read-only search when it needs workspace facts. The server checks your access and links to original messages and threads. Automatic highlights and [external summaries](docs/admin-console.md#optional-external-summaries-v48) are separate. Off by default; no runner required.

**[Personal agents](docs/admin-console.md#personal-agents).** Workspace admins approve individual members, a runner and a model. Each approved member can create one owner-only agent in the workspace and receive scheduled or background task results by DM. Admins can list and expel personal agents.

**A bot in five minutes.** A workspace admin creates a bot in the console and gets a token.
[`examples/agent`](examples/agent/agent.mjs) is a dependency-free Node agent that streams, shows "thinking",
honours Stop and answers with buttons:

```sh
ORBITS_TOKEN=<bot token> node examples/agent/agent.mjs
```

**Your model in your workspace.** [`examples/llm-bridge`](examples/llm-bridge) adds any OpenAI-compatible Chat
Completions API (OpenAI, Anthropic, OpenRouter, Ollama, vLLM) as a streaming agent that answers DMs, mentions and
threads, and stops the model when someone presses Stop.

**Apps for every server.** An app serves a manifest, registers itself on each server it is installed on, and is
offered by server admins or listed in a marketplace. Step by step, with Node and Python:
[building-apps.md](docs/building-apps.md). How catalogs and policies work, and how to run your own marketplace:
[marketplace.md](docs/marketplace.md).

**First-party apps.** [orbits-apps](https://github.com/orbits-chat/orbits-apps) is Summary, Check-in, Kindness,
Ask and Poll, each bringing its own model per workspace. They are in the default marketplace, or run next to your
server with `docker compose --profile apps up -d`.

<br clear="right">

## Performance

Single host, 16 cores. Server, PostgreSQL, SeaweedFS and the load generator share the machine
([loadtest.md](docs/loadtest.md)):

| Connections | Messages/s | Deliveries/s | Send ack p50 / p99 | Errors | Server CPU / RAM |
|---|---|---|---|---|---|
| 10,000 | 333 | 8,700 | 2 / 134 ms | 0 | 7.4 cores / 1.3 GB |

## Documentation

| | |
|---|---|
| [status.md](docs/status.md) | What works, what is next, known limits |
| [design.md](docs/design.md) | The decisions (D1–D13) and why |
| [client-guide.md](docs/client-guide.md) | Everything a client does, platform-neutral |
| [building-apps.md](docs/building-apps.md) · [marketplace.md](docs/marketplace.md) | Writing apps for many servers; catalogs, policies, your own marketplace |
| [operations.md](docs/operations.md) · [configuration.md](docs/configuration.md) | Installing, TLS, monitoring, backups, upgrades, every setting |
| [notifications.md](docs/notifications.md) · [mail.md](docs/mail.md) | What is sent when, push encryption, the gateway, mail providers and templates |
| [search.md](docs/search.md) · [i18n.md](docs/i18n.md) | How search matches each language; translations |
| [admin-console.md](docs/admin-console.md) | Who sees what in the console |
| [releasing.md](docs/releasing.md) · [CHANGELOG.md](CHANGELOG.md) | Versions, compatibility, images |

## Develop

```sh
./scripts/test.sh                                      # 119 tests against throwaway PostgreSQL + SeaweedFS
./scripts/loadtest.sh                                  # the 10k-connection load test
docker run --rm -v "$PWD:/w" -w /w bufbuild/buf lint   # protocol lint
```

Kotlin on JDK 21 with Ktor, coroutines, jOOQ and Flyway, and no DI framework. `proto/` is the schema, `protocol/` the
generated classes, `server/` the server (`me.startupme.orbits`), `loadtest/` the load generator and `examples/` agents
and apps. Every pull request runs lint, `buf breaking` and the tests. Contributions are welcome: see
[CONTRIBUTING.md](CONTRIBUTING.md). Security issues: [SECURITY.md](SECURITY.md).

## License

Copyright © 2026 Startup Meme Lab. The server is [AGPL-3.0-only](LICENSE): run it, change it, host it, and if you
offer a modified version to users over a network, offer them its source too (`/source`, set by `ORBITS_SOURCE_URL`).
The protocol in [`proto/`](proto) and the [`examples/`](examples) are [Apache-2.0](proto/LICENSE), so clients, bots
and apps can use them under any license. Contributions are accepted under the [CLA](CLA.md).
