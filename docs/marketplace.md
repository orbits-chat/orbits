# App marketplace

Status: **implemented on the server** (API: the marketplace section of [app.proto](../proto/orbits/v1/app.proto); tests:
`MarketplaceTest`; console: Server › Apps and a workspace's Apps tab). The example apps (`orbits-apps`) and the global
index (`orbits-marketplace`) are separate repositories. Builds on D8 (OAuth apps) and D9 (extension services).

Settled since the proposal:

- **Registration is signed.** The manifest carries an Ed25519 `registration_key`; `POST /oauth/register` is signed with
  it over the manifest URL, this server's `ORBITS_PUBLIC_URL` and a timestamp. Only the real app can register (nobody can
  squat an app's id on a server first), a lost secret is recovered by registering again, and a signature is bound
  to one server and five minutes.
- **Hand-registered apps stay usable**: their owner installs them in workspaces where the owner is an admin; a server
  admin can offer them on the whole server. Server admins may install anything.
- The global index defaults to `https://orbits-apps.startupme.me/catalog.json` (`ORBITS_MARKETPLACE_URL`), with each
  entry carrying the reviewed manifest snapshot; entries that break the manifest rules are skipped and logged.
- Self-hosted apps: `ORBITS_SERVER_APPS` (manifest URLs) are offered at start, retried until they answer.

Today an app is an OAuth client that someone registers by hand on one server (`POST /v1/apps`), then copies the
client id and secret into the app. That works for one app on one server. A marketplace needs three more things:

1. **Apps describe themselves** (a manifest), so registering is a click, not a form.
2. **Apps register themselves on any server** they are installed on, so one hosted app serves many self-hosted
   servers.
3. **Catalogs at three levels** (global, server, workspace), with a policy per server that decides what can be
   installed.

## 1. The manifest

A JSON document served by the app, on the app's own origin:

```json
{
  "manifest_version": 1,
  "id": "com.startupmemelab.summary",
  "name": "Summary",
  "description": "Summarizes channels and threads: decisions, action items, open questions.",
  "icon_url": "https://apps.example.com/summary/icon.png",
  "publisher": { "name": "Startup Meme Lab", "url": "https://example.com", "contact": "apps@example.com" },
  "homepage_url": "https://apps.example.com/summary",
  "privacy_url": "https://apps.example.com/privacy",
  "install_url": "https://apps.example.com/summary/install",
  "redirect_uris": ["https://apps.example.com/summary/callback"],
  "scopes": ["channels:create"],
  "webhook_url": null,
  "categories": ["ai", "productivity"],
  "version": "1.0.0"
}
```

- **Origin rule**: `install_url`, `redirect_uris` and `webhook_url` must be on the manifest's origin. Whoever
  controls that origin controls the app, which needs no other proof of identity.
- `id` is a reverse-DNS name, unique in a catalog. It ties together the catalog entry and a server's registration
  of the same app.
- Fetched with the SSRF guard (D8). At most 64 KiB.

## 2. Registration: the app registers itself (RFC 7591)

Like Mastodon apps, and following OAuth 2.0 Dynamic Client Registration:

```
admin presses Install (console or the app's own page)
  → browser goes to the app's install_url?server=https://chat.example.com&workspace_id=42
  → app: signed POST https://chat.example.com/oauth/register (manifest_url, timestamp, signature)
  → orbits fetches the manifest and checks the signature, the origin rule and this server's policy (section 4)
  → server returns client_id, client_secret, app_id
  → app redirects the admin to /oauth/authorize (the consent screen) → code → /oauth/token, as today
```

- One app record per (server, manifest `id`). A new signed registration returns the same app and rotates the
  client secret. The app stores client credentials **per server** it talks to.
- The signed timestamp must be within five minutes of the server's clock. An accepted request cannot be used
  again; to retry, sign a fresh timestamp.
- A manifest change (new scopes, name) is picked up when the app registers again; new scopes still need a new
  install approval (D8 rule: approved scopes never grow silently).
- Hand-registered apps (`POST /v1/apps`, the developer section) keep working and are the way to develop an app.
- On the consent screen, the approver can choose a first channel from their active, unencrypted channels in the
  selected workspace. At token exchange the bot joins that channel and can read its history. The token response
  includes `initial_channel_id` when chosen. This is an initial membership, not a limit on future membership.
  Leaving the selection blank adds no channel; reinstalling does not remove the bot from its existing channels.

## 3. Three catalogs

| Level | What it is | Who curates | Who sees and installs |
|---|---|---|---|
| **Global** | A public index of published apps, run by Startup Meme Lab. Apps are hosted by their publishers and work on any server | The marketplace maintainers review submissions; reviewed apps are **verified** | Servers that enable it |
| **Server** | Apps the server admin approved for this server: picked from the global index, or any manifest URL (self-hosted apps, internal tools) | Server admins | Workspace admins on this server |
| **Workspace** | Apps one workspace added for itself (an internal tool, a custom bot) | Workspace admins of that workspace | Only that workspace |

- The **global index** starts as a reviewed JSON file in a public repository (`orbits-marketplace/catalog.json`: one
  entry per manifest URL with categories and a verified flag; submissions by pull request), served over HTTPS.
  A marketplace service with publisher accounts, ratings and search can replace it later behind the same format.
- A server reads it from `ORBITS_MARKETPLACE_URL` (empty: no global marketplace, for air-gapped installs), caches it,
  and shows it in the console next to the server and workspace catalogs.
- In the console: **Apps** in a workspace shows what can be installed there (all three levels, as policy allows),
  with install buttons; **Server › Apps** lets server admins approve global apps or add manifest URLs; the developer
  section stays for hand-registered apps.

## 4. Server policy

`ORBITS_APP_POLICY` (and the console):

| Value | Workspace admins may install |
|---|---|
| `approved` (default) | server and workspace catalog apps. Global apps only after a server admin approved them |
| `verified` | the above, plus any verified global app |
| `open` | any app with a valid manifest, and hand-registered apps by link |

Workspace apps need `workspace:admin` in that workspace and are refused elsewhere. Suspending an app (admin.proto)
works at every level. Hand-registered apps without a manifest are installable by link only under `open`, or by
their owner's workspaces.

## 4a. Running your own marketplace

A server reads one index, `ORBITS_MARKETPLACE_URL` (default `https://orbits-apps.startupme.me/catalog.json`). Point it
anywhere to run your own marketplace, or leave it empty for none (air-gapped servers):

```sh
ORBITS_MARKETPLACE_URL=https://apps.example.com/catalog.json
```

The index is a JSON file, `{"apps": [{"manifest_url", "verified", "featured", "manifest": {...}}]}`. The easiest way to
make one is to fork [orbits-marketplace](https://github.com/orbits-chat/orbits-marketplace): edit `apps.json`, run
`node scripts/build.mjs` (it fetches each manifest, checks it with the rules of section 1 and snapshots it) and serve
`dist/catalog.json` from any web server. The URL is the operator's own setting, so it may be http or an internal
address.

- **`verified` is whatever the index says.** The server trusts the index it is pointed at: with
  `ORBITS_APP_POLICY=verified`, workspace admins can install every app it marks verified without a server admin. Point
  it only at an index you control or trust. Under the default `approved`, the index only lists apps; a server admin
  still offers each one.
- **One index per server.** A private index replaces the global one, so list the first-party apps in it too if you
  want them. To add a few in-house apps and keep the global index, offer them instead: `ORBITS_SERVER_APPS`, or
  Server › Apps › Marketplace › Add by manifest URL (section 3).
- **Entries are checked, not trusted for identity.** Entries breaking the manifest rules are skipped (logged), and
  installing fetches the manifest again from the app's own origin; an app id stays bound to the origin it first came
  from. An index cannot make one app pass for another.
- **Cached for an hour.** Changes reach a running server within an hour; if the index cannot be read, the last good
  copy stays in use.

## 5. Data and API (sketch)

- `apps`: add `manifest_url`, `manifest_id`, `manifest` (last fetched JSON), `level` (`server` | `workspace` |
  `developer`), `workspace_id` (workspace apps), `approved_at`.
- `POST /oauth/register` (no auth, policy-checked, rate-limited per IP and manifest origin).
- `GET /v1/workspaces/{id}/catalog` → apps installable there, with level, verified flag, installed state.
- `GET /v1/admin/marketplace` (the cached global index), `POST /v1/admin/apps/approve {manifest_url}`,
  `POST /v1/workspaces/{id}/apps/add {manifest_url}` (workspace apps).

## 6. First-party apps

They live in [`orbits-apps`](https://github.com/orbits-chat/orbits-apps) (Summary, Check-in, Kindness, Ask, Poll;
image `ghcr.io/orbits-chat/orbits-apps`) and are listed, verified, in
[`orbits-marketplace`](https://github.com/orbits-chat/orbits-marketplace), whose build checks each manifest with
the rules above and produces the `catalog.json` that `https://orbits-apps.startupme.me/catalog.json` serves.
`orbits-apps/test/e2e.sh` installs all five on a fresh server through this flow and uses each one.

### Running them next to your server

`docker compose --profile apps up -d` starts them as the `apps` service. Route `/apps` on your public host to it
(everything else stays on orbits), then add to `.env` and restart orbits:

```sh
ORBITS_SERVER_APPS=https://chat.example.com/apps/summary/manifest.json,https://chat.example.com/apps/checkin/manifest.json,https://chat.example.com/apps/kindness/manifest.json,https://chat.example.com/apps/ask/manifest.json,https://chat.example.com/apps/poll/manifest.json
ORBITS_APPS_LLM_BASE_URL=http://your-model:8000/v1   # optional: a default model; workspaces can set their own
ORBITS_APPS_LLM_MODEL=your-model
```

Caddy, for example: `chat.example.com { handle /apps* { reverse_proxy apps:3000 } handle { reverse_proxy orbits:8080 } }`.
The server fetches the manifests through the public URL; if that resolves to a private address (a LAN install), also
set `ORBITS_TRUSTED_HOSTS=chat.example.com` (or `ORBITS_WEBHOOK_ALLOW_PRIVATE=true` to allow every private address). Orbits retries `ORBITS_SERVER_APPS` every minute until the apps answer.

## 6a. Example apps (original plan)

The example apps (Summary, Check-in, Kindness, Ask, Poll, ...) become manifest apps in one image,
`orbits-apps`, that stores credentials per server. Two ways to use them:

- **Global**: Startup Meme Lab hosts them and lists them in the global index; any server can install them.
- **Self-hosted**: run the image next to your server (`docker compose --profile apps`) and add its manifest URLs
  as server apps. Nothing leaves your network except calls to the LLM you configure.

## 7. Open questions

1. Should the global index be a reviewed static file first (proposed), or a service from the start?
2. Default policy: `approved` (proposed: self-hosting first, nothing new runs without an admin's yes) or `verified`?
3. Should hand-registered apps stay installable by any workspace admin with the link (today), or only under `open`?
