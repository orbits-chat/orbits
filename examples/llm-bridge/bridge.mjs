// SPDX-License-Identifier: Apache-2.0
// LLM bridge: an OAuth app that puts any model with an OpenAI-compatible Chat Completions API (OpenAI, Anthropic
// Claude, OpenRouter, Ollama, vLLM, ...) into orbits workspaces as an agent. No dependencies: Node 22+.
// Setup and configuration: README.md next to this file.
//
// Each installation is a bot (app.proto). The bridge keeps one WebSocket per installation and answers DMs,
// mentions, and threads it is already part of: it shows THINKING, streams the answer token by token, stops the
// model when someone presses Stop, and stores the final message (D8).
import { createServer } from 'node:http'
import { createHash, randomBytes } from 'node:crypto'
import { existsSync, readFileSync, writeFileSync } from 'node:fs'

const env = process.env
const ORBITS = env.ORBITS_URL ?? 'http://localhost:8080'           // where browsers reach orbits (consent screen)
const API = env.ORBITS_API ?? ORBITS                                 // where the bridge reaches orbits
const WS = env.ORBITS_WS ?? API.replace(/^http/, 'ws') + '/v1/ws'
const PORT = Number(env.PORT ?? 3001)
const REDIRECT = env.REDIRECT_URI ?? `http://localhost:${PORT}/callback`
const STORE = env.INSTALLATIONS_FILE ?? 'installations.json'      // bot tokens: keep this file private
const LLM = {
  base: (env.LLM_BASE_URL ?? 'https://api.openai.com/v1').replace(/\/$/, ''),
  key: env.LLM_API_KEY ?? '',
  model: env.LLM_MODEL,
  system: env.SYSTEM_PROMPT ?? 'You are a helpful assistant in a team chat. Messages from people start with their name. Answer concisely, in the language you are addressed in.',
  history: Number(env.HISTORY_MESSAGES ?? 30),
}
const { CLIENT_ID, CLIENT_SECRET } = env
if (!CLIENT_ID || !CLIENT_SECRET || !LLM.model) fail('CLIENT_ID, CLIENT_SECRET and LLM_MODEL are required (see README.md)')

// ---- installations: workspace -> bot token, kept across restarts

const installations = existsSync(STORE) ? JSON.parse(readFileSync(STORE, 'utf8')) : {}
const save = () => writeFileSync(STORE, JSON.stringify(installations, null, 2), { mode: 0o600 })
const agents = new Map() // workspaceId -> Agent

// ---- the install page and OAuth callback

const pending = new Map() // state -> PKCE verifier
const page = (body) => `<!doctype html><meta charset="utf-8"><title>LLM bridge</title>
<body style="font:16px system-ui;max-width:560px;margin:80px auto;line-height:1.5">${body}</body>`
const escape = s => String(s).replace(/[&<>"']/g, c => `&#${c.charCodeAt(0)};`)

createServer(async (req, res) => {
  const url = new URL(req.url, `http://localhost:${PORT}`)
  const send = (status, html, headers = {}) => { res.writeHead(status, { 'content-type': 'text/html; charset=utf-8', ...headers }); res.end(html) }
  try {
    if (url.pathname === '/') {
      return send(200, page(`<h1>🤖 LLM bridge</h1><p>Adds <b>${escape(LLM.model)}</b> to an orbits workspace as an agent.
        It answers direct messages, mentions, and threads it is part of.</p>
        <a href="/install" style="display:inline-block;background:#4a154b;color:#fff;padding:10px 16px;border-radius:6px;text-decoration:none">Add to orbits</a>`))
    }
    if (url.pathname === '/install') {
      const state = randomBytes(16).toString('base64url')
      const verifier = randomBytes(32).toString('base64url')
      pending.set(state, verifier)
      setTimeout(() => pending.delete(state), 10 * 60_000)
      const authorize = new URL('/oauth/authorize', ORBITS)
      authorize.search = new URLSearchParams({
        client_id: CLIENT_ID, redirect_uri: REDIRECT, state,
        code_challenge: createHash('sha256').update(verifier).digest('base64url'), code_challenge_method: 'S256',
      })
      return send(302, '', { location: authorize.toString() })
    }
    if (url.pathname === '/callback') {
      const state = url.searchParams.get('state')
      const verifier = pending.get(state)
      pending.delete(state)
      if (!verifier) return send(400, page('<h1>Unknown or expired install attempt</h1><p><a href="/">Try again</a></p>'))
      if (url.searchParams.get('error')) return send(200, page('<h1>Not installed</h1><p>The admin declined.</p>'))
      const r = await fetch(new URL('/oauth/token', API), {
        method: 'POST', headers: { 'content-type': 'application/x-www-form-urlencoded' },
        body: new URLSearchParams({ grant_type: 'authorization_code', code: url.searchParams.get('code'), redirect_uri: REDIRECT,
          client_id: CLIENT_ID, client_secret: CLIENT_SECRET, code_verifier: verifier }),
      })
      const token = await r.json()
      if (!r.ok) return send(400, page(`<h1>Install failed</h1><p>${escape(token.error_description ?? token.error)}</p>`))
      installations[token.workspace_id] = { token: token.access_token, botUserId: token.bot_user_id }
      save()
      agents.get(token.workspace_id)?.stop() // a reinstall replaces the old token
      start(token.workspace_id)
      return send(200, page(`<h1>Installed ✅</h1><p>Send the bot a direct message, or mention it in a channel.</p>`))
    }
    send(404, page('Not found'))
  } catch (e) {
    console.error(e)
    send(500, page('<h1>Something went wrong</h1>'))
  }
}).listen(PORT, () => console.log(`LLM bridge for ${LLM.model} on http://localhost:${PORT}`))

function start(workspaceId) {
  const agent = new Agent(workspaceId, installations[workspaceId])
  agents.set(workspaceId, agent)
  agent.connect()
}

// ---- one installation: a bot on one WebSocket

class Agent {
  constructor(workspaceId, { token, botUserId }) {
    Object.assign(this, { workspaceId, token, bot: String(botUserId), reqId: 0, pending: new Map(), backoff: 1000, stopped: false })
    this.conversations = new Map() // id -> Conversation (kind)
    this.names = new Map()         // user id -> { name, isBot }
    this.streams = new Map()       // "conv:stream" -> AbortController
  }

  connect() {
    if (this.stopped) return
    const ws = this.ws = new WebSocket(WS, 'orbits.v1.json')
    ws.onopen = async () => {
      const ready = await this.request({ auth: { token: this.token, protocolVersion: 1 } }).catch(e => ({ error: e }))
      if (ready.error) return console.error(`workspace ${this.workspaceId}: ${ready.error.message ?? ready.error}`)
      this.backoff = 1000
      console.log(`workspace ${this.workspaceId}: connected as bot ${this.bot}`)
    }
    ws.onmessage = m => this.onFrame(JSON.parse(m.data))
    ws.onclose = e => {
      for (const p of this.pending.values()) p.reject(new Error('disconnected'))
      this.pending.clear()
      if (e.code === 1008) { // the token was revoked: uninstalled, reinstalled or suspended
        console.log(`workspace ${this.workspaceId}: ${e.reason || 'token revoked'}; dropping the installation`)
        if (installations[this.workspaceId]?.token === this.token) { delete installations[this.workspaceId]; save() }
        return
      }
      setTimeout(() => this.connect(), this.backoff)
      this.backoff = Math.min(this.backoff * 2, 30_000)
    }
  }

  stop() { this.stopped = true; this.ws?.close() }

  request(op) {
    const reqId = String(++this.reqId)
    this.ws.send(JSON.stringify({ reqId, ...op }))
    return new Promise((resolve, reject) => this.pending.set(reqId, { resolve, reject })).then(f => {
      if (f.error) throw new Error(f.error.message)
      return f
    })
  }

  fire(op) { this.ws.send(JSON.stringify({ reqId: '0', ...op })) } // req_id 0: no response (typing, deltas)

  onFrame(f) {
    if (f.reqId && f.reqId !== '0') { this.pending.get(f.reqId)?.resolve(f); this.pending.delete(f.reqId); return }
    if (f.conversationUpdated) this.conversations.set(f.conversationUpdated.conversation.id, f.conversationUpdated.conversation)
    if (f.streamCancel) this.streams.get(`${f.streamCancel.conversationId}:${f.streamCancel.streamId}`)?.abort()
    for (const ev of f.events?.events ?? []) this.onEvent(ev).catch(e => console.error(`workspace ${this.workspaceId}:`, e))
  }

  async onEvent(ev) {
    const message = ev.plain?.message
    if (!message || ev.senderId === this.bot || message.streamId) return // E2EE events have no plain text: not readable by bots
    const sender = await this.user(ev.senderId)
    if (sender.isBot) return // never answer other bots: two agents would talk forever
    const conv = await this.conversation(ev.conversationId)
    const mentioned = (message.content?.mentions ?? []).some(m => m.userId === this.bot)
    const root = message.threadRootSeq ?? '0'
    const thread = root !== '0' ? await this.thread(ev.conversationId, root) : null
    const inThread = thread?.some(e => e.senderId === this.bot)
    if (!(conv?.kind === 'DM' || mentioned || inThread)) return

    // In channels and groups the answer goes into a thread on the message; in DMs it stays where it was asked.
    const replyRoot = root !== '0' ? root : (conv?.kind === 'DM' ? '0' : ev.seq)
    const history = thread ?? (await this.request({ getHistory: { conversationId: ev.conversationId, limit: LLM.history } })).events.events ?? []
    await this.answer(ev.conversationId, replyRoot, await this.prompt(history))
  }

  /** The conversation as Chat Completions messages: the bot's own as assistant, everyone else's as named user turns. */
  async prompt(events) {
    const messages = [{ role: 'system', content: LLM.system }]
    for (const e of events.slice(-LLM.history)) {
      const text = e.plain?.message?.content?.text
      if (!text) continue
      if (e.senderId === this.bot) messages.push({ role: 'assistant', content: text })
      else messages.push({ role: 'user', content: `${(await this.user(e.senderId)).name}: ${text}` })
    }
    return messages
  }

  async answer(conversationId, threadRootSeq, messages) {
    const streamId = randomId()
    const key = `${conversationId}:${streamId}`
    const abort = new AbortController()
    this.streams.set(key, abort)
    const thinking = setInterval(() => this.fire({ typing: { conversationId, kind: 'THINKING', threadRootSeq } }), 3000)
    this.fire({ typing: { conversationId, kind: 'THINKING', threadRootSeq } })
    let text = '', buffered = '', started = false, stopped = false, failure = null
    const flush = () => {
      if (!buffered) return
      this.fire({ streamDelta: { conversationId, streamId, text: buffered } })
      buffered = ''
    }
    const ticker = setInterval(flush, 150) // one delta per 150 ms keeps far below the 50 ephemeral ops/s limit
    try {
      for await (const token of complete(messages, abort.signal)) {
        if (!started) {
          started = true
          clearInterval(thinking)
          await this.request({ streamStart: { conversationId, streamId, threadRootSeq } })
        }
        text += token
        buffered += token
        if (buffered.length > 3000) flush() // deltas are at most 4 KiB
      }
    } catch (e) {
      if (abort.signal.aborted) stopped = true
      else failure = e
    } finally {
      clearInterval(thinking)
      clearInterval(ticker)
      this.streams.delete(key)
    }
    if (failure) console.error(`workspace ${this.workspaceId}: model call failed:`, failure.message)
    const final = failure ? `⚠️ The model call failed: ${failure.message}`.slice(0, 500)
      : (text.trim() || (stopped ? '(stopped)' : '(no answer)')).slice(0, 16_000)
    const send = { conversationId, clientMsgId: randomId(), plain: { message: { content: { text: final }, threadRootSeq } } }
    if (started) { flush(); await this.request({ streamEnd: { streamId, final: send } }) } // also after Stop: the partial answer stays
    else { this.fire({ typing: { conversationId, kind: 'STOPPED', threadRootSeq } }); await this.request({ send }) }
  }

  async conversation(id) {
    if (!this.conversations.has(id)) {
      const r = await this.request({ listConversations: { workspaceId: this.workspaceId, limit: 500 } })
      for (const c of r.conversations.conversations ?? []) this.conversations.set(c.id, c)
    }
    return this.conversations.get(id)
  }

  async thread(conversationId, rootSeq) {
    return (await this.request({ getThread: { conversationId, rootSeq, limit: 200 } })).events.events ?? []
  }

  /** Name as shown in this workspace (profile name, else display name, else handle). */
  async user(id) {
    if (!this.names.has(id)) {
      const r = await fetch(new URL(`/v1/workspaces/${this.workspaceId}/members/${id}`, API), { headers: { authorization: `Bearer ${this.token}`, accept: 'application/json' } })
      const m = r.ok ? await r.json() : null
      this.names.set(id, { name: m?.profile?.displayName || m?.user?.displayName || m?.user?.handle || `user ${id}`, isBot: !!m?.user?.isBot })
    }
    return this.names.get(id)
  }
}

// ---- the model: streaming Chat Completions over server-sent events

async function* complete(messages, signal) {
  const r = await fetch(`${LLM.base}/chat/completions`, {
    method: 'POST', signal,
    headers: { 'content-type': 'application/json', ...(LLM.key && { authorization: `Bearer ${LLM.key}` }) },
    body: JSON.stringify({ model: LLM.model, messages, stream: true }),
  })
  if (!r.ok) throw new Error(`${r.status} ${(await r.text()).slice(0, 200)}`)
  const decoder = new TextDecoder()
  let buffer = ''
  for await (const chunk of r.body) {
    buffer += decoder.decode(chunk, { stream: true })
    let newline
    while ((newline = buffer.indexOf('\n')) >= 0) {
      const line = buffer.slice(0, newline).trim()
      buffer = buffer.slice(newline + 1)
      if (!line.startsWith('data:')) continue
      const data = line.slice(5).trim()
      if (data === '[DONE]') return
      const token = JSON.parse(data).choices?.[0]?.delta?.content
      if (token) yield token
    }
  }
}

// Reconnect earlier installations. Last, because class declarations are not hoisted.
for (const workspaceId of Object.keys(installations)) start(workspaceId)

function randomId() { return crypto.getRandomValues(new BigUint64Array(1))[0].toString() }
function fail(msg) { console.error(msg); process.exit(1) }
