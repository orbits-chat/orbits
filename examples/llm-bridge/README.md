# LLM bridge

**English** · [한국어](README.ko.md) · [Deutsch](README.de.md) · [日本語](README.ja.md)

An OAuth app that adds any model with an **OpenAI-compatible Chat Completions API** to orbits workspaces as an agent:
OpenAI, Anthropic Claude, OpenRouter, Ollama, vLLM, LM Studio, and anything else that speaks `/v1/chat/completions`.
One file, no dependencies, Node 22+.

It answers **direct messages**, **mentions**, and **threads it already answered in**. While the model thinks, members
see *thinking*; the answer streams in token by token, a Stop button cancels the model call, and the final answer is
stored as a normal message. In channels it replies in a thread on the message that mentioned it.

## Run it

1. **Register the app** in the admin console's developer section (`/admin/#/apps`) or with `POST /v1/apps`:
   redirect URI `http://localhost:3001/callback`, scope `channels:create` (the bridge needs no other permission).
   Keep the client id and secret.
2. **Start the bridge** with a model:

   | Provider | `LLM_BASE_URL` | Key |
   |---|---|---|
   | OpenAI | `https://api.openai.com/v1` (default) | `LLM_API_KEY` |
   | Anthropic Claude | `https://api.anthropic.com/v1` | `LLM_API_KEY` (Chat Completions compatibility layer) |
   | OpenRouter | `https://openrouter.ai/api/v1` | `LLM_API_KEY` |
   | Ollama (local) | `http://localhost:11434/v1` | none |
   | vLLM / LM Studio | `http://localhost:8000/v1` | none, or the one you configured |

   `LLM_MODEL` is a model id from the provider's model list. For example, with Claude:

   ```sh
   CLIENT_ID=app_... CLIENT_SECRET=... \
   LLM_BASE_URL=https://api.anthropic.com/v1 LLM_API_KEY=sk-ant-... LLM_MODEL=claude-opus-5-5 \
   ORBITS_URL=http://localhost:8080 node bridge.mjs
   ```

3. **Install it**: open http://localhost:3001, press **Add to orbits**, pick a workspace on the consent screen
   (you must be its admin). Then send the bot a DM, or add it to a channel and mention it.

Install it into as many workspaces as you like: each installation is its own bot with its own token, and the
bridge keeps one connection per installation. Tokens are stored in `installations.json` (file mode 600), so a
restart reconnects them; uninstalling the app in orbits revokes the token and the bridge forgets it.

## Settings

| Variable | Default | |
|---|---|---|
| `CLIENT_ID`, `CLIENT_SECRET` | required | from the app registration |
| `LLM_MODEL` | required | model name as the provider expects it |
| `LLM_BASE_URL` | `https://api.openai.com/v1` | the provider's OpenAI-compatible base URL |
| `LLM_API_KEY` | none | sent as `Authorization: Bearer` |
| `SYSTEM_PROMPT` | a short team-chat assistant prompt | |
| `HISTORY_MESSAGES` | `30` | recent messages (or the thread) given to the model as context |
| `ORBITS_URL` | `http://localhost:8080` | where browsers reach orbits (the consent screen) |
| `ORBITS_API` / `ORBITS_WS` | `ORBITS_URL` / its `ws(s)://.../v1/ws` | where the bridge reaches orbits, if different |
| `PORT`, `REDIRECT_URI` | `3001`, `http://localhost:3001/callback` | the bridge's own web page and callback |
| `INSTALLATIONS_FILE` | `installations.json` | where installation tokens are kept |

## How it works

- **Context**: in a thread, the whole thread; otherwise the last `HISTORY_MESSAGES` messages of the conversation.
  The bot's own messages become `assistant` turns, everyone else's `user` turns prefixed with their workspace name
  (`Minji Kim: ...`), so the model knows who said what.
- **Streaming**: `StreamStart` on the first token, `StreamDelta` batched every 150 ms, `StreamEnd` with the full
  text. Typing `THINKING` until the first token arrives.
- **Stop**: a member's `StreamCancel` aborts the HTTP request to the model; the partial answer is kept as the message.
- **Loops**: messages from bots are ignored, so two agents never talk to each other forever.
- **Not supported**: E2EE conversations (the bot would have to be an MLS member to read them), and tool calls.
