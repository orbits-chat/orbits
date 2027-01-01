package me.startupme.orbits

import io.ktor.http.HttpMethod.Companion.Delete
import io.ktor.http.HttpMethod.Companion.Get
import io.ktor.http.HttpMethod.Companion.Post
import io.ktor.http.HttpMethod.Companion.Put
import kotlin.test.*
import me.startupme.orbits.db.Tables.DEVICES
import me.startupme.orbits.db.Tables.USERS
import me.startupme.orbits.db.Tables.WORKSPACE_ASSISTANTS
import me.startupme.orbits.proto.v1.*

class WorkspaceChatTest {
    @Test fun `older indexed channel discussions are searchable but erased messages are not`() = orbitsTest {
        val s = currentServices!!
        val t = team("alice")
        val admin = t["alice"].token
        val p = s.auth.authenticate(admin)!!
        val ws = t.workspace.id
        optInWorkspaceAgent()
        rest(Put, "/v1/admin/server-policy", admin, ServerPolicy.newBuilder().setWorkspaceAgentEnabled(true).build()).parse(ServerPolicy.newBuilder())
        val assistant = s.agents.chats(p, ws).workspaceAgentId
        val channel = s.conversations.create(p, CreateConversation.newBuilder().setWorkspaceId(ws).setKind(Conversation.Kind.CHANNEL).setName("team").build()).id
        val dm = s.conversations.create(p, CreateConversation.newBuilder().setWorkspaceId(ws).setKind(Conversation.Kind.DM).addMemberIds(assistant).build()).id
        var nonce = 0L
        suspend fun send(id: Long, text: String) = s.timeline.send(p, Send.newBuilder().setConversationId(id).setClientMsgId(++nonce)
            .setPlain(Plain.newBuilder().setMessage(MessagePosted.newBuilder().setContent(Content.newBuilder().setText(text)))).build()).seq
        val source = send(channel, "Mercury launch Friday")
        repeat(65) { send(channel, "unrelated") }
        s.search.catchUp()
        suspend fun ask(): String {
            send(dm, "When is Mercury due?")
            s.outbox.drain()
            return s.timeline.history(p, GetHistory.newBuilder().setConversationId(dm).build()).eventsList.last().plain.message.content.text
        }
        assertTrue("Friday" in ask())
        s.timeline.redact(p, Redact.newBuilder().setConversationId(channel).setSeq(source).build())
        assertFalse("Friday" in ask())
    }

    @Test fun `one local DM assistant per workspace with visible sources, no runner, duplicate or shared replies`() = orbitsTest(Settings(search = false)) {
        val t = team("alice", "bob", "carol")
        val alice = t["alice"].token
        val bob = t["bob"].token
        val ws = t.workspace.id
        val other = rest(Post, "/v1/workspaces", alice, CreateWorkspace.newBuilder().setName("other").build()).parse(Workspace.newBuilder()).id
        suspend fun directory(token: String, id: Long = ws) = rest(Get, "/v1/workspaces/$id/agent-chats", token).parse(Members.newBuilder())
        val (a, _) = connect(alice)
        val (b, _) = connect(bob)
        suspend fun create(conn: Conn, kind: Conversation.Kind, peer: Long, encrypted: Boolean = false) = conn.request(ClientFrame.newBuilder()
            .setCreateConversation(CreateConversation.newBuilder().setWorkspaceId(ws).setKind(kind).addMemberIds(peer)
                .setE2Ee(encrypted).apply { if (kind == Conversation.Kind.CHANNEL) name = "team" }))
        fun message(dm: Long, id: Long, text: String) = ClientFrame.newBuilder().setSend(Send.newBuilder().setConversationId(dm).setClientMsgId(id)
            .setPlain(Plain.newBuilder().setMessage(MessagePosted.newBuilder().setContent(Content.newBuilder().setText(text)))))
        suspend fun enable(value: Boolean) = rest(Put, "/v1/admin/server-policy", alice, ServerPolicy.newBuilder()
            .setPublicServer(true).setAgentsDisabled(true).setWorkspaceAgentEnabled(value).build()).parse(ServerPolicy.newBuilder())
        assertEquals(0, directory(bob).membersCount)
        val channel = create(a, Conversation.Kind.CHANNEL, t["bob"].user.id).conversations.conversationsList.single().id
        a.request(message(channel, 1, "배포 비공개 이전 기록"))
        optInWorkspaceAgent()
        enable(true)
        val id = directory(bob).workspaceAgentId
        assertTrue(id > 0)
        val assistant = directory(alice).membersList.single()
        assertTrue(assistant.user.id == id && assistant.user.isAgent && assistant.user.isBot && assistant.scopesCount == 0)
        assertNotEquals(id, directory(alice, other).workspaceAgentId)
        assertEquals(2, currentServices!!.db.tx { it.fetchCount(WORKSPACE_ASSISTANTS) })
        assertEquals(0, rest(Get, "/v1/workspaces/$ws/agents", alice).parse(AgentRoster.newBuilder()).agentsCount)
        assertTrue(create(b, Conversation.Kind.GROUP, id).hasError())
        assertTrue(create(b, Conversation.Kind.DM, id, true).hasError())
        assertTrue(a.request(ClientFrame.newBuilder().setAddMembers(AddMembers.newBuilder().setConversationId(channel).addUserIds(id))).hasError())
        val dm = create(b, Conversation.Kind.DM, id).conversations.conversationsList.single().id
        assertEquals(dm, create(b, Conversation.Kind.DM, id).conversations.conversationsList.single().id)
        val privateDm = create(a, Conversation.Kind.DM, id).conversations.conversationsList.single().id
        assertNotEquals(dm, privateDm)
        suspend fun history(conn: Conn, conversation: Long) = conn.request(ClientFrame.newBuilder()
            .setGetHistory(GetHistory.newBuilder().setConversationId(conversation)))
        assertTrue(history(a, dm).hasError())
        rest(Put, "/v1/workspaces/$ws/profile", alice, UpdateProfile.newBuilder().setDisplayName("지수").setTitle("제품 디자이너").build()).parse(Member.newBuilder())
        val source = a.request(message(channel, 2, "배포 결정: 금요일")).sendResult.seq
        assertTrue(source > 0)
        val question = message(dm, 3, "배포 일정 알려줘")
        assertEquals(b.request(question).sendResult.seq, b.request(question).sendResult.seq)
        suspend fun replies(): List<String> {
            currentServices!!.outbox.drain()
            return history(b, dm).events.eventsList.filter { it.senderId == id }.map { it.plain.message.content.text }
        }
        val answer = replies().single()
        assertTrue("금요일" in answer && "?c=$channel&seq=$source" in answer && "이전 기록" !in answer)
        assertEquals(0, history(a, privateDm).events.eventsCount)
        b.request(message(dm, 4, "디자이너가 누구야?"))
        val people = replies().last()
        assertTrue("지수" in people && "제품 디자이너" in people && "@example.com" !in people)
        rest(Put, "/v1/me/blocks/${t["alice"].user.id}", bob).parse(BlockedUsers.newBuilder())
        b.request(message(dm, 5, "배포 담당 디자이너가 누구야?"))
        assertTrue(listOf("지수", "금요일", "@alice").none { it in replies().last() })
        enable(false)
        assertFalse(directory(bob).workspaceAgentEnabled)
        assertTrue(b.request(message(dm, 6, "off")).hasError())
        assertTrue(create(a, Conversation.Kind.DM, id).hasError())
        enable(true)
        assertEquals(id, directory(bob).workspaceAgentId)
        assertEquals(3, replies().size)
        rest(Put, "/v1/me/blocks/$id", bob).parse(BlockedUsers.newBuilder())
        assertEquals(0L, directory(bob).workspaceAgentId)
        assertTrue(b.request(message(dm, 7, "blocked")).hasError())
        rest(Delete, "/v1/workspaces/$ws", alice, DeleteWorkspace.newBuilder().setConfirmName("team").build()).parse(Ok.newBuilder())
        currentServices!!.db.tx { dsl ->
            assertFalse(dsl.fetchExists(USERS, USERS.ID.eq(id)))
            assertFalse(dsl.fetchExists(DEVICES, DEVICES.USER_ID.eq(id)))
            assertEquals(1, dsl.fetchCount(WORKSPACE_ASSISTANTS))
        }
        a.close(); b.close()
    }
}
