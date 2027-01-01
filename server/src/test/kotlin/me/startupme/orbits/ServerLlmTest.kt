package me.startupme.orbits

import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod.Companion.Delete
import io.ktor.http.HttpMethod.Companion.Get
import io.ktor.http.HttpMethod.Companion.Post
import io.ktor.http.HttpMethod.Companion.Put
import java.net.http.HttpRequest
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.Flow
import kotlin.test.*
import me.startupme.orbits.db.Tables.SERVER_POLICY as S
import me.startupme.orbits.db.Tables.WORKSPACE_RECAPS as R
import me.startupme.orbits.proto.v1.*

class ServerLlmTest {
    private val key = llmEncryptionKey(Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() }))
    private val path = "/v1/admin/llm"
    private val update = SetServerLlm.newBuilder().setModel("test-model").setBaseUrl("https://api.openai.com/v1")
        .setApiKey("provider-fixture").setEnabled(true).build()

    @Test fun `no provider or usable key by default`() = orbitsTest {
        assertFailsWith<IllegalArgumentException> { llmEncryptionKey("bad-key") }
        val admin = signup("owner").token
        val initial = rest(Get, path, admin).parse(ServerLlm.newBuilder())
        assertFalse(initial.encryptionReady || initial.keyStored || initial.enabled)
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
        assertTrue(state.encryptionReady && state.keyStored && state.enabled && !state.keyUnreadable)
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
        val cleared = next.setRevision(3).clearApiKey().setClearKey(true).setEnabled(false).build()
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

    @Test fun `workspace chat requires separate approval and rechecks live evidence before posting or stopping`() = orbitsTest(Settings(llmEncryptionKey = key, publicUrl = "https://chat.test")) {
        val s = currentServices!!
        val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
        val pause = java.util.concurrent.Semaphore(0)
        val model = ServerModel(s.db, key) { request ->
            requests += body(request)
            if (requests.size > 1) check(pause.tryAcquire(6, java.util.concurrent.TimeUnit.SECONDS))
            """{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"Phoenix ships Friday [1]"}]}]}"""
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
        rest(Put, "/v1/admin/server-policy", admin, enable).parse(ServerPolicy.newBuilder())
        val assistant = directory().workspaceAgentId
        val dm = b.request(ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder().setWorkspaceId(t.workspace.id)
            .setKind(Conversation.Kind.DM).addMemberIds(assistant))).conversations.conversationsList.single().id
        suspend fun replies(): List<MessagePosted> {
            s.outbox.drain()
            return b.request(ClientFrame.newBuilder().setGetHistory(GetHistory.newBuilder().setConversationId(dm)))
                .events.eventsList.filter { it.senderId == assistant }.map { it.plain.message }
        }
        rest(Put, path, admin, update).parse(ServerLlm.newBuilder())
        assertEquals(0L, directory().workspaceAnswersSince)
        say(a, channel, "Phoenix before external consent")
        val qa = update.toBuilder().clearApiKey().setRevision(1).setEnabled(false).setAnswersEnabled(true).build()
        val modelState = rest(Put, path, admin, qa).parse(ServerLlm.newBuilder())
        assertTrue(modelState.answersEnabled && !modelState.enabled)
        val version = directory().workspaceAnswersSince
        assertTrue(version > 0)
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
        val input = requests.single()
        assertTrue(listOf("Who owns Phoenix", "Phoenix confirmed Friday", "Phoenix lead", "Phoenix engineer").all { it in input })
        assertTrue(listOf("old proposal", "restricted", "private group", "private DM", "blocked message", "before external", "local-only", "@example.com", update.apiKey).none { it in input })
        say(b, dm, "What about the date?", version)
        suspend fun waitForModel(n: Int) = kotlinx.coroutines.withTimeout(5000) { while (requests.size < n) kotlinx.coroutines.delay(10) }
        waitForModel(2)
        assertTrue("Who owns Phoenix" in requests.last() && "Phoenix ships Friday" !in requests.last())
        assertTrue(a.request(ClientFrame.newBuilder().setRemoveMember(RemoveMember.newBuilder().setConversationId(channel).setUserId(t["member"].user.id))).hasOk())
        pause.release()
        assertFalse("Friday" in replies().last().content.text)
        val trigger = say(b, dm, "Who owns Phoenix?", version)
        waitForModel(3)
        var start = b.push(ServerFrame.BodyCase.STREAM_START).streamStart
        while (start.triggerSeq != trigger) start = b.push(ServerFrame.BodyCase.STREAM_START).streamStart
        assertTrue(b.request(ClientFrame.newBuilder().setStreamCancel(StreamCancel.newBuilder().setConversationId(dm).setStreamId(start.streamId))).hasOk())
        pause.release()
        assertEquals(3, replies().size)
        assertEquals(3, requests.size)
        a.close(); b.close(); other.close()
    }

    @Test fun `stale questions stay local and model failures or invented sources fall back to the original`() = orbitsTest(Settings(llmEncryptionKey = key)) {
        val s = currentServices!!
        val inputs = mutableListOf<String>()
        val model = ServerModel(s.db, key) { request ->
            inputs.add(body(request))
            if (inputs.size == 2) error("provider unavailable")
            val text = if (inputs.size == 1) "Invented [99]" else "Invented without reference"
            """{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"$text"}]}]}"""
        }
        WorkspaceChat(s.db, s.hub, s.outbox, s.timeline, model, s.settings)
        val t = team("owner")
        val token = t["owner"].token
        val p = s.auth.authenticate(token)!!
        val ws = t.workspace.id
        rest(Put, "/v1/admin/server-policy", token, ServerPolicy.newBuilder().setWorkspaceAgentEnabled(true).build()).parse(ServerPolicy.newBuilder())
        val config = update.toBuilder().setEnabled(false).setAnswersEnabled(true)
        model.settings(p, config.build())
        val first = s.agents.chats(p, ws)
        val dm = s.conversations.create(p, CreateConversation.newBuilder().setWorkspaceId(ws).setKind(Conversation.Kind.DM).addMemberIds(first.workspaceAgentId).build()).id
        val channel = s.conversations.create(p, CreateConversation.newBuilder().setWorkspaceId(ws).setKind(Conversation.Kind.CHANNEL).setName("launch").build()).id
        model.settings(p, config.setModel("next").setRevision(1).clearApiKey().build())
        val version = s.agents.chats(p, ws).workspaceAnswersSince
        assertTrue(version > first.workspaceAnswersSince)
        var nonce = 0L
        suspend fun send(id: Long, text: String, window: Long) = s.timeline.send(p, Send.newBuilder().setConversationId(id).setClientMsgId(++nonce)
            .setPlain(Plain.newBuilder().setMessage(MessagePosted.newBuilder().setWorkspaceAnswersSince(window).setContent(Content.newBuilder().setText(text)))).build())
        send(channel, "Mercury leaves tomorrow", 0)
        for (i in 0..3) {
            send(dm, if (i == 0) "Mercury queued locally" else "When is Mercury due?", if (i == 0) first.workspaceAnswersSince else version)
            s.outbox.drain()
            assertEquals(i, inputs.size)
            val result = s.timeline.history(p, GetHistory.newBuilder().setConversationId(dm).build()).eventsList.last()
            assertEquals(first.workspaceAgentId, result.senderId)
            val text = result.plain.message.content.text
            assertTrue("Mercury leaves tomorrow" in text && "Invented" !in text)
        }
        assertTrue(inputs.none { "queued locally" in it })
    }

    @Test fun `external summaries use one public channel after both switches, recheck every source and fail closed`() = orbitsTest(Settings(llmEncryptionKey = key)) {
        val s = currentServices!!
        val requests = mutableListOf<HttpRequest>()
        val model = ServerModel(s.db, key) { request ->
            requests.add(request)
            when (requests.size) {
                1 -> """{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"Friday launch agreed."}]}]}"""
                2 -> """{"choices":[{"message":{"content":"Budget approved."},"finish_reason":"stop"}]}"""
                else -> error("provider-fixture")
            }
        }
        val brief = WorkspaceBriefs(s.db, s.outbox, model)
        val t = team("alice", "bob", "outsider")
        val admin = t["alice"].token
        val bob = t["bob"].token
        val (a, _) = connect(admin)
        val (b, _) = connect(bob)
        val policy = "/v1/admin/server-policy"
        val local = ServerPolicy.newBuilder().setPublicServer(true).setWorkspaceAgentEnabled(true).setAgentsDisabled(true).build()
        suspend fun create(kind: Conversation.Kind, name: String, ws: Long = t.workspace.id): Long {
            val c = CreateConversation.newBuilder().setWorkspaceId(ws).setKind(kind).setName(name)
            if (ws == t.workspace.id) c.addMemberIds(t["bob"].user.id)
            return a.request(ClientFrame.newBuilder().setCreateConversation(c)).conversations.conversationsList.single().id
        }
        var clientId = 0L
        suspend fun say(id: Long, text: String, who: Conn = a, root: Long = 0L): Long {
            val msg = MessagePosted.newBuilder().setContent(Content.newBuilder().setText(text)).setThreadRootSeq(root)
            val result = who.request(ClientFrame.newBuilder().setSend(Send.newBuilder().setConversationId(id)
                .setClientMsgId(++clientId).setPlain(Plain.newBuilder().setMessage(msg))))
            assertTrue(result.hasSendResult())
            return result.sendResult.seq
        }
        suspend fun refresh() { brief.refresh(); s.outbox.drain() }
        suspend fun read(token: String = bob, ws: Long = t.workspace.id) = rest(Get, "/v1/workspaces/$ws/workspace-agent", token).parse(WorkspaceBrief.newBuilder())
        val second = rest(Post, "/v1/workspaces", admin, CreateWorkspace.newBuilder().setName("other").build()).parse(Workspace.newBuilder()).id
        val id = create(Conversation.Kind.CHANNEL, "release")
        say(id, "before local opt-in")
        rest(Put, policy, admin, local).parse(ServerPolicy.newBuilder())
        say(id, "before external opt-in")
        refresh()
        rest(Put, path, admin, update).parse(ServerLlm.newBuilder())
        val root = say(id, "Release date?")
        refresh()
        assertTrue(requests.isEmpty())
        val reply = say(id, "Decision: ship Friday", b, root)
        say(id, "I will notify the team", b)
        for (other in listOf(create(Conversation.Kind.GROUP, "internal"), create(Conversation.Kind.DM, ""))) {
            say(other, "private discussion"); say(other, "private decision")
        }
        refresh(); refresh()
        val first = requests.single()
        assertEquals("https://api.openai.com/v1/responses", first.uri().toString())
        assertTrue(first.headers().firstValue("Authorization").get() == "Bearer ${update.apiKey}")
        val input = body(first)
        assertTrue("\"store\":false" in input && "test-model" in input && "Release date?" in input && "ship Friday" in input)
        assertTrue(listOf("opt-in", "private", "tools", update.apiKey).none { it in input })
        val state = read()
        assertTrue(state.externalSummaries)
        val recap = state.recapsList.single { it.conversationId == id }
        assertEquals("Friday launch agreed.", recap.summary)
        assertEquals(root, recap.highlightsList.single { it.seq == reply }.threadRootSeq)
        assertTrue(state.recapsList.filterNot { it.conversationId == id }.all { it.summary.isEmpty() })
        assertEquals(0, read(t["outsider"].token).recapsCount)
        assertTrue(rest(Get, path, admin).parse(ServerLlm.newBuilder()).lastSucceeded)
        val enableAnswers = update.toBuilder().setRevision(1).clearApiKey().setAnswersEnabled(true)
        val both = rest(Put, path, admin, enableAnswers.build()).parse(ServerLlm.newBuilder())
        assertTrue(both.lastSucceeded && both.enabled && both.answersEnabled)
        assertEquals(recap, read().recapsList.single { it.conversationId == id })
        val blob = s.db.tx { it.select(R.LLM_SUMMARY).from(R).where(R.CONVERSATION_ID.eq(id)).fetchSingle().value1() }
        assertFalse(recap.summary in blob.decodeToString())
        val block = "/v1/me/blocks/${t["alice"].user.id}"
        rest(Put, block, bob).parse(BlockedUsers.newBuilder())
        val filtered = read().recapsList.single { it.conversationId == id }
        assertTrue(filtered.summary.isEmpty() && filtered.highlightsCount == 2 && filtered.highlightsList.any { it.seq == reply })
        rest(Delete, block, bob).parse(BlockedUsers.newBuilder())
        assertEquals(recap, read().recapsList.single { it.conversationId == id })
        assertTrue(a.request(ClientFrame.newBuilder().setSend(Send.newBuilder().setConversationId(id).setClientMsgId(++clientId)
            .setPlain(Plain.newBuilder().setDelete(MessageDeleted.newBuilder().setTargetSeq(root))))).hasSendResult())
        assertTrue(read().recapsList.none { it.summary.isNotBlank() })
        say(id, "Reconsider the schedule")
        refresh()
        assertEquals(1, requests.size) // per-channel cooldown
        val budget = create(Conversation.Kind.CHANNEL, "finance", second)
        val compatible = update.toBuilder().setRevision(2).setModel("other/model").setBaseUrl("https://second.example/v1").setApiKey("other-fixture")
        assertFalse(rest(Put, path, admin, compatible.build()).parse(ServerLlm.newBuilder()).answersEnabled)
        say(budget, "Budget review"); say(budget, "Decision: approved")
        refresh()
        assertEquals(2, requests.size)
        val last = requests.last()
        assertEquals("https://second.example/v1/chat/completions", last.uri().toString())
        assertTrue(last.headers().firstValue("Authorization").get() == "Bearer ${compatible.apiKey}")
        assertTrue("Budget review" in body(last) && "other/model" in body(last) && "ship Friday" !in body(last))
        assertEquals("Budget approved.", read(admin, second).recapsList.single().summary)
        assertEquals(3, rest(Put, path, admin, compatible.clearApiKey().setRevision(3).build()).parse(ServerLlm.newBuilder()).revision)
        assertEquals("Budget approved.", read(admin, second).recapsList.single().summary)
        assertEquals(404, rest(Get, "/v1/workspaces/$second/workspace-agent", bob).status.value)
        rest(Put, policy, admin, local.toBuilder().setWorkspaceAgentEnabled(false).build()).parse(ServerPolicy.newBuilder())
        assertEquals(0, s.db.tx { it.fetchCount(R, R.LLM_SUMMARY.isNotNull) })
        val fresh = create(Conversation.Kind.CHANNEL, "fresh")
        say(fresh, "before reactivation"); say(fresh, "still disabled")
        refresh()
        rest(Put, policy, admin, local).parse(ServerPolicy.newBuilder())
        s.db.tx { it.update(S).set(S.LLM_LAST_AT, 0L).execute() }
        say(fresh, "Should we move?"); say(fresh, "Decision: wait")
        refresh(); refresh()
        assertEquals(3, requests.size)
        assertFalse("before reactivation" in body(requests.last()))
        val fallback = read().recapsList.single()
        assertTrue(fallback.summary.isEmpty() && fallback.highlightsCount == 2)
        assertFalse(rest(Get, path, admin).parse(ServerLlm.newBuilder()).lastSucceeded)
        a.close(); b.close()
    }
}
