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
        val compatible = update.toBuilder().setRevision(1).setModel("other/model").setBaseUrl("https://second.example/v1").setApiKey("other-fixture")
        rest(Put, path, admin, compatible.build()).parse(ServerLlm.newBuilder())
        say(budget, "Budget review"); say(budget, "Decision: approved")
        refresh()
        assertEquals(2, requests.size)
        val last = requests.last()
        assertEquals("https://second.example/v1/chat/completions", last.uri().toString())
        assertTrue(last.headers().firstValue("Authorization").get() == "Bearer ${compatible.apiKey}")
        assertTrue("Budget review" in body(last) && "other/model" in body(last) && "ship Friday" !in body(last))
        assertEquals("Budget approved.", read(admin, second).recapsList.single().summary)
        assertEquals(2, rest(Put, path, admin, compatible.clearApiKey().setRevision(2).build()).parse(ServerLlm.newBuilder()).revision)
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
