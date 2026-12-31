package me.startupme.orbits

import io.ktor.http.HttpMethod
import me.startupme.orbits.proto.v1.BlockedUsers
import me.startupme.orbits.proto.v1.Ciphertext
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.Content
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.CreateConversation
import me.startupme.orbits.proto.v1.Error
import me.startupme.orbits.proto.v1.Me
import me.startupme.orbits.proto.v1.MessagePosted
import me.startupme.orbits.proto.v1.Plain
import me.startupme.orbits.proto.v1.Send
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.ServerPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UserBlocksTest {
    @Test
    fun `public policy is admin-only and personal blocks stop DMs without modifying channels`() = orbitsTest(Settings(openSignup = true)) {
        val team = team("alice", "bob", "carol")
        val alice = team["alice"]
        val bob = team["bob"]
        val outsider = signup("outsider")
        val policy = "/v1/admin/server-policy"
        val blockBob = "/v1/me/blocks/${bob.user.id}"
        val enabled = ServerPolicy.newBuilder().setPublicServer(true).build()
        suspend fun rpc(token: String, frame: ClientFrame.Builder) = rest(HttpMethod.Post, "/v1/rpc", token, frame.setReqId(1).build()).parse(ServerFrame.newBuilder())
        fun create(kind: Conversation.Kind, encrypted: Boolean = false) = ClientFrame.newBuilder().setCreateConversation(
            CreateConversation.newBuilder().setWorkspaceId(team.workspace.id).setKind(kind).setName("general").addMemberIds(bob.user.id).setE2Ee(encrypted))
        var msgId = 0L
        fun post(conv: Conversation, encrypted: Boolean = false) = ClientFrame.newBuilder().setSend(
            Send.newBuilder().setConversationId(conv.id).setClientMsgId(++msgId).apply {
                if (encrypted) ciphertext = Ciphertext.getDefaultInstance()
                else plain = Plain.newBuilder().setMessage(MessagePosted.newBuilder().setContent(Content.newBuilder().setText("hello"))).build()
            })
        suspend fun blocked(token: String) = rest(HttpMethod.Get, "/v1/me/blocks", token).parse(BlockedUsers.newBuilder()).usersList.map { it.id }
        suspend fun publicEnabled() = rest(HttpMethod.Get, "/v1/me", bob.token).parse(Me.newBuilder()).publicServer

        assertFalse(publicEnabled())
        assertEquals(403, rest(HttpMethod.Put, policy, bob.token, enabled).status.value)
        assertEquals(401, rest(HttpMethod.Get, "/v1/me/blocks").status.value)
        assertEquals(403, rest(HttpMethod.Put, blockBob, alice.token).status.value)
        val dm = rpc(alice.token, create(Conversation.Kind.DM)).conversations.getConversations(0)
        val encrypted = rpc(alice.token, create(Conversation.Kind.DM, true)).conversations.getConversations(0)
        val channel = rpc(alice.token, create(Conversation.Kind.CHANNEL)).conversations.getConversations(0)
        assertEquals(200, rest(HttpMethod.Put, policy, alice.token, enabled).status.value)
        assertTrue(publicEnabled())
        assertEquals(400, rest(HttpMethod.Put, "/v1/me/blocks/${alice.user.id}", alice.token).status.value)
        assertEquals(404, rest(HttpMethod.Put, "/v1/me/blocks/${outsider.user.id}", alice.token).status.value)
        repeat(2) { assertEquals(200, rest(HttpMethod.Put, blockBob, alice.token).status.value) }
        assertEquals(listOf(bob.user.id), blocked(alice.token))
        assertTrue(blocked(bob.token).isEmpty())
        assertEquals(Error.Code.FORBIDDEN, rpc(alice.token, create(Conversation.Kind.DM)).error.code)
        assertEquals(Error.Code.FORBIDDEN, rpc(bob.token, post(dm)).error.code)
        assertEquals(Error.Code.FORBIDDEN, rpc(alice.token, post(dm)).error.code)
        assertEquals(Error.Code.FORBIDDEN, rpc(bob.token, post(encrypted, true)).error.code)
        assertTrue(rpc(bob.token, post(channel)).hasSendResult())
        val unrelated = rpc(team["carol"].token, create(Conversation.Kind.DM)).conversations.getConversations(0)
        assertTrue(rpc(bob.token, post(unrelated)).hasSendResult())

        assertEquals(200, rest(HttpMethod.Put, policy, alice.token, ServerPolicy.getDefaultInstance()).status.value)
        assertFalse(publicEnabled())
        assertEquals(Error.Code.FORBIDDEN, rpc(bob.token, post(dm)).error.code)
        assertEquals(200, rest(HttpMethod.Delete, blockBob, alice.token).status.value)
        assertTrue(blocked(alice.token).isEmpty())
        assertTrue(rpc(bob.token, post(dm)).hasSendResult())
    }
}
