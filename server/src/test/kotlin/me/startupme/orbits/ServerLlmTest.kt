package me.startupme.orbits

import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod.Companion.Get
import io.ktor.http.HttpMethod.Companion.Post
import io.ktor.http.HttpMethod.Companion.Put
import io.ktor.server.testing.ApplicationTestBuilder
import java.net.http.HttpRequest
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.Flow
import kotlin.test.*
import me.startupme.orbits.db.Tables.SERVER_POLICY as S
import me.startupme.orbits.proto.v1.*

class ServerLlmTest {
    private val key = llmEncryptionKey(Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() }))
    private val path = "/v1/admin/llm"
    private val update = SetServerLlm.newBuilder().setModel("test-model").setBaseUrl("https://api.openai.com/v1")
        .setApiKey("provider-fixture").setAnswersEnabled(true).build()

    @Test fun `no provider or usable key by default`() = orbitsTest {
        assertFailsWith<IllegalArgumentException> { llmEncryptionKey("bad-key") }
        val admin = signup("owner").token
        val initial = rest(Get, path, admin).parse(ServerLlm.newBuilder())
        assertFalse(initial.encryptionReady || initial.keyStored || initial.answersEnabled)
        assertEquals(400, rest(Put, path, admin, update).status.value)
    }

    @Test fun `settings are for server admins, revision checked, write only and bound to one endpoint`() = orbitsTest(Settings(llmEncryptionKey = key)) {
        val t = team("owner", "member")
        val admin = t["owner"].token
        val member = t["member"].token
        rest(Put, "/v1/workspaces/${t.workspace.id}/members/${t["member"].user.id}/scopes", admin,
            SetScopes.newBuilder().addScopes(Scopes.WORKSPACE_ADMIN).build()).parse(Ok.newBuilder())
        assertEquals(401, rest(Get, path).status.value)
        assertEquals(403, rest(Get, path, member).status.value)
        assertEquals(403, rest(Put, path, member, update).status.value)
        for (url in listOf("http://model.example/v1", "https://127.0.0.1/v1", "https://localhost/v1", "https://user@model.example/v1",
            "https://model.example/v1?a=b", "https://model.example/v1#x", "https://model.example/v1/chat/completions")) {
            assertEquals(400, rest(Put, path, admin, update.toBuilder().setBaseUrl(url).build()).status.value)
        }
        assertEquals(400, rest(Put, path, admin, update.toBuilder().clearApiKey().build()).status.value)
        val saved = rest(Put, path, admin, update)
        assertEquals("no-store", saved.headers["Cache-Control"])
        assertFalse(update.apiKey in saved.bodyAsText())
        val state = rest(Get, path, admin).parse(ServerLlm.newBuilder()).build()
        assertTrue(state.encryptionReady && state.keyStored && state.answersEnabled && !state.keyUnreadable)
        assertEquals(1, state.revision)
        assertEquals(400, rest(Put, path, admin, update).status.value)
        val s = currentServices!!
        val ciphertext = s.db.tx { it.select(S.LLM_KEY).from(S).fetchSingle().value1() }
        assertFalse(update.apiKey in ciphertext.decodeToString())
        val wrong = ServerModel(s.db, llmEncryptionKey(Base64.getEncoder().encodeToString(ByteArray(32))))
        assertTrue(wrong.settings(s.auth.authenticate(admin)!!).keyUnreadable)
        val next = update.toBuilder().setRevision(1).clearApiKey().setModel("org/next")
        assertEquals("org/next", rest(Put, path, admin, next.build()).parse(ServerLlm.newBuilder()).model)
        assertContentEquals(ciphertext, s.db.tx { it.select(S.LLM_KEY).from(S).fetchSingle().value1() })
        next.setRevision(2).setBaseUrl("https://second.example/v1/")
        assertEquals(400, rest(Put, path, admin, next.build()).status.value)
        next.setApiKey("replacement-fixture")
        assertEquals("https://second.example/v1", rest(Put, path, admin, next.build()).parse(ServerLlm.newBuilder()).baseUrl)
        val cleared = next.setRevision(3).clearApiKey().setClearKey(true).setAnswersEnabled(false).build()
        assertFalse(rest(Put, path, admin, cleared).parse(ServerLlm.newBuilder()).keyStored)
        assertNull(s.db.tx { it.select(S.LLM_KEY).from(S).fetchSingle().value1() })
    }

    private fun body(request: HttpRequest): String = buildString {
        request.bodyPublisher().get().subscribe(object : Flow.Subscriber<ByteBuffer> {
            override fun onSubscribe(s: Flow.Subscription) = s.request(Long.MAX_VALUE)
            override fun onNext(b: ByteBuffer) { append(Charsets.UTF_8.decode(b)) }
            override fun onError(t: Throwable) = throw t
            override fun onComplete() = Unit
        })
    }

    private fun response(text: String) = """{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":${toJson(text)}}]}]}"""

    private fun search(scope: String, query: String) = calls(toJson(mapOf("scope" to scope, "query" to query)))

    private fun calls(vararg arguments: String): String {
        val reasoning = mapOf("type" to "reasoning", "id" to "rs_1", "summary" to emptyList<String>(), "encrypted_content" to "opaque")
        val calls = arguments.mapIndexed { i, args -> mapOf("type" to "function_call", "call_id" to "call_$i", "name" to "search_workspace", "arguments" to args) }
        return toJson(mapOf("status" to "completed", "output" to listOf(reasoning) + calls))
    }

    private class Chat(val owner: Principal, val ws: Long, val agents: Members, val dm: Long, val channel: Long) {
        private val s = currentServices!!
        private var nonce = 0L

        suspend fun send(id: Long, text: String, window: Long = if (id == dm) agents.workspaceAnswersSince else 0L) =
            s.timeline.send(owner, Send.newBuilder().setConversationId(id).setClientMsgId(++nonce).setPlain(Plain.newBuilder()
                .setMessage(MessagePosted.newBuilder().setWorkspaceAnswersSince(window).setContent(Content.newBuilder().setText(text)))).build()).seq

        suspend fun ask(text: String, window: Long = agents.workspaceAnswersSince): String {
            send(dm, text, window)
            s.outbox.drain()
            val reply = s.timeline.history(owner, GetHistory.newBuilder().setConversationId(dm).build()).eventsList.last()
            assertEquals(agents.workspaceAgentId, reply.senderId)
            return reply.plain.message.content.text
        }
    }

    private suspend fun ApplicationTestBuilder.chat(model: ServerModel, base: String = update.baseUrl): Chat {
        val s = currentServices!!
        WorkspaceChat(s.db, s.hub, s.outbox, s.timeline, model, s.settings)
        val t = team("owner")
        val token = t["owner"].token
        val p = s.auth.authenticate(token)!!
        val ws = t.workspace.id
        optInWorkspaceAgent()
        rest(Put, "/v1/admin/server-policy", token, ServerPolicy.newBuilder().setWorkspaceAgentEnabled(true).build()).parse(ServerPolicy.newBuilder())
        model.settings(p, update.toBuilder().setEnabled(false).setAnswersEnabled(true).setBaseUrl(base).build())
        agreeToExternalAnswers()
        val agents = s.agents.chats(p, ws)
        val dm = s.conversations.create(p, CreateConversation.newBuilder().setWorkspaceId(ws).setKind(Conversation.Kind.DM).addMemberIds(agents.workspaceAgentId).build()).id
        val channel = s.conversations.create(p, CreateConversation.newBuilder().setWorkspaceId(ws).setKind(Conversation.Kind.CHANNEL).setName("news").build()).id
        return Chat(p, ws, agents, dm, channel)
    }

    @Test fun `questions leave only while this person agrees to this provider`() = orbitsTest(Settings(llmEncryptionKey = key)) {
        val s = currentServices!!
        var calls = 0
        val chat = chat(ServerModel(s.db, key) { calls++; response("Hello!") })
        suspend fun choose(provider: String) = s.profiles.updateMe(chat.owner, UpdateMe.newBuilder().setExternalAnswersProvider(provider).build())
        suspend fun consent() = s.agents.chats(chat.owner, chat.ws).workspaceAnswersConsent
        val provider = s.agents.chats(chat.owner, chat.ws).workspaceAnswersProvider
        assertEquals(AnswersConsent.ANSWERS_CONSENT_AGREED, consent())
        choose("")
        assertEquals(AnswersConsent.ANSWERS_CONSENT_DECLINED, consent())
        chat.ask("Hi") // the client still sends the window
        assertEquals(0, calls)
        assertFailsWith<ApiError> { choose("someone else") }
        choose(provider)
        assertEquals("Hello!", chat.ask("Hi again"))
        assertEquals(1, calls)
        s.db.tx { it.execute("update users set external_answers = 'old.example'") }
        assertEquals(AnswersConsent.ANSWERS_CONSENT_UNASKED, consent())
        chat.ask("Still there?")
        assertEquals(1, calls)
    }

    @Test fun `conversation starts without workspace evidence and an empty search can clarify`() = orbitsTest(Settings(llmEncryptionKey = key)) {
        val s = currentServices!!
        val inputs = mutableListOf<String>()
        val model = ServerModel(s.db, key) { request ->
            inputs += body(request)
            when (inputs.size) {
                1 -> response("반가워요!")
                2 -> response("A planet close to the Sun.")
                3 -> search("messages", "Nebula")
                4 -> response("Which release channel should I look for?")
                else -> response("Invented [1]")
            }
        }
        val chat = chat(model)
        assertEquals("반가워요!", chat.ask("안녕하세요"))
        assertEquals(1, inputs.size)
        chat.send(chat.channel, "Mercury confidential schedule")
        assertEquals("A planet close to the Sun.", chat.ask("What is the planet Mercury?"))
        assertEquals(2, inputs.size)
        assertTrue("안녕하세요" in inputs.last() && "반가워요" !in inputs.last())
        assertEquals("Which release channel should I look for?", chat.ask("When are we shipping Nebula?"))
        assertEquals(4, inputs.size)
        assertTrue(inputs.take(3).all { "\"tools\"" in it && "search_workspace" in it && "\"parallel_tool_calls\":false" in it })
        assertTrue(inputs.all { "\"store\":false" in it && "confidential schedule" !in it && "@owner" !in it && "activeMemberCount" !in it })
        assertTrue("function_call_output" in inputs.last() && "\"tools\"" !in inputs.last() && "opaque" in inputs.last())
        assertFalse("Invented" in chat.ask("Mercury")) // A direct answer cannot cite a source it never requested.
        assertEquals(5, inputs.size)
    }

    @Test fun `compatible chat calls receive only the requested scope and use the model query`() = orbitsTest(Settings(llmEncryptionKey = key)) {
        val s = currentServices!!
        val requests = mutableListOf<HttpRequest>()
        val model = ServerModel(s.db, key) { request ->
            requests += request
            val args = toJson(mapOf("scope" to if (requests.size == 1) "members" else "messages", "query" to "Mercury"))
            when (requests.size) {
                1, 3 -> """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[
                    {"id":"call_2","type":"function","function":{"name":"search_workspace","arguments":${toJson(args)}}}]}}]}"""
                2 -> """{"choices":[{"finish_reason":"stop","message":{"content":"The designer is Pat."}}]}"""
                else -> """{"choices":[{"finish_reason":"stop","message":{"content":"We ship Monday [1]."}}]}"""
            }
        }
        val chat = chat(model, "https://model.test/v1")
        s.profiles.updateProfile(chat.owner, chat.ws, UpdateProfile.newBuilder().setDisplayName("Pat").setTitle("Mercury designer").build())
        val seq = chat.send(chat.channel, "Mercury launches Monday")
        assertEquals("The designer is Pat.", chat.ask("Who designed the innermost planet project?"))
        val reply = chat.ask("When do we ship it?")
        assertTrue("We ship Monday [1]." in reply && "?c=${chat.channel}&seq=$seq" in reply)
        assertEquals(4, requests.size)
        assertTrue(requests.all { it.uri().toString() == "https://model.test/v1/chat/completions" })
        val inputs = requests.map(::body)
        assertTrue(listOf(inputs[0], inputs[2]).all { "\"function\":{\"name\":\"search_workspace\"" in it && "Mercury" !in it })
        assertTrue(listOf(inputs[1], inputs[3]).all { "\"tool_call_id\":\"call_2\"" in it && "\"tools\"" !in it && "\"role\":\"assistant\"" in it })
        assertTrue("Mercury designer" in inputs[1] && "activeMemberCount" in inputs[1] && "Monday" !in inputs[1])
        assertTrue("Mercury launches Monday" in inputs[3] && "designer" !in inputs[3] && "activeMemberCount" !in inputs[3])
    }

    @Test fun `only one valid read-only call can run and summaries never use tools`() = orbitsTest(Settings(llmEncryptionKey = key)) {
        val s = currentServices!!
        val admin = s.auth.authenticate(signup("admin").token)!!
        val valid = search("messages", "release")
        var reply = valid
        var attempts = 0
        var lookups = 0
        val model = ServerModel(s.db, key) { attempts++; reply }
        model.settings(admin, update.toBuilder().setAnswersEnabled(true).build())
        val policy = s.db.tx { it.selectFrom(S).fetchSingle() }
        suspend fun run() = model.answer(policy, "{}") { lookups++; "{}" }
        val args = """{"scope":"both","query":"release"}"""
        for (invalid in listOf(valid.replace("search_workspace", "read_url"), valid.replace("call_0", ""),
            search("all", "release"), search("members", "x".repeat(241)), search("both", "bad\nquery"),
            calls("""{"scope":"both","query":"release","workspaceId":"other"}"""), calls("""{"scope":"both","query":null}"""),
            calls("invalid"), calls(args, args),
            response("https://example.test"), response(update.apiKey))) {
            reply = invalid
            attempts = 0
            assertNull(run())
            assertEquals(1, attempts)
            assertEquals(0, lookups)
        }
        reply = valid
        attempts = 0
        assertNull(run()) // Repeated call instead of a final answer.
        assertEquals(2, attempts)
        assertEquals(1, lookups)
    }

    @Test fun `revoking external answers during the first request prevents the tool continuation`() = orbitsTest(Settings(llmEncryptionKey = key)) {
        val s = currentServices!!
        val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
        val pause = java.util.concurrent.Semaphore(0)
        val model = ServerModel(s.db, key) { request ->
            requests += body(request)
            if (requests.size == 1) check(pause.tryAcquire(6, java.util.concurrent.TimeUnit.SECONDS))
            search("both", "")
        }
        val chat = chat(model)
        chat.send(chat.channel, "Mercury leaves tomorrow")
        chat.send(chat.dm, "What is the latest news?")
        kotlinx.coroutines.withTimeout(5000) { while (requests.isEmpty()) kotlinx.coroutines.delay(10) }
        model.settings(chat.owner, update.toBuilder().setRevision(1).clearApiKey().setEnabled(false).setAnswersEnabled(false).build())
        pause.release()
        s.outbox.drain()
        assertTrue("Mercury" !in requests.single())
    }

    @Test fun `workspace chat requires separate approval and rechecks live evidence before posting or stopping`() = orbitsTest(Settings(llmEncryptionKey = key, publicUrl = "https://chat.test")) {
        val s = currentServices!!
        val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
        val pause = java.util.concurrent.Semaphore(0)
        val model = ServerModel(s.db, key) { request ->
            requests += body(request)
            if (requests.size >= 4) check(pause.tryAcquire(6, java.util.concurrent.TimeUnit.SECONDS))
            if (requests.size % 2 == 1) search("both", "Phoenix") else response("Phoenix ships Friday [1]")
        }
        WorkspaceChat(s.db, s.hub, s.outbox, s.timeline, model, s.settings)
        val t = team("owner", "member", "blocked")
        val admin = t["owner"].token
        val member = t["member"].token
        val base = "/v1/workspaces/${t.workspace.id}"
        val (a, _) = connect(admin)
        val (b, _) = connect(member)
        val (other, _) = connect(t["blocked"].token)
        suspend fun directory() = rest(Get, "$base/agent-chats", member).parse(Members.newBuilder())
        suspend fun create(kind: Conversation.Kind, peer: Long, name: String = "") = a.request(ClientFrame.newBuilder()
            .setCreateConversation(CreateConversation.newBuilder().setWorkspaceId(t.workspace.id).setKind(kind).setName(name)
                .apply { if (peer > 0) addMemberIds(peer) })).conversations.conversationsList.single().id
        var id = 0L
        suspend fun say(conn: Conn, conversation: Long, text: String, version: Long = 0, root: Long = 0): Long {
            val msg = MessagePosted.newBuilder().setContent(Content.newBuilder().setText(text)).setThreadRootSeq(root).setWorkspaceAnswersSince(version)
            val r = conn.request(ClientFrame.newBuilder().setSend(Send.newBuilder().setConversationId(conversation).setClientMsgId(++id)
                .setPlain(Plain.newBuilder().setMessage(msg))))
            assertTrue(r.hasSendResult(), r.error.message)
            return r.sendResult.seq
        }
        val channel = create(Conversation.Kind.CHANNEL, t["member"].user.id, "release")
        val enable = ServerPolicy.newBuilder().setAgentsDisabled(true).setPublicServer(true).setWorkspaceAgentEnabled(true).build()
        optInWorkspaceAgent()
        rest(Put, "/v1/admin/server-policy", admin, enable).parse(ServerPolicy.newBuilder())
        val assistant = directory().workspaceAgentId
        val dm = b.request(ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder().setWorkspaceId(t.workspace.id)
            .setKind(Conversation.Kind.DM).addMemberIds(assistant))).conversations.conversationsList.single().id
        suspend fun replies(): List<MessagePosted> {
            s.outbox.drain()
            return b.request(ClientFrame.newBuilder().setGetHistory(GetHistory.newBuilder().setConversationId(dm)))
                .events.eventsList.filter { it.senderId == assistant }.map { it.plain.message }
        }
        rest(Put, path, admin, update.toBuilder().setAnswersEnabled(false).build()).parse(ServerLlm.newBuilder())
        assertEquals(0L, directory().workspaceAnswersSince)
        say(a, channel, "Phoenix before external consent")
        val qa = update.toBuilder().clearApiKey().setRevision(1).setEnabled(false).setAnswersEnabled(true).build()
        val modelState = rest(Put, path, admin, qa).parse(ServerLlm.newBuilder())
        assertTrue(modelState.answersEnabled && !modelState.enabled)
        val version = directory().workspaceAnswersSince
        assertTrue(version > 0)
        assertEquals(AnswersConsent.ANSWERS_CONSENT_UNASKED, directory().workspaceAnswersConsent)
        agreeToExternalAnswers()
        rest(Put, "$base/profile", admin, UpdateProfile.newBuilder().setTitle("Phoenix engineer").setDisplayName("Phoenix lead").build()).parse(Member.newBuilder())
        val root = say(a, channel, "Launch date?")
        val seq = say(a, channel, "Phoenix old proposal", root = root)
        assertTrue(a.request(ClientFrame.newBuilder().setSend(Send.newBuilder().setConversationId(channel).setClientMsgId(++id)
            .setPlain(Plain.newBuilder().setEdit(MessageEdited.newBuilder().setTargetSeq(seq).setContent(Content.newBuilder().setText("Phoenix confirmed Friday")))))).hasSendResult())
        say(a, create(Conversation.Kind.CHANNEL, 0, "hidden"), "Phoenix restricted")
        say(a, create(Conversation.Kind.GROUP, t["member"].user.id), "Phoenix private group")
        say(a, create(Conversation.Kind.DM, t["member"].user.id), "Phoenix private DM")
        assertTrue(a.request(ClientFrame.newBuilder().setAddMembers(AddMembers.newBuilder().setConversationId(channel)
            .addUserIds(t["blocked"].user.id))).hasConversations())
        say(other, channel, "Phoenix blocked message")
        rest(Put, "/v1/me/blocks/${t["blocked"].user.id}", member).parse(BlockedUsers.newBuilder())
        say(b, dm, "Phoenix local-only secret")
        val localReply = replies().single().content.text
        assertTrue("Phoenix confirmed Friday" in localReply && "blocked message" !in localReply)
        assertTrue(requests.isEmpty())
        say(b, dm, "Who owns Phoenix and when is it due?", version)
        val first = replies().last()
        assertTrue(first.streamId > 0 && "Phoenix ships Friday [1]" in first.content.text)
        assertTrue("https://chat.test/?c=$channel&seq=$seq&thread=$root" in first.content.text)
        assertEquals(2, requests.size)
        assertTrue("Who owns Phoenix" in requests.first() && "Phoenix confirmed" !in requests.first() && "Phoenix lead" !in requests.first())
        assertTrue(listOf("function_call_output", "Phoenix confirmed Friday", "Phoenix lead", "Phoenix engineer").all { it in requests.last() })
        assertTrue(listOf("old proposal", "restricted", "private group", "private DM", "blocked message", "before external", "local-only", "@example.com", update.apiKey).none { text -> requests.any { text in it } })
        say(b, dm, "What about the date?", version)
        suspend fun waitForModel(n: Int) = kotlinx.coroutines.withTimeout(5000) { while (requests.size < n) kotlinx.coroutines.delay(10) }
        waitForModel(4)
        assertTrue("Who owns Phoenix" in requests.last() && "Phoenix ships Friday" !in requests.last() && "Phoenix confirmed Friday" in requests.last())
        assertTrue(a.request(ClientFrame.newBuilder().setRemoveMember(RemoveMember.newBuilder().setConversationId(channel).setUserId(t["member"].user.id))).hasOk())
        pause.release()
        assertFalse("Friday" in replies().last().content.text)
        val trigger = say(b, dm, "Who owns Phoenix?", version)
        waitForModel(5)
        var start = b.push(ServerFrame.BodyCase.STREAM_START).streamStart
        while (start.triggerSeq != trigger) start = b.push(ServerFrame.BodyCase.STREAM_START).streamStart
        assertTrue(b.request(ClientFrame.newBuilder().setStreamCancel(StreamCancel.newBuilder().setConversationId(dm).setStreamId(start.streamId))).hasOk())
        pause.release()
        assertEquals(3, replies().size)
        assertEquals(5, requests.size)
        a.close(); b.close(); other.close()
    }

    @Test fun `stale questions stay local and model failures or invented sources fall back to the original`() = orbitsTest(Settings(llmEncryptionKey = key)) {
        val s = currentServices!!
        val inputs = mutableListOf<String>()
        val model = ServerModel(s.db, key) { request ->
            inputs.add(body(request))
            when (inputs.size) {
                1, 4 -> search("messages", "Mercury")
                2 -> response("Invented [99]")
                3 -> error("provider unavailable")
                else -> response("Invented without reference")
            }
        }
        val chat = chat(model)
        model.settings(chat.owner, update.toBuilder().setEnabled(false).setAnswersEnabled(true).setModel("next").setRevision(1).clearApiKey().build())
        val version = s.agents.chats(chat.owner, chat.ws).workspaceAnswersSince
        assertTrue(version > chat.agents.workspaceAnswersSince)
        chat.send(chat.channel, "Mercury leaves tomorrow")
        assertTrue("Mercury leaves tomorrow" in chat.ask("Mercury queued locally"))
        assertTrue(inputs.isEmpty())
        for (expected in listOf(2, 3, 5)) {
            val text = chat.ask("When is Mercury due?", version)
            assertEquals(expected, inputs.size)
            assertTrue("Mercury leaves tomorrow" in text && "Invented" !in text)
        }
        assertTrue(inputs.none { "queued locally" in it })
    }

    private fun read(channel: String, hours: Int) = calls(toJson(mapOf("channel" to channel, "hours" to hours))).replace("search_workspace", "read_channel")

    @Test fun `a channel is summarized only when asked, from posts this person can read`() = orbitsTest(Settings(llmEncryptionKey = key)) {
        val s = currentServices!!
        val requests = mutableListOf<String>()
        var call = ""
        var final = ""
        val chat = chat(ServerModel(s.db, key) { request ->
            requests += body(request)
            if (requests.size % 2 == 1) call else response(final)
        })
        suspend fun create(name: String, kind: Conversation.Kind = Conversation.Kind.CHANNEL) = s.conversations.create(chat.owner,
            CreateConversation.newBuilder().setWorkspaceId(chat.ws).setKind(kind).setName(name).build()).id
        val launch = create("launch")
        val first = chat.send(launch, "We ship on Friday")
        val typo = chat.send(launch, "Minji edits app.tsx on Mnday")
        s.timeline.send(chat.owner, Send.newBuilder().setConversationId(launch).setClientMsgId(900).setPlain(Plain.newBuilder().setEdit(
            MessageEdited.newBuilder().setTargetSeq(typo).setContent(Content.newBuilder().setText("Minji edits app.tsx on Monday")))).build())
        val gone = chat.send(launch, "Deleted remark")
        s.timeline.redact(chat.owner, Redact.newBuilder().setConversationId(launch).setSeq(gone).build())
        chat.send(chat.channel, "Unrelated news")
        chat.send(create("private", Conversation.Kind.GROUP), "Private group remark")
        // Nothing leaves until somebody asks.
        s.workspaceBriefs.refresh(); s.outbox.drain()
        assertTrue(requests.isEmpty())

        call = read("#Launch", 24)
        final = "Ship on Friday. [1]\nMinji edits app.tsx on Monday. [2]"
        val summary = chat.ask("Summarize launch today")
        assertTrue(summary.startsWith(final) && "?c=$launch&seq=$first" in summary, summary)
        val sent = requests.last().substringAfter("function_call_output")
        assertTrue(sent.indexOf("We ship on Friday") in 0..<sent.indexOf("app.tsx on Monday"))
        assertTrue(listOf("Mnday", "Deleted remark", "Unrelated news", "Private group remark", "truncated").none { it in sent })
        assertEquals(true, s.db.tx { it.select(S.LLM_LAST_OK).from(S).fetchSingle().value1() })

        // Without a channel: every joined public channel, and a summary needs no citation.
        call = read("", 24)
        final = "Friday launch and some news."
        assertEquals(final, chat.ask("What happened today?"))
        assertTrue("Unrelated news" in requests.last() && "We ship on Friday" in requests.last() && "Private group remark" !in requests.last())
    }

    @Test fun `an unclear channel name offers the joined ones and an invented link is dropped`() = orbitsTest(Settings(llmEncryptionKey = key)) {
        val s = currentServices!!
        val requests = mutableListOf<String>()
        var call = read("marketing", 24)
        var final = "Did you mean news?"
        val chat = chat(ServerModel(s.db, key) { request -> requests += body(request); if (requests.size % 2 == 1) call else response(final) })
        s.conversations.create(chat.owner, CreateConversation.newBuilder().setWorkspaceId(chat.ws).setKind(Conversation.Kind.GROUP).setName("hidden").build())
        chat.send(chat.channel, "We met at 3")
        assertEquals(final, chat.ask("Summarize marketing"))
        val offered = requests.last().substringAfter("function_call_output")
        assertTrue("news" in offered && "hidden" !in offered && "We met" !in offered)
        call = read("news", 24)
        final = "See evil.com for details."
        assertFalse("evil" in chat.ask("Summarize news"))
    }

    @Test fun `a long channel gives the latest 50 posts within the period and says so`() = orbitsTest(Settings(llmEncryptionKey = key)) {
        val s = currentServices!!
        val requests = mutableListOf<String>()
        var final = "Busy day."
        val chat = chat(ServerModel(s.db, key) { request -> requests += body(request); if (requests.size % 2 == 1) read("news", 2) else response(final) })
        for (i in 1..55) chat.send(chat.channel, "Update number $i.")
        assertEquals("Busy day.", chat.ask("Summarize news"))
        val sent = requests.last().substringAfter("function_call_output")
        assertTrue("truncated" in sent && "Update number 55." in sent && "Update number 6." in sent && "Update number 5." !in sent)
        final = "All done. [51]"
        assertFalse(final in chat.ask("Summarize news again"))
    }

    @Test fun `the old summary switch is ignored and highlights stay on the server`() = orbitsTest(Settings(llmEncryptionKey = key)) {
        val admin = signup("owner").token
        val saved = rest(Put, path, admin, update.toBuilder().setEnabled(true).setAnswersEnabled(false).build()).parse(ServerLlm.newBuilder())
        assertFalse(saved.enabled || saved.answersEnabled)
        assertTrue(saved.keyStored)
    }
}
