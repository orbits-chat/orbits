package me.startupme.orbits

import me.startupme.orbits.db.Tables.BOTS
import me.startupme.orbits.db.Tables.CONVERSATIONS
import me.startupme.orbits.db.Tables.EVENTS
import me.startupme.orbits.db.Tables.EVENT_MENTIONS
import me.startupme.orbits.db.Tables.MEMBERS
import me.startupme.orbits.db.Tables.MLS_WELCOMES
import me.startupme.orbits.db.Tables.NOTIFICATION_LEVELS
import me.startupme.orbits.db.Tables.THREAD_READS
import me.startupme.orbits.db.Tables.UPLOADS
import me.startupme.orbits.db.Tables.WORKSPACE_MEMBERS
import me.startupme.orbits.db.tables.records.ConversationsRecord
import me.startupme.orbits.proto.v1.AddMembers
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.ConversationMembers
import me.startupme.orbits.proto.v1.Conversations
import me.startupme.orbits.proto.v1.Event
import me.startupme.orbits.proto.v1.ListConversationMembers
import me.startupme.orbits.proto.v1.ListConversations
import me.startupme.orbits.proto.v1.ConversationRemoved
import me.startupme.orbits.proto.v1.ConversationUpdated
import me.startupme.orbits.proto.v1.CreateConversation
import me.startupme.orbits.proto.v1.DefaultChannels
import me.startupme.orbits.proto.v1.DeleteConversation
import me.startupme.orbits.proto.v1.JoinChannel
import me.startupme.orbits.proto.v1.ListChannels
import me.startupme.orbits.proto.v1.MarkRead
import me.startupme.orbits.proto.v1.Membership
import me.startupme.orbits.proto.v1.ReadState
import me.startupme.orbits.proto.v1.RemoveMember
import me.startupme.orbits.proto.v1.Send
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.MessageStyle
import me.startupme.orbits.proto.v1.MessageStyleChanged
import me.startupme.orbits.proto.v1.SetMessageStyle
import me.startupme.orbits.proto.v1.ThreadReadState
import me.startupme.orbits.proto.v1.UpdateConversation
import org.jooq.DSLContext
import org.jooq.impl.DSL

/** Conversations and their membership. Membership changes are timeline events written by the server. */
class Conversations(
    private val db: Db, private val hub: Hub, private val timeline: Timeline, private val uploads: UploadService, private val notifier: Notifier,
) {

    suspend fun create(p: Principal, r: CreateConversation): Conversation {
        val others = r.memberIdsList.toSet() - p.userId
        when (r.kind) {
            Conversation.Kind.DM -> if (others.size != 1) throw invalid("a DM needs exactly one other member")
            // A named group is a private channel its creator may start alone; with no name either, it is their self chat.
            Conversation.Kind.GROUP -> {}
            Conversation.Kind.CHANNEL -> if (r.name.isBlank()) throw invalid("a channel needs a name")
            else -> throw invalid("kind is required")
        }
        if (others.size >= MAX_MEMBERS) throw invalid("too many members")
        validateName(r.name)
        validateTopic(r.topic)
        val members = (others + p.userId).sorted()

        val selfChat = r.kind == Conversation.Kind.GROUP && others.isEmpty() && r.name.isBlank()
        val dmKey = when {
            r.kind == Conversation.Kind.DM -> members.joinToString(":")
            selfChat -> SELF_CHAT + p.userId
            else -> null
        }?.plus(if (r.e2Ee) ":e" else "")
        var existed = false
        val conversation = repeatOnRace { db.tx { dsl ->
            requireWorkspaceMember(dsl, r.workspaceId, p.userId)
            if (r.kind == Conversation.Kind.CHANNEL) requireWorkspaceScope(dsl, r.workspaceId, p.userId, Scopes.CHANNELS_CREATE)
            requireWorkspaceMembers(dsl, r.workspaceId, others)
            checkAgentAccess(dsl, others, 0L, r.kind.number, r.e2Ee)
            if (dmKey != null) {
                if (!selfChat) requireDmAllowed(dsl, p.userId, others.single())
                existingPrivate(dsl, r.workspaceId, dmKey, members)?.let {
                    existed = true
                    return@tx load(dsl, listOf(it), p.userId).single()
                }
            }
            val id = insertConversation(dsl, r, members, dmKey)
            load(dsl, listOf(id), p.userId).single()
        } }
        if (!existed) hub.publish(members, updated(conversation))
        return conversation
    }

    private fun existingPrivate(dsl: DSLContext, workspace: Long, key: String, members: List<Long>): Long? {
        val id = dsl.select(CONVERSATIONS.ID).from(CONVERSATIONS)
            .where(CONVERSATIONS.WORKSPACE_ID.eq(workspace), CONVERSATIONS.DM_KEY.eq(key)).forUpdate().fetchOne(CONVERSATIONS.ID) ?: return null
        if (dsl.fetchCount(MEMBERS, MEMBERS.CONVERSATION_ID.eq(id), MEMBERS.USER_ID.`in`(members)) == members.size) return id
        dsl.update(CONVERSATIONS).setNull(CONVERSATIONS.DM_KEY).where(CONVERSATIONS.ID.eq(id)).execute()
        return null
    }

    /** Only called with a validated schedule, in the same transaction as its first message. */
    internal fun agentDm(dsl: DSLContext, p: Principal, peer: Long): Long {
        val members = listOf(p.userId, peer).sorted()
        val key = members.joinToString(":")
        existingPrivate(dsl, p.agentWorkspace, key, members)?.let { return it }
        val dm = CreateConversation.newBuilder().setWorkspaceId(p.agentWorkspace).setKind(Conversation.Kind.DM).build()
        val id = insertConversation(dsl, dm, members, key)
        val frame = updated(load(dsl, listOf(id), null).single())
        afterCommit { hub.publish(members, frame) }
        return id
    }

    internal fun createInitialChannels(dsl: DSLContext, workspaceId: Long, ownerId: Long, names: List<String>) {
        if (names.isEmpty()) return
        if (names.size > 10) throw invalid("choose at most 10 initial channels")
        val channels = names.map { it.trim().removePrefix("#").trim() }
        if (channels.any { it.isEmpty() || it.length > 80 || it.contains('\n') || it.contains('\r') || it.contains('\u0000') } ||
            channels.distinctBy { it.lowercase() }.size != channels.size) throw invalid("choose unique channel names of 1 to 80 characters")
        val members = listOf(ownerId)
        val ids = channels.map { name ->
            val r = CreateConversation.newBuilder().setWorkspaceId(workspaceId).setKind(Conversation.Kind.CHANNEL).setName(name).build()
            insertConversation(dsl, r, members, null, autoJoin = true)
        }
        val frames = load(dsl, ids, ownerId).map(::updated)
        afterCommit { frames.forEach { hub.publish(members, it) } }
    }

    private fun insertConversation(dsl: DSLContext, r: CreateConversation, members: List<Long>, dmKey: String?, autoJoin: Boolean = false): Long {
        val now = now()
        val id = dsl.insertInto(CONVERSATIONS)
            .set(CONVERSATIONS.WORKSPACE_ID, r.workspaceId)
            .set(CONVERSATIONS.KIND, r.kind.number.toShort())
            .set(CONVERSATIONS.NAME, r.name.trim())
            .set(CONVERSATIONS.TOPIC, r.topic.trim())
            .set(CONVERSATIONS.E2EE, r.e2Ee)
            .set(CONVERSATIONS.AUTO_JOIN, autoJoin)
            .set(CONVERSATIONS.CREATED_AT, now)
            .set(CONVERSATIONS.LAST_ACTIVITY_AT, now)
            .set(CONVERSATIONS.DM_KEY, dmKey)
            .returningResult(CONVERSATIONS.ID).fetchSingle().value1()
        val insert = dsl.insertInto(MEMBERS, MEMBERS.CONVERSATION_ID, MEMBERS.USER_ID, MEMBERS.JOINED_AT)
        members.forEach { insert.values(id, it, now) }
        insert.execute()
        return id
    }

    /** Two people opening their DM at the same moment: the loser hits the unique pair key and finds the winner's. */
    private suspend fun <T> repeatOnRace(block: suspend () -> T): T = try {
        block()
    } catch (e: org.jooq.exception.DataAccessException) {
        if (!e.isUniqueViolation()) throw e
        block()
    }

    /** The caller's conversations, most recently active first, keyset-paged by (last_activity_at, id). */
    suspend fun list(p: Principal, r: ListConversations): Conversations {
        val limit = if (r.limit <= 0) 100 else minOf(r.limit, 500)
        val cursor = r.cursor.takeIf { it.isNotEmpty() }?.split(':')?.map { it.toLongOrNull() ?: throw invalid("bad cursor") }
        if (cursor != null && cursor.size != 2) throw invalid("bad cursor")
        return db.tx { dsl ->
            val page = dsl.select(CONVERSATIONS.ID, CONVERSATIONS.LAST_ACTIVITY_AT).from(CONVERSATIONS)
                .join(MEMBERS).on(MEMBERS.CONVERSATION_ID.eq(CONVERSATIONS.ID), MEMBERS.USER_ID.eq(p.userId))
                .where(
                    if (r.workspaceId != 0L) CONVERSATIONS.WORKSPACE_ID.eq(r.workspaceId) else DSL.noCondition(),
                    if (cursor == null) DSL.noCondition() else DSL.row(CONVERSATIONS.LAST_ACTIVITY_AT, CONVERSATIONS.ID).lt(cursor[0], cursor[1]),
                )
                .orderBy(CONVERSATIONS.LAST_ACTIVITY_AT.desc(), CONVERSATIONS.ID.desc())
                .limit(limit + 1).fetch()
            val ids = page.take(limit).map { it.value1() }
            val byId = load(dsl, ids, p.userId, details = true).associateBy { it.id }
            Conversations.newBuilder()
                .addAllConversations(ids.map(byId::getValue))
                .setNextCursor(if (page.size > limit) page[limit - 1].let { "${it.value2()}:${it.value1()}" } else "")
                .build()
        }
    }

    suspend fun members(p: Principal, r: ListConversationMembers): ConversationMembers {
        val limit = if (r.limit <= 0) 500 else minOf(r.limit, 1000)
        return db.tx { dsl ->
            requireMember(dsl, r.conversationId, p.userId)
            val ids = dsl.select(MEMBERS.USER_ID).from(MEMBERS)
                .where(MEMBERS.CONVERSATION_ID.eq(r.conversationId), MEMBERS.USER_ID.gt(r.afterId))
                .orderBy(MEMBERS.USER_ID).limit(limit + 1).fetch(MEMBERS.USER_ID)
            ConversationMembers.newBuilder().addAllUserIds(ids.take(limit))
                .setNextAfterId(if (ids.size > limit) ids[limit - 1] else 0).build()
        }
    }

    suspend fun addMembers(p: Principal, r: AddMembers): Conversation {
        val wanted = r.userIdsList.toSet() - p.userId
        if (wanted.isEmpty() || wanted.size > 100) throw invalid("add 1 to 100 users at a time")
        val fresh = db.tx { dsl ->
            val c = requireMember(dsl, r.conversationId, p.userId)
            if (c.kind.toInt() == Conversation.Kind.DM_VALUE) throw invalid("a DM cannot get more members; create a group")
            if (c.isSelfChat()) throw invalid("your own chat takes no other members; create a group")
            requireWorkspaceMembers(dsl, c.workspaceId, wanted)
            // Reject a mixed invite before committing any individual joins.
            if (wanted.size > 1) checkAgentAccess(dsl, wanted, c.id, c.kind.toInt(), c.e2ee)
            val present = memberIds(dsl, c.id).toSet()
            if (present.size + (wanted - present).size > MAX_MEMBERS) throw invalid("too many members")
            wanted - present
        }
        for (user in fresh) {
            timeline.membership(p, r.conversationId, Membership.Change.JOINED, user) { dsl, c ->
                checkAgentAccess(dsl, listOf(user), c.id, c.kind.toInt(), c.e2ee)
                insertMember(dsl, c.id, user)
            }
        }
        return publishUpdated(r.conversationId, p.userId)
    }

    /**
     * A person mentioning an eligible bot or agent in a channel or group it is not in adds it first, as Slack does:
     * otherwise the bot never sees the mention and nothing happens. Not in E2EE conversations (a bot cannot read them).
     */
    suspend fun addMentionedBots(p: Principal, r: Send) {
        if (p.user.isBot || !r.hasPlain() || !r.plain.hasMessage()) return
        val mentioned = r.plain.message.content.mentionsList.filter { it.hasUserId() }.map { it.userId }.toSet()
        if (mentioned.isEmpty()) return
        val bots = db.tx { dsl ->
            val c = dsl.selectFrom(CONVERSATIONS).where(CONVERSATIONS.ID.eq(r.conversationId)).fetchOne() ?: return@tx emptyList()
            if (c.e2ee || c.archived || c.kind.toInt() == Conversation.Kind.DM_VALUE) return@tx emptyList()
            if (!dsl.fetchExists(MEMBERS, MEMBERS.CONVERSATION_ID.eq(c.id), MEMBERS.USER_ID.eq(p.userId))) return@tx emptyList()
            val a = me.startupme.orbits.db.Tables.WORKSPACE_AGENTS
            val agents = dsl.select(a.USER_ID, a.SPEC).from(a).where(a.WORKSPACE_ID.eq(c.workspaceId), a.USER_ID.`in`(mentioned),
                a.USER_ID.notIn(dsl.select(MEMBERS.USER_ID).from(MEMBERS).where(MEMBERS.CONVERSATION_ID.eq(c.id))))
                .fetch().filter { me.startupme.orbits.proto.v1.AgentSpec.parseFrom(it.value2()).allows(c.id, c.kind.toInt(), c.e2ee) }.map { it.value1() }
            agents + dsl.select(BOTS.USER_ID).from(BOTS).where(
                BOTS.WORKSPACE_ID.eq(c.workspaceId), BOTS.USER_ID.`in`(mentioned),
                BOTS.USER_ID.notIn(dsl.select(MEMBERS.USER_ID).from(MEMBERS).where(MEMBERS.CONVERSATION_ID.eq(c.id))),
            ).fetch(BOTS.USER_ID)
        }
        if (bots.isNotEmpty()) addMembers(p, AddMembers.newBuilder().setConversationId(r.conversationId).addAllUserIds(bots).build())
    }

    internal fun initialAppChannel(dsl: DSLContext, workspaceId: Long, channelId: Long, actorId: Long, lock: Boolean = false): ConversationsRecord {
        val query = dsl.selectFrom(CONVERSATIONS).where(CONVERSATIONS.ID.eq(channelId), eligibleChannels(workspaceId))
        val channel = (if (lock) query.forUpdate() else query).fetchOne()
        if (channel == null || !dsl.fetchExists(MEMBERS, MEMBERS.CONVERSATION_ID.eq(channelId), MEMBERS.USER_ID.eq(actorId))) {
            throw invalid("choose an active, unencrypted channel you belong to in this workspace")
        }
        return channel
    }

    private fun eligibleChannels(workspaceId: Long) = CONVERSATIONS.WORKSPACE_ID.eq(workspaceId)
        .and(CONVERSATIONS.KIND.eq(Conversation.Kind.CHANNEL_VALUE.toShort()))
        .and(CONVERSATIONS.E2EE.isFalse).and(CONVERSATIONS.ARCHIVED.isFalse)

    suspend fun defaultChannels(p: Principal, workspaceId: Long, selected: Set<Long>? = null): DefaultChannels = db.tx { dsl ->
        requireWorkspaceScope(dsl, workspaceId, p.userId, Scopes.WORKSPACE_ADMIN)
        val query = dsl.selectFrom(CONVERSATIONS).where(eligibleChannels(workspaceId)).orderBy(CONVERSATIONS.ID)
        val rows = (if (selected == null) query else query.forUpdate()).fetch()
        if (selected != null) {
            if (!rows.map { it.id }.toSet().containsAll(selected)) throw invalid("choose active public plaintext channels in this workspace")
            for (row in rows) if (row.autoJoin != (row.id in selected)) {
                row.autoJoin = row.id in selected
                row.store()
            }
        }
        DefaultChannels.newBuilder().addAllChannels(rows.map {
            DefaultChannels.Channel.newBuilder().setId(it.id).setName(it.name).setAutoJoin(it.autoJoin).build()
        }).build()
    }

    internal fun joinDefaults(dsl: DSLContext, workspaceId: Long, p: Principal) {
        if (p.user.isBot) return
        val channels = dsl.selectFrom(CONVERSATIONS).where(eligibleChannels(workspaceId), CONVERSATIONS.AUTO_JOIN.isTrue)
            .orderBy(CONVERSATIONS.ID).forUpdate().fetch()
        for (channel in channels) {
            joinInTransaction(dsl, channel, p.userId, p.deviceId, p.userId, skipFull = true)
        }
    }

    internal fun joinInTransaction(dsl: DSLContext, channel: ConversationsRecord, actorId: Long, deviceId: Long, userId: Long, skipFull: Boolean = false) {
        if (dsl.fetchCount(MEMBERS, MEMBERS.CONVERSATION_ID.eq(channel.id)) >= MAX_MEMBERS) {
            if (skipFull || dsl.fetchExists(MEMBERS, MEMBERS.CONVERSATION_ID.eq(channel.id), MEMBERS.USER_ID.eq(userId))) return
            throw invalid("too many members")
        }
        if (insertMember(dsl, channel.id, userId) == 0) return
        timeline.channelJoined(dsl, channel, actorId, deviceId, userId)
        val audience = memberIds(dsl, channel.id)
        val frame = updated(load(dsl, listOf(channel.id), null).single())
        afterCommit { hub.publish(audience, frame) }
    }

    /** Leave (yourself) or remove someone (channels:manage). */
    suspend fun removeMember(p: Principal, r: RemoveMember) {
        val self = r.userId == p.userId
        db.tx { dsl ->
            val c = requireMember(dsl, r.conversationId, p.userId)
            if (!dsl.fetchExists(MEMBERS, MEMBERS.CONVERSATION_ID.eq(c.id), MEMBERS.USER_ID.eq(r.userId))) throw notFound("not a member")
            if (!self) {
                if (c.kind.toInt() == Conversation.Kind.DM_VALUE) throw invalid("nobody can be removed from a DM")
                requireWorkspaceScope(dsl, c.workspaceId, p.userId, Scopes.CHANNELS_MANAGE)
            }
        }
        val change = if (self) Membership.Change.LEFT else Membership.Change.REMOVED
        // The event is written while the user is still a member; the membership row goes after the insert.
        timeline.membership(p, r.conversationId, change, r.userId, after = { dsl, c ->
            dsl.deleteFrom(MEMBERS).where(MEMBERS.CONVERSATION_ID.eq(c.id), MEMBERS.USER_ID.eq(r.userId)).execute()
        })
        hub.publish(listOf(r.userId), removed(r.conversationId))
        publishUpdated(r.conversationId, null)
    }

    suspend fun update(p: Principal, r: UpdateConversation): Conversation {
        if (r.hasTopic()) validateTopic(r.topic)
        if (r.hasName()) validateName(r.name)
        db.tx { dsl ->
            val c = requireMember(dsl, r.conversationId, p.userId)
            val kind = c.kind.toInt()
            if ((r.hasName() || r.hasArchived()) && (kind == Conversation.Kind.DM_VALUE || c.isSelfChat())) {
                throw invalid("a DM or your own chat has no name and cannot be archived")
            }
            if ((r.hasName() || r.hasArchived()) && kind == Conversation.Kind.CHANNEL_VALUE) {
                requireWorkspaceScope(dsl, c.workspaceId, p.userId, Scopes.CHANNELS_MANAGE)
            }
            if (r.hasName() && kind == Conversation.Kind.CHANNEL_VALUE && r.name.isBlank()) throw invalid("a channel needs a name")
            if (r.hasName()) c.name = r.name.trim()
            if (r.hasTopic()) c.topic = r.topic.trim()
            if (r.hasArchived()) c.archived = r.archived
            if (r.archived) c.autoJoin = false
            c.store()
        }
        return publishUpdated(r.conversationId, p.userId)
    }

    /** Deletes the conversation with its events and files. channels:manage in its workspace; you need not be a member. */
    suspend fun delete(p: Principal, r: DeleteConversation) {
        val (members, keys) = db.tx { dsl ->
            val c = dsl.selectFrom(CONVERSATIONS).where(CONVERSATIONS.ID.eq(r.conversationId)).fetchOne() ?: throw notFound("conversation not found")
            requireWorkspaceScope(dsl, c.workspaceId, p.userId, Scopes.CHANNELS_MANAGE)
            val members = memberIds(dsl, c.id)
            notifier.queueRetract(dsl, Notifier.Conv(c.id, c.workspaceId, c.kind.toInt(), c.name, c.e2ee), 0, members)
            members to deleteConversationData(dsl, c.id)
        }
        uploads.deleteObjects(keys)
        hub.publish(members, removed(r.conversationId))
    }

    suspend fun listChannels(p: Principal, r: ListChannels): List<Conversation> {
        val limit = if (r.limit <= 0) 50 else minOf(r.limit, 200)
        return db.tx { dsl ->
            requireWorkspaceMember(dsl, r.workspaceId, p.userId)
            val pattern = "%" + r.query.trim().lowercase().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
            val ids = dsl.select(CONVERSATIONS.ID).from(CONVERSATIONS)
                .where(
                    CONVERSATIONS.WORKSPACE_ID.eq(r.workspaceId),
                    CONVERSATIONS.KIND.eq(Conversation.Kind.CHANNEL_VALUE.toShort()),
                    CONVERSATIONS.ARCHIVED.isFalse,
                    CONVERSATIONS.ID.gt(r.afterId),
                    CONVERSATIONS.NAME.lower().like(pattern, '\\'),
                )
                .orderBy(CONVERSATIONS.ID).limit(limit).fetch(CONVERSATIONS.ID)
            load(dsl, ids, p.userId, withMembers = false)
        }
    }

    suspend fun join(p: Principal, r: JoinChannel): Conversation {
        val already = db.tx { dsl ->
            val c = dsl.selectFrom(CONVERSATIONS).where(CONVERSATIONS.ID.eq(r.conversationId)).fetchOne() ?: throw notFound("conversation not found")
            requireWorkspaceMember(dsl, c.workspaceId, p.userId)
            if (c.kind.toInt() != Conversation.Kind.CHANNEL_VALUE) throw invalid("only channels can be joined; ask a member to add you")
            if (c.e2ee) throw invalid("e2ee channels are joined through MLS; ask a member to add you")
            if (c.archived) throw invalid("conversation is archived")
            dsl.fetchExists(MEMBERS, MEMBERS.CONVERSATION_ID.eq(c.id), MEMBERS.USER_ID.eq(p.userId))
        }
        if (!already) {
            timeline.membership(p, r.conversationId, Membership.Change.JOINED, p.userId, actorMustBeMember = false) { dsl, c -> insertMember(dsl, c.id, p.userId) }
        }
        return publishUpdated(r.conversationId, p.userId)
    }

    /**
     * Moves the caller's read watermark forward (D5). The caller's own devices always hear about it; other members
     * only in conversations small enough for read receipts, since a big channel would fan out O(members^2).
     */
    suspend fun markRead(p: Principal, r: MarkRead) {
        if (r.threadRootSeq != 0L) return markThreadRead(p, r)
        val (others, seq, unread, badge) = db.tx { dsl ->
            val c = requireMember(dsl, r.conversationId, p.userId)
            val seq = minOf(r.seq, c.lastSeq)
            val moved = dsl.update(MEMBERS).set(MEMBERS.LAST_READ_SEQ, seq)
                .where(MEMBERS.CONVERSATION_ID.eq(c.id), MEMBERS.USER_ID.eq(p.userId), MEMBERS.LAST_READ_SEQ.lt(seq))
                .execute()
            if (moved == 0) return@tx null
            notifier.queueRead(dsl, p, Notifier.Conv(c.id, c.workspaceId, c.kind.toInt(), c.name, c.e2ee), seq)
            val members = memberIds(dsl, c.id)
            // Same rule as ListConversations.unread_count, so the reader's other devices can fix their badge.
            val unread = dsl.fetchCount(EVENTS, EVENTS.CONVERSATION_ID.eq(c.id), EVENTS.SEQ.gt(seq), EVENTS.MESSAGE.isTrue, EVENTS.SENDER_ID.ne(p.userId))
            ReadResult(if (members.size <= READ_RECEIPT_MAX_MEMBERS) members - p.userId else emptyList(), seq, unread, badgeOf(dsl, p.userId))
        } ?: return
        val state = ReadState.newBuilder().setConversationId(r.conversationId).setUserId(p.userId).setLastReadSeq(seq)
        hub.publish(listOf(p.userId), ServerFrame.newBuilder().setReadState(state.clone().setUnreadCount(unread).setBadge(badge)).build())
        if (others.isNotEmpty()) hub.publish(others, ServerFrame.newBuilder().setReadState(state).build())
    }

    private data class ReadResult(val others: List<Long>, val seq: Long, val unread: Int, val badge: Int)

    /** Reads one thread of a plain conversation; only the reader's own devices hear about it. */
    private suspend fun markThreadRead(p: Principal, r: MarkRead) {
        val state = db.tx { dsl ->
            val c = requireMember(dsl, r.conversationId, p.userId)
            if (c.e2ee) throw invalid("thread read marks are for plain conversations")
            if (!dsl.fetchExists(EVENTS, EVENTS.CONVERSATION_ID.eq(c.id), EVENTS.SEQ.eq(r.threadRootSeq), EVENTS.THREAD_ROOT_SEQ.isNull)) {
                throw notFound("thread not found")
            }
            val seq = minOf(r.seq, c.lastSeq)
            val moved = dsl.insertInto(THREAD_READS)
                .set(THREAD_READS.CONVERSATION_ID, c.id).set(THREAD_READS.USER_ID, p.userId)
                .set(THREAD_READS.ROOT_SEQ, r.threadRootSeq).set(THREAD_READS.LAST_READ_SEQ, seq)
                .onConflict(THREAD_READS.CONVERSATION_ID, THREAD_READS.USER_ID, THREAD_READS.ROOT_SEQ)
                .doUpdate().set(THREAD_READS.LAST_READ_SEQ, seq).where(THREAD_READS.LAST_READ_SEQ.lt(seq))
                .execute()
            if (moved == 0) return@tx null
            notifier.queueRead(dsl, p, Notifier.Conv(c.id, c.workspaceId, c.kind.toInt(), c.name, c.e2ee), seq, threadRoot = r.threadRootSeq)
            val mentions = unreadMentions(dsl, p.userId, listOf(DSL.count())).and(EVENT_MENTIONS.CONVERSATION_ID.eq(c.id)).fetchOne(0, Int::class.java) ?: 0
            ThreadReadState.newBuilder().setConversationId(c.id).setRootSeq(r.threadRootSeq).setLastReadSeq(seq)
                .setMentionCount(mentions).setBadge(badgeOf(dsl, p.userId)).build()
        } ?: return
        hub.publish(listOf(p.userId), ServerFrame.newBuilder().setThreadReadState(state).build())
    }

    /** ORB-50: the caller's own message style for a conversation; their devices hear about it, nobody else does. */
    suspend fun setMessageStyle(p: Principal, r: SetMessageStyle): Conversation {
        if (r.style == MessageStyle.UNRECOGNIZED) throw invalid("unknown message style")
        val conversation = db.tx { dsl ->
            val c = requireMember(dsl, r.conversationId, p.userId)
            dsl.update(MEMBERS).set(MEMBERS.MESSAGE_STYLE, r.styleValue.toShort())
                .where(MEMBERS.CONVERSATION_ID.eq(c.id), MEMBERS.USER_ID.eq(p.userId)).execute()
            load(dsl, listOf(c.id), p.userId).single()
        }
        val changed = MessageStyleChanged.newBuilder().setConversationId(r.conversationId).setStyle(r.style)
        hub.publish(listOf(p.userId), ServerFrame.newBuilder().setMessageStyleChanged(changed).build())
        return conversation
    }

    /** Tells every member about the conversation's current state; returns it as [viewer] sees it. */
    private suspend fun publishUpdated(conversationId: Long, viewer: Long?): Conversation {
        val (members, shared, mine) = db.tx { dsl ->
            Triple(memberIds(dsl, conversationId), load(dsl, listOf(conversationId), null).single(),
                viewer?.let { load(dsl, listOf(conversationId), it).single() })
        }
        hub.publish(members, updated(shared))
        return mine ?: shared
    }

    private fun updated(c: Conversation) = ServerFrame.newBuilder().setConversationUpdated(ConversationUpdated.newBuilder().setConversation(c)).build()
    private fun removed(id: Long) = ServerFrame.newBuilder().setConversationRemoved(ConversationRemoved.newBuilder().setConversationId(id)).build()

    private fun validateTopic(topic: String) {
        if (topic.length > 250) throw invalid("topic is too long")
    }

    private fun validateName(name: String) {
        if (name.length > 80) throw invalid("name is too long")
    }

    private fun insertMember(dsl: DSLContext, conversationId: Long, userId: Long): Int =
        dsl.insertInto(MEMBERS).set(MEMBERS.CONVERSATION_ID, conversationId).set(MEMBERS.USER_ID, userId)
            .set(MEMBERS.JOINED_AT, now()).onConflictDoNothing().execute()

    private companion object {
        const val MAX_MEMBERS = 1000
    }
}

/** dm_key prefix of self chats: one per user, workspace and e2ee setting. */
private const val SELF_CHAT = "self:"

fun ConversationsRecord.isSelfChat() = dmKey?.startsWith(SELF_CHAT) == true

/**
 * Small conversations carry their member ids and read receipts (other members' read positions) inline (D5, D11).
 * Bigger ones would fan out O(members^2); clients page members with ListConversationMembers.
 */
const val READ_RECEIPT_MAX_MEMBERS = 50

/** Deletes a conversation and everything in it; returns the object keys of its files, to delete after commit. */
fun deleteConversationData(dsl: DSLContext, conversationId: Long): List<String> {
    dsl.deleteFrom(EVENT_MENTIONS).where(EVENT_MENTIONS.CONVERSATION_ID.eq(conversationId)).execute()
    val keys = dsl.deleteFrom(UPLOADS).where(UPLOADS.CONVERSATION_ID.eq(conversationId)).returning(UPLOADS.OBJECT_KEY).fetch(UPLOADS.OBJECT_KEY)
    dsl.deleteFrom(MLS_WELCOMES).where(MLS_WELCOMES.CONVERSATION_ID.eq(conversationId)).execute()
    dsl.deleteFrom(me.startupme.orbits.db.Tables.JOIN_REQUESTS).where(me.startupme.orbits.db.Tables.JOIN_REQUESTS.CONVERSATION_ID.eq(conversationId)).execute()
    dsl.deleteFrom(EVENTS).where(EVENTS.CONVERSATION_ID.eq(conversationId)).execute()
    dsl.deleteFrom(me.startupme.orbits.db.Tables.SEARCH_DOCS).where(me.startupme.orbits.db.Tables.SEARCH_DOCS.CONVERSATION_ID.eq(conversationId)).execute()
    dsl.deleteFrom(MEMBERS).where(MEMBERS.CONVERSATION_ID.eq(conversationId)).execute()
    dsl.deleteFrom(NOTIFICATION_LEVELS).where(NOTIFICATION_LEVELS.SCOPE.eq(2.toShort()), NOTIFICATION_LEVELS.SCOPE_ID.eq(conversationId)).execute()
    dsl.deleteFrom(CONVERSATIONS).where(CONVERSATIONS.ID.eq(conversationId)).execute()
    return keys
}

fun requireMember(dsl: DSLContext, conversationId: Long, userId: Long): ConversationsRecord =
    dsl.select(CONVERSATIONS.asterisk()).from(CONVERSATIONS)
        .join(MEMBERS).on(MEMBERS.CONVERSATION_ID.eq(CONVERSATIONS.ID), MEMBERS.USER_ID.eq(userId))
        .where(CONVERSATIONS.ID.eq(conversationId))
        .fetchOne()?.into(CONVERSATIONS)
        ?: throw notFound("conversation not found") // also for non-members: do not reveal existence

fun memberIds(dsl: DSLContext, conversationId: Long): List<Long> =
    dsl.select(MEMBERS.USER_ID).from(MEMBERS).where(MEMBERS.CONVERSATION_ID.eq(conversationId)).fetch(MEMBERS.USER_ID)

fun requireWorkspaceMembers(dsl: DSLContext, workspaceId: Long, users: Set<Long>) {
    if (users.isEmpty()) return
    val found = dsl.fetchCount(WORKSPACE_MEMBERS, WORKSPACE_MEMBERS.WORKSPACE_ID.eq(workspaceId), WORKSPACE_MEMBERS.USER_ID.`in`(users))
    if (found != users.size) throw notFound("unknown member")
}

/**
 * Conversations as protos, in id order. Small conversations carry member ids and read receipts. [viewer] gets
 * their last_read_seq, and with [details] their unread_count and a last_message preview.
 */
fun load(dsl: DSLContext, ids: List<Long>, viewer: Long?, withMembers: Boolean = true, details: Boolean = false): List<Conversation> {
    if (ids.isEmpty()) return emptyList()
    val rows = dsl.selectFrom(CONVERSATIONS).where(CONVERSATIONS.ID.`in`(ids)).orderBy(CONVERSATIONS.ID).fetch()
    val counts = dsl.select(MEMBERS.CONVERSATION_ID, DSL.count()).from(MEMBERS)
        .where(MEMBERS.CONVERSATION_ID.`in`(ids)).groupBy(MEMBERS.CONVERSATION_ID).fetchMap(MEMBERS.CONVERSATION_ID, DSL.count())
    val small = ids.filter { (counts[it] ?: 0) <= READ_RECEIPT_MAX_MEMBERS }
    val reads = dsl.select(MEMBERS.CONVERSATION_ID, MEMBERS.USER_ID, MEMBERS.LAST_READ_SEQ).from(MEMBERS)
        .where(MEMBERS.CONVERSATION_ID.`in`(small)).fetchGroups(MEMBERS.CONVERSATION_ID)
    val mine = if (viewer == null) emptyMap() else dsl.select(MEMBERS.CONVERSATION_ID, MEMBERS.LAST_READ_SEQ, MEMBERS.MESSAGE_STYLE).from(MEMBERS)
        .where(MEMBERS.CONVERSATION_ID.`in`(ids), MEMBERS.USER_ID.eq(viewer)).fetchMap(MEMBERS.CONVERSATION_ID)
    val unread = if (viewer == null || !details) emptyMap() else dsl.select(EVENTS.CONVERSATION_ID, DSL.count()).from(EVENTS)
        .join(MEMBERS).on(MEMBERS.CONVERSATION_ID.eq(EVENTS.CONVERSATION_ID), MEMBERS.USER_ID.eq(viewer))
        .where(EVENTS.CONVERSATION_ID.`in`(ids), EVENTS.SEQ.gt(MEMBERS.LAST_READ_SEQ), EVENTS.MESSAGE.isTrue, EVENTS.SENDER_ID.ne(viewer))
        .groupBy(EVENTS.CONVERSATION_ID).fetchMap(EVENTS.CONVERSATION_ID, DSL.count())
    val mentions = if (viewer == null || !details) emptyMap() else unreadMentions(dsl, viewer, listOf(EVENT_MENTIONS.CONVERSATION_ID, DSL.count()))
        .and(EVENT_MENTIONS.CONVERSATION_ID.`in`(ids))
        .groupBy(EVENT_MENTIONS.CONVERSATION_ID).fetchMap(EVENT_MENTIONS.CONVERSATION_ID, DSL.count())
    val last = if (!details) emptyMap() else dsl.select(EVENTS.CONVERSATION_ID, EVENTS.PAYLOAD).distinctOn(EVENTS.CONVERSATION_ID).from(EVENTS)
        .where(EVENTS.CONVERSATION_ID.`in`(ids), EVENTS.MESSAGE.isTrue)
        .orderBy(EVENTS.CONVERSATION_ID, EVENTS.SEQ.desc()).fetchMap(EVENTS.CONVERSATION_ID, EVENTS.PAYLOAD)
    return rows.map { c ->
        val receipts = reads[c.id].orEmpty().associate { it[MEMBERS.USER_ID] to it[MEMBERS.LAST_READ_SEQ] }
        Conversation.newBuilder()
            .setId(c.id)
            .setWorkspaceId(c.workspaceId)
            .setKindValue(c.kind.toInt())
            .setName(c.name)
            .setTopic(c.topic)
            .setE2Ee(c.e2ee)
            .setLastSeq(c.lastSeq)
            .setLastReadSeq(mine[c.id]?.get(MEMBERS.LAST_READ_SEQ) ?: 0)
            .setMessageStyleValue(mine[c.id]?.get(MEMBERS.MESSAGE_STYLE)?.toInt() ?: 0)
            .setCreatedAt(c.createdAt)
            .setMlsEpoch(c.mlsEpoch)
            .setMemberCount(counts[c.id] ?: 0)
            .setArchived(c.archived)
            .setLastActivityAt(c.lastActivityAt)
            .setUnreadCount(unread[c.id] ?: 0)
            .setMentionCount(mentions[c.id] ?: 0)
            .setSelfChat(c.isSelfChat())
            .apply {
                last[c.id]?.let { setLastMessage(Event.parseFrom(it)) }
                if (withMembers && c.id in small) {
                    addAllMemberIds(receipts.keys.sorted())
                    putAllMemberLastReadSeq(receipts)
                }
            }
            .build()
    }
}
