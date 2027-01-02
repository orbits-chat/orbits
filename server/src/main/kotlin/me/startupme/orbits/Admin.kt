package me.startupme.orbits

import io.ktor.websocket.CloseReason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.startupme.orbits.db.Tables.APPS
import me.startupme.orbits.db.Tables.BOTS
import me.startupme.orbits.db.Tables.CONVERSATIONS
import me.startupme.orbits.db.Tables.DEVICES
import me.startupme.orbits.db.Tables.EMAIL_TOKENS
import me.startupme.orbits.db.Tables.EVENTS
import me.startupme.orbits.db.Tables.KEY_PACKAGES
import me.startupme.orbits.db.Tables.MEMBERS
import me.startupme.orbits.db.Tables.MLS_WELCOMES
import me.startupme.orbits.db.Tables.NOTIFICATION_LEVELS
import me.startupme.orbits.db.Tables.NOTIFICATION_SETTINGS
import me.startupme.orbits.db.Tables.PUSH_REGISTRATIONS
import me.startupme.orbits.db.Tables.SERVER_GRANTS
import me.startupme.orbits.db.Tables.SESSIONS
import me.startupme.orbits.db.Tables.UPLOADS
import me.startupme.orbits.db.Tables.USERS
import me.startupme.orbits.db.Tables.WORKSPACES
import me.startupme.orbits.db.Tables.WORKSPACE_MEMBERS
import me.startupme.orbits.proto.v1.AdminUser
import me.startupme.orbits.proto.v1.AdminUsers
import me.startupme.orbits.proto.v1.AdminWorkspace
import me.startupme.orbits.proto.v1.AdminWorkspaces
import me.startupme.orbits.proto.v1.DeleteAccount
import me.startupme.orbits.proto.v1.Membership
import me.startupme.orbits.proto.v1.ServerStats
import me.startupme.orbits.proto.v1.SetSuspension
import org.jooq.DSLContext
import org.jooq.impl.DSL

/** Deleting accounts, by their owner or a server admin (admin.proto DeleteAccount). */
class AccountService(private val db: Db, private val hub: Hub, private val timeline: Timeline, private val apps: AppService, private val uploads: UploadService) {

    suspend fun deleteSelf(p: Principal, r: DeleteAccount) {
        val stored = db.tx { it.select(USERS.PASSWORD_HASH).from(USERS).where(USERS.ID.eq(p.userId)).fetchOne(USERS.PASSWORD_HASH) }
            ?: throw invalid("this account has no password; ask an admin")
        if (!withContext(Dispatchers.Default) { Passwords.verify(r.password, stored) }) throw forbidden("password is wrong")
        delete(p.userId, p)
    }

    /**
     * Messages stay (the sender becomes "Deleted user"); identity, credentials, keys, memberships and owned apps go.
     * Conversations get a Membership event so their history shows the departure.
     */
    suspend fun delete(userId: Long, actor: Principal) {
        db.tx { dsl ->
            val user = dsl.selectFrom(USERS).where(USERS.ID.eq(userId), USERS.DELETED_AT.isNull).fetchOne() ?: throw notFound("user not found")
            if (user.isAgent) throw invalid("delete agents from the Agents tab")
            if (Scopes.SERVER_ADMIN in serverScopes(dsl, user.id) && serverAdmins(dsl) <= 1) throw invalid("the last server admin cannot be deleted")
            val sole = soleAdminOf(dsl, user.id)
            if (sole.isNotEmpty()) {
                val names = dsl.select(WORKSPACES.NAME).from(WORKSPACES).where(WORKSPACES.ID.`in`(sole)).fetch(WORKSPACES.NAME)
                throw invalid("the account is the last admin of ${names.joinToString()}: make someone else workspace:admin there first")
            }
        }
        erase(userId, actor)
    }

    /** After a restore. The checks passed the first time, but roles handed over since the backup are gone. */
    suspend fun eraseAgain(userId: Long) {
        val user = db.tx { it.selectFrom(USERS).where(USERS.ID.eq(userId), USERS.DELETED_AT.isNull).fetchOne()?.toProto() } ?: return
        erase(userId, Principal(user, 0))
    }

    private suspend fun erase(userId: Long, actor: Principal) {
        val conversations = db.tx { dsl ->
            dsl.select(MEMBERS.CONVERSATION_ID).from(MEMBERS).where(MEMBERS.USER_ID.eq(userId)).fetch(MEMBERS.CONVERSATION_ID)
        }
        val change = if (actor.userId == userId) Membership.Change.LEFT else Membership.Change.REMOVED
        for (conversation in conversations) {
            runCatching {
                timeline.membership(actor, conversation, change, userId, actorMustBeMember = false, after = { dsl, c ->
                    dsl.deleteFrom(MEMBERS).where(MEMBERS.CONVERSATION_ID.eq(c.id), MEMBERS.USER_ID.eq(userId)).execute()
                })
            }.onFailure {
                // e.g. an archived conversation refuses events: leave it without one
                db.tx { dsl -> dsl.deleteFrom(MEMBERS).where(MEMBERS.CONVERSATION_ID.eq(conversation), MEMBERS.USER_ID.eq(userId)).execute() }
            }
        }
        db.tx { dsl -> dsl.select(APPS.ID).from(APPS).where(APPS.OWNER_ID.eq(userId)).fetch(APPS.ID) }.forEach { apps.deleteAsOwner(userId, it) }

        val (left, avatarKeys) = db.tx { dsl ->
            val workspaces = dsl.select(WORKSPACE_MEMBERS.WORKSPACE_ID).from(WORKSPACE_MEMBERS)
                .where(WORKSPACE_MEMBERS.USER_ID.eq(userId)).forUpdate().fetch(WORKSPACE_MEMBERS.WORKSPACE_ID)
            val audiences = workspaces.associateWith { workspaceAudience(dsl, it) }
            val devices = dsl.select(DEVICES.ID).from(DEVICES).where(DEVICES.USER_ID.eq(userId))
            endSessions(dsl, SESSIONS.USER_ID.eq(userId)) // no publish: the user already left every conversation above
            dsl.deleteFrom(PUSH_REGISTRATIONS).where(PUSH_REGISTRATIONS.USER_ID.eq(userId)).execute()
            dsl.deleteFrom(KEY_PACKAGES).where(KEY_PACKAGES.DEVICE_ID.`in`(devices)).execute()
            dsl.deleteFrom(MLS_WELCOMES).where(MLS_WELCOMES.DEVICE_ID.`in`(devices)).execute()
            dsl.deleteFrom(EMAIL_TOKENS).where(EMAIL_TOKENS.USER_ID.eq(userId)).execute()
            dsl.execute("delete from workspace_email_codes where user_id = ?", userId)
            dsl.deleteFrom(NOTIFICATION_SETTINGS).where(NOTIFICATION_SETTINGS.USER_ID.eq(userId)).execute()
            dsl.deleteFrom(NOTIFICATION_LEVELS).where(NOTIFICATION_LEVELS.USER_ID.eq(userId)).execute()
            dsl.deleteFrom(SERVER_GRANTS).where(SERVER_GRANTS.USER_ID.eq(userId)).execute()
            for (workspace in workspaces) removePersonalGrant(dsl, hub, workspace, userId)
            dsl.deleteFrom(WORKSPACE_MEMBERS).where(WORKSPACE_MEMBERS.USER_ID.eq(userId)).execute() // profiles and grants cascade
            val keys = dsl.deleteFrom(UPLOADS).where(UPLOADS.OWNER_ID.eq(userId), UPLOADS.CONVERSATION_ID.isNull).returning(UPLOADS.OBJECT_KEY).fetch(UPLOADS.OBJECT_KEY)
            dsl.update(USERS)
                .set(USERS.HANDLE, "deleted-$userId").set(USERS.EMAIL, null as String?).set(USERS.EMAIL_VERIFIED, false)
                .set(USERS.SIGNUP_AGREEMENT, null as String?).set(USERS.EXTERNAL_ANSWERS, null as String?)
                .set(USERS.DISPLAY_NAME, "Deleted user").set(USERS.PASSWORD_HASH, null as String?).set(USERS.DELETED_AT, now())
                .where(USERS.ID.eq(userId)).execute()
            Erased.ACCOUNT.log(dsl, userId)
            audiences to keys
        }
        uploads.deleteObjects(avatarKeys)
        left.forEach { (workspace, audience) -> announceLeft(hub, audience, workspace, userId) }
        hub.kick(userId, CloseReason(CloseReason.Codes.VIOLATED_POLICY, "account deleted")) { true }
    }
}

fun serverAdmins(dsl: DSLContext): Int =
    dsl.fetchCount(SERVER_GRANTS.join(USERS).on(USERS.ID.eq(SERVER_GRANTS.USER_ID)), SERVER_GRANTS.SCOPE.eq(Scopes.SERVER_ADMIN), USERS.DELETED_AT.isNull)

/** Server administration (admin.proto), server:admin only. */
class AdminService(private val db: Db, private val hub: Hub, private val accounts: AccountService, private val apps: AppService) {

    suspend fun apps(p: Principal, query: String, afterId: Long, limit: Int) = db.tx { dsl -> requireServerAdmin(dsl, p.userId) }.let { apps.adminList(query, afterId, limit) }

    suspend fun setAppSuspension(p: Principal, appId: Long, r: SetSuspension): me.startupme.orbits.proto.v1.AdminApp {
        db.tx { dsl -> requireServerAdmin(dsl, p.userId) }
        apps.setSuspended(appId, r.suspended)
        return apps.adminList("", appId - 1, 1).appsList.single()
    }

    suspend fun deleteApp(p: Principal, appId: Long) {
        db.tx { dsl -> requireServerAdmin(dsl, p.userId) }
        apps.adminDelete(appId)
    }


    suspend fun users(p: Principal, query: String, afterId: Long, limit: Int): AdminUsers = db.tx { dsl ->
        requireServerAdmin(dsl, p.userId)
        val n = if (limit <= 0) 100 else minOf(limit, 500)
        val q = query.trim().lowercase().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        val match = if (q.isEmpty()) DSL.noCondition()
            else DSL.or(USERS.HANDLE.lower().like("$q%", '\\'), USERS.EMAIL.lower().like("$q%", '\\'), USERS.DISPLAY_NAME.lower().like("%$q%", '\\'))
        val rows = dsl.selectFrom(USERS).where(USERS.DELETED_AT.isNull, USERS.ID.gt(afterId), match).orderBy(USERS.ID).limit(n + 1).fetch()
        val ids = rows.take(n).map { it.id }
        val scopes = dsl.select(SERVER_GRANTS.USER_ID, SERVER_GRANTS.SCOPE).from(SERVER_GRANTS).where(SERVER_GRANTS.USER_ID.`in`(ids)).fetchGroups(SERVER_GRANTS.USER_ID, SERVER_GRANTS.SCOPE)
        val workspaces = dsl.select(WORKSPACE_MEMBERS.USER_ID, DSL.count()).from(WORKSPACE_MEMBERS).where(WORKSPACE_MEMBERS.USER_ID.`in`(ids))
            .groupBy(WORKSPACE_MEMBERS.USER_ID).fetchMap(WORKSPACE_MEMBERS.USER_ID, DSL.count())
        val seen = dsl.select(SESSIONS.USER_ID, DSL.max(SESSIONS.LAST_USED_AT)).from(SESSIONS).where(SESSIONS.USER_ID.`in`(ids))
            .groupBy(SESSIONS.USER_ID).fetchMap(SESSIONS.USER_ID, DSL.max(SESSIONS.LAST_USED_AT))
        AdminUsers.newBuilder().addAllUsers(rows.take(n).map { u ->
            AdminUser.newBuilder().setUser(u.toProto()).setEmail(u.email ?: "").setEmailVerified(u.emailVerified)
                .addAllScopes(scopes[u.id].orEmpty().sorted()).setCreatedAt(u.createdAt).setSuspendedAt(u.suspendedAt ?: 0)
                .setWorkspaceCount(workspaces[u.id] ?: 0).setLastSeenAt(seen[u.id] ?: 0).build()
        }).setNextAfterId(if (rows.size > n) ids.last() else 0).build()
    }

    /** Suspending signs the user out everywhere; they cannot sign in until unsuspended. */
    suspend fun setSuspension(p: Principal, userId: Long, r: SetSuspension): AdminUser {
        if (userId == p.userId) throw invalid("you cannot suspend yourself")
        val ended = db.tx { dsl ->
            requireServerAdmin(dsl, p.userId)
            val updated = dsl.update(USERS).set(USERS.SUSPENDED_AT, if (r.suspended) now() else null)
                .where(USERS.ID.eq(userId), USERS.DELETED_AT.isNull).execute()
            if (updated == 0) throw notFound("user not found")
            val runners = me.startupme.orbits.db.Tables.AGENT_RUNNERS
            val agents = me.startupme.orbits.db.Tables.WORKSPACE_AGENTS
            dsl.update(runners).set(runners.REVISION, runners.REVISION.plus(1L))
                .where(runners.ID.`in`(dsl.select(agents.RUNNER_ID).from(agents).where(agents.USER_ID.eq(userId)))).execute()
            if (r.suspended) {
                for (agent in dsl.selectFrom(agents).where(agents.OWNER_ID.eq(userId)).forUpdate().fetch()) {
                    agent.spec = me.startupme.orbits.proto.v1.AgentSpec.parseFrom(agent.spec).toBuilder().setPaused(true).build().toByteArray()
                    agent.revision += 1L
                    agent.store()
                    dsl.update(runners).set(runners.REVISION, runners.REVISION.plus(1L)).where(runners.ID.eq(agent.runnerId)).execute()
                    afterCommit { hub.disconnectAgent(agent.userId) }
                }
                dsl.deleteFrom(PUSH_REGISTRATIONS).where(PUSH_REGISTRATIONS.USER_ID.eq(userId)).execute()
                endSessions(dsl, SESSIONS.USER_ID.eq(userId))
            } else AfterCommit(emptyList())
        }
        if (r.suspended) hub.kick(userId, CloseReason(CloseReason.Codes.VIOLATED_POLICY, "account suspended")) { true }
        ended.publish(hub)
        return users(p, "", userId - 1, 1).usersList.single()
    }

    suspend fun deleteUser(p: Principal, userId: Long) {
        if (userId == p.userId) throw invalid("delete your own account with DELETE /v1/me")
        db.tx { dsl -> requireServerAdmin(dsl, p.userId) }
        accounts.delete(userId, p)
    }

    suspend fun workspaces(p: Principal, afterId: Long, limit: Int): AdminWorkspaces = db.tx { dsl ->
        requireServerAdmin(dsl, p.userId)
        val n = if (limit <= 0) 100 else minOf(limit, 500)
        val rows = dsl.selectFrom(WORKSPACES).where(WORKSPACES.ID.gt(afterId)).orderBy(WORKSPACES.ID).limit(n + 1).fetch()
        val ids = rows.take(n).map { it.id }
        val members = dsl.select(WORKSPACE_MEMBERS.WORKSPACE_ID, DSL.count()).from(WORKSPACE_MEMBERS).where(WORKSPACE_MEMBERS.WORKSPACE_ID.`in`(ids))
            .groupBy(WORKSPACE_MEMBERS.WORKSPACE_ID).fetchMap(WORKSPACE_MEMBERS.WORKSPACE_ID, DSL.count())
        val conversations = dsl.select(CONVERSATIONS.WORKSPACE_ID, DSL.count()).from(CONVERSATIONS).where(CONVERSATIONS.WORKSPACE_ID.`in`(ids))
            .groupBy(CONVERSATIONS.WORKSPACE_ID).fetchMap(CONVERSATIONS.WORKSPACE_ID, DSL.count())
        AdminWorkspaces.newBuilder().addAllWorkspaces(rows.take(n).map { w ->
            AdminWorkspace.newBuilder().setId(w.id).setName(w.name).setMemberCount(members[w.id] ?: 0)
                .setConversationCount(conversations[w.id] ?: 0).setCreatedBy(w.createdBy).setCreatedAt(w.createdAt).setListed(w.listed).setOpenJoin(w.openJoin).build()
        }).setNextAfterId(if (rows.size > n) ids.last() else 0).build()
    }

    suspend fun stats(p: Principal): ServerStats = db.tx { dsl ->
        requireServerAdmin(dsl, p.userId)
        ServerStats.newBuilder()
            .setUsers(dsl.fetchCount(USERS, USERS.DELETED_AT.isNull, USERS.IS_BOT.isFalse))
            .setBots(dsl.fetchCount(BOTS))
            .setSuspended(dsl.fetchCount(USERS, USERS.SUSPENDED_AT.isNotNull, USERS.DELETED_AT.isNull))
            .setWorkspaces(dsl.fetchCount(WORKSPACES))
            .setConversations(dsl.fetchCount(CONVERSATIONS))
            .setEvents(dsl.fetchCount(EVENTS).toLong())
            .setConnections(hub.connectionCount())
            .setUploadBytes(dsl.select(DSL.coalesce(DSL.sum(UPLOADS.SIZE), java.math.BigDecimal.ZERO)).from(UPLOADS).fetchOne(0, Long::class.java) ?: 0)
            .setPushRegistrations(dsl.fetchCount(PUSH_REGISTRATIONS))
            .setVersion(VERSION)
            .build()
    }
}
