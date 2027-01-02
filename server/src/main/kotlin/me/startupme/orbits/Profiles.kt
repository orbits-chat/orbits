package me.startupme.orbits

import me.startupme.orbits.db.Tables.SERVER_POLICY
import me.startupme.orbits.db.Tables.USERS
import me.startupme.orbits.db.Tables.WORKSPACE_GRANTS
import me.startupme.orbits.db.Tables.WORKSPACE_MEMBERS
import me.startupme.orbits.db.Tables.WORKSPACE_PROFILES
import me.startupme.orbits.proto.v1.Me
import me.startupme.orbits.proto.v1.Member
import me.startupme.orbits.proto.v1.Members
import me.startupme.orbits.proto.v1.Profile
import me.startupme.orbits.proto.v1.ProfileUpdated
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.UpdateMe
import me.startupme.orbits.proto.v1.UpdateProfile
import me.startupme.orbits.proto.v1.User
import me.startupme.orbits.proto.v1.WorkspaceMemberJoined
import me.startupme.orbits.proto.v1.WorkspaceMemberLeft
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.impl.DSL

/** Global names, per-workspace profiles (D10), member search for mentions, and user lookup. */
class Profiles(private val db: Db, private val hub: Hub, private val auth: Auth, private val uploads: UploadService) {

    suspend fun updateMe(p: Principal, r: UpdateMe): Me {
        if (r.hasDisplayName()) {
            val name = r.displayName.trim()
            if (name.isEmpty() || name.length > 64) throw invalid("display_name must be 1 to 64 characters")
            db.tx { dsl ->
                db.words.check(dsl, p.userId, name)
                dsl.update(USERS).set(USERS.DISPLAY_NAME, name).where(USERS.ID.eq(p.userId)).execute()
            }
        }
        if (r.hasLocale()) {
            val locale = if (r.locale.isEmpty()) null else I18n.supported(r.locale) ?: throw invalid("locale must be one of ${I18n.SUPPORTED}")
            db.tx { dsl -> dsl.update(USERS).set(USERS.LOCALE, locale).where(USERS.ID.eq(p.userId)).execute() }
        }
        if (r.hasExternalAnswersProvider()) db.tx { dsl ->
            val provider = r.externalAnswersProvider
            if (provider.isNotEmpty() && provider != answersProvider(dsl.select(SERVER_POLICY.LLM_BASE_URL).from(SERVER_POLICY).fetchSingle().value1()))
                throw invalid("the answer provider changed; refresh and try again")
            dsl.update(USERS).set(USERS.EXTERNAL_ANSWERS, provider).where(USERS.ID.eq(p.userId)).execute()
        }
        return auth.me(p)
    }

    /** Your profile in one workspace. Every member of that workspace is told. */
    suspend fun updateProfile(p: Principal, workspaceId: Long, r: UpdateProfile): Member {
        if (r.hasDisplayName() && r.displayName.trim().length > 64) throw invalid("display_name is too long")
        if (r.hasTitle() && r.title.trim().length > 100) throw invalid("title is too long")
        if (r.hasAvatarUploadId() && r.avatarUploadId != 0L) uploads.makeAvatar(p, r.avatarUploadId)
        val (member, everyone) = db.tx { dsl ->
            requireWorkspaceMember(dsl, workspaceId, p.userId)
            db.words.check(dsl, p.userId, r.displayName, r.title)
            val profile = dsl.selectFrom(WORKSPACE_PROFILES)
                .where(WORKSPACE_PROFILES.WORKSPACE_ID.eq(workspaceId), WORKSPACE_PROFILES.USER_ID.eq(p.userId)).fetchOne()
                ?: dsl.newRecord(WORKSPACE_PROFILES).apply { this.workspaceId = workspaceId; userId = p.userId; displayName = ""; title = "" }
            if (r.hasDisplayName()) profile.displayName = r.displayName.trim()
            if (r.hasTitle()) profile.title = r.title.trim()
            if (r.hasAvatarUploadId()) profile.avatarUploadId = r.avatarUploadId.takeIf { it != 0L }
            profile.updatedAt = now()
            profile.store()
            val everyone = dsl.select(WORKSPACE_MEMBERS.USER_ID).from(WORKSPACE_MEMBERS)
                .where(WORKSPACE_MEMBERS.WORKSPACE_ID.eq(workspaceId)).fetch(WORKSPACE_MEMBERS.USER_ID)
            memberRows(dsl, workspaceId, showEmail = true, USERS.ID.eq(p.userId), 0L, 1).single() to everyone
        }
        hub.publish(everyone, ServerFrame.newBuilder().setProfileUpdated(ProfileUpdated.newBuilder()
            .setWorkspaceId(workspaceId).setUserId(p.userId).setProfile(member.profile)).build())
        return member
    }

    /**
     * Workspace members, paged by user id. [query] matches the start of the handle, or the start of any word of the
     * workspace profile name or the global display name, case-insensitive: "@kim" finds "Minji Kim" (D10 mentions).
     */
    suspend fun members(p: Principal, workspaceId: Long, query: String, limit: Int, afterId: Long): Members = db.tx { dsl ->
        requireWorkspaceReader(dsl, workspaceId, p.userId)
        val q = query.trim().removePrefix("@").lowercase()
        val condition = if (q.isEmpty()) DSL.noCondition() else {
            val prefix = like(q) + "%"
            val word = "% " + like(q) + "%"
            DSL.or(
                USERS.HANDLE.lower().like(prefix, '\\'),
                USERS.DISPLAY_NAME.lower().like(prefix, '\\'), USERS.DISPLAY_NAME.lower().like(word, '\\'),
                WORKSPACE_PROFILES.DISPLAY_NAME.lower().like(prefix, '\\'), WORKSPACE_PROFILES.DISPLAY_NAME.lower().like(word, '\\'),
            )
        }
        val n = if (limit <= 0) 500 else minOf(limit, 1000)
        Members.newBuilder().addAllMembers(memberRows(dsl, workspaceId, isWorkspaceAdmin(dsl, workspaceId, p.userId), condition, afterId, n)).build()
    }

    suspend fun member(p: Principal, workspaceId: Long, userId: Long): Member = db.tx { dsl ->
        requireWorkspaceReader(dsl, workspaceId, p.userId)
        memberRows(dsl, workspaceId, isWorkspaceAdmin(dsl, workspaceId, p.userId), USERS.ID.eq(userId), 0L, 1).singleOrNull()
            ?: throw notFound("member not found")
    }

    /** Users you share a workspace with (or yourself). */
    suspend fun user(p: Principal, id: Long?, handle: String?): User = db.tx { dsl ->
        val u = dsl.selectFrom(USERS).where(if (id != null) USERS.ID.eq(id) else USERS.HANDLE.eq(handle.orEmpty().lowercase())).fetchOne()
        if (u == null || (u.id != p.userId && sharedWorkspaceUsers(dsl, p.userId, setOf(u.id)).isEmpty())) throw notFound("user not found")
        u.toProto()
    }

    private fun like(s: String) = s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
}

fun memberRows(dsl: DSLContext, workspaceId: Long, showEmail: Boolean, condition: Condition, afterId: Long, limit: Int): List<Member> {
    val rows = dsl.select(USERS.asterisk(), WORKSPACE_MEMBERS.JOINED_AT, WORKSPACE_PROFILES.asterisk()).from(WORKSPACE_MEMBERS)
        .join(USERS).on(USERS.ID.eq(WORKSPACE_MEMBERS.USER_ID))
        .leftJoin(WORKSPACE_PROFILES).on(WORKSPACE_PROFILES.WORKSPACE_ID.eq(WORKSPACE_MEMBERS.WORKSPACE_ID), WORKSPACE_PROFILES.USER_ID.eq(WORKSPACE_MEMBERS.USER_ID))
        .where(WORKSPACE_MEMBERS.WORKSPACE_ID.eq(workspaceId), USERS.ID.gt(afterId), condition)
        .orderBy(USERS.ID).limit(limit).fetch()
    val ids = rows.map { it[USERS.ID] }
    val grants = dsl.select(WORKSPACE_GRANTS.USER_ID, WORKSPACE_GRANTS.SCOPE).from(WORKSPACE_GRANTS)
        .where(WORKSPACE_GRANTS.WORKSPACE_ID.eq(workspaceId), WORKSPACE_GRANTS.USER_ID.`in`(ids))
        .fetchGroups(WORKSPACE_GRANTS.USER_ID, WORKSPACE_GRANTS.SCOPE)
    return rows.map { row ->
        val u = row.into(USERS)
        Member.newBuilder()
            .setUser(u.toProto())
            .setEmail(if (showEmail) u.email ?: "" else "")
            .addAllScopes(grants[u.id].orEmpty().sorted())
            .setJoinedAt(row[WORKSPACE_MEMBERS.JOINED_AT])
            .setProfile(profile(row))
            .build()
    }
}

private fun profile(row: Record) = Profile.newBuilder()
    .setDisplayName(row[WORKSPACE_PROFILES.DISPLAY_NAME] ?: "")
    .setTitle(row[WORKSPACE_PROFILES.TITLE] ?: "")
    .setAvatarUploadId(row[WORKSPACE_PROFILES.AVATAR_UPLOAD_ID] ?: 0)
    .setUpdatedAt(row[WORKSPACE_PROFILES.UPDATED_AT] ?: 0)
    .build()

private fun workspaceUserIds(dsl: DSLContext, workspaceId: Long): List<Long> =
    dsl.select(WORKSPACE_MEMBERS.USER_ID).from(WORKSPACE_MEMBERS).where(WORKSPACE_MEMBERS.WORKSPACE_ID.eq(workspaceId)).fetch(WORKSPACE_MEMBERS.USER_ID)

/** Tells a workspace's members that someone joined (after the joining transaction committed). */
suspend fun announceJoined(db: Db, hub: Hub, workspaceId: Long, userId: Long) {
    val (member, everyone) = db.tx { dsl -> memberRows(dsl, workspaceId, false, USERS.ID.eq(userId), 0L, 1).singleOrNull() to workspaceUserIds(dsl, workspaceId) }
    member ?: return
    hub.publish(everyone, ServerFrame.newBuilder().setWorkspaceMemberJoined(WorkspaceMemberJoined.newBuilder().setWorkspaceId(workspaceId).setMember(member)).build())
}

/** Members to tell about a departure; read before the membership row goes. */
fun workspaceAudience(dsl: DSLContext, workspaceId: Long): List<Long> = workspaceUserIds(dsl, workspaceId)

fun announceLeft(hub: Hub, audience: Collection<Long>, workspaceId: Long, userId: Long) {
    hub.publish(audience + userId, ServerFrame.newBuilder().setWorkspaceMemberLeft(WorkspaceMemberLeft.newBuilder().setWorkspaceId(workspaceId).setUserId(userId)).build())
}
