package me.startupme.orbits

import io.ktor.http.HttpMethod.Companion.Delete
import io.ktor.http.HttpMethod.Companion.Get
import io.ktor.http.HttpMethod.Companion.Put
import kotlin.test.*
import me.startupme.orbits.db.Tables.WORKSPACE_RECAPS as R
import me.startupme.orbits.proto.v1.*

class WorkspaceBriefTest {
    @Test fun `only server admin controls local recaps, independently of runners and without backfill`() = orbitsTest {
        val t = team("alice", "bob", "carol")
        val base = "/v1/workspaces/${t.workspace.id}"
        val admin = t["alice"].token
        val bob = t["bob"].token
        val policy = "/v1/admin/server-policy"
        val path = "$base/workspace-agent"
        val service = currentServices!!.workspaceBriefs
        val (a, _) = connect(admin)
        var clientId = 0L
        suspend fun create(kind: Conversation.Kind, name: String, peer: String? = null, encrypted: Boolean = false): Long {
            val request = CreateConversation.newBuilder().setWorkspaceId(t.workspace.id).setKind(kind).setName(name).setE2Ee(encrypted)
            if (peer != null) request.addMemberIds(t[peer].user.id)
            return a.request(ClientFrame.newBuilder().setCreateConversation(request)).conversations.conversationsList.single().id
        }
        suspend fun append(id: Long, plain: Plain.Builder): Long {
            val frame = a.request(ClientFrame.newBuilder().setSend(Send.newBuilder().setConversationId(id).setClientMsgId(++clientId).setPlain(plain)))
            assertTrue(frame.hasSendResult(), frame.error.message)
            return frame.sendResult.seq
        }
        suspend fun say(id: Long, text: String, root: Long = 0) = append(id, Plain.newBuilder().setMessage(
            MessagePosted.newBuilder().setThreadRootSeq(root).setContent(Content.newBuilder().setText(text))))
        suspend fun recaps(token: String) = rest(Get, path, token).parse(WorkspaceBrief.newBuilder()).recapsList
        val channel = create(Conversation.Kind.CHANNEL, "general", "bob")
        say(channel, "Decision before opt-in")
        service.refresh()
        assertEquals(403, rest(Get, path, admin).status.value)
        assertEquals(401, rest(Get, path).status.value)
        optInWorkspaceAgent()
        val enable = ServerPolicy.newBuilder().setAgentsDisabled(true).setWorkspaceAgentEnabled(true).build()
        rest(Put, "$base/members/${t["bob"].user.id}/scopes", admin, SetScopes.newBuilder().addScopes(Scopes.WORKSPACE_ADMIN).build()).parse(Ok.newBuilder())
        assertEquals(403, rest(Put, policy, bob, enable).status.value)
        assertTrue(rest(Put, policy, admin, enable).parse(ServerPolicy.newBuilder()).workspaceAgentEnabled)
        val current = rest(Put, policy, admin, ServerPolicy.newBuilder().setPublicServer(true).build()).parse(ServerPolicy.newBuilder())
        assertTrue(current.workspaceAgentEnabled && current.agentsDisabled)
        assertTrue(rest(Get, "$base/agent-chats", bob).parse(Members.newBuilder()).workspaceAgentEnabled)
        val root = say(channel, "release discussion")
        val reply = say(channel, "Decision: ship on Friday", root)
        say(channel, "OK"); say(channel, "OK"); say(channel, "thanks")
        val group = create(Conversation.Kind.GROUP, "staff", "carol")
        val secret = say(group, "Internal decision")
        say(create(Conversation.Kind.DM, "", "bob"), "not for the recap")
        say(create(Conversation.Kind.GROUP, ""), "private notes")
        create(Conversation.Kind.CHANNEL, "encrypted", "bob", true)
        service.refresh()
        val shared = recaps(bob).single()
        assertEquals(channel, shared.conversationId)
        assertEquals(reply, shared.highlightsList.first().seq)
        assertEquals(root, shared.highlightsList.first().threadRootSeq)
        assertTrue(shared.highlightsCount <= 3 && shared.highlightsList.none { it.text.contains("before opt-in") })
        assertEquals(setOf(channel, group), recaps(admin).map { it.conversationId }.toSet())
        assertEquals(group, recaps(t["carol"].token).single().conversationId)
        val block = "/v1/me/blocks/${t["alice"].user.id}"
        assertEquals(200, rest(Put, block, bob).status.value)
        assertTrue(recaps(bob).isEmpty())
        assertEquals(200, rest(Delete, block, bob).status.value)
        assertEquals(shared, recaps(bob).single())
        currentServices!!.db.tx { dsl ->
            assertEquals(2, dsl.fetchCount(R))
            assertTrue(dsl.select(R.HIGHLIGHTS).from(R).fetch(R.HIGHLIGHTS).all { bytes ->
                ConversationRecap.parseFrom(bytes).highlightsList.all { it.text.isEmpty() }
            })
        }
        append(group, Plain.newBuilder().setEdit(MessageEdited.newBuilder().setTargetSeq(secret).setContent(Content.newBuilder().setText("Revised deadline"))))
        service.refresh()
        val revised = recaps(t["carol"].token).single().highlightsList.single()
        assertEquals(secret, revised.seq)
        assertEquals("Revised deadline", revised.text)
        append(group, Plain.newBuilder().setDelete(MessageDeleted.newBuilder().setTargetSeq(secret)))
        assertTrue(recaps(t["carol"].token).isEmpty())
        assertTrue(a.request(ClientFrame.newBuilder().setRemoveMember(RemoveMember.newBuilder().setConversationId(channel).setUserId(t["bob"].user.id))).hasOk())
        service.refresh()
        assertTrue(recaps(bob).isEmpty())
        rest(Put, policy, admin, ServerPolicy.newBuilder().setWorkspaceAgentEnabled(false).build()).parse(ServerPolicy.newBuilder())
        assertEquals(403, rest(Get, path, admin).status.value)
        assertFalse(rest(Get, "$base/agent-chats", admin).parse(Members.newBuilder()).workspaceAgentEnabled)
        say(channel, "Decision while disabled")
        service.refresh()
        rest(Put, policy, admin, enable).parse(ServerPolicy.newBuilder())
        val fresh = say(channel, "Decision after reactivation")
        service.refresh()
        assertEquals(fresh, recaps(admin).single().highlightsList.single().seq)
        a.close()
    }
}
