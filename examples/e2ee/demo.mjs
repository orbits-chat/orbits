// SPDX-License-Identifier: Apache-2.0
// End-to-end encryption demo (D7): real MLS (RFC 9420) clients, alice and bob (and later bob's laptop), each holding only their own
// keys. Everything between them goes through an orbits server, which orders commits and stores ciphertext but never
// sees a key or a plaintext. Run against a fresh server (alice must be its first account):
//
//   npm install && ORBITS_HTTP=http://localhost:8080 ORBITS_WS=ws://localhost:8080/v1/ws node demo.mjs
import {
  createApplicationMessage, createCommit, createGroup, decode, defaultCredentialTypes, defaultProposalTypes, encode,
  generateKeyPackage, generateKeyPackageWithKey, generateSignatureKeyPair, getCiphersuiteImpl, joinGroup,
  mlsMessageDecoder, mlsMessageEncoder, nodeTypes, processKeyPackage, processMessage, protocolVersions,
  unsafeTestingAuthenticationService, wireformats, zeroOutUint8Array,
} from 'ts-mls'

const HTTP = process.env.ORBITS_HTTP ?? 'http://localhost:8080'
const WS = process.env.ORBITS_WS ?? 'ws://localhost:8080/v1/ws'
const impl = await getCiphersuiteImpl('MLS_128_DHKEMX25519_AES128GCM_SHA256_Ed25519')
// shortcut: accepts any credential; a real client verifies identities (e.g. key transparency or safety numbers).
const context = { cipherSuite: impl, authService: unsafeTestingAuthenticationService }

const b64 = bytes => Buffer.from(bytes).toString('base64')
const unb64 = s => new Uint8Array(Buffer.from(s, 'base64'))
const mlsBytes = message => b64(encode(mlsMessageEncoder, message))
const randomId = () => crypto.getRandomValues(new BigUint64Array(1))[0].toString()
const say = (who, text) => console.log(`${who.padEnd(6)} │ ${text}`)

// The decrypted bytes are a serialized orbits.v1.Plain (D7). This demo only needs Plain.message.content.text,
// field 1 at every level, so it hand-rolls those few protobuf bytes instead of pulling in a protobuf library.
const varint = n => { const out = []; while (n > 127) { out.push((n & 127) | 128); n >>>= 7 } out.push(n); return out }
const field1 = bytes => Uint8Array.from([0x0a, ...varint(bytes.length), ...bytes])
const encodePlainText = text => field1(field1(field1(new TextEncoder().encode(text))))
function decodePlainText(buf) {
  for (let depth = 0; depth < 3; depth++) {
    if (buf[0] !== 0x0a) return null
    let len = 0, shift = 0, i = 1
    for (; buf[i] & 128; i++, shift += 7) len |= (buf[i] & 127) << shift
    len |= buf[i] << shift
    buf = buf.subarray(i + 1, i + 1 + len)
  }
  return new TextDecoder().decode(buf)
}

async function rest(method, path, body, token) {
  const r = await fetch(HTTP + path, {
    method,
    headers: { 'content-type': 'application/json', accept: 'application/json', ...(token && { authorization: `Bearer ${token}` }) },
    body: body && JSON.stringify(body),
  })
  const json = await r.json()
  if (!r.ok) throw new Error(`${path}: ${json.message}`)
  return json
}

/** One device: a WebSocket over the JSON subprotocol, plus its own MLS state. */
class Device {
  constructor(name, auth) {
    Object.assign(this, { name, auth, reqId: 0, pending: new Map(), waiters: [] })
  }

  async connect() {
    this.ws = new WebSocket(WS, 'orbits.v1.json')
    this.ws.onmessage = e => {
      const f = JSON.parse(e.data)
      if (f.reqId && this.pending.has(f.reqId)) { this.pending.get(f.reqId)(f); this.pending.delete(f.reqId); return }
      this.waiters = this.waiters.filter(w => !w(f))
    }
    await new Promise(r => { this.ws.onopen = r })
    const ready = await this.request({ auth: { token: this.auth.token, protocolVersion: 1 } })
    if (ready.error) throw new Error(ready.error.message)
  }

  request(op) {
    const reqId = String(++this.reqId)
    this.ws.send(JSON.stringify({ reqId, ...op }))
    return new Promise(r => this.pending.set(reqId, r)).then(f => { if (f.error) throw new Error(`${this.name}: ${f.error.message}`); return f })
  }

  /** Resolves with the first push for which pick returns something. */
  next(pick) {
    return new Promise(resolve => this.waiters.push(f => { const v = pick(f); if (v) resolve(v); return !!v }))
  }

  async newKeyPackage() {
    const credential = { credentialType: defaultCredentialTypes.basic, identity: new TextEncoder().encode(this.auth.user.handle) }
    this.keys = await generateKeyPackage({ credential, cipherSuite: impl })
    return this.keys
  }

  async encrypt(conversationId, text) {
    const { newState, message, consumed } = await createApplicationMessage({ context, state: this.group, message: encodePlainText(text) })
    this.group = newState
    consumed.forEach(zeroOutUint8Array)
    return this.request({ send: {
      conversationId, clientMsgId: randomId(),
      ciphertext: { epoch: this.group.groupContext.epoch.toString(), mlsMessage: mlsBytes(message) },
      countsAsUnread: true, // a top-level message: tell the server so unread counts stay exact (one bit of metadata)
    } })
  }

  async decrypt(ciphertext) {
    const result = await processMessage({ context, state: this.group, message: decode(mlsMessageDecoder, unb64(ciphertext.mlsMessage)) })
    this.group = result.newState
    result.consumed.forEach(zeroOutUint8Array)
    return decodePlainText(result.message)
  }
}

console.log('─── setup: accounts and a workspace (plain REST) ───')
const aliceAuth = await rest('POST', '/v1/auth/signup', { handle: 'alice', email: 'alice@example.com', password: 'password123', deviceName: 'alice laptop' })
const ws = await rest('POST', '/v1/workspaces', { name: 'E2EE demo' }, aliceAuth.token)
const invite = await rest('POST', `/v1/workspaces/${ws.id}/invites`, {}, aliceAuth.token)
const bobAuth = await rest('POST', '/v1/auth/signup', { handle: 'bob', email: 'bob@example.com', password: 'password123', inviteCode: invite.code, deviceName: 'bob phone' })
const alice = new Device('alice', aliceAuth)
const bob = new Device('bob', bobAuth)
await alice.connect(); await bob.connect()
say('alice', `device ${aliceAuth.deviceId} online`); say('bob', `device ${bobAuth.deviceId} online`)

console.log('\n─── 1. bob publishes a KeyPackage (public key material only) ───')
const bobKeys = await bob.newKeyPackage()
await bob.request({ uploadKeyPackages: { keyPackages: [mlsBytes({ keyPackage: bobKeys.publicPackage, wireformat: wireformats.mls_key_package, version: protocolVersions.mls10 })] } })
say('bob', 'uploaded 1 KeyPackage; private keys never leave this process')

console.log('\n─── 2. alice creates an E2EE conversation and an MLS group, adds bob ───')
const conv = (await alice.request({ createConversation: { workspaceId: ws.id, kind: 'DM', memberIds: [bobAuth.user.id], e2ee: true } })).conversations.conversations[0]
say('alice', `conversation ${conv.id} created with e2ee=${conv.e2ee}, server epoch ${conv.mlsEpoch ?? 0}`)
const aliceKeys = await alice.newKeyPackage()
alice.group = await createGroup({ context, groupId: new TextEncoder().encode(`orbits-conversation-${conv.id}`), keyPackage: aliceKeys.publicPackage, privateKeyPackage: aliceKeys.privatePackage })
const claimed = (await alice.request({ claimKeyPackages: { userIds: [bobAuth.user.id] } })).keyPackages.items
say('alice', `claimed ${claimed.length} KeyPackage(s) for bob (device ${claimed[0].deviceId})`)
const bobKp = decode(mlsMessageDecoder, unb64(claimed[0].keyPackage))
const addBob = await processKeyPackage({ context, state: alice.group, keyPackage: bobKp.keyPackage })
const committed = await createCommit({ context, state: alice.group, extraProposals: [addBob], ratchetTreeExtension: true })
committed.consumed.forEach(zeroOutUint8Array)
const welcomeFor = bob.next(f => f.mlsWelcome)
await alice.request({ submitCommit: {
  conversationId: conv.id, clientMsgId: randomId(),
  commit: { epoch: alice.group.groupContext.epoch.toString(), commit: mlsBytes(committed.commit) },
  welcome: mlsBytes(committed.welcome), welcomeDeviceIds: [claimed[0].deviceId],
} })
alice.group = committed.newState
say('alice', `server accepted the commit; MLS epoch is now ${alice.group.groupContext.epoch}`)

console.log('\n─── 3. bob joins from the Welcome in his mailbox ───')
const welcome = await welcomeFor
bob.group = await joinGroup({ context, welcome: decode(mlsMessageDecoder, unb64(welcome.welcome)).welcome, keyPackage: bobKeys.publicPackage, privateKeys: bobKeys.privatePackage })
await bob.request({ ackWelcomes: { ids: [welcome.id] } })
say('bob', `joined at epoch ${bob.group.groupContext.epoch}; acknowledged welcome ${welcome.id}`)

console.log('\n─── 4. encrypted messages ───')
const secret = 'The launch code is 0000 🤫'
const bobGets = bob.next(f => f.events?.events.find(e => e.ciphertext && e.senderId === aliceAuth.user.id))
await alice.encrypt(conv.id, secret)
say('alice', `sent: "${secret}"`)
const onWire = await bobGets
say('server', `stored and relayed ${unb64(onWire.ciphertext.mlsMessage).length} bytes of ciphertext: ${onWire.ciphertext.mlsMessage.slice(0, 48)}…`)
say('bob', `decrypted: "${await bob.decrypt(onWire.ciphertext)}"`)

const reply = '받았어. 서버는 이 문장을 못 읽어 🔐'
const aliceGets = alice.next(f => f.events?.events.find(e => e.ciphertext && e.senderId === bobAuth.user.id))
await bob.encrypt(conv.id, reply)
say('bob', `sent: "${reply}"`)
say('alice', `decrypted: "${await alice.decrypt((await aliceGets).ciphertext)}"`)

console.log('\n─── 5. what the server enforces ───')
try {
  await alice.request({ send: { conversationId: conv.id, clientMsgId: randomId(), plain: { message: { content: { text: 'plaintext?' } } } } })
} catch (e) { say('server', `refused plaintext in an E2EE conversation (${e.message.split(': ')[1]})`) }
try {
  await alice.request({ send: { conversationId: conv.id, clientMsgId: randomId(), ciphertext: { epoch: '0', mlsMessage: b64([1, 2, 3]) } } })
} catch (e) { say('server', `refused a ciphertext for a stale epoch (${e.message.split(': ')[1]})`) }

console.log('\n─── 6. bob signs in on a laptop: it asks to join, alice verifies and adds it (docs/e2ee-devices.md) ───')
const laptopAuth = await rest('POST', '/v1/auth/login', { handle: 'bob', password: 'password123', deviceName: 'bob laptop' })
const laptop = new Device('laptop', laptopAuth)
await laptop.connect()
// One identity (signature) key for the device's whole life, used in every KeyPackage it makes.
const identity = await generateSignatureKeyPair(impl)
const announced = alice.next(f => f.deviceAdded)
await laptop.request({ publishIdentityKey: { signatureKey: b64(identity.publicKey) } })
const added = await announced
say('alice', `told: bob has a new device ${added.deviceId} with identity key ${added.signatureKey.slice(0, 16)}…`)
const laptopCredential = { credentialType: defaultCredentialTypes.basic, identity: new TextEncoder().encode(`u:${laptopAuth.user.id}:d:${laptopAuth.deviceId}`) }
const laptopKeys = await generateKeyPackageWithKey({ credential: laptopCredential, signatureKeyPair: identity, cipherSuite: impl })
await laptop.request({ uploadKeyPackages: { keyPackages: [mlsBytes({ keyPackage: laptopKeys.publicPackage, wireformat: wireformats.mls_key_package, version: protocolVersions.mls10 })] } })
const asked = alice.next(f => f.joinRequested)
await laptop.request({ requestJoin: { conversationId: conv.id } })
say('laptop', `not in the MLS group yet: asked to join (JoinRequested reaches alice as ${JSON.stringify(await asked)})`)

// Alice checks that the KeyPackage she claims carries the identity key the server lists for that device.
const listed = (await alice.request({ listUserDevices: { userIds: [bobAuth.user.id] } })).userDevices.devices.find(d => d.deviceId === laptopAuth.deviceId)
const claimedLaptop = (await alice.request({ claimKeyPackages: { userIds: [bobAuth.user.id] } })).keyPackages.items.find(i => i.deviceId === laptopAuth.deviceId)
const laptopKp = decode(mlsMessageDecoder, unb64(claimedLaptop.keyPackage)).keyPackage
if (b64(laptopKp.leafNode.signaturePublicKey) !== listed.signatureKey) throw new Error('identity key mismatch: refusing to add')
say('alice', `the claimed KeyPackage is signed with the listed identity key (${new TextDecoder().decode(laptopKp.leafNode.credential.identity)}); adding it`)
const addLaptop = await processKeyPackage({ context, state: alice.group, keyPackage: laptopKp })
const addCommit = await createCommit({ context, state: alice.group, extraProposals: [addLaptop], ratchetTreeExtension: true })
const laptopWelcome = laptop.next(f => f.mlsWelcome)
const bobSeesAdd = bob.next(f => f.events?.events.find(e => e.mlsCommit && e.senderId === aliceAuth.user.id))
await alice.request({ submitCommit: {
  conversationId: conv.id, clientMsgId: randomId(),
  commit: { epoch: alice.group.groupContext.epoch.toString(), commit: mlsBytes(addCommit.commit) },
  welcome: mlsBytes(addCommit.welcome), welcomeDeviceIds: [laptopAuth.deviceId],
} })
alice.group = addCommit.newState
bob.group = (await processMessage({ context, state: bob.group, message: decode(mlsMessageDecoder, unb64((await bobSeesAdd).mlsCommit.commit)) })).newState
const w = await laptopWelcome
laptop.group = await joinGroup({ context, welcome: decode(mlsMessageDecoder, unb64(w.welcome)).welcome, keyPackage: laptopKeys.publicPackage, privateKeys: laptopKeys.privatePackage })
await laptop.request({ ackWelcomes: { ids: [w.id] } })
say('laptop', `joined at epoch ${laptop.group.groupContext.epoch}; bob's phone applied the commit too (epoch ${bob.group.groupContext.epoch})`)
const laptopGets = laptop.next(f => f.events?.events.find(e => e.ciphertext && e.senderId === aliceAuth.user.id))
await alice.encrypt(conv.id, 'Welcome, laptop 💻')
say('laptop', `decrypted: "${await laptop.decrypt((await laptopGets).ciphertext)}"`)

console.log('\n─── 7. bob removes the laptop: alice commits its removal ───')
const removedNotice = alice.next(f => f.deviceRemoved)
await rest('DELETE', `/v1/devices/${laptopAuth.deviceId}`, undefined, bobAuth.token)
const gone = await removedNotice
const leaf = alice.group.ratchetTree.findIndex(n => n?.nodeType === nodeTypes.leaf && b64(n.leaf.signaturePublicKey) === listed.signatureKey) / 2
const removeCommit = await createCommit({ context, state: alice.group, extraProposals: [{ proposalType: defaultProposalTypes.remove, remove: { removed: leaf } }] })
await alice.request({ submitCommit: { conversationId: conv.id, clientMsgId: randomId(),
  commit: { epoch: alice.group.groupContext.epoch.toString(), commit: mlsBytes(removeCommit.commit) } } })
alice.group = removeCommit.newState
say('alice', `DeviceRemoved(${gone.deviceId}) → committed the removal of leaf ${leaf}; epoch ${alice.group.groupContext.epoch}, the laptop holds no key for it`)

console.log('\nDONE: MLS clients, devices that come and go, one server that only ever held ciphertext.')
process.exit(0)
