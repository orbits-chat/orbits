// SPDX-License-Identifier: Apache-2.0
// Minimal AI-agent example for orbits (D8). No dependencies: Node 22+ has a global WebSocket.
//
//   ORBITS_TOKEN=<bot token> ORBITS_URL=ws://localhost:8080/v1/ws node agent.mjs
//
// It answers every message it can see with a streamed reply plus feedback buttons, shows THINKING while it
// "thinks", stops when a user presses Stop, and replaces the buttons once someone clicks one.
// Swap think() for a call to your LLM, and forward its tokens as StreamDelta frames.

const url = process.env.ORBITS_URL ?? 'ws://localhost:8080/v1/ws';
const token = process.env.ORBITS_TOKEN ?? fail('ORBITS_TOKEN is required');

const ws = new WebSocket(url, 'orbits.v1.json'); // JSON subprotocol: plain objects, no protobuf library
const pending = new Map();
const cancelled = new Set(); // "conversation:stream" pairs a user stopped
const answers = new Map();   // seq of each answer -> its text, to edit the buttons away later
let reqId = 0;
let me;

/** A request whose response we wait for. */
const request = op => new Promise(resolve => {
  const id = String(++reqId);
  pending.set(id, resolve);
  ws.send(JSON.stringify({ reqId: id, ...op }));
});
/** req_id 0: the server sends no response. Used for typing and stream deltas. */
const fire = op => ws.send(JSON.stringify(op));

ws.onopen = async () => {
  const r = await request({ auth: { token, protocolVersion: 1 } });
  if (r.error) fail(r.error.message);
  me = r.ready.user;
  console.log(`agent online as @${me.handle}`);
};

ws.onmessage = e => {
  const f = JSON.parse(e.data);
  if (f.reqId && pending.has(f.reqId)) { pending.get(f.reqId)(f); pending.delete(f.reqId); return; }
  if (f.streamCancel) cancelled.add(`${f.streamCancel.conversationId}:${f.streamCancel.streamId}`);
  for (const ev of f.events?.events ?? []) {
    if (ev.senderId !== me?.id) onEvent(ev).catch(err => console.error(err));
  }
};

ws.onclose = () => fail('disconnected');

async function onEvent(ev) {
  const conv = ev.conversationId;
  const action = ev.plain?.action;
  if (action) {
    // Replace the message without its buttons, so feedback is given once.
    const seq = action.targetSeq;
    if (answers.has(seq)) {
      await request({ send: { conversationId: conv, clientMsgId: randomId(), plain: { edit: { targetSeq: seq, content: { text: answers.get(seq) } } } } });
      answers.delete(seq);
    }
    return send(conv, action.value === 'up' ? 'Thanks for the feedback! 🙌' : 'Sorry about that. I will try harder 🙏');
  }

  const message = ev.plain?.message;
  if (!message?.content?.text) return;

  fire({ typing: { conversationId: conv, kind: 'THINKING' } });
  await sleep(700);

  const streamId = String(Date.now());
  const thread = message.threadRootSeq ?? '0';
  await request({ streamStart: { conversationId: conv, streamId, threadRootSeq: thread } });
  let text = '';
  for (const token of think(message.content.text).split(/(?<= )/)) {
    if (cancelled.has(`${conv}:${streamId}`)) { text += ' …(stopped)'; break; }
    fire({ streamDelta: { conversationId: conv, streamId, text: token } });
    text += token;
    await sleep(90);
  }
  const r = await request({ streamEnd: { streamId, final: {
    conversationId: conv, clientMsgId: randomId(),
    plain: { message: { threadRootSeq: thread, content: { text, blocks: [
      { button: { actionId: 'feedback-up', label: '👍 Helpful', value: 'up', style: 'PRIMARY' } },
      { button: { actionId: 'feedback-down', label: '👎 Not helpful', value: 'down' } },
    ] } } },
  } } });
  if (r.error) return console.error(r.error);
  answers.set(r.sendResult.seq, text);
}

/** Stand-in for an LLM. */
function think(input) {
  return `You said: "${input}". This answer is streamed to you token by token over orbits' agent protocol: ` +
    `StreamStart, a StreamDelta per token, then StreamEnd stores the final message with these buttons. ` +
    `Press Stop while I am talking to cancel me.`;
}

function send(conversationId, text) {
  return request({ send: { conversationId, clientMsgId: randomId(), plain: { message: { content: { text } } } } });
}

function randomId() { return crypto.getRandomValues(new BigUint64Array(1))[0].toString(); }
function sleep(ms) { return new Promise(r => setTimeout(r, ms)); }
function fail(msg) { console.error(msg); process.exit(1); }
