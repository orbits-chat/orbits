package me.startupme.orbits

import io.ktor.http.HttpMethod
import io.ktor.server.testing.ApplicationTestBuilder
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.CreateWorkspace
import me.startupme.orbits.proto.v1.Ok
import me.startupme.orbits.proto.v1.SetScopes
import me.startupme.orbits.proto.v1.Workspace
import me.startupme.orbits.proto.v1.Content
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.CreateConversation
import me.startupme.orbits.proto.v1.Error
import me.startupme.orbits.proto.v1.GetHistory
import me.startupme.orbits.proto.v1.ListConversations
import me.startupme.orbits.proto.v1.MarkRead
import me.startupme.orbits.proto.v1.MessagePosted
import me.startupme.orbits.proto.v1.Plain
import me.startupme.orbits.proto.v1.Send
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.Sync
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MessagingTest {

    private fun send(conversationId: Long, clientMsgId: Long, text: String) = ClientFrame.newBuilder().setSend(
        Send.newBuilder().setConversationId(conversationId).setClientMsgId(clientMsgId).setPlain(
            Plain.newBuilder().setMessage(MessagePosted.newBuilder().setContent(Content.newBuilder().setText(text)))
        )
    )

    private fun dm(workspaceId: Long, otherId: Long) = ClientFrame.newBuilder().setCreateConversation(
        CreateConversation.newBuilder().setWorkspaceId(workspaceId).setKind(Conversation.Kind.DM).addMemberIds(otherId)
    )

    @Test
    fun `dm round trip with ack, dedup, sync, history and read state`() = orbitsTest {
        val t = team("alice", "bob")
        val alice = t["alice"]
        val bob = t["bob"]
        val (a, aReady) = connect(alice.token)
        val (b, _) = connect(bob.token)
        assertEquals(alice.user.id, aReady.ready.user.id)

        val conv = a.request(dm(t.workspace.id, bob.user.id)).conversations.getConversations(0)
        assertEquals(listOf(alice.user.id, bob.user.id).sorted(), conv.memberIdsList)
        assertEquals(t.workspace.id, conv.workspaceId)
        assertEquals(conv.id, b.push().conversationUpdated.conversation.id)

        val sent = a.request(send(conv.id, 42, "hi 👋")).sendResult
        assertEquals(1, sent.seq)
        val pushed = b.push().events.getEvents(0)
        assertEquals("hi 👋", pushed.plain.message.content.text)
        assertEquals(alice.user.id, pushed.senderId)
        assertEquals(1, pushed.seq)

        // A retry with the same client_msg_id returns the original seq and is not delivered again.
        assertEquals(1, a.request(send(conv.id, 42, "hi 👋")).sendResult.seq)
        assertEquals(2, a.request(send(conv.id, 43, "second")).sendResult.seq)
        assertEquals(2, b.push().events.getEvents(0).seq)

        val synced = b.request(ClientFrame.newBuilder().setSync(
            Sync.newBuilder().addCursors(Sync.Cursor.newBuilder().setConversationId(conv.id).setLastSeq(0))
        )).events
        assertEquals(listOf(1L, 2L), synced.eventsList.map { it.seq })
        assertFalse(synced.hasMore)

        val history = b.request(ClientFrame.newBuilder().setGetHistory(
            GetHistory.newBuilder().setConversationId(conv.id).setLimit(1)
        )).events
        assertEquals(listOf(2L), history.eventsList.map { it.seq })
        assertTrue(history.hasMore)

        assertTrue(b.request(ClientFrame.newBuilder().setMarkRead(MarkRead.newBuilder().setConversationId(conv.id).setSeq(99))).hasOk())
        val read = a.push(ServerFrame.BodyCase.READ_STATE).readState
        assertEquals(bob.user.id, read.userId)
        assertEquals(2, read.lastReadSeq) // clamped to last_seq

        val listed = b.request(ClientFrame.newBuilder().setListConversations(ListConversations.getDefaultInstance()))
        assertEquals(2, listed.conversations.getConversations(0).lastReadSeq)
        assertEquals(2, listed.conversations.getConversations(0).lastSeq)
    }

    @Test
    fun `non members cannot read or write`() = orbitsTest {
        val t = team("alice", "bob", "eve")
        val (a, _) = connect(t["alice"].token)
        val (e, _) = connect(t["eve"].token)
        val conv = a.request(dm(t.workspace.id, t["bob"].user.id)).conversations.getConversations(0)

        assertEquals(Error.Code.NOT_FOUND, e.request(send(conv.id, 1, "x")).error.code)
        assertEquals(Error.Code.NOT_FOUND, e.request(ClientFrame.newBuilder().setGetHistory(
            GetHistory.newBuilder().setConversationId(conv.id)
        )).error.code)
        val synced = e.request(ClientFrame.newBuilder().setSync(
            Sync.newBuilder().addCursors(Sync.Cursor.newBuilder().setConversationId(conv.id))
        ))
        assertEquals(0, synced.events.eventsCount)
    }

    @Test
    fun `invalid sends are rejected`() = orbitsTest {
        val t = team("alice", "bob")
        val bob = t["bob"]
        val (a, _) = connect(t["alice"].token)
        val conv = a.request(dm(t.workspace.id, bob.user.id)).conversations.getConversations(0)

        assertEquals(Error.Code.INVALID, a.request(send(conv.id, 0, "no client id")).error.code)
        assertEquals(Error.Code.INVALID, a.request(send(conv.id, 1, "   ")).error.code)
        assertEquals(Error.Code.INVALID, a.request(send(conv.id, 2, "x".repeat(16 * 1024 + 1))).error.code)
        val e2ee = a.request(ClientFrame.newBuilder().setCreateConversation(
            CreateConversation.newBuilder().setWorkspaceId(t.workspace.id).setKind(Conversation.Kind.DM).addMemberIds(bob.user.id).setE2Ee(true)
        ))
        assertTrue(e2ee.conversations.getConversations(0).e2Ee) // allowed since step 3; plain sends to it are refused (E2eeTest)
    }

    @Test
    fun `conversations stay inside their workspace`() = orbitsTest {
        val t = team("alice", "bob")
        val outsider = signup("outsider", invite = otherWorkspaceInvite(t["alice"].token))
        val (a, _) = connect(t["alice"].token)
        // outsider is on the server but not in the team workspace
        assertEquals(Error.Code.NOT_FOUND, a.request(dm(t.workspace.id, outsider.user.id)).error.code)
        val (o, _) = connect(outsider.token)
        assertEquals(Error.Code.NOT_FOUND, o.request(dm(t.workspace.id, t["alice"].user.id)).error.code)

        // a member without channels:create can open DMs but not channels
        val (b, _) = connect(t["bob"].token)
        rest(HttpMethod.Put, "/v1/workspaces/${t.workspace.id}/members/${t["bob"].user.id}/scopes", t["alice"].token,
            SetScopes.getDefaultInstance()).parse(Ok.newBuilder())
        val channel = ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder()
            .setWorkspaceId(t.workspace.id).setKind(Conversation.Kind.CHANNEL).setName("general"))
        assertEquals(Error.Code.FORBIDDEN, b.request(channel).error.code)
        assertTrue(b.request(dm(t.workspace.id, t["alice"].user.id)).hasConversations())
        assertTrue(a.request(channel).hasConversations())
    }

    private suspend fun ApplicationTestBuilder.otherWorkspaceInvite(adminToken: String): String {
        val other = rest(HttpMethod.Post, "/v1/workspaces", adminToken, CreateWorkspace.newBuilder().setName("other").build())
            .parse(Workspace.newBuilder()).build()
        return invite(adminToken, other.id)
    }

    @Test
    fun `bad token is rejected and json subprotocol works`() = orbitsTest {
        val (_, rejected) = connect("nope")
        assertEquals(Error.Code.UNAUTHENTICATED, rejected.error.code)

        val alice = signup("alice")
        val (a, ready) = connect(alice.token, json = true)
        assertEquals(ServerFrame.BodyCase.READY, ready.bodyCase)
        assertTrue(a.request(ClientFrame.newBuilder().setPing(me.startupme.orbits.proto.v1.Ping.getDefaultInstance())).hasPong())
    }

    @Test
    fun `passwords verify`() {
        val h = Passwords.hash("correct horse")
        assertTrue(Passwords.verify("correct horse", h))
        assertFalse(Passwords.verify("wrong", h))
        assertFalse(Passwords.verify("x", "garbage"))
    }
}
