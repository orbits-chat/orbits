# Building a marketplace app

This guide takes an app from nothing to installable on any orbits server. It is the practical companion to
[marketplace.md](marketplace.md) (the design) and [app.proto](../proto/orbits/v1/app.proto) (the messages).

**Which kind of app do you need?**

- **One server, your own workspaces:** register an OAuth app by hand under *Developers › My apps* in the console (or
  `POST /v1/apps`) and copy its client id and secret. No manifest, no keys. The console's API reference walks you
  through the install link and the token.
- **Many servers** (listed in a marketplace, offered by server admins, or hosted by you for others): a **manifest
  app**. It describes itself in a manifest and registers itself on every server it is installed on. The rest of this
  guide is about this kind.

A complete, working example of everything below is [orbits-apps](https://github.com/orbits-chat/orbits-apps)
(Apache-2.0): `src/core/keys.mjs` (keys and signing) and `src/core/web.mjs` (manifest, registration, OAuth).

## 1. Create the signing key

The app proves it is itself with an Ed25519 key pair. You make it once and keep it for the life of the app.

```sh
openssl genpkey -algorithm ed25519 -out signing.pem                       # private key: keep it secret
openssl pkey -in signing.pem -pubout -outform DER | tail -c 32 | base64   # public key: goes in the manifest
```

- The **public key** (the 32-byte base64 line) is the manifest's `registration_key`. It is meant to be public.
- The **private key** (`signing.pem`) signs registrations. Store it like any credential (a secret manager, a
  Kubernetes Secret) and back it up: servers know your app by this key, and **a new key cannot re-register on servers
  that already have the app** (there is no key rotation yet).
- Anyone with the private key can register as your app on a server, though they still cannot change the manifest
  that the server reads from your origin.

## 2. Serve a manifest

Serve JSON over https on your own origin, for example `https://apps.example.com/notes/manifest.json`:

```json
{
  "manifest_version": 1,
  "id": "com.example.notes",
  "name": "Notes",
  "description": "Turns a thread into a shared note.",
  "icon_url": "https://apps.example.com/notes/icon.svg",
  "publisher": { "name": "Example Inc.", "url": "https://example.com", "contact": "apps@example.com" },
  "homepage_url": "https://apps.example.com/notes",
  "privacy_url": "https://apps.example.com/privacy",
  "install_url": "https://apps.example.com/notes/install",
  "settings_url": "https://apps.example.com/notes/settings",
  "redirect_uris": ["https://apps.example.com/notes/callback"],
  "scopes": ["channels:create"],
  "categories": ["productivity"],
  "version": "1.0.0",
  "registration_key": "v8f6UILfv0LaKuw54QRIhbPQrb+7oQdnNIcnLa5vVrM="
}
```

Servers check:

- `id` is reverse-DNS and stays bound to the origin that first used it on a server.
- `install_url`, `redirect_uris` and `webhook_url` are on the manifest's origin. Whoever controls the origin
  controls the app.
- 1 to 10 redirect URIs (https, or http on localhost for development), workspace scopes only, name up to 60
  characters, description up to 500, the whole file up to 64 KiB.

## 3. Register on the server being installed on

A workspace admin clicks *Install* in their console. The server sends them to your `install_url` with
`?server=<the server's URL>&workspace_id=<id>`. If you have no client credentials for that server yet, register
first: sign four lines and POST them.

```
orbits-app-registration
<manifest URL>
<server URL, exactly as given in ?server=>
<unix time in milliseconds>
```

```js
// Node 18+
import { createPrivateKey, sign } from 'node:crypto'
import { readFileSync } from 'node:fs'

const key = createPrivateKey(readFileSync('signing.pem'))

export async function register(server, manifestUrl) {
  const timestamp = Date.now()
  const message = `orbits-app-registration\n${manifestUrl}\n${server}\n${timestamp}`
  const r = await fetch(`${server}/oauth/register`, {
    method: 'POST',
    headers: { 'content-type': 'application/json', accept: 'application/json' },
    body: JSON.stringify({ manifestUrl, timestamp: String(timestamp), signature: sign(null, Buffer.from(message), key).toString('base64') }),
  })
  if (!r.ok) throw new Error(`register: ${r.status} ${(await r.json()).message}`)
  return r.json() // { clientId, clientSecret, appId }: store them for this server
}
```

```python
# Python 3, pip install cryptography
import base64, json, time, urllib.request
from cryptography.hazmat.primitives.serialization import load_pem_private_key

key = load_pem_private_key(open("signing.pem", "rb").read(), password=None)

def register(server: str, manifest_url: str) -> dict:
    timestamp = int(time.time() * 1000)
    message = f"orbits-app-registration\n{manifest_url}\n{server}\n{timestamp}".encode()
    body = {"manifestUrl": manifest_url, "timestamp": str(timestamp), "signature": base64.b64encode(key.sign(message)).decode()}
    request = urllib.request.Request(f"{server}/oauth/register", json.dumps(body).encode(),
                                     {"Content-Type": "application/json", "Accept": "application/json"})
    return json.load(urllib.request.urlopen(request))  # {"clientId", "clientSecret", "appId"}: store them for this server
```

The server fetches your manifest, checks the signature with its `registration_key`, the timestamp (within 5 minutes
of its clock) and its policy (the app must be offered on the server, verified in its index, or the server must be
open). It answers with a client id and a **new** client secret.

- Keep credentials **per server**. Registering again with a freshly signed timestamp returns the same client id
  with a new secret (the old secret stops working). The server will not accept a previously used request.
- Check `?server=` before contacting it: https only, and refuse private addresses unless you mean to (it comes from
  the browser, so treat it like any user input).

## 4. Install with OAuth

From here it is the ordinary install flow, the same as for a hand-registered app:

1. Redirect the admin to `<server>/oauth/authorize?client_id=…&redirect_uri=…&state=…&code_challenge=…&code_challenge_method=S256&workspace_id=…`.
2. They approve. Their browser comes back to your redirect URI with `?code=…&state=…`.
3. Exchange the code within 10 minutes, from your server:
   `POST <server>/oauth/token` with `grant_type=authorization_code`, `code`, `redirect_uri`, `client_id`,
   `client_secret`, `code_verifier`.
4. The answer's `access_token` is the token of your app's bot in that workspace. Connect to
   `<server>/v1/ws` with it, or call the REST API.

The console's *Developers › API reference* has the API, the WebSocket and webhook details.

## 5. Provide a settings page (optional)

Declare a `settings_url` on the manifest's origin, without a query or fragment. Once the app is installed, a
workspace admin can open it from **Apps → App catalog**. The browser lands at that URL with `server`, `workspace_id`,
and `settings_code` query parameters. The code expires after one minute and can be used once by that installation.

Look up the named installation in your own storage first. Do not send credentials to an arbitrary `server` URL from
an incoming request. With the installation's stored bot token, redeem the code **from your app server**:

```js
// `installation` is a stored record for this app, matched by server and workspace ID.
const r = await fetch(`${installation.server}/v1/apps/settings/redeem`, {
  method: 'POST', redirect: 'error',
  headers: { authorization: `Bearer ${installation.botToken}`,
    'content-type': 'application/json', accept: 'application/json' },
  body: JSON.stringify({ code: settingsCode }),
})
if (!r.ok) throw new Error('Open the app settings again from the orbits admin console.')
const { workspaceId, userId } = await r.json()
if (workspaceId !== installation.workspaceId || !userId) throw new Error('Wrong installation')
// Create a short-lived app session for this user and workspace and redirect to a URL without the code.
```

The orbits server checks that the approving user can still administer the workspace at redemption. Your app protects
subsequent reads and writes with its own short-lived session (with CSRF protection if using cookies). Do not log
settings codes or expose bot tokens to the browser. See `orbits-apps/src/core/web.mjs` for a working reference.
For an already registered app, refresh the manifest on the orbits server (offer it again or update the workspace's
manifest) to expose the new button; users do not need to reinstall it.

## 6. Get listed

- **On one server:** give its admin your manifest URL. They add it under *Server › Apps › Marketplace*, and every
  workspace admin there can install it. A workspace admin can also add it for their workspace only.
- **In the global marketplace:** open a pull request to
  [orbits-marketplace](https://github.com/orbits-chat/orbits-marketplace) adding your manifest URL to
  `apps.json`. Its README lists what reviewers look for.
- **In your own marketplace:** see [Running your own marketplace](marketplace.md#4a-running-your-own-marketplace).
