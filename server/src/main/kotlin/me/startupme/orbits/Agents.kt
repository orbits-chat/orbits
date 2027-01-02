package me.startupme.orbits

import com.google.protobuf.ByteString
import io.ktor.websocket.CloseReason
import java.net.URI
import java.security.KeyFactory
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import me.startupme.orbits.db.Tables.AGENT_ACTIVITY as ACT
import me.startupme.orbits.db.Tables.AGENT_RUNNERS as R
import me.startupme.orbits.db.Tables.CONVERSATIONS as C
import me.startupme.orbits.db.Tables.DEVICES
import me.startupme.orbits.db.Tables.EVENTS as E
import me.startupme.orbits.db.Tables.MEMBERS
import me.startupme.orbits.db.Tables.PERSONAL_AGENT_GRANTS as G
import me.startupme.orbits.db.Tables.SERVER_POLICY
import me.startupme.orbits.db.Tables.USER_BLOCKS as B
import me.startupme.orbits.db.Tables.USERS
import me.startupme.orbits.db.Tables.WORKSPACES
import me.startupme.orbits.db.Tables.WORKSPACE_AGENTS as A
import me.startupme.orbits.db.Tables.WORKSPACE_ASSISTANTS as W
import me.startupme.orbits.db.Tables.WORKSPACE_MEMBERS
import me.startupme.orbits.db.tables.records.AgentRunnersRecord
import me.startupme.orbits.db.tables.records.WorkspaceAgentsRecord
import me.startupme.orbits.proto.v1.AgentRoster
import me.startupme.orbits.proto.v1.AnswersConsent
import me.startupme.orbits.proto.v1.PersonalAgent
import me.startupme.orbits.proto.v1.PersonalAgentGrant
import me.startupme.orbits.proto.v1.AgentRunner
import me.startupme.orbits.proto.v1.AgentSpec
import me.startupme.orbits.proto.v1.AgentToolAccess
import me.startupme.orbits.proto.v1.RunnerTools
import me.startupme.orbits.proto.v1.SyncAgentRunner
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.Event
import me.startupme.orbits.proto.v1.Members
import me.startupme.orbits.proto.v1.PairRunner
import me.startupme.orbits.proto.v1.RunnerCredential
import me.startupme.orbits.proto.v1.RunnerInvite
import me.startupme.orbits.proto.v1.WorkspaceAgent
import org.jooq.DSLContext
import org.jooq.exception.DataAccessException

internal const val PERSONAL_START = "personal-dm"

internal fun agentsDisabled(dsl: DSLContext) = dsl.select(SERVER_POLICY.AGENTS_DISABLED).from(SERVER_POLICY).fetchSingle().value1()

internal fun AgentSpec.allows(id: Long, kind: Int, encrypted: Boolean) = !encrypted &&
    if (kind == Conversation.Kind.DM_VALUE) allowDms else allChannels || id in channelIdsList

/** Check inside the same transaction that adds the membership, including explicit invites and mentions. */
internal fun checkAgentAccess(dsl: DSLContext, ids: Collection<Long>, conversation: Long, kind: Int, encrypted: Boolean, actor: Long? = null) {
    if (ids.isEmpty()) return
    val assistants = dsl.select(W.WORKSPACE_ID).from(W).where(W.USER_ID.`in`(ids)).fetch(W.WORKSPACE_ID)
    if (assistants.isNotEmpty() && (actor == null || encrypted || kind != Conversation.Kind.DM_VALUE ||
            assistants.any { workspaceAgentSince(dsl, it) == 0L } || !dsl.fetchExists(USERS, USERS.ID.eq(actor), USERS.IS_BOT.isFalse)))
        throw forbidden("workspace agent only accepts direct questions from members")
    for ((spec, owner) in dsl.select(A.SPEC, A.OWNER_ID).from(A).where(A.USER_ID.`in`(ids)).orderBy(A.USER_ID).forUpdate().fetch()) {
        if ((owner != null && (actor != owner || kind != Conversation.Kind.DM_VALUE)) || !AgentSpec.parseFrom(spec).allows(conversation, kind, encrypted))
            throw forbidden("agent not allowed in this conversation")
    }
}

internal fun Hub.disconnectAgent(id: Long) = kick(id, CloseReason(CloseReason.Codes.VIOLATED_POLICY, "agent configuration changed")) { true }

private fun touch(dsl: DSLContext, runner: Long) {
    dsl.update(R).set(R.REVISION, R.REVISION.plus(1L)).where(R.ID.eq(runner)).execute()
}

private fun removeAgent(dsl: DSLContext, hub: Hub, agent: WorkspaceAgentsRecord) {
    val id = agent.userId
    val workspace = agent.workspaceId
    agent.runnerId?.let { touch(dsl, it) }
    agent.delete()
    dsl.deleteFrom(MEMBERS).where(MEMBERS.USER_ID.eq(id)).execute()
    dsl.deleteFrom(WORKSPACE_MEMBERS).where(WORKSPACE_MEMBERS.USER_ID.eq(id), WORKSPACE_MEMBERS.WORKSPACE_ID.eq(workspace)).execute()
    val audience = workspaceAudience(dsl, workspace)
    afterCommit { hub.disconnectAgent(id); announceLeft(hub, audience, workspace, id) }
}

internal fun removePersonalGrant(dsl: DSLContext, hub: Hub, workspace: Long, owner: Long): Boolean {
    val grant = dsl.selectFrom(G).where(G.WORKSPACE_ID.eq(workspace), G.OWNER_ID.eq(owner)).forUpdate().fetchOne() ?: return false
    dsl.selectFrom(A).where(A.WORKSPACE_ID.eq(workspace), A.OWNER_ID.eq(owner)).forUpdate().fetchOne()?.let { removeAgent(dsl, hub, it) }
    grant.delete()
    return true
}

/** The server assistant shares agent identity and discovery, never a runner assignment or seat. */
class AgentService(private val db: Db, private val hub: Hub, private val conversations: Conversations) {
    private val pairing = RateLimiter(30, 60_000)
    private val heartbeats = TokenBucket(1.0, 5.0)
    private val personalWrites = TokenBucket(0.1, 5.0)

    private fun lockWorkspace(dsl: DSLContext, workspace: Long) {
        dsl.select(WORKSPACES.ID).from(WORKSPACES).where(WORKSPACES.ID.eq(workspace)).forUpdate().fetchOne() ?: throw notFound("workspace not found")
    }

    private fun admin(dsl: DSLContext, p: Principal, workspace: Long, write: Boolean = false) {
        if (p.user.isBot) throw forbidden("agent management requires a person")
        requireWorkspaceScope(dsl, workspace, p.userId, Scopes.WORKSPACE_ADMIN)
        if (write) lockWorkspace(dsl, workspace)
    }

    private val toolName = Regex("[A-Za-z0-9_-]{1,64}")
    private val legacyTools = setOf("calculator", "datetime", "unit_convert", "data_analysis", "python", "read_url")

    private fun checkedCatalog(c: RunnerTools): ByteArray {
        fun valid(names: List<String>) = names.size <= 32 && names.distinct().size == names.size && names.all(toolName::matches)
        fun subset(names: List<String>) = valid(names) && c.installedList.containsAll(names)
        if (!valid(c.installedList) || "load_skill" in c.installedList || !subset(c.readyList) || !subset(c.managedList) ||
            !valid(c.mcpList) || "load_skill" in c.mcpList || c.restEndpoints !in 0..80 || c.grantsCount > 10 ||
            c.grantsMap.any { (id, grant) -> id <= 0 || !subset(grant.enabledList) }) throw invalid("invalid runner tool catalog")
        return c.toByteArray()
    }

    private fun AgentRunnersRecord.toProto(agents: List<WorkspaceAgent> = emptyList()): AgentRunner {
        val result = AgentRunner.newBuilder().setId(id).setName(name).setExpiresAt(expiresAt).setLastSeen(lastSeen)
            .setPublicKey(ByteString.copyFrom(publicKey ?: byteArrayOf()))
        toolCatalog?.let { bytes ->
            val catalog = RunnerTools.parseFrom(bytes).toBuilder()
            val assigned = agents.filter { it.spec.runnerId == id }.map { it.user.id }
            for (uid in catalog.grantsMap.keys - assigned.toSet()) catalog.removeGrants(uid)
            result.setCatalog(catalog)
        }
        return result.build()
    }

    private fun roster(dsl: DSLContext, workspace: Long, runner: Long? = null): List<WorkspaceAgent> =
        dsl.select(A.asterisk(), USERS.asterisk()).from(A).join(USERS).on(USERS.ID.eq(A.USER_ID))
            .where(A.WORKSPACE_ID.eq(workspace)).apply {
                if (runner != null) and(A.RUNNER_ID.eq(runner)).and(USERS.SUSPENDED_AT.isNull).and(USERS.DELETED_AT.isNull)
            }.orderBy(A.USER_ID).fetch { row ->
                val spec = AgentSpec.parseFrom(row[A.SPEC]).toBuilder()
                if (runner == null && row[A.OWNER_ID] != null) spec.clearSystemPrompt().clearSchedules()
                WorkspaceAgent.newBuilder().setUser(row.into(USERS).toProto()).setOwnerId(row[A.OWNER_ID] ?: 0L)
                    .setSpec(spec).setRevision(row[A.REVISION]).build()
            }

    suspend fun list(p: Principal, workspace: Long): AgentRoster = db.tx { dsl ->
        admin(dsl, p, workspace)
        val agents = roster(dsl, workspace)
        val grants = dsl.select(G.asterisk(), USERS.HANDLE).from(G).join(USERS).on(USERS.ID.eq(G.OWNER_ID))
            .where(G.WORKSPACE_ID.eq(workspace)).orderBy(G.OWNER_ID).fetch {
                PersonalAgentGrant.newBuilder().setOwnerId(it[G.OWNER_ID]).setHandle(it[USERS.HANDLE]).setRunnerId(it[G.RUNNER_ID])
                    .setModel(it[G.MODEL]).setModelUrl(it[G.MODEL_URL]).build()
            }
        AgentRoster.newBuilder().setDisabled(agentsDisabled(dsl)).addAllAgents(agents).addAllPersonalGrants(grants)
            .setWorkspaceAgentEnabled(workspaceAgentSince(dsl, workspace) > 0).setWorkspaceAgentAvailable(serverAgentSince(dsl) > 0)
            .addAllRunners(dsl.selectFrom(R).where(R.WORKSPACE_ID.eq(workspace)).orderBy(R.ID).fetch { it.toProto(agents) }).build()
    }

    /** Member directory only: never send runner settings, prompts or sealed keys to a chat client. */
    suspend fun chats(p: Principal, workspace: Long): Members = db.tx { dsl ->
        requireWorkspaceMember(dsl, workspace, p.userId)
        val since = workspaceAgentSince(dsl, workspace)
        val (answers, url) = dsl.select(SERVER_POLICY.LLM_ANSWERS_SINCE, SERVER_POLICY.LLM_BASE_URL).from(SERVER_POLICY).fetchSingle()
        val directory = Members.newBuilder().setWorkspaceAgentEnabled(!p.user.isBot && since > 0)
        if (directory.workspaceAgentEnabled) {
            val id = assistant(dsl, workspace)
            val active = USERS.ID.eq(id).and(USERS.SUSPENDED_AT.isNull).and(USERS.DELETED_AT.isNull)
                .andNotExists(dsl.selectOne().from(B).where(blockedPair(p.userId, USERS.ID)))
            memberRows(dsl, workspace, false, active, 0, 1).singleOrNull()?.let {
                directory.addMembers(it).setWorkspaceAgentId(id)
                if (answers > 0) {
                    val provider = answersProvider(url)
                    directory.setWorkspaceAnswersSince(maxOf(since, answers)).setWorkspaceAnswersProvider(provider).workspaceAnswersConsent =
                        when (dsl.select(USERS.EXTERNAL_ANSWERS).from(USERS).where(USERS.ID.eq(p.userId)).fetchOne(USERS.EXTERNAL_ANSWERS)) {
                            provider -> AnswersConsent.ANSWERS_CONSENT_AGREED
                            "" -> AnswersConsent.ANSWERS_CONSENT_DECLINED
                            else -> AnswersConsent.ANSWERS_CONSENT_UNASKED
                        }
                }
            }
        }
        if (agentsDisabled(dsl)) return@tx directory.build()
        directory.personalAgentAllowed = dsl.fetchExists(G, G.WORKSPACE_ID.eq(workspace), G.OWNER_ID.eq(p.userId))
        val ids = dsl.select(A.USER_ID, A.SPEC).from(A).where(A.WORKSPACE_ID.eq(workspace), A.RUNNER_ID.isNotNull,
            A.OWNER_ID.isNull.or(A.OWNER_ID.eq(p.userId)))
            .andNotExists(dsl.selectOne().from(B).where(B.BLOCKER_ID.eq(p.userId).and(B.BLOCKED_ID.eq(A.USER_ID))
                .or(B.BLOCKED_ID.eq(p.userId).and(B.BLOCKER_ID.eq(A.USER_ID)))))
            .fetch().mapNotNull { row ->
                val spec = AgentSpec.parseFrom(row[A.SPEC])
                row[A.USER_ID].takeIf { spec.allowDms && !spec.paused }
            }
        if (ids.isEmpty()) return@tx directory.build()
        val active = USERS.ID.`in`(ids).and(USERS.IS_AGENT.isTrue).and(USERS.SUSPENDED_AT.isNull).and(USERS.DELETED_AT.isNull)
        directory.addAllMembers(memberRows(dsl, workspace, false, active, 0L, ids.size)).build()
    }

    suspend fun invite(p: Principal, workspace: Long, name: String): RunnerInvite = db.tx { dsl ->
        admin(dsl, p, workspace, true)
        if (agentsDisabled(dsl)) throw forbidden("agents disabled")
        if (name.isBlank() || name.length > 80 || dsl.fetchExists(R, R.WORKSPACE_ID.eq(workspace), R.NAME.eq(name.trim()))) throw invalid("choose a unique runner name (1–80 characters)")
        if (dsl.fetchCount(R, R.WORKSPACE_ID.eq(workspace)) >= 3) throw rateLimited()
        val code = Tokens.new()
        val runner = dsl.insertInto(R).set(R.NAME, name.trim()).set(R.WORKSPACE_ID, workspace)
            .set(R.PAIRING_HASH, Tokens.hash(code)).set(R.EXPIRES_AT, now() + 600_000).returning().fetchOne()!!
        RunnerInvite.newBuilder().setCode(code).setRunner(runner.toProto()).build()
    }

    suspend fun pair(request: PairRunner, ip: String): RunnerCredential {
        if (!pairing.hit(ip)) throw rateLimited()
        val key = request.publicKey.toByteArray()
        if (key.size !in 384..1024 || runCatching {
                (KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(key)) as RSAPublicKey).modulus.bitLength()
            }.getOrNull() != 3072) throw invalid("expected RSA-3072 public key")
        return db.tx { dsl ->
            if (agentsDisabled(dsl)) throw forbidden("agents disabled")
            val token = Tokens.new()
            val updated = dsl.update(R).setNull(R.PAIRING_HASH).set(R.EXPIRES_AT, 0L).set(R.TOKEN_HASH, Tokens.hash(token))
                .set(R.PUBLIC_KEY, key).set(R.LAST_SEEN, now()).where(R.PAIRING_HASH.eq(Tokens.hash(request.code)), R.EXPIRES_AT.gt(now())).execute()
            if (updated != 1) throw unauthenticated("invalid or expired pairing code")
            RunnerCredential.newBuilder().setToken(token).build()
        }
    }

    suspend fun sync(token: String, request: SyncAgentRunner): AgentRoster = db.tx { dsl ->
        val runner = dsl.selectFrom(R).where(R.TOKEN_HASH.eq(Tokens.hash(token))).fetchOne() ?: throw unauthenticated("runner revoked")
        if (!heartbeats.take(runner.id)) throw rateLimited()
        val result = AgentRoster.newBuilder()
        if (agentsDisabled(dsl)) return@tx result.setDisabled(true).build()
        val catalog = if (request.hasCatalog()) checkedCatalog(request.catalog) else null
        if (runner.lastSeen < now() - 10_000 || !runner.toolCatalog.contentEquals(catalog))
            dsl.update(R).set(R.LAST_SEEN, now()).set(R.TOOL_CATALOG, catalog).where(R.ID.eq(runner.id)).execute()
        result.revision = runner.revision
        if (request.revision == runner.revision && runner.toolCatalog.contentEquals(catalog)) result.unchanged = true
        else result.addAllAgents(roster(dsl, runner.workspaceId, runner.id).filterNot {
            // A downgraded runner would silently ignore the deny list.
            it.spec.paused || (!request.hasCatalog() && it.spec.disabledToolsCount > 0) || (it.ownerId != 0L && !request.catalog.personalAgents)
        })
        result.build()
    }

    suspend fun authenticate(token: String, agent: Long, revision: Long, registered: Session? = null): Principal? = db.tx { dsl ->
        val row = dsl.select(USERS.asterisk(), A.DEVICE_ID, A.SPEC, A.WORKSPACE_ID, A.OWNER_ID, R.TOOL_CATALOG).from(A).join(USERS).on(USERS.ID.eq(A.USER_ID))
            .join(R).on(R.ID.eq(A.RUNNER_ID)).where(A.USER_ID.eq(agent), A.REVISION.eq(revision), USERS.SUSPENDED_AT.isNull,
                USERS.DELETED_AT.isNull, R.TOKEN_HASH.eq(Tokens.hash(token))).fetchOne() ?: return@tx null
        if (agentsDisabled(dsl) || AgentSpec.parseFrom(row[A.SPEC]).paused) return@tx null
        val owner = row[A.OWNER_ID]
        if (owner != null && row[R.TOOL_CATALOG]?.let { RunnerTools.parseFrom(it).personalAgents } != true) return@tx null
        val p = Principal(row.into(USERS).toProto(), row[A.DEVICE_ID], row[A.WORKSPACE_ID], revision)
        if (owner != null && registered?.principal == p) {
            openingDm(dsl, p, owner)?.let { event -> afterCommit { registered.push(eventFrame(event)) } }
        }
        p
    }

    // Consume once after live registration, even for an empty DM. A racing live push has the same trigger seq.
    private fun openingDm(dsl: DSLContext, p: Principal, owner: Long): Event? {
        val start = dsl.deleteFrom(ACT).where(ACT.AGENT_ID.eq(p.userId), ACT.KIND.eq(PERSONAL_START), ACT.TARGET_ID.eq(owner))
            .returning().fetchOne() ?: return null
        if (start.revision != p.agentRevision || now() - start.claimedAt !in 0L..30_000L) return null
        val event = dsl.select(E.PAYLOAD).from(MEMBERS).join(C).on(C.ID.eq(MEMBERS.CONVERSATION_ID))
            .join(E).on(E.CONVERSATION_ID.eq(C.ID), E.SEQ.eq(C.LAST_SEQ)).join(USERS).on(USERS.ID.eq(E.SENDER_ID))
            .where(MEMBERS.USER_ID.eq(p.userId), C.WORKSPACE_ID.eq(p.agentWorkspace), C.KIND.eq(Conversation.Kind.DM_VALUE.toShort()),
                C.ARCHIVED.isFalse, C.E2EE.isFalse, E.CREATED_AT.ge(start.claimedAt), USERS.ID.eq(owner), USERS.IS_BOT.isFalse,
                USERS.DELETED_AT.isNull, USERS.SUSPENDED_AT.isNull)
            .andNotExists(dsl.selectOne().from(B).where(blockedPair(p.userId, USERS.ID)))
            .fetchOne(E.PAYLOAD)?.let(Event::parseFrom) ?: return null
        return event.takeIf { it.plain.message.content.text.isNotBlank() && memberIds(dsl, it.conversationId).toSet() == setOf(p.userId, owner) }
    }

    suspend fun revoke(p: Principal, workspace: Long, id: Long) = db.tx { dsl ->
        admin(dsl, p, workspace, true)
        val runner = dsl.selectFrom(R).where(R.ID.eq(id), R.WORKSPACE_ID.eq(workspace)).forUpdate().fetchOne() ?: throw notFound("runner not found")
        for (owner in dsl.select(G.OWNER_ID).from(G).where(G.RUNNER_ID.eq(id)).fetch(G.OWNER_ID)) removePersonalGrant(dsl, hub, workspace, owner)
        for (agent in dsl.selectFrom(A).where(A.RUNNER_ID.eq(id)).fetch()) {
            agent.spec = AgentSpec.parseFrom(agent.spec).toBuilder().clearRunnerId().clearMcpKey().clearModelKey()
                .apply { restToolsBuilderList.forEach { it.clearKey() } }.setPaused(true).build().toByteArray()
            agent.revision += 1L
            agent.store()
            afterCommit { hub.disconnectAgent(agent.userId) }
        }
        runner.delete()
    }

    private fun validate(spec: AgentSpec, runner: AgentRunnersRecord, id: Long?, old: AgentSpec?) {
        if (!HANDLE.matches(spec.handle) || spec.displayName.length > 80 || spec.model.isBlank() || spec.model.length > 256 ||
            spec.systemPrompt.length > 16_384 || spec.serializedSize > 48 * 1024) throw invalid("invalid handle, model or agent settings size")
        if (spec.channelIdsCount > 100 || (spec.allChannels && spec.channelIdsCount != 0) || spec.peersCount > 9 ||
            spec.peersList.any { !HANDLE.matches(it) || it == spec.handle }) throw invalid("invalid channels or peers")
        val name = toolName
        if (spec.skillsCount > 32 || spec.skillsMap.any { !name.matches(it.key) || it.value.isBlank() }) throw invalid("invalid skill")
        if (spec.toolsCount > 32 || spec.toolsList.any { !name.matches(it) || it == "load_skill" } ||
            spec.mcpUrl.isEmpty() != (spec.toolsCount == 0)) throw invalid("MCP needs a URL and explicit tool names")
        if (spec.restToolsCount > 8) throw invalid("at most 8 REST tools per agent")
        val catalog = runner.toolCatalog?.let { RunnerTools.parseFrom(it) }
        val previous = old?.takeIf { it.runnerId == spec.runnerId }
        val permitted = if (catalog == null) legacyTools else catalog.managedList + catalog.grantsMap[id]?.enabledList.orEmpty()
        val used = spec.toolsList.toMutableSet().apply { add("load_skill") }
        if (spec.builtins.enabledList.any { !used.add(it) || (it !in permitted && it !in previous?.builtins?.enabledList.orEmpty()) })
            throw invalid("unknown, unapproved or duplicate built-in tool")
        used.add("web_search")
        val switches = spec.toolsList + spec.restToolsList.map { it.name } + listOf("load_skill", "web_search")
        if (spec.disabledToolsList.distinct().size != spec.disabledToolsCount || spec.disabledToolsList.any { it !in switches } ||
            (catalog == null && spec.disabledToolsList.any { it !in previous?.disabledToolsList.orEmpty() })) throw invalid("invalid tool restrictions")
        val parameter = Regex("[A-Za-z][A-Za-z0-9_.-]{0,63}")
        for (tool in spec.restToolsList) {
            if (!name.matches(tool.name) || !used.add(tool.name) || tool.description.isBlank() || tool.description.length > 512 || tool.url.isBlank())
                throw invalid("REST tools need unique function names, descriptions and URLs")
            if (tool.queryCount > 8 || tool.queryList.distinct().size != tool.queryCount || tool.queryList.any { !parameter.matches(it) })
                throw invalid("expected up to 8 unique REST query parameter names")
        }
        val endpoints = listOf(spec.modelUrl to spec.modelKey, spec.mcpUrl to spec.mcpKey) + spec.restToolsList.map { it.url to it.key }
        for ((url, key) in endpoints) {
            if (!key.isEmpty && (key.size() != 384 || url.isEmpty())) throw invalid("expected sealed credential and endpoint")
            if (url.isEmpty()) continue
            val uri = runCatching { URI(url) }.getOrNull() ?: throw invalid("invalid endpoint")
            if (url.length > 2048 || uri.scheme !in setOf("http", "https") || uri.host.isNullOrEmpty() || uri.rawUserInfo != null ||
                uri.port > 65535 || uri.rawQuery != null || uri.rawFragment != null) throw invalid("expected HTTP(S) endpoint without credentials, query or fragment")
        }
    }

    private fun paired(dsl: DSLContext, workspace: Long, runner: Long) =
        dsl.selectFrom(R).where(R.ID.eq(runner), R.WORKSPACE_ID.eq(workspace), R.TOKEN_HASH.isNotNull).fetchOne()
            ?: throw invalid("choose a paired runner in this workspace")

    suspend fun tools(p: Principal, workspace: Long, id: Long, request: AgentToolAccess): WorkspaceAgent = db.tx { dsl ->
        admin(dsl, p, workspace, true)
        if (agentsDisabled(dsl)) throw forbidden("agents disabled")
        val agent = dsl.selectFrom(A).where(A.USER_ID.eq(id), A.WORKSPACE_ID.eq(workspace)).forUpdate().fetchOne() ?: throw notFound("agent not found")
        if (agent.ownerId != null) throw forbidden("personal agents have no tools")
        if (agent.revision != request.revision) throw invalid("agent changed; refresh and try again")
        val old = AgentSpec.parseFrom(agent.spec)
        val spec = old.toBuilder().clearBuiltins().clearDisabledTools().addAllDisabledTools(request.disabledToolsList)
            .apply { if (request.hasBuiltins()) setBuiltins(request.builtins) }.build()
        validate(spec, paired(dsl, workspace, old.runnerId), id, old)
        if (old != spec) {
            agent.spec = spec.toByteArray()
            agent.revision += 1L
            agent.store()
            touch(dsl, old.runnerId)
            afterCommit { hub.disconnectAgent(id) }
        }
        roster(dsl, workspace).single { it.user.id == id }
    }

    suspend fun save(p: Principal, workspace: Long, id: Long?, requested: AgentSpec): WorkspaceAgent {
        val saved = try { db.tx { dsl ->
            admin(dsl, p, workspace, true)
            if (agentsDisabled(dsl)) throw forbidden("agents disabled")
            val agent = id?.let { dsl.selectFrom(A).where(A.USER_ID.eq(it), A.WORKSPACE_ID.eq(workspace)).forUpdate().fetchOne() ?: throw notFound("agent not found") }
            if (agent?.ownerId != null) throw forbidden("only the owner can edit a personal agent")
            val old = agent?.let { AgentSpec.parseFrom(it.spec) }
            // A departed recipient or archived channel must never prevent an emergency pause.
            val pauseOnly = requested.paused && old?.toBuilder()?.setPaused(true)?.build() == requested
            val spec = if (pauseOnly) requested else prepareAutomation(dsl, workspace, requested)
            validate(spec, paired(dsl, workspace, spec.runnerId), id, old)
            if (!pauseOnly && spec.channelIdsCount != dsl.fetchCount(C, C.WORKSPACE_ID.eq(workspace), C.ID.`in`(spec.channelIdsList),
                    C.KIND.eq(Conversation.Kind.CHANNEL_VALUE.toShort()), C.E2EE.isFalse, C.ARCHIVED.isFalse)) throw invalid("choose active public plaintext channels in this workspace")
            val uid = if (id == null) {
                requireSeat(dsl, workspace)
                create(dsl, workspace, spec, null)
            } else {
                check(agent != null && old != null)
                if (old.handle != spec.handle) throw invalid("agent handle cannot change")
                if (old.runnerId != spec.runnerId) touch(dsl, old.runnerId)
                dsl.update(USERS).set(USERS.DISPLAY_NAME, spec.displayName.ifBlank { spec.handle }).where(USERS.ID.eq(id)).execute()
                agent.runnerId = spec.runnerId
                agent.spec = spec.toByteArray()
                agent.revision += 1L
                agent.store()
                val dm = C.KIND.eq(Conversation.Kind.DM_VALUE.toShort())
                val allowed = if (spec.allChannels) dm.not() else C.ID.`in`(spec.channelIdsList)
                val permitted = C.E2EE.isFalse.and(if (spec.allowDms) allowed.or(dm) else allowed)
                dsl.deleteFrom(MEMBERS).where(MEMBERS.USER_ID.eq(id), MEMBERS.CONVERSATION_ID.`in`(
                    dsl.select(C.ID).from(C).where(C.WORKSPACE_ID.eq(workspace), permitted.not()))).execute()
                afterCommit { hub.disconnectAgent(id) }
                id
            }
            if (!spec.paused) for (channel in spec.automaticChannels().sorted()) {
                val row = dsl.selectFrom(C).where(C.ID.eq(channel), C.WORKSPACE_ID.eq(workspace), C.ARCHIVED.isFalse,
                    C.KIND.eq(Conversation.Kind.CHANNEL_VALUE.toShort()), C.E2EE.isFalse).forUpdate().fetchOne()
                    ?: throw invalid("choose active public plaintext channels in this workspace")
                conversations.joinInTransaction(dsl, row, p.userId, p.deviceId, uid)
            }
            touch(dsl, spec.runnerId)
            roster(dsl, workspace).single { it.user.id == uid }
        } } catch (e: DataAccessException) {
            if (e.isUniqueViolation()) throw invalid("handle is taken")
            throw e
        }
        announceJoined(db, hub, workspace, saved.user.id)
        return saved
    }

    private fun requireSeat(dsl: DSLContext, workspace: Long) {
        if (dsl.fetchCount(A, A.WORKSPACE_ID.eq(workspace), A.OWNER_ID.isNull) + dsl.fetchCount(G, G.WORKSPACE_ID.eq(workspace)) >= 10)
            throw rateLimited()
    }

    private fun assistant(dsl: DSLContext, workspace: Long): Long {
        fun existing() = dsl.select(W.USER_ID).from(W).where(W.WORKSPACE_ID.eq(workspace)).fetchOne(W.USER_ID)
        existing()?.let { return it }
        lockWorkspace(dsl, workspace)
        existing()?.let { return it }
        val (user, device) = identity(dsl, workspace, AppService.botHandle("workspace"), I18n.t(I18n.defaultLocale, "Workspace agent"))
        dsl.insertInto(W, W.WORKSPACE_ID, W.USER_ID, W.DEVICE_ID).values(workspace, user, device).execute()
        return user
    }

    private fun identity(dsl: DSLContext, workspace: Long, handle: String, name: String): Pair<Long, Long> {
        val user = dsl.insertInto(USERS).set(USERS.HANDLE, handle).set(USERS.DISPLAY_NAME, name.ifBlank { handle })
            .set(USERS.IS_BOT, true).set(USERS.IS_AGENT, true).set(USERS.CREATED_AT, now()).returningResult(USERS.ID).fetchSingle().value1()
        joinWorkspace(dsl, workspace, user, emptySet())
        val device = dsl.insertInto(DEVICES).set(DEVICES.USER_ID, user).set(DEVICES.NAME, "agent").set(DEVICES.CREATED_AT, now())
            .returningResult(DEVICES.ID).fetchSingle().value1()
        return user to device
    }

    private fun create(dsl: DSLContext, workspace: Long, spec: AgentSpec, owner: Long?): Long {
        val (user, device) = identity(dsl, workspace, spec.handle, spec.displayName)
        dsl.insertInto(A).set(A.USER_ID, user).set(A.DEVICE_ID, device).set(A.WORKSPACE_ID, workspace)
            .set(A.OWNER_ID, owner).set(A.RUNNER_ID, spec.runnerId).set(A.SPEC, spec.toByteArray()).execute()
        if (owner != null && !spec.paused) {
            dsl.insertInto(ACT, ACT.AGENT_ID, ACT.KIND, ACT.TARGET_ID, ACT.SLOT, ACT.CLAIMED_AT, ACT.REVISION)
                .values(user, PERSONAL_START, owner, 0L, now(), 1L).execute()
        }
        return user
    }

    suspend fun delete(p: Principal, workspace: Long, id: Long) = db.tx { dsl ->
        admin(dsl, p, workspace, true)
        val agent = dsl.selectFrom(A).where(A.USER_ID.eq(id), A.WORKSPACE_ID.eq(workspace)).forUpdate().fetchOne() ?: throw notFound("agent not found")
        removeAgent(dsl, hub, agent)
        if (agent.ownerId != null) dsl.deleteFrom(G).where(G.WORKSPACE_ID.eq(workspace), G.OWNER_ID.eq(agent.ownerId)).execute()
    }

    suspend fun grant(p: Principal, workspace: Long, request: PersonalAgentGrant) = db.tx { dsl ->
        admin(dsl, p, workspace, true)
        if (agentsDisabled(dsl)) throw forbidden("agents disabled")
        val runner = paired(dsl, workspace, request.runnerId)
        if (runner.toolCatalog?.let { RunnerTools.parseFrom(it).personalAgents } != true) throw invalid("update the runner first")
        val owner = dsl.select(USERS.ID).from(USERS).join(WORKSPACE_MEMBERS).on(WORKSPACE_MEMBERS.USER_ID.eq(USERS.ID))
            .where(WORKSPACE_MEMBERS.WORKSPACE_ID.eq(workspace), USERS.HANDLE.eq(request.handle), USERS.IS_BOT.isFalse,
                USERS.SUSPENDED_AT.isNull, USERS.DELETED_AT.isNull).forShare().fetchOne(USERS.ID) ?: throw invalid("choose an active human workspace member")
        validate(AgentSpec.newBuilder().setHandle("personal").setModel(request.model).setModelUrl(request.modelUrl).build(), runner, null, null)
        requireSeat(dsl, workspace)
        if (dsl.insertInto(G, G.WORKSPACE_ID, G.OWNER_ID, G.RUNNER_ID, G.MODEL, G.MODEL_URL)
                .values(workspace, owner, request.runnerId, request.model, request.modelUrl).onConflictDoNothing().execute() == 0)
            throw invalid("member already has a personal agent grant")
    }

    suspend fun expel(p: Principal, workspace: Long, owner: Long) = db.tx { dsl ->
        admin(dsl, p, workspace, true)
        if (!removePersonalGrant(dsl, hub, workspace, owner)) throw notFound("personal agent grant not found")
    }

    suspend fun deletePersonal(p: Principal, workspace: Long) = db.tx { dsl ->
        requireWorkspaceMember(dsl, workspace, p.userId)
        lockWorkspace(dsl, workspace)
        val agent = dsl.selectFrom(A).where(A.WORKSPACE_ID.eq(workspace), A.OWNER_ID.eq(p.userId)).forUpdate().fetchOne()
            ?: throw notFound("personal agent not found")
        removeAgent(dsl, hub, agent)
    }

    suspend fun personal(p: Principal, workspace: Long, update: PersonalAgent? = null): PersonalAgent {
        val result = db.tx { dsl ->
            requireWorkspaceMember(dsl, workspace, p.userId)
            if (p.user.isBot || agentsDisabled(dsl)) throw forbidden("personal agent unavailable")
            if (update != null) {
                if (!personalWrites.take(p.userId)) throw rateLimited()
                lockWorkspace(dsl, workspace)
            }
            val handle = dsl.select(USERS.HANDLE).from(USERS).where(USERS.ID.eq(p.userId), USERS.SUSPENDED_AT.isNull,
                USERS.DELETED_AT.isNull).forShare().fetchOne(USERS.HANDLE) ?: throw forbidden("account unavailable")
            val grant = dsl.selectFrom(G).where(G.WORKSPACE_ID.eq(workspace), G.OWNER_ID.eq(p.userId)).forUpdate().fetchOne()
                ?: throw forbidden("personal agent not approved")
            val agent = dsl.selectFrom(A).where(A.WORKSPACE_ID.eq(workspace), A.OWNER_ID.eq(p.userId)).forUpdate().fetchOne()
            val old = agent?.let { AgentSpec.parseFrom(it.spec) }
            val info = PersonalAgent.newBuilder().setModel(grant.model)
            if (update != null) {
                if (update.revision != (agent?.revision ?: 0L) || (agent != null && update.user.id != agent.userId)) throw invalid("agent changed; refresh and try again")
                val runner = paired(dsl, workspace, grant.runnerId)
                if (runner.toolCatalog?.let { RunnerTools.parseFrom(it).personalAgents } != true) throw invalid("update the runner first")
                val spec = personalSpec(update, old?.handle ?: AppService.botHandle("personal"), grant, handle, dsl)
                validate(spec, runner, agent?.userId, old)
                if (agent == null) create(dsl, workspace, spec, p.userId) else {
                    dsl.update(USERS).set(USERS.DISPLAY_NAME, spec.displayName).where(USERS.ID.eq(agent.userId)).execute()
                    agent.spec = spec.toByteArray()
                    agent.revision += 1L
                    agent.store()
                    afterCommit { hub.disconnectAgent(agent.userId) }
                }
                touch(dsl, grant.runnerId)
            } else if (agent == null) return@tx info.build()
            val row = dsl.select(USERS.asterisk(), A.SPEC, A.REVISION).from(A).join(USERS).on(USERS.ID.eq(A.USER_ID))
                .where(A.WORKSPACE_ID.eq(workspace), A.OWNER_ID.eq(p.userId)).fetchSingle()
            val spec = AgentSpec.parseFrom(row[A.SPEC])
            info.setRevision(row[A.REVISION]).setUser(row.into(USERS).toProto()).setDisplayName(spec.displayName)
                .setSystemPrompt(spec.systemPrompt).setPaused(spec.paused)
            spec.schedulesList.firstOrNull { !it.background }?.let { info.setSchedule(it.toBuilder().clearDmHandle().clearDmUserId()) }
            info.build()
        }
        if (update != null) announceJoined(db, hub, workspace, result.user.id)
        return result
    }
}
