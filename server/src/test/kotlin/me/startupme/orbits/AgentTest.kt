package me.startupme.orbits

import com.google.protobuf.ByteString
import io.ktor.http.HttpMethod.Companion.Delete
import io.ktor.http.HttpMethod.Companion.Get
import io.ktor.http.HttpMethod.Companion.Post
import io.ktor.http.HttpMethod.Companion.Put
import io.ktor.server.testing.ApplicationTestBuilder
import java.security.KeyPairGenerator
import kotlin.test.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import me.startupme.orbits.db.Tables.AGENT_ACTIVITY as ACT
import me.startupme.orbits.db.Tables.EVENTS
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

    @Test fun `members discover only eligible agent chats and reopen the same plaintext DM`() = orbitsTest {
        val t = team("alice", "bob")
        val base = "/v1/workspaces/${t.workspace.id}"
        val admin = t["alice"].token
        val member = t["bob"].token
        val (id, _) = register(t)
        val path = "$base/agent-chats"
        suspend fun directory() = rest(Get, path, member).parse(Members.newBuilder()).membersList
        assertEquals(401, rest(Get, path).status.value)
        assertTrue(directory().isEmpty())
        val request = spec(id).setSystemPrompt("not for members").build()
        val agent = rest(Post, "$base/agents", admin, request).parse(WorkspaceAgent.newBuilder()).user
        rest(Post, "$base/agents", admin, spec(id).setHandle("paused").setPaused(true).build()).parse(WorkspaceAgent.newBuilder())
        rest(Post, "$base/agents", admin, spec(id).setHandle("channels").setAllowDms(false).build()).parse(WorkspaceAgent.newBuilder())
        assertEquals(agent, directory().single().user)
        assertEquals(403, rest(Get, "$base/agents", member).status.value)
        val (bob, _) = connect(member)
        val dm = CreateConversation.newBuilder().setKind(Conversation.Kind.DM).setWorkspaceId(t.workspace.id).addMemberIds(agent.id)
        suspend fun open() = bob.request(ClientFrame.newBuilder().setCreateConversation(dm))
        val first = open().conversations.conversationsList.single()
        assertFalse(first.e2Ee)
        assertEquals(setOf(t["bob"].user.id, agent.id), first.memberIdsList.toSet())
        assertEquals(first.id, open().conversations.conversationsList.single().id)
        rest(Put, policy, admin, ServerPolicy.newBuilder().setPublicServer(true).build()).parse(ServerPolicy.newBuilder())
        assertEquals(200, rest(Put, "/v1/me/blocks/${agent.id}", member).status.value)
        assertTrue(directory().isEmpty())
        assertEquals(Code.FORBIDDEN, open().error.code)
        bob.close()
        assertEquals(200, rest(Delete, "$base/members/${t["bob"].user.id}", admin).status.value)
        assertEquals(404, rest(Get, path, member).status.value)
    }

    @Test fun `one approved personal agent per member, owner-only DM and jobs, no admin or member impersonation`() = orbitsTest {
        val t = team("alice", "bob")
        val base = "/v1/workspaces/${t.workspace.id}"
        val grants = "$base/personal-agent-grants"
        val mine = "$base/personal-agent"
        val alice = t["alice"].token
        val bob = t["bob"].token
        val owner = t["bob"].user.id
        val (id, token) = register(t)
        val access = PersonalAgentGrant.newBuilder().setHandle("bob").setRunnerId(id).setModel("approved").build()
        val modern = SyncAgentRunner.newBuilder().setCatalog(RunnerTools.newBuilder().setPersonalAgents(true)).build()
        suspend fun sync(request: SyncAgentRunner = modern) = rest(Post, syncPath, token, request).parse(AgentRoster.newBuilder())
        assertEquals(403, rest(Get, mine, bob).status.value)
        assertEquals(403, rest(Post, grants, bob, access).status.value)
        assertEquals(400, rest(Post, grants, alice, access).status.value) // legacy runner
        sync()
        assertEquals(200, rest(Post, grants, alice, access).status.value)
        assertEquals(400, rest(Post, grants, alice, access).status.value)
        assertEquals(403, rest(Get, mine, alice).status.value)
        assertTrue(rest(Get, "$base/agent-chats", bob).parse(Members.newBuilder()).personalAgentAllowed)
        val schedule = AgentSchedule.newBuilder().setStartAt(now()).setRepeatMinutes(15).setPrompt("scheduled")
        val request = PersonalAgent.newBuilder().setDisplayName("Helper").setModel("not approved").setSystemPrompt("private")
            .setBackgroundTask("do this now").setSchedule(schedule)
        assertEquals(400, rest(Put, mine, bob, request.clone().setSchedule(schedule.clone().setDmHandle("alice")).build()).status.value)
        val create = request.build()
        val attempts = coroutineScope { List(2) { async { rest(Put, mine, bob, create) } }.awaitAll() }
        assertEquals(listOf(200, 400), attempts.map { it.status.value }.sorted())
        val saved = attempts.single { it.status.value == 200 }.parse(PersonalAgent.newBuilder())
        assertEquals("approved", saved.model)
        assertEquals("private", rest(Get, mine, bob).parse(PersonalAgent.newBuilder()).systemPrompt)
        assertEquals("", saved.backgroundTask)
        val uid = saved.user.id
        val roster = rest(Get, "$base/agents", alice).parse(AgentRoster.newBuilder())
        assertEquals(owner, roster.personalGrantsList.single().ownerId)
        val listed = roster.agentsList.single()
        assertEquals(owner, listed.ownerId)
        assertTrue(listed.spec.systemPrompt.isEmpty() && listed.spec.schedulesCount == 0)
        assertEquals(403, rest(Put, "$base/agents/$uid", alice, spec(id).build()).status.value)
        assertEquals(403, rest(Put, "$base/agents/$uid/tools", alice, AgentToolAccess.newBuilder().setRevision(saved.revision).build()).status.value)
        assertTrue(rest(Get, "$base/agent-chats", alice).parse(Members.newBuilder()).membersList.isEmpty())
        assertEquals(uid, rest(Get, "$base/agent-chats", bob).parse(Members.newBuilder()).membersList.single().user.id)
        val (other, _) = connect(alice)
        val (user, _) = connect(bob)
        fun open(kind: Conversation.Kind = Conversation.Kind.DM, encrypted: Boolean = false) = ClientFrame.newBuilder().setCreateConversation(
            CreateConversation.newBuilder().setWorkspaceId(t.workspace.id).setKind(kind).setE2Ee(encrypted).addMemberIds(uid))
        assertEquals(Code.FORBIDDEN, other.request(open()).error.code)
        assertEquals(Code.FORBIDDEN, user.request(open(Conversation.Kind.GROUP)).error.code)
        assertEquals(Code.FORBIDDEN, user.request(open(encrypted = true)).error.code)
        val dm = user.request(open()).conversations.conversationsList.single().id
        assertTrue(sync(SyncAgentRunner.newBuilder().setCatalog(RunnerTools.getDefaultInstance()).build()).agentsList.isEmpty())
        assertEquals(Code.UNAUTHENTICATED, connect(token, true, uid, saved.revision).second.error.code)
        val spec = sync().agentsList.single().spec
        assertEquals(2, spec.schedulesCount)
        assertTrue(spec.schedulesList.all { it.dmUserId == owner && it.channelId == 0L })
        assertTrue(spec.schedulesList.last().background && spec.hasBuiltins() && spec.builtins.enabledCount == 0)
        assertEquals(listOf("web_search"), spec.disabledToolsList)
        val (runner, _) = connect(token, true, uid, saved.revision)
        spec.schedulesList.forEachIndexed { index, rule ->
            val slot = AgentAction.newBuilder().setScheduleNumber(index + 1).setScheduledAt(rule.startAt)
            assertTrue(runner.request(action(slot)).hasOk())
            assertEquals(dm, runner.request(action(slot, "done")).sendResult.conversationId)
            assertEquals(Code.RATE_LIMITED, runner.request(action(slot)).error.code)
        }
        assertEquals(403, rest(Delete, "$grants/$owner", bob).status.value)
        assertEquals(200, rest(Delete, "$grants/$owner", alice).status.value)
        assertEquals(1008, runner.closeReason()?.code?.toInt())
        assertEquals(403, rest(Put, mine, bob, request.build()).status.value)
        assertEquals(Code.UNAUTHENTICATED, connect(token, true, uid, saved.revision).second.error.code)
        assertTrue(sync().agentsList.isEmpty())
        other.close(); user.close()
    }

    @Test fun `a personal agent receives the latest opening DM once, not an offline backlog`() = orbitsTest {
        val cases = arrayOf("normal", "blocked", "deleted", "edited", "updated", "expired", "empty", "disabled")
        val t = team("alice", *cases)
        val base = "/v1/workspaces/${t.workspace.id}"
        val admin = t["alice"].token
        val (id, token) = register(t)
        rest(Post, syncPath, token, SyncAgentRunner.newBuilder().setCatalog(RunnerTools.newBuilder().setPersonalAgents(true)).build()).parse(AgentRoster.newBuilder())
        rest(Put, policy, admin, ServerPolicy.newBuilder().setPublicServer(true).build()).parse(ServerPolicy.newBuilder())
        for (name in cases) {
            val owner = t[name].token
            val grant = PersonalAgentGrant.newBuilder().setHandle(name).setRunnerId(id).setModel("test").build()
            assertEquals(200, rest(Post, "$base/personal-agent-grants", admin, grant).status.value)
            suspend fun save(body: PersonalAgent.Builder) = rest(Put, "$base/personal-agent", owner, body.build()).parse(PersonalAgent.newBuilder())
            var agent = save(PersonalAgent.newBuilder().setDisplayName("Helper"))
            val uid = agent.user.id
            val (user, _) = connect(owner)
            val dm = user.request(ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder().setWorkspaceId(t.workspace.id)
                .setKind(Conversation.Kind.DM).addMemberIds(uid))).conversations.conversationsList.single().id
            suspend fun send(n: Long, body: Plain.Builder = Plain.newBuilder().setMessage(MessagePosted.newBuilder()
                .setContent(Content.newBuilder().setText("question $n")))) = assertTrue(user.request(ClientFrame.newBuilder()
                .setSend(Send.newBuilder().setConversationId(dm).setClientMsgId(n).setPlain(body))).hasSendResult())
            if (name != "empty") { send(1); send(2) }
            when (name) {
                "normal" -> assertEquals(Code.UNAUTHENTICATED, connect(token, true, uid, agent.revision + 1).second.error.code)
                "blocked" -> assertEquals(200, rest(Put, "/v1/me/blocks/$uid", owner).status.value)
                "deleted" -> send(3, Plain.newBuilder().setDelete(MessageDeleted.newBuilder().setTargetSeq(2)))
                "edited" -> send(3, Plain.newBuilder().setEdit(MessageEdited.newBuilder().setTargetSeq(2).setContent(Content.newBuilder().setText("changed"))))
                "updated" -> agent = save(agent.setSystemPrompt("new instructions"))
                "expired" -> currentServices!!.db.tx { dsl ->
                    assertEquals(1, dsl.update(ACT).set(ACT.CLAIMED_AT, now() - 31_000).where(ACT.AGENT_ID.eq(uid), ACT.KIND.eq(PERSONAL_START)).execute())
                }
                "disabled" -> {
                    for (off in listOf(true, false)) rest(Put, policy, admin, ServerPolicy.newBuilder().setPublicServer(true)
                        .setAgentsDisabled(off).build()).parse(ServerPolicy.newBuilder())
                }
            }
            suspend fun connectRunner(): Conn {
                val (runner, ready) = connect(token, true, uid, agent.revision)
                assertTrue(ready.hasReady())
                assertTrue(runner.request(ClientFrame.newBuilder().setPing(Ping.getDefaultInstance())).hasPong())
                return runner
            }
            val runner = connectRunner()
            val opening = runner.pending().flatMap { it.events.eventsList }
            if (name == "normal") {
                assertEquals(listOf(2L), opening.map { it.seq })
                assertEquals(dm, opening.single().conversationId)
                assertEquals(t[name].user.id, opening.single().senderId)
                assertTrue(runner.request(ClientFrame.newBuilder().setStreamStart(StreamStart.newBuilder()
                    .setConversationId(dm).setStreamId(1).setTriggerSeq(2))).hasOk())
            } else assertTrue(opening.isEmpty(), name)
            runner.close()
            if (name == "blocked") assertEquals(200, rest(Delete, "/v1/me/blocks/$uid", owner).status.value)
            if (name == "empty") send(3)
            val again = connectRunner()
            assertTrue(again.pending().none { it.hasEvents() }, name)
            send(4)
            assertEquals(4L, again.push(ServerFrame.BodyCase.EVENTS).events.eventsList.single().clientMsgId)
            again.close(); user.close()
        }
    }

    @Test fun `personal agents cannot outlive membership, suspension or the runner grant`() = orbitsTest {
        val t = team("alice", "bob", "carol")
        val base = "/v1/workspaces/${t.workspace.id}"
        val admin = t["alice"].token
        val (id, token) = register(t)
        rest(Post, syncPath, token, SyncAgentRunner.newBuilder().setCatalog(RunnerTools.newBuilder().setPersonalAgents(true)).build()).parse(AgentRoster.newBuilder())
        suspend fun roster() = rest(Get, "$base/agents", admin).parse(AgentRoster.newBuilder())
        for (owner in listOf("alice", "bob", "carol")) {
            val access = PersonalAgentGrant.newBuilder().setHandle(owner).setRunnerId(id).setModel("test").build()
            assertEquals(200, rest(Post, "$base/personal-agent-grants", admin, access).status.value)
            val mine = "$base/personal-agent"
            val personal = rest(Put, mine, t[owner].token, PersonalAgent.newBuilder().setDisplayName("Helper").build()).parse(PersonalAgent.newBuilder())
            val changed = rest(Put, mine, t[owner].token, personal.setSystemPrompt("new").build()).parse(PersonalAgent.newBuilder())
            assertEquals(personal.user.id, changed.user.id)
            assertEquals(2L, changed.revision)
        }
        assertEquals(200, rest(Delete, "$base/personal-agent", admin).status.value)
        assertFalse(rest(Get, "$base/personal-agent", admin).parse(PersonalAgent.newBuilder()).hasUser())
        assertEquals(200, rest(Put, "$base/personal-agent", admin, PersonalAgent.newBuilder().setDisplayName("New").build()).status.value)
        val bob = t["bob"].user.id
        assertEquals(200, rest(Put, "/v1/admin/users/$bob/suspension", admin, SetSuspension.newBuilder().setSuspended(true).build()).status.value)
        assertTrue(roster().agentsList.single { it.ownerId == bob }.spec.paused)
        assertEquals(200, rest(Delete, "$base/members/$bob", admin).status.value)
        assertEquals(200, rest(Delete, "/v1/admin/users/${t["carol"].user.id}", admin).status.value)
        assertEquals(t["alice"].user.id, roster().agentsList.single().ownerId)
        assertEquals(200, rest(Delete, "$base/agent-runners/$id", admin).status.value)
        assertTrue(roster().let { it.personalGrantsCount == 0 && it.agentsCount == 0 })
        assertEquals(403, rest(Get, "$base/personal-agent", admin).status.value)
    }

    @Test fun `built-in tools preserve explicit denial and reject unknown or conflicting names`() = orbitsTest {
        val t = team("alice")
        val (id, token) = register(t)
        val path = "/v1/workspaces/${t.workspace.id}/agents"
        val admin = t["alice"].token
        fun request(vararg names: String) = spec(id).setBuiltins(AgentBuiltins.newBuilder().addAllEnabled(names.toList()))
        for (bad in listOf(request("shell"), request("python", "python"), request("datetime").setMcpUrl("https://tools.example/mcp").addTools("datetime"),
                request("read_url").addRestTools(AgentRestTool.newBuilder().setName("read_url").setUrl("https://tools.example/test").setDescription("Test"))))
            assertEquals(400, rest(Post, path, admin, bad.build()).status.value)
        val enabled = request("python", "calculator", "datetime", "unit_convert", "data_analysis", "read_url").build()
        val saved = rest(Post, path, admin, enabled).parse(WorkspaceAgent.newBuilder())
        assertEquals(enabled, rest(Post, syncPath, token).parse(AgentRoster.newBuilder()).agentsList.single().spec)
        rest(Put, "$path/${saved.user.id}", admin, request().build()).parse(WorkspaceAgent.newBuilder())
        val denied = rest(Post, syncPath, token).parse(AgentRoster.newBuilder()).agentsList.single().spec
        assertTrue(denied.hasBuiltins())
        assertEquals(0, denied.builtins.enabledCount)
        val defaults = rest(Put, "$path/${saved.user.id}", admin, spec(id).build()).parse(WorkspaceAgent.newBuilder())
        assertFalse(defaults.spec.hasBuiltins())
    }

    @Test fun `only administrators see runner inventories and narrow tool access without replacing agent settings`() = orbitsTest {
        val t = team("alice", "bob")
        val (id, token) = register(t)
        val (other, _) = register(t, "other")
        val path = "/v1/workspaces/${t.workspace.id}/agents"
        val admin = t["alice"].token
        val agent = rest(Post, path, admin, spec(id).setSystemPrompt("unchanged").putSkills("review", "test")
            .setMcpUrl("https://tools.example/mcp").addTools("lookup").setMcpKey(ByteString.copyFrom(ByteArray(384))).build()).parse(WorkspaceAgent.newBuilder())
        val uid = agent.user.id
        val url = "$path/$uid/tools"
        fun names(vararg tools: String) = AgentBuiltins.newBuilder().addAllEnabled(tools.toList()).build()
        val catalog = RunnerTools.newBuilder().addAllInstalled(listOf("python", "web_search", "double_value"))
            .addReady("web_search").addManaged("web_search").addMcp("lookup").putGrants(uid, names("double_value")).putGrants(uid + 100, names("python"))
        fun report(c: RunnerTools.Builder) = SyncAgentRunner.newBuilder().setCatalog(c).build()
        assertEquals(401, rest(Post, syncPath, admin, report(catalog)).status.value)
        for (bad in listOf(catalog.clone().addInstalled("https://bad"), catalog.clone().addReady("other"), catalog.clone().addManaged("web_search")))
            assertEquals(400, rest(Post, syncPath, token, report(bad)).status.value)
        val sync = rest(Post, syncPath, token, report(catalog)).parse(AgentRoster.newBuilder())
        assertEquals(0, sync.runnersCount)
        val list = rest(Get, path, admin).parse(AgentRoster.newBuilder())
        assertEquals(catalog.clone().removeGrants(uid + 100).build(), list.runnersList.single { it.id == id }.catalog)
        assertFalse(list.runnersList.single { it.id == other }.hasCatalog())
        val access = AgentToolAccess.newBuilder().setRevision(agent.revision).setBuiltins(names("web_search", "double_value"))
            .addDisabledTools("lookup").addDisabledTools("load_skill").build()
        assertEquals(403, rest(Put, url, t["bob"].token, access).status.value)
        assertEquals(400, rest(Put, url, admin, access.toBuilder().setBuiltins(names("python")).build()).status.value)
        assertEquals(400, rest(Put, url, admin, access.toBuilder().addDisabledTools("fake").build()).status.value)
        val updated = rest(Put, url, admin, access).parse(WorkspaceAgent.newBuilder())
        assertEquals(agent.spec.toBuilder().setBuiltins(access.builtins).addAllDisabledTools(access.disabledToolsList).build(), updated.spec)
        assertEquals(400, rest(Put, url, admin, access).status.value)
        assertEquals(400, rest(Post, path, admin, spec(other).setHandle("beta").setBuiltins(names("double_value")).build()).status.value)
        val denied = rest(Put, url, admin, access.toBuilder().setRevision(updated.revision).setBuiltins(names()).build()).parse(WorkspaceAgent.newBuilder())
        assertTrue(denied.spec.hasBuiltins() && denied.spec.builtins.enabledCount == 0)
        val inherited = rest(Put, url, admin, access.toBuilder().setRevision(denied.revision).clearBuiltins().build()).parse(WorkspaceAgent.newBuilder())
        assertFalse(inherited.spec.hasBuiltins())
    }

    @Test fun `legacy runners never receive assignments with unsupported tool restrictions`() = orbitsTest {
        val t = team("alice")
        val (id, token) = register(t)
        val path = "/v1/workspaces/${t.workspace.id}/agents"
        val report = SyncAgentRunner.newBuilder().setCatalog(RunnerTools.newBuilder().setHostedDefault(true))
        val revision = rest(Post, syncPath, token, report.build()).parse(AgentRoster.newBuilder()).revision
        assertTrue(rest(Post, syncPath, token, report.setRevision(revision).build()).parse(AgentRoster.newBuilder()).unchanged)
        val spec = spec(id).addDisabledTools("web_search").build()
        rest(Post, path, t["alice"].token, spec).parse(WorkspaceAgent.newBuilder())
        assertEquals(spec, rest(Post, syncPath, token, report.build()).parse(AgentRoster.newBuilder()).agentsList.single().spec)
        assertEquals(0, rest(Post, syncPath, token).parse(AgentRoster.newBuilder()).agentsCount)
        assertFalse(rest(Get, path, t["alice"].token).parse(AgentRoster.newBuilder()).runnersList.single().hasCatalog())
    }

    @Test fun `REST tools have fixed endpoints, distinct names and sealed credentials that are cleared on revocation`() = orbitsTest {
        val t = team("alice", "bob")
        val admin = t["alice"].token
        val (id, token) = register(t)
        val path = "/v1/workspaces/${t.workspace.id}"
        val tool = AgentRestTool.newBuilder().setName("lookup").setDescription("Look up an issue")
            .setUrl("https://tools.example.test/issue").addQuery("issue_id").setApiKeyHeader(true).setKey(ByteString.copyFrom(ByteArray(384)))
        fun request(r: AgentRestTool.Builder) = spec(id).addRestTools(r)
        suspend fun rejected(r: AgentSpec.Builder) = assertEquals(400, rest(Post, "$path/agents", admin, r.build()).status.value)
        for (url in listOf("", "file:///etc/hosts", "https://u:p@example.test", "https://example.test/?key=x", "https://example.test/#x"))
            rejected(request(tool.clone().setUrl(url)))
        rejected(request(tool.clone().setKey(ByteString.copyFromUtf8("plaintext"))))
        rejected(request(tool.clone().setName("load_skill")))
        rejected(request(tool.clone().addQuery("issue_id")))
        rejected(request(tool.clone().addQuery("a&b")))
        rejected(request(tool).addRestTools(tool))
        rejected(request(tool).setMcpUrl("https://tools.example.test/mcp").addTools("lookup"))
        assertEquals(403, rest(Post, "$path/agents", t["bob"].token, request(tool).build()).status.value)
        val saved = rest(Post, "$path/agents", admin, request(tool).build()).parse(WorkspaceAgent.newBuilder())
        assertEquals(tool.build(), saved.spec.restToolsList.single())
        assertEquals(saved.spec, rest(Post, syncPath, token).parse(AgentRoster.newBuilder()).agentsList.single().spec)
        assertEquals(200, rest(Delete, "$path/agent-runners/$id", admin).status.value)
        val revoked = rest(Get, "$path/agents", admin).parse(AgentRoster.newBuilder()).agentsList.single().spec
        assertTrue(revoked.paused)
        assertEquals(tool.clearKey().build(), revoked.restToolsList.single())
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

    private fun action(r: AgentAction.Builder, text: String = "") = ClientFrame.newBuilder().setAgentAction(r.clone().setText(text))

    @Test fun `unmentioned turns require a selected channel and a fresh human trigger and survive reconnect only once`() = orbitsTest {
        val t = team("alice")
        val (id, token) = register(t)
        val admin = t["alice"].token
        val (a, _) = connect(admin)
        val path = "/v1/workspaces/${t.workspace.id}/agents"
        suspend fun channel(name: String, encrypted: Boolean = false) = a.request(ClientFrame.newBuilder().setCreateConversation(
            CreateConversation.newBuilder().setWorkspaceId(t.workspace.id).setKind(Conversation.Kind.CHANNEL).setName(name).setE2Ee(encrypted)))
            .conversations.conversationsList.single().id
        val general = channel("general")
        val other = channel("other")
        val encrypted = channel("encrypted", true)
        val request = spec(id).setProactiveIntervalMinutes(5).addProactiveChannelIds(general)
        assertEquals(400, rest(Post, path, admin, request.build()).status.value)
        request.setAllChannels(true)
        assertEquals(400, rest(Post, path, admin, request.clone().addProactiveChannelIds(encrypted).build()).status.value)
        assertEquals(400, rest(Post, path, admin, request.clone().setProactiveIntervalMinutes(0).build()).status.value)
        val agent = rest(Post, path, admin, request.build()).parse(WorkspaceAgent.newBuilder())
        val uid = agent.user.id
        val (runner, _) = connect(token, true, uid, agent.revision)
        suspend fun trigger(c: Long, n: Long, mention: Boolean = false): AgentAction.Builder {
            val content = Content.newBuilder().setText("question")
            if (mention) content.addMentions(Mention.newBuilder().setUserId(uid).setLength(8))
            val event = a.request(ClientFrame.newBuilder().setSend(Send.newBuilder().setConversationId(c).setClientMsgId(n)
                .setPlain(Plain.newBuilder().setMessage(MessagePosted.newBuilder().setContent(content))))).sendResult
            return AgentAction.newBuilder().setConversationId(c).setTriggerSeq(event.seq)
        }
        assertTrue(a.request(ClientFrame.newBuilder().setAddMembers(AddMembers.newBuilder().setConversationId(other).addUserIds(uid))).hasConversations())
        assertEquals(Code.FORBIDDEN, runner.request(action(trigger(other, 1))).error.code)
        assertEquals(Code.FORBIDDEN, runner.request(action(trigger(general, 2, true))).error.code)
        val first = trigger(general, 3)
        assertEquals(Code.FORBIDDEN, a.request(action(first)).error.code)
        assertEquals(Code.FORBIDDEN, runner.request(action(first, "no reservation")).error.code)
        assertTrue(runner.request(action(first)).hasOk())
        assertEquals(Code.RATE_LIMITED, runner.request(action(first)).error.code)
        val result = runner.request(action(first, "help")).sendResult
        assertEquals(general, result.conversationId)
        val event = a.request(ClientFrame.newBuilder().setGetHistory(GetHistory.newBuilder().setConversationId(general).setLimit(1))).events.eventsList.single()
        assertEquals(first.triggerSeq, event.plain.message.threadRootSeq)
        assertEquals(uid, event.senderId)
        runner.close()
        val (again, _) = connect(token, true, uid, agent.revision)
        assertEquals(Code.FORBIDDEN, again.request(action(first, "replay")).error.code)
        assertEquals(Code.RATE_LIMITED, again.request(action(trigger(general, 4))).error.code)
        again.close(); a.close()
    }

    @Test fun `scheduled DMs and channel posts are pinned, time gated and checked again on delivery`() = orbitsTest {
        val t = team("alice", "bob")
        val (id, token) = register(t)
        val admin = t["alice"].token
        val (a, _) = connect(admin)
        val path = "/v1/workspaces/${t.workspace.id}/agents"
        val channel = a.request(ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder().setWorkspaceId(t.workspace.id)
            .setKind(Conversation.Kind.CHANNEL).setName("general"))).conversations.conversationsList.single().id
        val at = now() - 1000L
        val dm = AgentSchedule.newBuilder().setStartAt(at).setDmHandle("bob").setPrompt("Greet")
        val post = AgentSchedule.newBuilder().setChannelId(channel).setPrompt("Report").setStartAt(at - 900_000).setRepeatMinutes(15)
        suspend fun rejected(s: AgentSchedule.Builder, dms: Boolean = true) = assertEquals(400,
            rest(Post, path, admin, spec(id).setAllowDms(dms).setAllChannels(true).addSchedules(s).build()).status.value)
        rejected(dm, false); rejected(dm.clone().setDmHandle("nobody")); rejected(dm.clone().setChannelId(channel))
        rejected(dm.clone().setDmUserId(t["alice"].user.id)); rejected(post.clone().setRepeatMinutes(14))
        val request = spec(id).addChannelIds(channel).addProactiveChannelIds(channel).setProactiveIntervalMinutes(5)
            .addSchedules(dm).addSchedules(post).addSchedules(dm.clone().setDmHandle("alice").setPaused(true))
        val agent = rest(Post, path, admin, request.build()).parse(WorkspaceAgent.newBuilder())
        val uid = agent.user.id
        assertEquals(t["bob"].user.id, agent.spec.getSchedules(0).dmUserId)
        rejected(dm.clone().setDmHandle("atlas"))
        val (runner, _) = connect(token, true, uid, agent.revision)
        val due = AgentAction.newBuilder().setScheduleNumber(1).setScheduledAt(at)
        assertEquals(Code.FORBIDDEN, runner.request(action(due.clone().setScheduleNumber(3))).error.code)
        assertEquals(Code.FORBIDDEN, runner.request(action(due.clone().setConversationId(channel))).error.code)
        assertEquals(Code.FORBIDDEN, runner.request(action(due.clone().setScheduledAt(at + 1))).error.code)
        assertEquals(Code.FORBIDDEN, runner.request(action(due.clone().setScheduleNumber(2).setScheduledAt(at + 900_000))).error.code)
        assertTrue(runner.request(action(due)).hasOk())
        val list = ClientFrame.newBuilder().setListConversations(ListConversations.getDefaultInstance())
        assertEquals(listOf(channel), runner.request(list).conversations.conversationsList.map { it.id })
        rest(Put, policy, admin, ServerPolicy.newBuilder().setPublicServer(true).build()).parse(ServerPolicy.newBuilder())
        val block = "/v1/me/blocks/$uid"
        assertEquals(200, rest(Put, block, t["bob"].token).status.value)
        assertEquals(Code.FORBIDDEN, runner.request(action(due, "blocked")).error.code)
        assertEquals(200, rest(Delete, block, t["bob"].token).status.value)
        val sent = runner.request(action(due, "hello")).sendResult
        assertTrue(sent.conversationId > 0L && sent.conversationId != channel)
        assertEquals(Code.FORBIDDEN, runner.request(action(due, "retry")).error.code)
        val (bob, _) = connect(t["bob"].token)
        val opened = bob.request(ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder().setWorkspaceId(t.workspace.id)
            .setKind(Conversation.Kind.DM).addMemberIds(uid))).conversations.conversationsList.single()
        assertEquals(sent.conversationId, opened.id)
        assertEquals(1L, opened.lastSeq)
        val scheduled = due.clone().setScheduleNumber(2)
        assertTrue(runner.request(action(scheduled)).hasOk())
        val report = runner.request(action(scheduled, "report")).sendResult
        assertEquals(channel, report.conversationId)
        val revised = rest(Put, "$path/$uid", admin, request.build()).parse(WorkspaceAgent.newBuilder())
        val (again, _) = connect(token, true, uid, revised.revision)
        assertEquals(Code.RATE_LIMITED, again.request(action(due)).error.code)
        assertEquals(Code.RATE_LIMITED, again.request(action(scheduled)).error.code)
        val botTrigger = AgentAction.newBuilder().setConversationId(channel).setTriggerSeq(report.seq)
        assertEquals(Code.FORBIDDEN, again.request(action(botTrigger)).error.code)
        assertEquals(200, rest(Delete, "/v1/workspaces/${t.workspace.id}/members/${t["bob"].user.id}", admin).status.value)
        assertEquals(Code.FORBIDDEN, again.request(action(due)).error.code)
        assertTrue(rest(Put, "$path/$uid", admin, revised.spec.toBuilder().setPaused(true).build()).parse(WorkspaceAgent.newBuilder()).spec.paused)
        assertEquals(1008, again.closeReason()?.code?.toInt())
        bob.close(); a.close()
    }

    @Test fun `main timeline replies respect their own cooldown and a quiet follow-up never recurses`() = orbitsTest {
        val t = team("alice")
        val (id, token) = register(t)
        val admin = t["alice"].token
        val (a, _) = connect(admin)
        val path = "/v1/workspaces/${t.workspace.id}/agents"
        val channel = a.request(ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder().setWorkspaceId(t.workspace.id)
            .setKind(Conversation.Kind.CHANNEL).setName("general"))).conversations.conversationsList.single().id
        val follow = AgentSchedule.newBuilder().setChannelId(channel).setPrompt("Any more questions?").setAfterSilenceMinutes(1)
        val agent = rest(Post, path, admin, spec(id).addChannelIds(channel).setReplyInChannel(true).setReplyIntervalSeconds(60)
            .addSchedules(follow).build()).parse(WorkspaceAgent.newBuilder())
        val uid = agent.user.id
        val (runner, _) = connect(token, true, uid, agent.revision)
        fun message(n: Long, ask: Boolean) = Send.newBuilder().setClientMsgId(n).setConversationId(channel).setPlain(Plain.newBuilder()
            .setMessage(MessagePosted.newBuilder().setContent(Content.newBuilder().setText("hello").apply {
                if (ask) addMentions(Mention.newBuilder().setUserId(uid).setLength(5))
            })))
        fun start(seq: Long) = ClientFrame.newBuilder().setStreamStart(StreamStart.newBuilder().setConversationId(channel).setTriggerSeq(seq).setStreamId(1))
        val seq = a.request(ClientFrame.newBuilder().setSend(message(1, true))).sendResult.seq
        assertTrue(runner.request(start(seq)).hasOk())
        val saved = runner.request(ClientFrame.newBuilder().setStreamEnd(StreamEnd.newBuilder().setStreamId(1).setFinal(message(2, false)))).sendResult
        val r = AgentAction.newBuilder().setScheduleNumber(1).setConversationId(channel).setTriggerSeq(saved.seq)
        assertEquals(Code.FORBIDDEN, runner.request(action(r)).error.code)
        currentServices!!.db.tx { dsl ->
            val row = dsl.selectFrom(EVENTS).where(EVENTS.CONVERSATION_ID.eq(channel), EVENTS.SEQ.eq(saved.seq)).fetchSingle()
            row.payload = Event.parseFrom(row.payload).toBuilder().setCreatedAt(now() - 61_000).build().toByteArray()
            row.store()
        }
        assertTrue(runner.request(action(r)).hasOk())
        val nudge = runner.request(action(r, "anything else?")).sendResult
        assertTrue(nudge.seq > saved.seq)
        assertEquals(Code.FORBIDDEN, runner.request(action(r.setTriggerSeq(nudge.seq))).error.code)
        val next = a.request(ClientFrame.newBuilder().setSend(message(3, true))).sendResult.seq
        assertEquals(Code.RATE_LIMITED, runner.request(start(next)).error.code)
        runner.close(); a.close()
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
        assertEquals(0, rest(Get, "/v1/workspaces/$ws/agent-chats", alice).parse(Members.newBuilder()).membersCount)
        assertEquals(Code.UNAUTHENTICATED, connect(token, true, uid, tightened.revision).second.error.code)
        a.close()
    }
}
