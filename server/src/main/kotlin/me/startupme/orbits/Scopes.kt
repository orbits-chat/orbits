package me.startupme.orbits

import me.startupme.orbits.db.Tables.SERVER_GRANTS
import me.startupme.orbits.db.Tables.WORKSPACES
import me.startupme.orbits.db.Tables.WORKSPACE_GRANTS
import me.startupme.orbits.db.Tables.WORKSPACE_MEMBERS
import org.jooq.DSLContext
import org.jooq.impl.DSL

/** Scope vocabulary and the only place scopes are checked (D10). */
object Scopes {
    const val SERVER_ADMIN = "server:admin"

    const val WORKSPACE_ADMIN = "workspace:admin"
    const val MEMBERS_INVITE = "members:invite"
    const val MEMBERS_REMOVE = "members:remove"
    const val CHANNELS_CREATE = "channels:create"
    const val CHANNELS_MANAGE = "channels:manage"
    const val MESSAGES_MODERATE = "messages:moderate"

    val SERVER = setOf(SERVER_ADMIN)
    val WORKSPACE = setOf(WORKSPACE_ADMIN, MEMBERS_INVITE, MEMBERS_REMOVE, CHANNELS_CREATE, CHANNELS_MANAGE, MESSAGES_MODERATE)

    val MEMBER_PRESET = setOf(CHANNELS_CREATE)
    val ADMIN_PRESET = WORKSPACE
}

enum class ModeratorDeletion {
    OFF, WORKSPACE, ON;

    fun allows(workspaceEnabled: Boolean) = this == ON || (this == WORKSPACE && workspaceEnabled)
}

fun serverScopes(dsl: DSLContext, userId: Long): Set<String> =
    dsl.select(SERVER_GRANTS.SCOPE).from(SERVER_GRANTS).where(SERVER_GRANTS.USER_ID.eq(userId)).fetchSet(SERVER_GRANTS.SCOPE)

fun isServerAdmin(dsl: DSLContext, userId: Long) = Scopes.SERVER_ADMIN in serverScopes(dsl, userId)

fun requireServerAdmin(dsl: DSLContext, userId: Long) {
    if (!isServerAdmin(dsl, userId)) throw forbidden("missing scope ${Scopes.SERVER_ADMIN}")
}

/** The user's workspace scopes, or null if not a member. */
fun workspaceScopes(dsl: DSLContext, workspaceId: Long, userId: Long): Set<String>? {
    val member = dsl.fetchExists(WORKSPACE_MEMBERS,
        WORKSPACE_MEMBERS.WORKSPACE_ID.eq(workspaceId), WORKSPACE_MEMBERS.USER_ID.eq(userId))
    if (!member) return null
    return dsl.select(WORKSPACE_GRANTS.SCOPE).from(WORKSPACE_GRANTS)
        .where(WORKSPACE_GRANTS.WORKSPACE_ID.eq(workspaceId), WORKSPACE_GRANTS.USER_ID.eq(userId))
        .fetchSet(WORKSPACE_GRANTS.SCOPE)
}

fun requireWorkspaceMember(dsl: DSLContext, workspaceId: Long, userId: Long): Set<String> =
    workspaceScopes(dsl, workspaceId, userId) ?: throw notFound("workspace not found")

/** Members read their workspace; server admins read every workspace (the admin console). */
fun requireWorkspaceReader(dsl: DSLContext, workspaceId: Long, userId: Long) {
    if (workspaceScopes(dsl, workspaceId, userId) != null) return
    if (isServerAdmin(dsl, userId) && dsl.fetchExists(WORKSPACES, WORKSPACES.ID.eq(workspaceId))) return
    throw notFound("workspace not found")
}

/** Passes if the user holds [scope], holds workspace:admin there, or is server:admin. */
fun requireWorkspaceScope(dsl: DSLContext, workspaceId: Long, userId: Long, scope: String) {
    if (isServerAdmin(dsl, userId)) {
        if (!dsl.fetchExists(WORKSPACES, WORKSPACES.ID.eq(workspaceId))) throw notFound("workspace not found")
        return
    }
    val granted = requireWorkspaceMember(dsl, workspaceId, userId)
    if (scope !in granted && Scopes.WORKSPACE_ADMIN !in granted) throw forbidden("missing scope $scope")
}

fun isWorkspaceAdmin(dsl: DSLContext, workspaceId: Long, userId: Long) =
    isServerAdmin(dsl, userId) || workspaceScopes(dsl, workspaceId, userId)?.contains(Scopes.WORKSPACE_ADMIN) == true

/** Of [candidates], the users who share at least one workspace with [userId]. */
fun sharedWorkspaceUsers(dsl: DSLContext, userId: Long, candidates: Set<Long>): Set<Long> {
    if (candidates.isEmpty()) return emptySet()
    val mine = dsl.select(WORKSPACE_MEMBERS.WORKSPACE_ID).from(WORKSPACE_MEMBERS).where(WORKSPACE_MEMBERS.USER_ID.eq(userId))
    return dsl.selectDistinct(WORKSPACE_MEMBERS.USER_ID).from(WORKSPACE_MEMBERS)
        .where(WORKSPACE_MEMBERS.WORKSPACE_ID.`in`(mine), WORKSPACE_MEMBERS.USER_ID.`in`(candidates))
        .fetchSet(WORKSPACE_MEMBERS.USER_ID)
}

/** The installation bot [userId] belongs to an app a server admin suspended (admin.proto). */
fun suspendedAppBot(userId: org.jooq.Field<Long?>) = DSL.selectOne().from(me.startupme.orbits.db.Tables.INSTALLATIONS)
    .join(me.startupme.orbits.db.Tables.APPS).on(me.startupme.orbits.db.Tables.APPS.ID.eq(me.startupme.orbits.db.Tables.INSTALLATIONS.APP_ID))
    .where(me.startupme.orbits.db.Tables.INSTALLATIONS.BOT_USER_ID.eq(userId), me.startupme.orbits.db.Tables.APPS.SUSPENDED_AT.isNotNull)

/**
 * Workspaces where [userId] is the only person holding workspace:admin while other people remain: losing them there
 * would leave the workspace without anyone to run it (server admins aside).
 */
fun soleAdminOf(dsl: DSLContext, userId: Long, workspaceId: Long? = null): List<Long> {
    val admins = me.startupme.orbits.db.Tables.WORKSPACE_GRANTS
    val users = me.startupme.orbits.db.Tables.USERS
    val people = DSL.select(WORKSPACE_MEMBERS.USER_ID).from(WORKSPACE_MEMBERS).join(users).on(users.ID.eq(WORKSPACE_MEMBERS.USER_ID))
    return dsl.select(admins.WORKSPACE_ID).from(admins)
        .where(admins.USER_ID.eq(userId), admins.SCOPE.eq(Scopes.WORKSPACE_ADMIN),
            if (workspaceId != null) admins.WORKSPACE_ID.eq(workspaceId) else DSL.noCondition())
        .fetch(admins.WORKSPACE_ID)
        .filter { ws ->
            val others = dsl.fetchCount(people.where(WORKSPACE_MEMBERS.WORKSPACE_ID.eq(ws), WORKSPACE_MEMBERS.USER_ID.ne(userId), users.IS_BOT.isFalse))
            val otherAdmins = dsl.fetchCount(admins.join(users).on(users.ID.eq(admins.USER_ID)),
                admins.WORKSPACE_ID.eq(ws), admins.SCOPE.eq(Scopes.WORKSPACE_ADMIN), admins.USER_ID.ne(userId), users.IS_BOT.isFalse)
            others > 0 && otherAdmins == 0
        }
}

const val SOLE_ADMIN = "the last workspace admin cannot leave while others remain: make someone else workspace:admin first, or delete the workspace"
