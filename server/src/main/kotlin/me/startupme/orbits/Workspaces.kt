package me.startupme.orbits

import com.google.protobuf.ByteString
import io.ktor.websocket.CloseReason
import me.startupme.orbits.db.Tables.BOTS
import me.startupme.orbits.db.Tables.CONVERSATIONS
import me.startupme.orbits.db.Tables.DEVICES
import me.startupme.orbits.db.Tables.NOTIFICATION_LEVELS
import me.startupme.orbits.db.Tables.OAUTH_CODES
import me.startupme.orbits.db.Tables.INVITES
import me.startupme.orbits.db.Tables.SESSIONS
import me.startupme.orbits.db.Tables.WORKSPACE_ONBOARDING_GRANTS as GRANTS
import me.startupme.orbits.db.Tables.MEMBERS
import me.startupme.orbits.db.Tables.USERS
import me.startupme.orbits.db.Tables.WORKSPACES
import me.startupme.orbits.db.Tables.WORKSPACE_ASSISTANTS
import me.startupme.orbits.db.Tables.WORKSPACE_GRANTS
import me.startupme.orbits.db.Tables.WORKSPACE_MEMBERS
import me.startupme.orbits.db.tables.records.WorkspacesRecord
import me.startupme.orbits.proto.v1.CreateInvite
import me.startupme.orbits.proto.v1.CreateWorkspace
import me.startupme.orbits.proto.v1.DeleteWorkspace
import me.startupme.orbits.proto.v1.DiscoverableWorkspace
import me.startupme.orbits.proto.v1.WorkspaceDirectory
import me.startupme.orbits.proto.v1.Invite
import me.startupme.orbits.proto.v1.InviteInfo
import me.startupme.orbits.proto.v1.Invites
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.UpdateWorkspace
import me.startupme.orbits.proto.v1.WorkspaceRemoved
import me.startupme.orbits.proto.v1.WorkspaceUpdated
import me.startupme.orbits.proto.v1.SetScopes
import me.startupme.orbits.proto.v1.Workspace
import me.startupme.orbits.proto.v1.Workspaces
import org.jooq.DSLContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream

/** Workspaces, their members, scopes and invites (D10). */
class WorkspaceService(private val db: Db, private val hub: Hub, private val settings: Settings, private val notifier: Notifier, private val uploads: UploadService, private val mailer: Mailer, private val conversations: Conversations) {
    private val invitesMailedPerUser = RateLimiter(max = 50, windowMillis = 3_600_000)

    suspend fun create(p: Principal, r: CreateWorkspace): Workspace = db.tx { create(it, p, r) }

    private fun create(dsl: DSLContext, p: Principal, r: CreateWorkspace): Workspace {
        if (!settings.openWorkspaceCreation) requireServerAdmin(dsl, p.userId)
        if (isPublicServer(dsl) && dsl.fetchExists(USERS, USERS.ID.eq(p.userId).and(USERS.EMAIL_VERIFIED.isFalse)))
            throw forbidden("verify your email before creating a workspace")
        val name = r.name.trim()
        if (name.isEmpty() || name.length > 80) throw invalid("name must be 1 to 80 characters")
        val description = description(r.description)
        db.words.check(dsl, p.userId, name, description)
        if (r.openJoin && !r.listed) throw invalid("open participation requires a listed workspace")
        val emails = inviteEmails(r.inviteEmailsList)
        val ws = dsl.insertInto(WORKSPACES)
            .set(WORKSPACES.NAME, name)
            .set(WORKSPACES.DESCRIPTION, description)
            .set(WORKSPACES.LISTED, r.listed)
            .set(WORKSPACES.OPEN_JOIN, r.openJoin)
            .set(WORKSPACES.AVATAR, avatar(r.avatarJpeg))
            .set(WORKSPACES.CREATED_BY, p.userId)
            .set(WORKSPACES.CREATED_AT, now())
            .returning().fetchOne()!!
        joinWorkspace(dsl, ws.id, p.userId, Scopes.ADMIN_PRESET)
        conversations.createInitialChannels(dsl, ws.id, p.userId, r.initialChannelsList)
        if (emails.isNotEmpty()) issueInvite(dsl, p, ws.id, emails, emails.size, DEFAULT_INVITE_SECONDS)
        return ws.toProto(Scopes.ADMIN_PRESET)
    }

    suspend fun issueOnboardingGrant(p: Principal, sessionHash: String): String = db.tx { dsl ->
        if (p.user.isBot) throw forbidden("onboarding requires a user account")
        if (!settings.openWorkspaceCreation) requireServerAdmin(dsl, p.userId)
        val grant = Tokens.new()
        val hash = Tokens.hash(grant)
        val expires = now() + 20 * 60_000L
        dsl.select(SESSIONS.TOKEN_HASH).from(SESSIONS).where(SESSIONS.TOKEN_HASH.eq(sessionHash), SESSIONS.DEVICE_ID.eq(p.deviceId))
            .forShare().fetchOne() ?: throw unauthenticated("session expired")
        dsl.insertInto(GRANTS, GRANTS.SESSION_HASH, GRANTS.GRANT_HASH, GRANTS.EXPIRES_AT).values(sessionHash, hash, expires)
            .onConflict(GRANTS.SESSION_HASH).doUpdate()
            .set(GRANTS.GRANT_HASH, hash).set(GRANTS.EXPIRES_AT, expires).setNull(GRANTS.WORKSPACE_ID).execute()
        grant
    }

    private fun onboardingGrant(dsl: DSLContext, grant: String) = dsl.selectFrom(GRANTS).where(GRANTS.GRANT_HASH.eq(Tokens.hash(grant)))
            .forNoKeyUpdate().fetchOne()?.takeIf { it.expiresAt > now() } ?: throw unauthenticated("creation session expired")

    private val codeRandom = java.security.SecureRandom()
    private val codeSends = RateLimiter(max = 5, windowMillis = 3_600_000)

    /** Null checks status, empty requests a new code, six digits confirm it. The grant never becomes a login token. */
    suspend fun verifyOnboardingEmail(auth: Auth, grant: String, input: String?): Boolean = db.tx { dsl ->
        val g = onboardingGrant(dsl, grant)
        val p = auth.authenticateHash(dsl, g.sessionHash) ?: throw unauthenticated("creation session expired")
        auth.limits.rest(p.userId)
        val u = dsl.selectFrom(USERS).where(USERS.ID.eq(p.userId)).forUpdate().fetchSingle()
        if (!isPublicServer(dsl) || u.emailVerified) return@tx true
        val email = u.email ?: throw invalid("missing account email")
        if (input == null) return@tx false
        val time = now()
        if (input.isEmpty()) {
            if (!mailer.enabled) throw invalid("verification mail is unavailable")
            val last = dsl.fetchOne("select sent_at from workspace_email_codes where user_id = ?", u.id)?.get(0, Long::class.java)
            if ((last != null && last > time - 60_000) || !codeSends.hit(u.id.toString())) throw rateLimited()
            val code = codeRandom.nextInt(1_000_000).toString().padStart(6, '0')
            dsl.execute("""insert into workspace_email_codes(user_id,email,digest,sent_at) values(?,?,?,?)
                on conflict(user_id) do update set email=excluded.email,digest=excluded.digest,sent_at=excluded.sent_at,attempts=0""", u.id, email, Passwords.hash(code), time)
            mailer.send(dsl, email, MailTemplates.Kind.WORKSPACE_CODE, mapOf("code" to code), I18n.localeOf(u.locale))
            return@tx false
        }
        if (!Regex("[0-9]{6}").matches(input)) throw invalid("expected six digits")
        val row = dsl.fetchOne("""update workspace_email_codes set attempts=attempts+1 where user_id=? and email=? and attempts<5 and sent_at>? returning digest""", u.id, email, time - 600_000)
        val digest = row?.get(0, String::class.java) ?: return@tx false
        if (!Passwords.verify(input, digest)) return@tx false
        dsl.update(USERS).set(USERS.EMAIL_VERIFIED, true).where(USERS.ID.eq(u.id)).execute()
        dsl.execute("delete from workspace_email_codes where user_id=?", u.id)
        true
    }

    suspend fun createFromOnboarding(auth: Auth, grant: String, r: CreateWorkspace): Workspace = db.tx { dsl ->
        val row = onboardingGrant(dsl, grant)
        val p = auth.authenticateHash(dsl, row.sessionHash) ?: throw unauthenticated("creation session expired")
        auth.limits.rest(p.userId)
        // A retry after a lost response returns the workspace instead of creating it or sending invites again.
        row.workspaceId?.let { id ->
            requireWorkspaceReader(dsl, id, p.userId)
            return@tx dsl.fetchOne(WORKSPACES, WORKSPACES.ID.eq(id))!!.toProto(workspaceScopes(dsl, id, p.userId).orEmpty())
        }
        create(dsl, p, r).also { row.workspaceId = it.id; row.store() }
    }

    suspend fun list(p: Principal): Workspaces = db.tx { dsl ->
        val rows = dsl.select(WORKSPACES.asterisk()).from(WORKSPACES)
            .join(WORKSPACE_MEMBERS).on(WORKSPACE_MEMBERS.WORKSPACE_ID.eq(WORKSPACES.ID), WORKSPACE_MEMBERS.USER_ID.eq(p.userId))
            .orderBy(WORKSPACES.ID)
            .fetchInto(WORKSPACES)
        val grants = dsl.select(WORKSPACE_GRANTS.WORKSPACE_ID, WORKSPACE_GRANTS.SCOPE).from(WORKSPACE_GRANTS)
            .where(WORKSPACE_GRANTS.USER_ID.eq(p.userId))
            .fetchGroups(WORKSPACE_GRANTS.WORKSPACE_ID, WORKSPACE_GRANTS.SCOPE)
        Workspaces.newBuilder().addAllWorkspaces(rows.map { it.toProto(grants[it.id].orEmpty()) }).build()
    }

    suspend fun discover(p: Principal, query: String, afterId: Long): WorkspaceDirectory = db.tx { dsl ->
        if (p.user.isBot) throw forbidden("workspace discovery requires a user account")
        val q = query.trim().take(100)
        val rows = dsl.selectFrom(WORKSPACES).where(WORKSPACES.LISTED.isTrue, WORKSPACES.ID.gt(afterId),
            WORKSPACES.NAME.containsIgnoreCase(q).or(WORKSPACES.DESCRIPTION.containsIgnoreCase(q)))
            .orderBy(WORKSPACES.ID).limit(DIRECTORY_PAGE + 1).fetch()
        val page = rows.take(DIRECTORY_PAGE)
        WorkspaceDirectory.newBuilder().addAllWorkspaces(page.map { w ->
            DiscoverableWorkspace.newBuilder().setId(w.id).setName(w.name).setDescription(w.description)
                .setOpenJoin(w.openJoin).setAvatarJpeg(w.avatar?.let(ByteString::copyFrom) ?: ByteString.EMPTY).build()
        }).setNextAfterId(if (rows.size > DIRECTORY_PAGE) page.last().id else 0L).build()
    }

    internal fun joinMember(dsl: DSLContext, workspaceId: Long, p: Principal) {
        joinWorkspace(dsl, workspaceId, p.userId, Scopes.MEMBER_PRESET)
        conversations.joinDefaults(dsl, workspaceId, p)
    }

    suspend fun joinListed(p: Principal, workspaceId: Long): Workspace {
        if (p.user.isBot) throw forbidden("open participation requires a user account")
        var joined = false
        val ws = db.tx { dsl ->
            val row = dsl.selectFrom(WORKSPACES).where(WORKSPACES.ID.eq(workspaceId), WORKSPACES.LISTED.isTrue)
                .forNoKeyUpdate().fetchOne() ?: throw notFound("workspace not found")
            val scopes = workspaceScopes(dsl, workspaceId, p.userId) ?: run {
                if (!row.openJoin) throw forbidden("workspace requires an invite")
                joinMember(dsl, workspaceId, p)
                joined = true
                Scopes.MEMBER_PRESET
            }
            row.toProto(scopes)
        }
        if (joined) announceJoined(db, hub, ws.id, p.userId)
        return ws
    }

    suspend fun createInvite(p: Principal, workspaceId: Long, r: CreateInvite): Invite {
        if (r.maxUses !in 0..MAX_INVITE_USES) throw invalid("max_uses must be 0 to $MAX_INVITE_USES")
        val expiresIn = if (r.expiresInSeconds == 0) DEFAULT_INVITE_SECONDS else r.expiresInSeconds.toLong()
        if (expiresIn !in 1..MAX_INVITE_SECONDS) throw invalid("expires_in_seconds is out of range")
        val emails = inviteEmails(r.emailsList)
        return db.tx { dsl ->
            requireWorkspaceScope(dsl, workspaceId, p.userId, Scopes.MEMBERS_INVITE)
            issueInvite(dsl, p, workspaceId, emails, r.maxUses, expiresIn)
        }
    }

    private fun inviteEmails(input: List<String>): List<String> {
        val emails = input.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        if (emails.size > MAX_INVITE_EMAILS) throw invalid("at most $MAX_INVITE_EMAILS emails per invite")
        emails.firstOrNull { it.length > 254 || !EMAIL.matches(it) }?.let { throw invalid("$it is not an email address") }
        if (emails.isNotEmpty() && !mailer.enabled) throw invalid("invites by email need mail on the server")
        return emails
    }

    private fun issueInvite(dsl: DSLContext, p: Principal, workspaceId: Long, emails: List<String>, maxUses: Int, expiresIn: Long): Invite {
        // Counted after the scope check so outsiders cannot use up a member's allowance.
        if (emails.any { !invitesMailedPerUser.hit(p.userId.toString()) }) throw rateLimited()
        val code = Tokens.new()
        val now = now()
        val expiresAt = now + expiresIn * 1000
        dsl.insertInto(INVITES)
            .set(INVITES.CODE_HASH, Tokens.hash(code))
            .set(INVITES.WORKSPACE_ID, workspaceId)
            .set(INVITES.CREATED_BY, p.userId)
            .set(INVITES.MAX_USES, maxUses)
            .set(INVITES.EXPIRES_AT, expiresAt)
            .set(INVITES.CREATED_AT, now)
            .execute()
        if (emails.isNotEmpty()) {
            val inviter = dsl.selectFrom(USERS).where(USERS.ID.eq(p.userId)).fetchOne()!!
            val vars = mapOf(
                "link" to "${settings.publicUrl}/?invite=$code",
                "workspace" to dsl.select(WORKSPACES.NAME).from(WORKSPACES).where(WORKSPACES.ID.eq(workspaceId)).fetchOne(WORKSPACES.NAME)!!,
                "inviter" to (inviter.displayName.ifBlank { inviter.handle }),
                "expires" to java.time.format.DateTimeFormatter.ISO_LOCAL_DATE.format(java.time.Instant.ofEpochMilli(expiresAt).atZone(java.time.ZoneOffset.UTC)),
            )
            // The inviter's language: the recipients have no account yet.
            emails.forEach { mailer.send(dsl, it, MailTemplates.Kind.INVITE, vars, I18n.localeOf(inviter.locale)) }
        }
        return Invite.newBuilder().setCode(code).setWorkspaceId(workspaceId).setMaxUses(maxUses).setExpiresAt(expiresAt).build()
    }

    /** Joins the invite's workspace. Accepting while already a member changes nothing and uses nothing. */
    suspend fun accept(p: Principal, code: String): Workspace {
        var joined = false
        val ws = db.tx { dsl ->
            val workspaceId = dsl.select(INVITES.WORKSPACE_ID).from(INVITES)
                .where(INVITES.CODE_HASH.eq(Tokens.hash(code))).fetchOne(INVITES.WORKSPACE_ID)
                ?: throw notFound("invite not found")
            val row = dsl.selectFrom(WORKSPACES).where(WORKSPACES.ID.eq(workspaceId)).forNoKeyUpdate().fetchOne()
                ?: throw notFound("workspace not found")
            val scopes = workspaceScopes(dsl, workspaceId, p.userId) ?: run {
                consumeInvite(dsl, code)
                joinMember(dsl, workspaceId, p)
                joined = true
                Scopes.MEMBER_PRESET
            }
            row.toProto(scopes)
        }
        if (joined) announceJoined(db, hub, ws.id, p.userId)
        return ws
    }

    suspend fun get(p: Principal, workspaceId: Long): Workspace = db.tx { dsl ->
        requireWorkspaceReader(dsl, workspaceId, p.userId)
        dsl.selectFrom(WORKSPACES).where(WORKSPACES.ID.eq(workspaceId)).fetchOne()!!
            .toProto(workspaceScopes(dsl, workspaceId, p.userId).orEmpty())
    }

    suspend fun update(p: Principal, workspaceId: Long, r: UpdateWorkspace): Workspace {
        val name = if (r.hasName()) r.name.trim().also { if (it.isEmpty() || it.length > 80) throw invalid("name must be 1 to 80 characters") } else null
        val (ws, everyone) = db.tx { dsl ->
            requireWorkspaceScope(dsl, workspaceId, p.userId, Scopes.WORKSPACE_ADMIN)
            val row = dsl.selectFrom(WORKSPACES).where(WORKSPACES.ID.eq(workspaceId)).forNoKeyUpdate().fetchOne()!!
            if (r.hasModeratorDeletionEnabled()) {
                if (settings.moderatorDeletion != ModeratorDeletion.WORKSPACE) throw forbidden("moderator deletion is controlled by the server")
                row.moderatorDeletionEnabled = r.moderatorDeletionEnabled
            }
            if (r.hasWorkspaceAgentEnabled() && r.workspaceAgentEnabled != (row.agentSince > 0)) {
                row.agentSince = if (r.workspaceAgentEnabled) now() else 0L
                if (!r.workspaceAgentEnabled) forgetRecaps(dsl, workspaceId)
            }
            db.words.check(dsl, p.userId, name.orEmpty(), r.description)
            if (name != null) row.name = name
            if (r.hasDescription()) row.description = description(r.description)
            if (r.hasListed()) row.listed = r.listed
            if (r.hasOpenJoin()) row.openJoin = r.openJoin
            else if (!row.listed) row.openJoin = false
            if (row.openJoin && !row.listed) throw invalid("open participation requires a listed workspace")
            if (r.hasAvatarJpeg()) row.avatar = avatar(r.avatarJpeg)
            row.store()
            row.toProto(workspaceScopes(dsl, workspaceId, p.userId).orEmpty()) to workspaceAudience(dsl, workspaceId)
        }
        hub.publish(everyone, ServerFrame.newBuilder()
            .setWorkspaceUpdated(WorkspaceUpdated.newBuilder().setWorkspaceId(workspaceId).setName(ws.name)
                .setModeratorDeletionEnabled(ws.moderatorDeletionEnabled)).build())
        return ws
    }

    /** Deletes the workspace with its conversations, files, bots, app installations and invites. */
    suspend fun delete(p: Principal, workspaceId: Long, r: DeleteWorkspace) {
        val removedBots = mutableListOf<Long>()
        val (everyone, keys) = db.tx { dsl ->
            requireWorkspaceScope(dsl, workspaceId, p.userId, Scopes.WORKSPACE_ADMIN)
            val ws = dsl.selectFrom(WORKSPACES).where(WORKSPACES.ID.eq(workspaceId)).fetchOne()!!
            if (r.confirmName != ws.name) throw invalid("confirm_name must be the workspace's name")
            val everyone = workspaceAudience(dsl, workspaceId)
            val (keys, bots) = erase(dsl, workspaceId)
            removedBots += bots
            everyone to keys
        }
        uploads.deleteObjects(keys)
        removedBots.forEach { hub.kick(it, CloseReason(CloseReason.Codes.VIOLATED_POLICY, "workspace deleted")) { true } }
        hub.publish(everyone, ServerFrame.newBuilder().setWorkspaceRemoved(WorkspaceRemoved.newBuilder().setWorkspaceId(workspaceId)).build())
    }

    /** Everything a workspace holds. Returns the object keys of its files and the ids of its bots. */
    private fun erase(dsl: DSLContext, workspaceId: Long): Pair<List<String>, List<Long>> {
        val keys = dsl.select(CONVERSATIONS.ID).from(CONVERSATIONS).where(CONVERSATIONS.WORKSPACE_ID.eq(workspaceId)).fetch(CONVERSATIONS.ID)
            .flatMap { deleteConversationData(dsl, it) }
        val agents = me.startupme.orbits.db.Tables.WORKSPACE_AGENTS
        val removed = dsl.select(agents.USER_ID).from(agents).where(agents.WORKSPACE_ID.eq(workspaceId)).fetch(agents.USER_ID).toMutableList()
        dsl.select(BOTS.USER_ID).from(BOTS).where(BOTS.WORKSPACE_ID.eq(workspaceId)).fetch(BOTS.USER_ID).forEach {
            removeBot(dsl, workspaceId, it); removed += it
        }
        dsl.deleteFrom(OAUTH_CODES).where(OAUTH_CODES.WORKSPACE_ID.eq(workspaceId)).execute()
        dsl.deleteFrom(INVITES).where(INVITES.WORKSPACE_ID.eq(workspaceId)).execute()
        dsl.deleteFrom(NOTIFICATION_LEVELS).where(NOTIFICATION_LEVELS.SCOPE.eq(1.toShort()), NOTIFICATION_LEVELS.SCOPE_ID.eq(workspaceId)).execute()
        dsl.deleteFrom(WORKSPACE_MEMBERS).where(WORKSPACE_MEMBERS.WORKSPACE_ID.eq(workspaceId)).execute() // profiles and grants cascade
        dsl.deleteFrom(WORKSPACE_ASSISTANTS).where(WORKSPACE_ASSISTANTS.WORKSPACE_ID.eq(workspaceId)).returning().fetchOne()?.let { assistant ->
            dsl.deleteFrom(DEVICES).where(DEVICES.ID.eq(assistant.deviceId)).execute()
            dsl.deleteFrom(USERS).where(USERS.ID.eq(assistant.userId)).execute()
        }
        dsl.deleteFrom(WORKSPACES).where(WORKSPACES.ID.eq(workspaceId)).execute()
        Erased.WORKSPACE.log(dsl, workspaceId)
        return keys to removed
    }

    /** After a restore. */
    suspend fun eraseAgain(workspaceId: Long) = uploads.deleteObjects(db.tx { dsl -> erase(dsl, workspaceId).first })

    /** Invites still usable. Their codes cannot be shown again (only hashes are stored). */
    suspend fun invites(p: Principal, workspaceId: Long): Invites = db.tx { dsl ->
        requireWorkspaceScope(dsl, workspaceId, p.userId, Scopes.MEMBERS_INVITE)
        val rows = dsl.selectFrom(INVITES).where(INVITES.WORKSPACE_ID.eq(workspaceId), INVITES.EXPIRES_AT.gt(now()),
            INVITES.MAX_USES.eq(0).or(INVITES.USES.lt(INVITES.MAX_USES))).orderBy(INVITES.CREATED_AT.desc()).fetch()
        Invites.newBuilder().addAllInvites(rows.map {
            InviteInfo.newBuilder().setId(it.codeHash).setCreatedBy(it.createdBy).setMaxUses(it.maxUses).setUses(it.uses)
                .setExpiresAt(it.expiresAt).setCreatedAt(it.createdAt).build()
        }).build()
    }

    suspend fun revokeInvite(p: Principal, workspaceId: Long, inviteId: String) = db.tx { dsl ->
        requireWorkspaceScope(dsl, workspaceId, p.userId, Scopes.MEMBERS_INVITE)
        if (dsl.deleteFrom(INVITES).where(INVITES.WORKSPACE_ID.eq(workspaceId), INVITES.CODE_HASH.eq(inviteId)).execute() == 0) throw notFound("invite not found")
    }

    /** Removes a member (members:remove), or lets the caller leave. They also leave the workspace's conversations. */
    suspend fun removeMember(p: Principal, workspaceId: Long, userId: Long) {
        val audience = db.tx { dsl -> workspaceAudience(dsl, workspaceId) }
        removeMemberTx(p, workspaceId, userId)
        announceLeft(hub, audience, workspaceId, userId)
    }

    private suspend fun removeMemberTx(p: Principal, workspaceId: Long, userId: Long) = db.tx { dsl ->
        if (userId == p.userId) requireWorkspaceMember(dsl, workspaceId, p.userId)
        else requireWorkspaceScope(dsl, workspaceId, p.userId, Scopes.MEMBERS_REMOVE)
        if (dsl.fetchExists(USERS, USERS.ID.eq(userId), USERS.IS_AGENT.isTrue)) throw invalid("remove agents from the Agents tab")
        if (soleAdminOf(dsl, userId, workspaceId).isNotEmpty()) throw invalid(SOLE_ADMIN)
        // A concurrent personal approval takes a shared lock on this membership.
        dsl.selectFrom(WORKSPACE_MEMBERS).where(WORKSPACE_MEMBERS.WORKSPACE_ID.eq(workspaceId), WORKSPACE_MEMBERS.USER_ID.eq(userId))
            .forUpdate().fetchOne() ?: throw notFound("member not found")
        removePersonalGrant(dsl, hub, workspaceId, userId)
        dsl.deleteFrom(MEMBERS).where(
            MEMBERS.USER_ID.eq(userId),
            MEMBERS.CONVERSATION_ID.`in`(dsl.select(CONVERSATIONS.ID).from(CONVERSATIONS).where(CONVERSATIONS.WORKSPACE_ID.eq(workspaceId))),
        ).execute()
        val removed = dsl.deleteFrom(WORKSPACE_MEMBERS)
            .where(WORKSPACE_MEMBERS.WORKSPACE_ID.eq(workspaceId), WORKSPACE_MEMBERS.USER_ID.eq(userId)).execute()
        if (removed == 0) throw notFound("member not found")
    }

    suspend fun setScopes(p: Principal, workspaceId: Long, userId: Long, r: SetScopes) {
        val scopes = r.scopesList.toSet()
        if (!Scopes.WORKSPACE.containsAll(scopes)) throw invalid("unknown workspace scope")
        db.tx { dsl ->
            requireWorkspaceScope(dsl, workspaceId, p.userId, Scopes.WORKSPACE_ADMIN)
            if (dsl.fetchExists(USERS, USERS.ID.eq(userId), USERS.IS_AGENT.isTrue)) throw invalid("agents cannot have workspace grants")
            if (userId == p.userId && Scopes.WORKSPACE_ADMIN !in scopes && !isServerAdmin(dsl, p.userId)) {
                throw invalid("you cannot drop your own ${Scopes.WORKSPACE_ADMIN}")
            }
            if (workspaceScopes(dsl, workspaceId, userId) == null) throw notFound("member not found")
            if (Scopes.WORKSPACE_ADMIN !in scopes && soleAdminOf(dsl, userId, workspaceId).isNotEmpty()) throw invalid(SOLE_ADMIN)
            dsl.deleteFrom(WORKSPACE_GRANTS)
                .where(WORKSPACE_GRANTS.WORKSPACE_ID.eq(workspaceId), WORKSPACE_GRANTS.USER_ID.eq(userId)).execute()
            grantWorkspaceScopes(dsl, workspaceId, userId, scopes)
            notifier.queueScopesChanged(dsl, userId, workspaceId)
        }
    }

    private fun WorkspacesRecord.toProto(scopes: Collection<String>): Workspace =
        Workspace.newBuilder().setId(id).setName(name).setCreatedAt(createdAt).addAllScopes(scopes.sorted())
            .setModeratorDeletionEnabled(settings.moderatorDeletion.allows(moderatorDeletionEnabled))
            .setModeratorDeletionLocked(settings.moderatorDeletion != ModeratorDeletion.WORKSPACE)
            .setDescription(description).setListed(listed).setOpenJoin(openJoin).setWorkspaceAgentEnabled(agentSince > 0)
            .setAvatarJpeg(avatar?.let(ByteString::copyFrom) ?: ByteString.EMPTY).build()

    private fun description(value: String): String = value.trim().also {
        if ('\u0000' in it || it.encodeToByteArray().size > 500) throw invalid("description must be at most 500 UTF-8 bytes")
    }

    private fun avatar(bytes: ByteString): ByteArray? {
        if (bytes.isEmpty) return null
        if (bytes.size() > AVATAR_BYTES) throw invalid("avatar must be at most 16 KiB")
        val clean = try {
            MemoryCacheImageInputStream(bytes.newInput()).use { input ->
                val reader = ImageIO.getImageReadersByFormatName("JPEG").next()
                try {
                    reader.setInput(input, true, true)
                    if (reader.getWidth(0) > 128 || reader.getHeight(0) > 128) throw invalid("avatar must fit within 128 × 128 pixels")
                    ByteArrayOutputStream().apply { ImageIO.write(reader.read(0), "JPEG", this) }.toByteArray()
                } finally { reader.dispose() }
            }
        } catch (_: IOException) { throw invalid("avatar must be a valid JPEG") }
        if (clean.size !in 1..AVATAR_BYTES) throw invalid("avatar must be at most 16 KiB")
        return clean
    }

    private companion object {
        const val DIRECTORY_PAGE = 25
        const val AVATAR_BYTES = 16 * 1024
        const val MAX_INVITE_USES = 10_000
        const val MAX_INVITE_EMAILS = 20
        const val DEFAULT_INVITE_SECONDS = 7L * 24 * 3600
        const val MAX_INVITE_SECONDS = 30L * 24 * 3600
    }
}

/** Uses one invite and returns its workspace. Locks the invite row so concurrent uses respect max_uses. */
fun consumeInvite(dsl: DSLContext, code: String): Long {
    val invite = dsl.selectFrom(INVITES).where(INVITES.CODE_HASH.eq(Tokens.hash(code))).forUpdate().fetchOne()
        ?: throw notFound("invite not found")
    if (invite.expiresAt <= now() || (invite.maxUses > 0 && invite.uses >= invite.maxUses)) throw notFound("invite expired")
    dsl.update(INVITES).set(INVITES.USES, INVITES.USES.plus(1)).where(INVITES.CODE_HASH.eq(invite.codeHash)).execute()
    return invite.workspaceId
}

fun joinWorkspace(dsl: DSLContext, workspaceId: Long, userId: Long, scopes: Set<String>) {
    dsl.insertInto(WORKSPACE_MEMBERS)
        .set(WORKSPACE_MEMBERS.WORKSPACE_ID, workspaceId)
        .set(WORKSPACE_MEMBERS.USER_ID, userId)
        .set(WORKSPACE_MEMBERS.JOINED_AT, now())
        .execute()
    grantWorkspaceScopes(dsl, workspaceId, userId, scopes)
}

fun grantWorkspaceScopes(dsl: DSLContext, workspaceId: Long, userId: Long, scopes: Set<String>) {
    if (scopes.isEmpty()) return
    val insert = dsl.insertInto(WORKSPACE_GRANTS, WORKSPACE_GRANTS.WORKSPACE_ID, WORKSPACE_GRANTS.USER_ID, WORKSPACE_GRANTS.SCOPE)
    scopes.forEach { insert.values(workspaceId, userId, it) }
    insert.execute()
}
