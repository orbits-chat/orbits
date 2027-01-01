package me.startupme.orbits

import com.google.protobuf.ByteString
import io.ktor.websocket.CloseReason
import java.net.URI
import java.security.KeyFactory
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import me.startupme.orbits.db.Tables.AGENT_RUNNERS as R
import me.startupme.orbits.db.Tables.CONVERSATIONS as C
import me.startupme.orbits.db.Tables.DEVICES
import me.startupme.orbits.db.Tables.MEMBERS
import me.startupme.orbits.db.Tables.SERVER_POLICY
import me.startupme.orbits.db.Tables.USER_BLOCKS as B
import me.startupme.orbits.db.Tables.USERS
import me.startupme.orbits.db.Tables.WORKSPACES
import me.startupme.orbits.db.Tables.WORKSPACE_AGENTS as A
import me.startupme.orbits.db.Tables.WORKSPACE_MEMBERS
import me.startupme.orbits.db.tables.records.AgentRunnersRecord
import me.startupme.orbits.proto.v1.AgentRoster
import me.startupme.orbits.proto.v1.AgentRunner
import me.startupme.orbits.proto.v1.AgentSpec
import me.startupme.orbits.proto.v1.AgentToolAccess
import me.startupme.orbits.proto.v1.RunnerTools
import me.startupme.orbits.proto.v1.SyncAgentRunner
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.Members
import me.startupme.orbits.proto.v1.PairRunner
import me.startupme.orbits.proto.v1.RunnerCredential
import me.startupme.orbits.proto.v1.RunnerInvite
import me.startupme.orbits.proto.v1.WorkspaceAgent
import org.jooq.DSLContext
import org.jooq.exception.DataAccessException

internal fun agentsDisabled(dsl: DSLContext) = dsl.select(SERVER_POLICY.AGENTS_DISABLED).from(SERVER_POLICY).fetchSingle().value1()

internal fun AgentSpec.allows(id: Long, kind: Int, encrypted: Boolean) = !encrypted &&
    if (kind == Conversation.Kind.DM_VALUE) allowDms else allChannels || id in channelIdsList

/** Check inside the same transaction that adds the membership, including explicit invites and mentions. */
internal fun checkAgentAccess(dsl: DSLContext, ids: Collection<Long>, conversation: Long, kind: Int, encrypted: Boolean) {
    if (ids.isEmpty()) return
    for (spec in dsl.select(A.SPEC).from(A).where(A.USER_ID.`in`(ids)).orderBy(A.USER_ID).forUpdate().fetch(A.SPEC)) {
        if (!AgentSpec.parseFrom(spec).allows(conversation, kind, encrypted)) throw forbidden("agent not allowed in this conversation")
    }
}

internal fun Hub.disconnectAgent(id: Long) = kick(id, CloseReason(CloseReason.Codes.VIOLATED_POLICY, "agent configuration changed")) { true }

/** External execution only. No network client, provider credentials or model calls in the Orbits core. */
class AgentService(private val db: Db, private val hub: Hub, private val conversations: Conversations) {
    private val pairing = RateLimiter(30, 60_000)
    private val heartbeats = TokenBucket(1.0, 5.0)

    private fun admin(dsl: DSLContext, p: Principal, workspace: Long, write: Boolean = false) {
        if (p.user.isBot) throw forbidden("agent management requires a person")
        requireWorkspaceScope(dsl, workspace, p.userId, Scopes.WORKSPACE_ADMIN)
        if (write) dsl.select(WORKSPACES.ID).from(WORKSPACES).where(WORKSPACES.ID.eq(workspace)).forUpdate().fetchSingle()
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
            }.orderBy(A.USER_ID).fetch { row -> WorkspaceAgent.newBuilder().setUser(row.into(USERS).toProto())
                .setSpec(AgentSpec.parseFrom(row[A.SPEC])).setRevision(row[A.REVISION]).build() }

    suspend fun list(p: Principal, workspace: Long): AgentRoster = db.tx { dsl ->
        admin(dsl, p, workspace)
        val agents = roster(dsl, workspace)
        AgentRoster.newBuilder().setDisabled(agentsDisabled(dsl)).addAllAgents(agents)
            .addAllRunners(dsl.selectFrom(R).where(R.WORKSPACE_ID.eq(workspace)).orderBy(R.ID).fetch { it.toProto(agents) }).build()
    }

    /** Member directory only: never send runner settings, prompts or sealed keys to a chat client. */
    suspend fun chats(p: Principal, workspace: Long): Members = db.tx { dsl ->
        requireWorkspaceMember(dsl, workspace, p.userId)
        if (agentsDisabled(dsl)) return@tx Members.getDefaultInstance()
        val ids = dsl.select(A.USER_ID, A.SPEC).from(A).where(A.WORKSPACE_ID.eq(workspace), A.RUNNER_ID.isNotNull)
            .andNotExists(dsl.selectOne().from(B).where(B.BLOCKER_ID.eq(p.userId).and(B.BLOCKED_ID.eq(A.USER_ID))
                .or(B.BLOCKED_ID.eq(p.userId).and(B.BLOCKER_ID.eq(A.USER_ID)))))
            .fetch().mapNotNull { row ->
                val spec = AgentSpec.parseFrom(row[A.SPEC])
                row[A.USER_ID].takeIf { spec.allowDms && !spec.paused }
            }
        if (ids.isEmpty()) return@tx Members.getDefaultInstance()
        val active = USERS.ID.`in`(ids).and(USERS.IS_AGENT.isTrue).and(USERS.SUSPENDED_AT.isNull).and(USERS.DELETED_AT.isNull)
        Members.newBuilder().addAllMembers(memberRows(dsl, workspace, false, active, 0L, ids.size)).build()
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
        if (request.revision == runner.revision && request.hasCatalog() == (runner.toolCatalog != null)) result.unchanged = true
        else result.addAllAgents(roster(dsl, runner.workspaceId, runner.id).filterNot {
            // A downgraded runner would silently ignore the deny list.
            it.spec.paused || (!request.hasCatalog() && it.spec.disabledToolsCount > 0)
        })
        result.build()
    }

    suspend fun authenticate(token: String, agent: Long, revision: Long): Principal? = db.tx { dsl ->
        val row = dsl.select(USERS.asterisk(), A.DEVICE_ID, A.SPEC, A.WORKSPACE_ID).from(A).join(USERS).on(USERS.ID.eq(A.USER_ID))
            .join(R).on(R.ID.eq(A.RUNNER_ID)).where(A.USER_ID.eq(agent), A.REVISION.eq(revision), USERS.SUSPENDED_AT.isNull,
                USERS.DELETED_AT.isNull, R.TOKEN_HASH.eq(Tokens.hash(token))).fetchOne() ?: return@tx null
        if (agentsDisabled(dsl) || AgentSpec.parseFrom(row[A.SPEC]).paused) return@tx null
        Principal(row.into(USERS).toProto(), row[A.DEVICE_ID], row[A.WORKSPACE_ID], revision)
    }

    suspend fun revoke(p: Principal, workspace: Long, id: Long) = db.tx { dsl ->
        admin(dsl, p, workspace, true)
        val runner = dsl.selectFrom(R).where(R.ID.eq(id), R.WORKSPACE_ID.eq(workspace)).forUpdate().fetchOne() ?: throw notFound("runner not found")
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
            val old = agent?.let { AgentSpec.parseFrom(it.spec) }
            // A departed recipient or archived channel must never prevent an emergency pause.
            val pauseOnly = requested.paused && old?.toBuilder()?.setPaused(true)?.build() == requested
            val spec = if (pauseOnly) requested else prepareAutomation(dsl, workspace, requested)
            validate(spec, paired(dsl, workspace, spec.runnerId), id, old)
            if (!pauseOnly && spec.channelIdsCount != dsl.fetchCount(C, C.WORKSPACE_ID.eq(workspace), C.ID.`in`(spec.channelIdsList),
                    C.KIND.eq(Conversation.Kind.CHANNEL_VALUE.toShort()), C.E2EE.isFalse, C.ARCHIVED.isFalse)) throw invalid("choose active public plaintext channels in this workspace")
            val uid = if (id == null) {
                if (dsl.fetchCount(A, A.WORKSPACE_ID.eq(workspace)) >= 10) throw rateLimited()
                val user = dsl.insertInto(USERS).set(USERS.HANDLE, spec.handle).set(USERS.DISPLAY_NAME, spec.displayName.ifBlank { spec.handle })
                    .set(USERS.IS_BOT, true).set(USERS.IS_AGENT, true).set(USERS.CREATED_AT, now()).returningResult(USERS.ID).fetchSingle().value1()
                joinWorkspace(dsl, workspace, user, emptySet())
                val device = dsl.insertInto(DEVICES).set(DEVICES.USER_ID, user).set(DEVICES.NAME, "agent").set(DEVICES.CREATED_AT, now())
                    .returningResult(DEVICES.ID).fetchSingle().value1()
                dsl.insertInto(A).set(A.USER_ID, user).set(A.DEVICE_ID, device).set(A.WORKSPACE_ID, workspace)
                    .set(A.RUNNER_ID, spec.runnerId).set(A.SPEC, spec.toByteArray()).execute()
                user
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

    private fun touch(dsl: DSLContext, runner: Long) {
        dsl.update(R).set(R.REVISION, R.REVISION.plus(1L)).where(R.ID.eq(runner)).execute()
    }

    suspend fun delete(p: Principal, workspace: Long, id: Long) {
        val audience = db.tx { dsl ->
            admin(dsl, p, workspace, true)
            val agent = dsl.selectFrom(A).where(A.USER_ID.eq(id), A.WORKSPACE_ID.eq(workspace)).forUpdate().fetchOne() ?: throw notFound("agent not found")
            agent.runnerId?.let { touch(dsl, it) }
            agent.delete()
            dsl.deleteFrom(MEMBERS).where(MEMBERS.USER_ID.eq(id)).execute()
            dsl.deleteFrom(WORKSPACE_MEMBERS).where(WORKSPACE_MEMBERS.USER_ID.eq(id), WORKSPACE_MEMBERS.WORKSPACE_ID.eq(workspace)).execute()
            workspaceAudience(dsl, workspace)
        }
        hub.disconnectAgent(id)
        announceLeft(hub, audience, workspace, id)
    }
}
