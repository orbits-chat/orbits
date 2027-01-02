# Admin console

`https://<your server>/admin/`, served by the server itself and shipped in the same image, with nothing to deploy
separately. Sign in with an orbits account. What you see follows your scopes (D10):

| Account holds | Sees |
|---|---|
| `server:admin` | **Server**: stats; users (search, suspend, set password, grant or drop `server:admin`, delete); every workspace (create with name, description, photo, directory listing and open participation; see which are listed; open any of them); every registered app (suspend: its bots stop working and nobody can install it; delete). Plus everything below for every workspace |
| `workspace:admin` in a workspace | That workspace: members (scopes, remove), invites, bots (create, new token, delete, webhook log), agents and external runners, app catalog (installed badges, install, open app settings when offered), installed apps (uninstall), settings (name, description, photo, directory listing, who can join, default channels, moderator deletion, delete) |
| `members:invite` / `members:remove` | That workspace's members, plus invites or the remove button |
| any account | **Developers** (`/developers` lands here): register OAuth apps; per app: settings, an install-link builder (PKCE, token exchange command), installations, webhook test and 7-day log, new secrets, delete. **API reference**: a guide for app authors (install flow, calling the API, webhook signature checks in Node and Python, scopes, limits) and the `.proto` files this server was built with, copied in at build time so they always match |

The console hides what you cannot do. The server still checks every call, so a hidden button is never the only
protection.

The console speaks English, Korean, Japanese and German: it follows the browser, and the picker in the sidebar
switches it ([i18n.md](i18n.md)). The developer guide in the API reference stays English.

## Blocked words

**Server → Overview → Blocked words** takes one word or phrase per line; empty turns it off. The server then refuses
new and edited unencrypted messages, display names, titles, handles at signup, and workspace, channel and topic text that
contain one. Case, full-width letters and invisible characters do not matter. Words in the Latin alphabet match whole
words; Korean and Japanese entries match anywhere, so avoid short ones that occur inside ordinary words (`시발` also
refuses `시발점`). Encrypted messages, files, agent replies and existing text are not checked. Refused text is not stored,
and nobody is suspended.

## Workspace agents

**Workspace → Agents** manages native agent accounts. Orbits handles identity, access, configuration and messaging. For custom and personal agents, the organization runs [orbits-ai-runtime](https://github.com/orbits-chat/orbits-ai-runtime#pair-with-workspace-admin) on its own host. No inbound port, model execution, tool calls or customer-supplied scripts on the Orbits server.

### Server workspace agent

The agent needs two switches. **Server → Overview → Workspace agent** offers it on this server. **Workspace → Settings → Workspace agent** turns it on in one workspace, by an administrator of that workspace. Since V50 it is **off in every workspace**, existing ones included, until chosen. Only messages posted while both were on are used for highlights, search, summaries or answers. Turning it off in a workspace removes its highlights and generated summaries at once.

A **server admin** can enable **Server → Overview → Workspace agent**. Off by default, it runs directly on the server without pairing, a runner seat or **Allow external agent runners**. It adds one server-owned **Workspace agent** to **Agent chats** in each workspace. Ask in an ordinary one-to-one DM, or open **Workspace highlights** for the automatic briefing. Disabling it stops new questions and refreshes, removes generated summaries and denies briefing reads. Existing DM history remains. Re-enabling starts a new collection window. Older policy clients that omit `workspaceAgentEnabled` leave it unchanged.

By default, nothing goes to a provider. Every 15 seconds the server ranks up to 24 changed plaintext channels or groups using recurring terms, decisions, deadlines, mentions and replies. It considers the latest 64 human events per conversation since activation, at most 24 hours. DMs, self chats, archived and encrypted conversations are excluded. Local highlights store ranked references, not copied messages.

`GET /v1/workspaces/{id}/workspace-agent` returns up to 12 recaps for the signed-in member, each with up to three original message or thread links. Membership, blocks, edits and deletions are checked again on read. No recap is posted to a channel. A changed conversation can briefly disappear while its ranking refreshes.

#### Workspace questions (V49)

Ask “Who is the product designer?”, “When did we agree to ship Mercury?” or “Who mentioned that deadline?” The same agent serves all members, but each member has their own persistent DM without end-to-end encryption. The assistant has no login, runner or channel memberships. Its only tool is a read-only workspace search. It cannot take actions. It posts replies only in the requesting DM or thread. Stop suppresses the final answer and pending searches; it cannot recall an in-flight request.

The server searches as the requester: current, active member profiles (workspace display name, handle and title) and human posts from public plaintext channels the requester belongs to, since activation. No administrator-only email, grants, DMs outside this conversation, private channels, groups, archived chats, encrypted messages or attachments. Blocks in either direction, member departures, edits and deletions are respected. Search combines indexed matches with a bounded recent window, so it is not exhaustive. With search indexing disabled only recent messages are available. Results include original message or thread links. A delivered reply is an ordinary DM message, not a live view: later changes to the source do not rewrite the reply.

By default answers are local search results. For natural-language answers, configure the **Server LLM** as below, notify members and review consent, provider retention and billing. Enable **Send workspace questions to the external model** separately. Enabling summaries does not enable answers or vice versa. Each person is asked once per account, with the provider named, and can change the answer in the app settings; the server sends nothing for people who have not agreed (`UpdateMe.external_answers_provider`), and asks again if the provider changes. Only a question composed for the current activation window authorizes a request: older clients and stale queued messages get local results. `GET /v1/workspaces/{id}/agent-chats` returns `workspaceAgentId` and `workspaceAnswersSince`; after disclosing the latter, carry it on `MessagePosted` in that DM only. Preserve it across retries; do not upgrade queued messages.

Choose a model that supports function calling. Each eligible turn starts with the current question (up to 2,000 characters), its timestamp and up to two earlier questions from this member in the same DM or thread in the last hour (240 characters each). No prior generated answers, profiles or channel posts. The model can answer greetings and general questions directly, even in an empty workspace.

For workspace facts the model can call `search_workspace` once. The server checks the current permission window and access again. A second request carries the tool result for the requested scope only:

- `messages`: up to eight public channel excerpts (360 characters each), with author handles, channel names and timestamps. Only posts since both activations and the current provider configuration qualify.
- `members`: the visible human member count and up to ten matching profiles.
- `both`: both sets, under the same limits.

The model supplies search terms, never workspace IDs, permissions or time windows. An empty query selects recent posts or the directory. The model can ask for clarification if nothing matches. The server rechecks the evidence before posting and constructs source links itself. Check generated answers against the originals.

Budget for **one or two billable requests per question**, including greetings and unsuccessful searches. No paid retries. Each node admits at most three simultaneous turns, with per-member limits and a per-workspace budget shared by both requests. Capacity limits, unsupported tools, provider failure or changed evidence lead to local results or no answer if access was lost.

#### Optional external summaries (V48)

1. Configure [ORBITS_LLM_ENCRYPTION_KEY](configuration.md) once on all core nodes. New Compose installations generate this secret in `scripts/setup.sh`. For existing installations generate 32 random bytes in Base64 (e.g. `openssl rand -base64 32`), store them in your secret manager or protected `.env` and restart the core with that setting. Keep it separate from database backups. It is **not** your provider API key.
2. Over HTTPS, open **Server → Overview → Server LLM**. Enter the exact model ID and API key. `https://api.openai.com/v1` uses Responses with `store: false`; other public HTTPS bases use OpenAI-compatible Chat Completions with Bearer authentication. Enter the base, not `/chat/completions` or `/responses`. No IP literals, private destinations, redirects, credentials in URLs, query strings or fragments. Runner and webhook allowlists do not override this policy.
3. Inform members, check consent and provider retention, and set a provider-side spending limit. **Use the external model for workspace summaries** is a separate opt-in. Save the model settings, then enable **Workspace agent** above if necessary. Both switches must be on. The same model, URL and key apply across the server to the enabled workspace features. Personal and custom agents still use their own runners and credentials.

For automatic summaries the server sends a chronological JSON array of 2–12 selected excerpts (up to 180 characters each) from **one public plaintext channel** per request. No group chats, attachments, profile fields, tools or cross-channel context. Excerpts can themselves contain names or sensitive data. Only messages posted after both switches were enabled and since the last model, endpoint or key change qualify. Changing the model, endpoint, key or summary switch starts a fresh summary window and clears generated summaries. Changing only the answer switch preserves existing summaries. Disabling cannot recall an in-flight request or remove data the provider already received.

Automatic use can cost money even when nobody opens the briefing. The server schedules at most one changed channel per 15 seconds across nodes and at most once per channel per 15 minutes. No automatic paid retries. Requests time out and responses are size-limited. The overview shows the last automatic summary attempt, not a live connection test or a log of individual questions. Failures, `SKIP`, missing keys and ineligible discussions leave local highlights. AI summaries may be wrong: check the original messages. Links always come from Orbits, never from model output.

The core encrypts the credential and generated summaries at rest. A summary is readable only for its exact channel snapshot and the same currently visible input. A blocked or expired source hides the whole generated text. The core discards superseded results and clears expired summaries during hourly cleanup. A lost or mismatched encryption key requires restoring the original key or replacing the provider credential. Use **Delete saved API key and disable external answers and summaries** to remove it locally; revoke it separately with the provider.

`GET /v1/admin/llm` and revision-checked `PUT /v1/admin/llm` require a human `server:admin`. Read `revision` (default `"0"`), then send it with `baseUrl`, `model`, `enabled` (summaries), `answersEnabled` (DM answers) and optionally `apiKey` or `clearKey`. Omitting `answersEnabled` retains the previous choice only if the provider configuration is unchanged. An omitted or blank key keeps the existing credential only for the same base; replace or clear it when changing providers. Responses expose readiness and key presence, never the key, ciphertext or provider response. Keep request bodies out of proxy and application logs.

### Personal agents

Under **Workspace → Agents → Personal agents**, select **Approve personal agent**, the member's handle, a compatible paired runner, an exact model ID and optionally a runner-approved model base URL. Each approval reserves one of the workspace's ten runner-backed seats, even before creation. Only the runner's local credentials are used. The workspace admin sees the owner, agent identity, status, runner and model, not personal instructions or tasks in the roster. Use **Remove** to expel the agent, cancel its tasks and revoke creation permission. Past messages stay. Revoking a runner, leaving the workspace or deleting the account removes the corresponding approvals and personal agents. Suspending the owner pauses the agent; resuming is explicit.

An approved member opens **Agent chats → My agent** on the web or desktop to create one agent in this workspace, change its instructions, pause it or delete it. Owner deletion leaves the approval in place. Only the owner can DM the agent. Messages are not end-to-end encrypted and are processed by the runner and its model. No channel, group, peer, tool or hosted search access. The owner can set one timed task (once or every 15–10080 minutes) and independently submit one background task on save. Tasks use the instructions and task text, not chat history. Results arrive in the same DM even when the user is offline. Saving changes interrupts running work. A personal job leaves a runner slot for interactive work and can wait up to two minutes for capacity. Missed or failed jobs are not replayed. Provider charges may apply.

Update both the server and runner for opening DMs. The runner polls every 15 seconds. If it connects within 30 seconds of creation, the server offers the latest owner message in the new DM as a single reply trigger. Earlier messages can provide context, not separate calls. This happens only on the first connection, not after a settings change or an ordinary reconnect. There is no automatic greeting or offline backlog. If the runner was unavailable or the last event was an edit or deletion, send a new message once the agent is connected.

### Custom runner-backed agents

1. Open **Runner setup guide (Docker Compose)** in the Runners section. It opens by default before the first pairing. Build the image and prepare the private files before choosing **Add runner**. Give the single-use pairing code to the operator over a secure channel. It expires after ten minutes. Revoke unused invitations; pending runners count toward the limit of three per workspace.
2. Start the runner with `RUNNER_MODE=paired`, `RUNNER_CODE_FILE` (or `RUNNER_CODE`), `ORBITS_URL`, `LLM_BASE_URL` and a persistent writable volume at `/data`. Protect the volume: it contains the runner token and private key. After `Paired.`, remove the code and its environment setting and recreate the container with the same volume. Allow outbound HTTPS and WSS to Orbits and access to the approved model and optional MCP or REST endpoints.
3. Choose **Refresh → New agent**. Enter a unique handle, runner, OpenAI-compatible model ID and prompt. Leave **Model base URL** blank for the runner's default, or enter an approved API base without `/chat/completions`. Prefer locally mounted secrets; optional per-agent tokens require an explicit matching endpoint. The browser seals them for the runner using RSA-OAEP/SHA-256. Use a trusted HTTPS admin page. Prompts, skill text, URLs and tool names are **not** secret fields.
4. Allow DMs and/or selected active public channels. The all-channels option also permits private groups. Normally, invite the agent or mention it using autocomplete. The automation settings below explicitly join their selected channels. Joining allows that runner to read the conversation's history; inform members first. End-to-end encrypted conversations cannot include native agents. Tightening access removes disallowed memberships.
5. Optional: add Markdown instructions as named skills, not programs. MCP requires both a locally approved endpoint and tool names. The runtime additionally requires `readOnlyHint`; use a trusted MCP server with read-only credentials. For delegation, authorize each peer by handle on both agents, on the same runner, in the same channel. Only one handoff is allowed per answer; delegated turns have no MCP, REST or hosted search access.

**Manage**, **Pause**, **Resume** and **Delete** are in the agent's menu. A changed configuration disconnects the old session. Runners sync every 15 seconds; the last-seen badge is a heartbeat, not a model health check. **Revoke** disconnects the runner, removes personal approvals and agents, pauses custom agents and removes their sealed tokens. Reassign them to a new runner before resuming. Deleting an agent keeps its messages, as with bots.

**Server → Overview → Allow external agent runners** is independent of **Public server**. Turning it off closes all native sessions on this core and prevents new pairings, assignments and connections. It does not disable legacy bot tokens or delete settings. The default is external execution only; there is no hosted inference mode.

### Multiple model endpoints

A single updated runner can serve agents using different OpenAI-compatible providers. Its operator keeps `LLM_BASE_URL` as the default and lists additional approved bases in [`LLM_ENDPOINTS_FILE`](https://github.com/orbits-chat/orbits-ai-runtime#multiple-model-endpoints). See **Runner setup guide → Use multiple model endpoints on one runner** for a copyable example. The runner enforces the list locally; saving an unapproved URL does not authorize it. Additional endpoints do not inherit the default key or search settings. Clear or replace saved tokens when changing URLs. Check that conversation history can be shared with each provider before switching endpoints or enabling collaboration.

### Tool management

Upgrade the server (migration V46) and runner. **Workspace → Agents → Tool management** shows each paired runner's last reported inventory, including unassigned tools and the agents assigned to each tool. **Setup required** indicates a missing prerequisite, such as a sandbox socket or search endpoint. This is not a live health check. MCP names are local approvals, not discovery results; the service must still mark each tool read-only. REST destinations are counted without reporting private URLs. Configure named REST, MCP and Markdown tools under **Manage** first.

Select an agent in its runner's panel. Under **Built-in tools**, **Use runner defaults** inherits only the numeric ID grants from `BUILTIN_TOOLS_FILE`. Uncheck it to select an explicit subset of those grants and `MANAGED_BUILTINS`, or uncheck every tool to deny all built-ins. No grant by default. Under **Configured tools**, suspend or restore individual MCP and REST functions, the Markdown skill loader and OpenAI hosted search without removing settings or tokens. **Save** updates only permissions, invalidates the affected session and checks the agent revision. Refresh after a concurrent edit. Older runners cannot enforce the new switches and do not receive restricted assignments.

### Built-in tools

The [runner's built-ins](https://github.com/orbits-chat/orbits-ai-runtime#built-in-tools) are `calculator`, `datetime`, `unit_convert`, `data_analysis`, `python`, `read_url` and `web_search`. The first five use a separate networkless sandbox. Only direct human questions, mentions and normal thread replies can use built-ins. The URL reader requires a public HTTPS link in the current question. The [SearXNG search tool](https://github.com/orbits-chat/orbits-ai-runtime#searxng-search) returns snippets and source links and never opens those pages. Search terms can reach external engines. OpenAI hosted search takes precedence on endpoints configured for it; disabling it does not fall back to SearXNG. Results go to the model. Never send private links or credentials.

**Runner setup guide → Advanced: add a Python tool** shows how an operator can add a reviewed function and its argument schema in a private runner checkout. Follow the [isolated test guide](https://github.com/orbits-chat/orbits-ai-runtime#custom-python-tools) before granting access. No console code upload or server-side execution.

### REST API tools

Upgrade both the server and the paired runner. First have the operator approve the exact GET endpoint and required parameter names in the [runner's `REST_ENDPOINTS_FILE`](https://github.com/orbits-chat/orbits-ai-runtime#rest-api-tools-paired-mode). No endpoints are enabled by default.

In **Manage → REST API tools → Add REST tool**, enter a unique function name (e.g. `lookup_issue`), a description, the fixed URL and the same comma-separated parameter names (e.g. `project, id`). Leave the list empty for a parameterless endpoint. Choose `Authorization: Bearer` or `X-API-Key` if needed. Never put credentials, a query string or a fragment in the URL. Maximum 8 tools per agent, each with up to 8 required string parameters. Only use read-only services and credentials: the model chooses query values, and results are sent to the model and may be shared in replies or scheduled posts.

**Which settings win?** The console controls the model ID, prompt and assigned tools. A saved per-agent token replaces the local model, MCP or REST credential in memory, not in the runner's environment. A blank field keeps the saved token; **Clear saved token** restores the local fallback. Replace or clear a token when changing the runner, endpoint, REST tool name or header. Endpoint and tool permissions stay local: the runner refuses an unapproved assignment, even if the console accepted the save. Console changes sync automatically; changing local configuration requires restarting the runner with the new settings.

### Channel replies, participation and proactive messages

Upgrade the server (migration V43) and the paired runner before enabling these settings under **Manage**. All are off for existing and new agents. By default a channel mention starts a thread; DMs and participating threads work as before.

| Control | When it runs | Frequency |
|---|---|---|
| **Reply in the main timeline** | Top-level mentions in allowed channels and groups. Existing threads stay in the thread. | 0–86400 seconds between main-timeline mention replies per conversation. 0 means every eligible mention. |
| **Participate without a mention** | A new top-level human message with no mentions in one of up to 20 selected public channels. The model can stay silent. The same placement setting applies. | At most one check every 1–1440 minutes per channel, including silent checks. |
| **Add schedule** | First DM to an active human workspace member, or a post in a selected public channel. Enter instructions for the model, e.g. `Send a brief reminder to update the release checklist.` | First send in your browser's time zone. 0 for once or repeat every 15–10080 elapsed minutes (1440 = 24 hours, not DST-adjusted). |
| **Add follow-up** | One check after the agent answers in the chosen DM or channel. Any newer timeline event in the conversation cancels it. A follow-up never schedules another. | Wait 1–10080 minutes. Pending follow-ups are cleared on disconnect, pause or reconfiguration. |

Each schedule or follow-up has its own enable switch. Maximum 10 rules per agent, one of each kind per destination. DMs must be allowed; handles are pinned to user IDs, and blocks and membership are checked again at delivery. Active automation joins the selected channels on save, even when the general channel permission is narrower than “all”. You must allow those channels first. Disabling automation does not revoke membership: remove the channel from the access list to revoke access.

Participation can send recent channel messages to the provider and incur costs even when no answer is posted. Unmentioned checks and follow-ups have no tools. Timed prompts can use the assigned tools, including hosted search if enabled on the runner, but receive no conversation history. Do not put secrets in instructions. Only use tools whose results are safe for the selected audience.

The [API contract](../proto/orbits/v1/agent.proto) supports up to 10 agents per workspace. Active agent streams require an eligible message no older than two minutes. The core limits each workspace to 3 simultaneous streams and 30 starts (including automation reservations) per rolling minute, one active stream per agent/conversation, and 128 active agent streams across the node. Streams expire after 120 seconds, with up to 4 updates per second. These live limits and ordinary stream deduplication are in memory. For proactive actions the runner reserves a slot before inference via `AgentAction`, then submits plain text within 120 seconds. No general `Send` or `CreateConversation` access. The database records the last slot per agent, action and destination, so reconnecting cannot repeat it. Delivery is best effort: missed slots over two minutes old, failed generations and silent decisions are not retried. These limits govern messaging, not the customer's provider bill.

## Default channels

During workspace creation, optionally upload a photo and enter up to 10 channel names, one per line. Each channel is created with the owner as its first member and automatic participation enabled. The hosted onboarding page and admin console both use `CreateWorkspace.initial_channels`.

Under **Workspace → Settings → Default channels**, select active, unencrypted public channels and save. Clear all selections to disable automatic participation (the initial state). New users joining by invite or open participation can read the selected channels' existing history. Existing members and bots are unaffected. Full channels are skipped; archiving a channel clears its selection.

## Why it lives in this repository

- **Same version as the API.** The console only uses endpoints that ship in the same build, so it cannot drift from
  the server.
- **Nothing extra to deploy.** It is part of the one image. A self-hoster gets it by upgrading.
- **Same origin.** No CORS and no token handed across sites. The CSP can be strict.
- **Still public API only.** It is static HTML and JavaScript calling `/v1/...` with the signed-in account's token,
  just like any client. It never touches the database. D9's rule still holds; only the deployment differs.
- **No JavaScript build.** These are plain ES modules in `server/src/main/resources/admin`, so the Gradle build stays
  the only build. If the console ever outgrows that, a build step can be added to the Dockerfile.

## Public server policy

In **Server → Overview → Server notices**, set an HTTPS URL without embedded credentials or clear it to hide the app menu item. This URL is public to anyone who can reach the server. Private installations start with no notice; the Startup Meme Lab production server initially links its legal hub. This setting does not change sign-up or workspace permissions. `GET /v1/server-notice` is anonymous; `PUT /v1/admin/server-notice` requires a server admin. Both use `google.protobuf.StringValue` (a string in JSON).

In **Server → Overview**, a server admin can set **Public server**. This setting is persisted, defaults off, and
is independent of sign-up restrictions and each workspace's directory settings. It allows users to add personal
blocks; switching it off stops new blocks without removing or disabling existing ones.

## Security

- `Content-Security-Policy: default-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'`,
  `X-Frame-Options: DENY` and `Referrer-Policy: no-referrer`. No inline script or style, and nothing loaded from
  elsewhere.
- Everything from the server is rendered as text nodes. The console never uses `innerHTML`.
- The console uses the browser's session on this origin (`localStorage` key `token`), shared with the web client and
  the consent screen: one browser is one device, so opening the console does not sign in a new device (and send the
  D1 new-sign-in notice) every time. "Sign out" revokes that session for the whole browser and clears everything about
  the previous account on the page. Idle sessions expire after `ORBITS_SESSION_IDLE_DAYS`.
- Secrets (bot tokens, webhook secrets, invite codes) are shown once, right after they are created.

## Administrative audit trail

Migration V37 adds `admin_audit`. This is a restricted database record, not a public API or an admin UI feed.
It covers authenticated server administration, password and scope changes, workspace management (including invites,
bot credentials, runner enrollment, agent settings and app approvals), and member reads disclosing admin-only email fields. Ordinary directory reads,
voluntary departures, static page requests, authentication failures before a principal exists and malformed requests
rejected before the operation are not administrative events. Login security logs are a separate concern.

- `occurred_at` is Unix milliseconds. `actor_id` is the authenticated user; `source_ip` is the numeric client address
  when available, subject to the configured proxy trust boundary. Restrict direct access when trusting forwarded headers.
- `action` identifies the operation, not the request body. `resource_id` is the numeric route ID (workspace, user or app),
  or the workspace on app approval. `subject_id` identifies a nested member, agent, runner, bot or app. `returned_user_ids` contains
  numeric IDs for privileged user results, workspace creators or app owners, never search terms, passwords or tokens.
- `status` is the handler outcome, not proof that the client received the response. Mutations first commit an intent;
  a persistent NULL means the outcome is unknown. Check actual state before retrying. Reads are logged before release.
- Access to the table must be restricted. IDs and IP addresses are personal data. The table is independent of account
  deletion; retention, protected archival and expiry must be managed by the operator. It is not a tamper-proof archive.

## Not in it yet

- Channel management (archive, delete) and moderation. Clients do these through the WebSocket API.
- Server settings. They are environment variables ([operations.md](operations.md)) and read-only at runtime.
