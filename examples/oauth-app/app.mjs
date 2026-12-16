// SPDX-License-Identifier: Apache-2.0
// Example third-party app installed with OAuth (app.proto). No dependencies: Node 22+.
//
//   CLIENT_ID=app_... CLIENT_SECRET=... ORBITS_URL=http://localhost:8080 node app.mjs   # then open http://localhost:3000
//
// "Add to orbits" sends the workspace admin to orbits' consent screen (with state and PKCE). After approval the
// callback exchanges the code for the installation's bot token, and the bot creates #orbits-sync for the installer
// and says hello. A real app would store the token per workspace instead of keeping it in memory.
import { createServer } from 'node:http'
import { createHash, randomBytes } from 'node:crypto'

const ORBITS = process.env.ORBITS_URL ?? 'http://localhost:8080' // where browsers reach orbits
const API = process.env.ORBITS_API ?? ORBITS                       // where this server reaches orbits
const PORT = Number(process.env.PORT ?? 3000)
const REDIRECT = process.env.REDIRECT_URI ?? `http://localhost:${PORT}/callback`
const { CLIENT_ID, CLIENT_SECRET } = process.env
if (!CLIENT_ID || !CLIENT_SECRET) { console.error('CLIENT_ID and CLIENT_SECRET are required'); process.exit(1) }

const pending = new Map() // state -> PKCE verifier, for flows in progress
const b64url = buf => buf.toString('base64url')

const page = (title, body) => `<!doctype html><meta charset="utf-8"><title>${title}</title>
<body style="font:16px system-ui;max-width:520px;margin:80px auto;line-height:1.5">${body}</body>`
const escape = s => String(s).replace(/[&<>"']/g, c => `&#${c.charCodeAt(0)};`)

createServer(async (req, res) => {
  const url = new URL(req.url, `http://localhost:${PORT}`)
  const send = (status, html, headers = {}) => { res.writeHead(status, { 'content-type': 'text/html; charset=utf-8', ...headers }); res.end(html) }
  try {
    if (url.pathname === '/') {
      return send(200, page('Orbits Sync', `<h1>🔄 Orbits Sync</h1><p>An example third-party app for orbits.</p>
        <a id="install" href="/install" style="display:inline-block;background:#4a154b;color:#fff;padding:10px 16px;border-radius:6px;text-decoration:none">Add to orbits</a>`))
    }
    if (url.pathname === '/install') {
      const state = b64url(randomBytes(16))
      const verifier = b64url(randomBytes(32))
      pending.set(state, verifier)
      const authorize = new URL('/oauth/authorize', ORBITS)
      authorize.search = new URLSearchParams({
        client_id: CLIENT_ID, redirect_uri: REDIRECT, scope: 'channels:create', state,
        code_challenge: b64url(createHash('sha256').update(verifier).digest()), code_challenge_method: 'S256',
      })
      return send(302, '', { location: authorize.toString() })
    }
    if (url.pathname === '/callback') {
      const state = url.searchParams.get('state')
      const verifier = pending.get(state)
      pending.delete(state)
      if (!verifier) return send(400, page('Error', '<h1>Unknown or reused state</h1>'))
      if (url.searchParams.get('error')) return send(200, page('Cancelled', `<h1 id="result">Installation cancelled</h1><p>${escape(url.searchParams.get('error'))}</p>`))

      const tokenRes = await fetch(new URL('/oauth/token', API), {
        method: 'POST',
        headers: { 'content-type': 'application/x-www-form-urlencoded' },
        body: new URLSearchParams({
          grant_type: 'authorization_code', code: url.searchParams.get('code'), redirect_uri: REDIRECT,
          client_id: CLIENT_ID, client_secret: CLIENT_SECRET, code_verifier: verifier,
        }),
      })
      const token = await tokenRes.json()
      if (!tokenRes.ok) return send(400, page('Error', `<h1>Token exchange failed</h1><p>${escape(token.error_description)}</p>`))
      await greet(token)
      return send(200, page('Installed', `<h1 id="result">✅ Installed</h1>
        <p>Workspace ${escape(token.workspace_id)} · scopes <code>${escape(token.scope)}</code></p>
        <p>Your bot posted in <b>#orbits-sync</b>. <a href="${ORBITS}/demo/">Open orbits</a></p>`))
    }
    send(404, page('Not found', 'Not found'))
  } catch (e) {
    console.error(e)
    send(500, page('Error', 'Something went wrong'))
  }
}).listen(PORT, () => console.log(`example app on http://localhost:${PORT}`))

/** As the freshly installed bot: create #orbits-sync with the installer and say hello. */
async function greet(token) {
  const ws = new WebSocket(API.replace(/^http/, 'ws') + '/v1/ws', 'orbits.v1.json')
  let reqId = 0
  const pending = new Map()
  ws.onmessage = e => { const f = JSON.parse(e.data); pending.get(f.reqId)?.(f); pending.delete(f.reqId) }
  const request = op => new Promise(resolve => { const id = String(++reqId); pending.set(id, resolve); ws.send(JSON.stringify({ reqId: id, ...op })) })
  await new Promise(r => { ws.onopen = r })
  await request({ auth: { token: token.access_token, protocolVersion: 1 } })
  const created = await request({ createConversation: {
    workspaceId: token.workspace_id, kind: 'CHANNEL', name: 'orbits-sync', memberIds: [token.installer_user_id],
  } })
  const conversationId = created.conversations.conversations[0].id
  await request({ send: { conversationId, clientMsgId: Date.now().toString(), plain: { message: { content: {
    text: '👋 Thanks for installing Orbits Sync! I was added through OAuth and can only act in this workspace.',
  } } } } })
  ws.close()
}
