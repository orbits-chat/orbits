package me.startupme.orbits

import me.startupme.orbits.db.Tables.AGENT_ACTIVITY
import me.startupme.orbits.db.Tables.MEMBERS
import me.startupme.orbits.db.Tables.SERVER_POLICY
import me.startupme.orbits.db.Tables.USER_BLOCKS
import me.startupme.orbits.db.Tables.USERS
import me.startupme.orbits.db.Tables.WORKSPACE_RECAPS as R
import me.startupme.orbits.db.tables.records.ConversationsRecord
import me.startupme.orbits.proto.v1.BlockedUsers
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.ServerPolicy
import org.jooq.DSLContext

class UserBlocks(private val db: Db, private val hub: Hub) {
    suspend fun policy(p: Principal, update: ServerPolicy? = null): ServerPolicy = db.tx { dsl ->
        requireServerAdmin(dsl, p.userId)
        if (update != null) {
            dsl.update(SERVER_POLICY).set(SERVER_POLICY.PUBLIC_SERVER, update.publicServer).apply {
                if (update.hasAgentsDisabled()) set(SERVER_POLICY.AGENTS_DISABLED, update.agentsDisabled)
                if (update.hasWorkspaceAgentEnabled()) {
                    val since = SERVER_POLICY.WORKSPACE_AGENT_SINCE
                    if (update.workspaceAgentEnabled) set(since, org.jooq.impl.DSL.`when`(since.eq(0L), now()).otherwise(since))
                    else set(since, 0L)
                }
            }.execute()
            if (update.hasWorkspaceAgentEnabled() && !update.workspaceAgentEnabled) {
                dsl.update(R).setNull(R.LLM_SUMMARY).where(R.LLM_SUMMARY.isNotNull).execute()
            }
            if (update.hasBlockedWords()) db.words.update(dsl, update.blockedWords)
            if (update.agentsDisabled) {
                dsl.deleteFrom(AGENT_ACTIVITY).where(AGENT_ACTIVITY.KIND.eq(PERSONAL_START)).execute()
                afterCommit { hub.disconnectAgents() }
            }
        }
        ServerPolicy.newBuilder().setPublicServer(isPublicServer(dsl)).setAgentsDisabled(agentsDisabled(dsl))
            .setWorkspaceAgentEnabled(serverAgentSince(dsl) > 0)
            .setBlockedWords(dsl.select(SERVER_POLICY.BLOCKED_WORDS).from(SERVER_POLICY).fetchSingle().value1()).build()
    }

    suspend fun list(p: Principal): BlockedUsers = db.tx { list(it, p.userId) }

    suspend fun update(p: Principal, userId: Long, block: Boolean): BlockedUsers = db.tx { dsl ->
        if (block) {
            if (!isPublicServer(dsl)) throw forbidden("new blocks are not enabled on this server")
            if (userId == p.userId) throw invalid("you cannot block yourself")
            if (sharedWorkspaceUsers(dsl, p.userId, setOf(userId)).isEmpty() ||
                !dsl.fetchExists(USERS, USERS.ID.eq(userId), USERS.DELETED_AT.isNull)) throw notFound("user not found")
            dsl.insertInto(USER_BLOCKS, USER_BLOCKS.BLOCKER_ID, USER_BLOCKS.BLOCKED_ID)
                .values(p.userId, userId).onConflictDoNothing().execute()
        } else {
            dsl.deleteFrom(USER_BLOCKS).where(USER_BLOCKS.BLOCKER_ID.eq(p.userId), USER_BLOCKS.BLOCKED_ID.eq(userId)).execute()
        }
        list(dsl, p.userId)
    }

    private fun list(dsl: DSLContext, userId: Long): BlockedUsers = BlockedUsers.newBuilder().addAllUsers(
        dsl.select(USERS.asterisk()).from(USER_BLOCKS).join(USERS).on(USERS.ID.eq(USER_BLOCKS.BLOCKED_ID))
            .where(USER_BLOCKS.BLOCKER_ID.eq(userId)).orderBy(USERS.ID).fetchInto(USERS).map { it.toProto() }
    ).build()
}

fun isPublicServer(dsl: DSLContext): Boolean = dsl.select(SERVER_POLICY.PUBLIC_SERVER).from(SERVER_POLICY).fetchSingle().value1()

fun blocks(dsl: DSLContext, viewer: Long, sender: Long): Boolean =
    dsl.fetchExists(USER_BLOCKS, USER_BLOCKS.BLOCKER_ID.eq(viewer), USER_BLOCKS.BLOCKED_ID.eq(sender))

internal fun blockedPair(userId: Long, otherId: org.jooq.Field<Long>): org.jooq.Condition {
    val a = USER_BLOCKS.BLOCKER_ID
    val b = USER_BLOCKS.BLOCKED_ID
    return a.eq(userId).and(b.eq(otherId)).or(a.eq(otherId).and(b.eq(userId)))
}

fun requireDmAllowed(dsl: DSLContext, userId: Long, otherId: Long) {
    if (dsl.fetchExists(USER_BLOCKS, blockedPair(userId, org.jooq.impl.DSL.`val`(otherId))))
        throw forbidden("direct messaging is unavailable")
}

fun requireDmAllowed(dsl: DSLContext, c: ConversationsRecord, userId: Long) {
    if (c.kind.toInt() != Conversation.Kind.DM_VALUE) return
    val blockedPeers = MEMBERS.join(USER_BLOCKS).on(blockedPair(userId, MEMBERS.USER_ID))
    if (dsl.fetchExists(blockedPeers, MEMBERS.CONVERSATION_ID.eq(c.id), MEMBERS.USER_ID.ne(userId)))
        throw forbidden("direct messaging is unavailable")
}
