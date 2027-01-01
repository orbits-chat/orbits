package me.startupme.orbits

import io.ktor.http.HttpMethod.Companion.Get
import io.ktor.http.HttpMethod.Companion.Post
import io.ktor.http.HttpMethod.Companion.Put
import kotlin.test.*
import me.startupme.orbits.db.Tables.WORKSPACE_RECAPS as R
import me.startupme.orbits.proto.v1.*

class WorkspaceAgentOptInTest {
    @Test fun `each workspace turns the agent on for itself and older messages are never used`() = orbitsTest {
        val t = team("alice", "bob")
        val alice = t["alice"].token
        val bob = t["bob"].token
        val ws = t.workspace.id
        val other = rest(Post, "/v1/workspaces", alice, CreateWorkspace.newBuilder().setName("other").build()).parse(Workspace.newBuilder()).id
        val s = currentServices!!
        val (a, _) = connect(alice)
        var nonce = 0L
        suspend fun channel(workspace: Long) = a.request(ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder()
            .setWorkspaceId(workspace).setKind(Conversation.Kind.CHANNEL).setName("general"))).conversations.conversationsList.single().id
        suspend fun say(id: Long, text: String) = a.request(ClientFrame.newBuilder().setSend(Send.newBuilder().setConversationId(id).setClientMsgId(++nonce)
            .setPlain(Plain.newBuilder().setMessage(MessagePosted.newBuilder().setContent(Content.newBuilder().setText(text))))))
        suspend fun choose(on: Boolean, token: String = alice, workspace: Long = ws) =
            rest(Put, "/v1/workspaces/$workspace", token, UpdateWorkspace.newBuilder().setWorkspaceAgentEnabled(on).build())
        suspend fun directory(workspace: Long = ws) = rest(Get, "/v1/workspaces/$workspace/agent-chats", alice).parse(Members.newBuilder()).build()
        suspend fun brief(workspace: Long = ws) = rest(Get, "/v1/workspaces/$workspace/workspace-agent", alice)
        suspend fun texts() = brief().parse(WorkspaceBrief.newBuilder()).recapsList.flatMap { r -> r.highlightsList.map { it.text } }
        suspend fun dm(agent: Long) = a.request(ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder()
            .setWorkspaceId(ws).setKind(Conversation.Kind.DM).addMemberIds(agent)))

        val here = channel(ws)
        val there = channel(other)
        rest(Put, "/v1/admin/server-policy", alice, ServerPolicy.newBuilder().setWorkspaceAgentEnabled(true).build()).parse(ServerPolicy.newBuilder())
        // The server only offers it: nothing is read, stored or answered anywhere yet.
        say(here, "Decision before the workspace agreed"); say(there, "Decision elsewhere")
        s.workspaceBriefs.refresh()
        assertEquals(0, s.db.tx { it.fetchCount(R) })
        assertFalse(directory().workspaceAgentEnabled)
        assertEquals(403, brief().status.value)
        rest(Get, "/v1/workspaces/$ws/agents", alice).parse(AgentRoster.newBuilder()).let { assertTrue(it.workspaceAgentAvailable && !it.workspaceAgentEnabled) }

        assertEquals(403, choose(true, bob).status.value)
        assertTrue(choose(true).parse(Workspace.newBuilder()).workspaceAgentEnabled)
        val agent = directory().workspaceAgentId
        val chat = dm(agent).conversations.conversationsList.single().id
        say(here, "Decision after the workspace agreed"); say(there, "Decision still elsewhere")
        s.workspaceBriefs.refresh()
        assertEquals(listOf("Decision after the workspace agreed"), texts())
        assertEquals(listOf(here), s.db.tx { it.select(R.CONVERSATION_ID).from(R).fetch(R.CONVERSATION_ID) })
        assertFalse(directory(other).workspaceAgentEnabled)
        assertEquals(403, brief(other).status.value)
        // Saving other settings or the same choice keeps the window.
        rest(Put, "/v1/workspaces/$ws", alice, UpdateWorkspace.newBuilder().setName("renamed").build()).parse(Workspace.newBuilder())
        choose(true).parse(Workspace.newBuilder())
        assertEquals(1, texts().size)

        assertFalse(choose(false).parse(Workspace.newBuilder()).workspaceAgentEnabled)
        assertEquals(0, s.db.tx { it.fetchCount(R) })
        assertEquals(403, brief().status.value)
        assertTrue(say(chat, "anyone there?").hasError())
        assertTrue(dm(agent).hasError())
        say(here, "Decision while it was off")
        s.workspaceBriefs.refresh()
        choose(true).parse(Workspace.newBuilder())
        say(here, "Decision after turning it on again")
        s.workspaceBriefs.refresh()
        assertEquals(listOf("Decision after turning it on again"), texts())
        assertEquals(agent, directory().workspaceAgentId)
        a.close()
    }
}
