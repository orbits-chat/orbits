package me.startupme.orbits

import com.google.protobuf.ByteString
import io.ktor.http.HttpMethod.Companion.Delete
import io.ktor.http.HttpMethod.Companion.Get
import io.ktor.http.HttpMethod.Companion.Post
import io.ktor.http.HttpMethod.Companion.Put
import io.ktor.server.testing.ApplicationTestBuilder
import java.security.KeyPairGenerator
import kotlin.test.*
import me.startupme.orbits.proto.v1.*
import me.startupme.orbits.proto.v1.Error.Code

class AgentTest {
    private val publicKey by lazy { ByteString.copyFrom(KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair().public.encoded) }
    private val syncPath = "/v1/agent-runners/sync"
    private val pairPath = "/v1/agent-runners/pair"
    private val policy = "/v1/admin/server-policy"
    private fun newRunner(name: String) = NewRunner.newBuilder().setName(name).build()
    private fun spec(id: Long) = AgentSpec.newBuilder().setRunnerId(id).setHandle("atlas").setModel("test").setAllowDms(true)

    private suspend fun ApplicationTestBuilder.register(t: Team, name: String = "office"): Pair<Long, String> {
        val invite = rest(Post, "/v1/workspaces/${t.workspace.id}/agent-runners", t["alice"].token, newRunner(name)).parse(RunnerInvite.newBuilder())
        val pair = PairRunner.newBuilder().setCode(invite.code).setPublicKey(publicKey).build()
        val token = rest(Post, pairPath, body = pair).parse(RunnerCredential.newBuilder()).token
        assertEquals(401, rest(Post, pairPath, body = pair).status.value)
        assertEquals(401, rest(Get, "/v1/me", token).status.value)
        return invite.runner.id to token
    }

    @Test fun `pair once, scope runner to assignments and invalidate stale sessions`() = orbitsTest {
        val t = team("alice", "bob")
        val base = "/v1/workspaces/${t.workspace.id}"
        val admin = t["alice"].token
        assertEquals(403, rest(Get, "$base/agents", t["bob"].token).status.value)
        assertEquals(403, rest(Post, "$base/agent-runners", t["bob"].token, newRunner("no")).status.value)
        val (id, token) = register(t)
        val (_, other) = register(t, "other")
        val request = spec(id).putSkills("review", "Check tests").setSystemPrompt("hello").build()
        val agent = rest(Post, "$base/agents", admin, request).parse(WorkspaceAgent.newBuilder())
        assertTrue(agent.user.isBot && agent.user.isAgent)
        val uid = agent.user.id
        assertEquals(0, rest(Get, "$base/bots", admin).parse(Bots.newBuilder()).botsCount)
        assertEquals(404, rest(Post, "$base/bots/$uid/token", admin).status.value)
        assertEquals(0, rest(Post, syncPath, other).parse(AgentRoster.newBuilder()).agentsCount)
        val sync = rest(Post, syncPath, token).parse(AgentRoster.newBuilder())
        assertEquals(request, sync.agentsList.single().spec)
        assertTrue(rest(Post, syncPath, token, SyncAgentRunner.newBuilder().setRevision(sync.revision).build()).parse(AgentRoster.newBuilder()).unchanged)
        assertEquals(Code.UNAUTHENTICATED, connect(other, true, uid, agent.revision).second.error.code)
        val (runner, ready) = connect(token, true, uid, agent.revision)
        assertTrue(ready.ready.user.isAgent)
        assertEquals(Code.FORBIDDEN, runner.request(ClientFrame.newBuilder().setSend(Send.getDefaultInstance())).error.code)
        val paused = rest(Put, "$base/agents/$uid", admin, request.toBuilder().setPaused(true).build()).parse(WorkspaceAgent.newBuilder())
        assertEquals(1008, runner.closeReason()?.code?.toInt())
        assertEquals(Code.UNAUTHENTICATED, connect(token, true, uid, paused.revision).second.error.code)
        assertEquals(0, rest(Post, syncPath, token).parse(AgentRoster.newBuilder()).agentsCount)
        assertEquals(200, rest(Delete, "$base/agent-runners/$id", admin).status.value)
        assertEquals(401, rest(Post, syncPath, token).status.value)
        assertEquals(0L, rest(Get, "$base/agents", admin).parse(AgentRoster.newBuilder()).agentsList.single().spec.runnerId)
        assertEquals(200, rest(Delete, "$base/agents/$uid", admin).status.value)
    }

    @Test fun `only one response per trigger and only one mutually authorized handoff`() = orbitsTest {
        val t = team("alice")
        val (id, token) = register(t)
        val alice = t["alice"].token
        val path = "/v1/workspaces/${t.workspace.id}/agents"
        suspend fun agent(handle: String, peer: String) = rest(Post, path, alice, spec(id).setHandle(handle)
            .setAllChannels(true).addPeers(peer).build()).parse(WorkspaceAgent.newBuilder()).user.id
        val atlas = agent("atlas", "scout")
        val scout = agent("scout", "atlas")
        val other = agent("other", "atlas")
        val (a, _) = connect(alice)
        val (first, _) = connect(token, true, atlas, 1)
        val (second, _) = connect(token, true, scout, 1)
        val channel = a.request(ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder().setWorkspaceId(t.workspace.id)
            .setKind(Conversation.Kind.CHANNEL).setName("general").addMemberIds(scout).addMemberIds(other))).conversations.conversationsList.single().id
        fun message(seq: Long, mention: Long, root: Long = 0): Send.Builder {
            val content = Content.newBuilder().setText("question")
            if (mention != 0L) content.addMentions(Mention.newBuilder().setUserId(mention).setLength(8))
            return Send.newBuilder().setConversationId(channel).setClientMsgId(seq).setPlain(Plain.newBuilder()
                .setMessage(MessagePosted.newBuilder().setThreadRootSeq(root).setContent(content)))
        }
        fun start(trigger: Long, stream: Long, root: Long = trigger) = ClientFrame.newBuilder().setStreamStart(StreamStart.newBuilder()
            .setConversationId(channel).setStreamId(stream).setTriggerSeq(trigger).setThreadRootSeq(root))
        val regular = a.request(ClientFrame.newBuilder().setSend(message(10, 0))).sendResult.seq
        val root = a.request(ClientFrame.newBuilder().setSend(message(11, atlas))).sendResult.seq
        fun end(stream: Long, peer: Long) = ClientFrame.newBuilder().setStreamEnd(StreamEnd.newBuilder().setStreamId(stream).setFinal(message(stream, peer, root)))
        assertEquals(Code.FORBIDDEN, first.request(start(regular, 1)).error.code)
        assertEquals(Code.FORBIDDEN, first.request(start(root, 1, 0)).error.code)
        assertTrue(first.request(start(root, 1)).hasOk())
        assertEquals(Code.RATE_LIMITED, first.request(start(root, 2)).error.code)
        assertEquals(Code.FORBIDDEN, first.request(end(1, other)).error.code)
        val handoff = first.request(end(1, scout)).sendResult.seq
        assertTrue(handoff > root)
        assertEquals(Code.INVALID, first.request(start(root, 3)).error.code)
        assertTrue(second.request(start(handoff, 4, root)).hasOk())
        assertEquals(Code.FORBIDDEN, second.request(end(4, atlas)).error.code)
        assertTrue(second.request(end(4, 0)).hasSendResult())
        first.close(); second.close(); a.close()
    }

    @Test fun `denied channels and encrypted invites cannot bypass access and the server switch stops running agents`() = orbitsTest {
        val t = team("alice")
        val (id, token) = register(t)
        val ws = t.workspace.id
        val base = "/v1/workspaces/$ws/agents"
        val alice = t["alice"].token
        val (a, _) = connect(alice)
        val channel = a.request(ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder().setWorkspaceId(ws)
            .setKind(Conversation.Kind.CHANNEL).setName("general"))).conversations.conversationsList.single().id
        val agent = rest(Post, base, alice, spec(id).setAllowDms(false).build()).parse(WorkspaceAgent.newBuilder())
        val uid = agent.user.id
        val add = ClientFrame.newBuilder().setAddMembers(AddMembers.newBuilder().setConversationId(channel).addUserIds(uid))
        assertEquals(Code.FORBIDDEN, a.request(add).error.code)
        val mention = Content.newBuilder().setText("@atlas").addMentions(Mention.newBuilder().setUserId(uid).setLength(6))
        assertTrue(a.request(ClientFrame.newBuilder().setSend(Send.newBuilder().setConversationId(channel).setClientMsgId(7)
            .setPlain(Plain.newBuilder().setMessage(MessagePosted.newBuilder().setContent(mention))))).hasSendResult())
        val members = a.request(ClientFrame.newBuilder().setListConversationMembers(ListConversationMembers.newBuilder().setConversationId(channel)))
        assertFalse(uid in members.conversationMembers.userIdsList)
        val dm = CreateConversation.newBuilder().setWorkspaceId(ws).setKind(Conversation.Kind.DM).addMemberIds(uid)
        assertEquals(Code.FORBIDDEN, a.request(ClientFrame.newBuilder().setCreateConversation(dm)).error.code)
        val allowed = rest(Put, "$base/$uid", alice, spec(id).addChannelIds(channel).build()).parse(WorkspaceAgent.newBuilder())
        assertEquals(Code.FORBIDDEN, a.request(ClientFrame.newBuilder().setCreateConversation(dm.setE2Ee(true))).error.code)
        assertTrue(a.request(add).hasConversations())
        val (runner, _) = connect(token, true, uid, allowed.revision)
        val tightened = rest(Put, "$base/$uid", alice, spec(id).build()).parse(WorkspaceAgent.newBuilder())
        assertEquals(1008, runner.closeReason()?.code?.toInt())
        val (active, _) = connect(token, true, uid, tightened.revision)
        assertEquals(0, active.request(ClientFrame.newBuilder().setListConversations(ListConversations.getDefaultInstance())).conversations.conversationsCount)
        rest(Put, policy, alice, ServerPolicy.newBuilder().setAgentsDisabled(true).build()).parse(ServerPolicy.newBuilder())
        assertEquals(1008, active.closeReason()?.code?.toInt())
        assertTrue(rest(Put, policy, alice, ServerPolicy.newBuilder().setPublicServer(true).build()).parse(ServerPolicy.newBuilder()).agentsDisabled)
        assertTrue(rest(Post, syncPath, token).parse(AgentRoster.newBuilder()).disabled)
        assertEquals(Code.UNAUTHENTICATED, connect(token, true, uid, tightened.revision).second.error.code)
        a.close()
    }
}
