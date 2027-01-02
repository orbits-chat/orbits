package me.startupme.orbits

import me.startupme.orbits.db.Tables.CONVERSATIONS
import me.startupme.orbits.db.Tables.DEVICES
import me.startupme.orbits.db.Tables.EVENTS
import me.startupme.orbits.db.Tables.EVENT_MENTIONS
import me.startupme.orbits.db.Tables.MEMBERS
import me.startupme.orbits.db.Tables.MLS_WELCOMES
import me.startupme.orbits.db.Tables.PUSH_REGISTRATIONS
import me.startupme.orbits.db.Tables.WORKSPACES
import me.startupme.orbits.db.Tables.WORKSPACE_MEMBERS
import me.startupme.orbits.db.tables.records.ConversationsRecord
import me.startupme.orbits.proto.v1.Content
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.Error
import me.startupme.orbits.proto.v1.Event
import me.startupme.orbits.proto.v1.Events
import me.startupme.orbits.proto.v1.GetHistory
import me.startupme.orbits.proto.v1.GetThread
import me.startupme.orbits.proto.v1.Membership
import me.startupme.orbits.proto.v1.MlsWelcome
import me.startupme.orbits.proto.v1.Plain
import me.startupme.orbits.proto.v1.Redact
import me.startupme.orbits.proto.v1.Redacted
import me.startupme.orbits.proto.v1.Send
import me.startupme.orbits.proto.v1.SendResult
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.SubmitCommit
import me.startupme.orbits.proto.v1.Sync
import org.jooq.DSLContext
import org.jooq.exception.DataAccessException
import org.jooq.impl.DSL
import kotlin.random.Random

internal fun eventFrame(event: Event) = ServerFrame.newBuilder().setEvents(Events.newBuilder().addEvents(event)).build()

/** Appends to and reads conversation timelines (D4). */
class Timeline(
    private val db: Db, private val hub: Hub, private val uploads: UploadService, private val webhooks: Webhooks, private val notifier: Notifier,
    private val search: Search, private val moderatorDeletion: ModeratorDeletion,
    private val retentionBots: Set<Long>, private val outbox: Outbox,
) {
    private val questions = TokenBucket(0.2, 4.0)

    suspend fun send(p: Principal, r: Send): SendResult {
        if (r.clientMsgId == 0L) throw invalid("client_msg_id is required")
        return when (r.bodyCase) {
            Send.BodyCase.PLAIN -> {
                if (r.uploadIdsCount > 0) throw invalid("upload_ids is only for e2ee messages; plain messages list attachments in content")
                // Storage checks are network calls, so they happen before the transaction.
                val body = if (r.plain.hasMessage()) {
                    val content = uploads.resolve(p, r.conversationId, r.plain.message.content)
                    r.plain.toBuilder().setMessage(r.plain.message.toBuilder().setContent(content)).build()
                } else r.plain
                append(p, r.conversationId, r.clientMsgId) { dsl, c ->
                    if (c.e2ee) throw invalid("conversation is end-to-end encrypted")
                    if (!body.hasDelete()) requireDmAllowed(dsl, c, p.userId)
                    val thread = if (body.hasMessage() && body.message.threadRootSeq != 0L) body.message.threadRootSeq else null
                    val target = validate(dsl, p, c, body)
                    db.words.check(dsl, p.userId, body.message.content.text, body.edit.content.text)
                    // Mentions to index: all of a message's; only those an edit adds (A7).
                    val mentioned = when {
                        body.hasMessage() -> mentionedUsers(body.message.content)
                        body.hasEdit() -> mentionedUsers(body.edit.content) - mentionedUsers(currentContent(dsl, c.id, message(dsl, c.id, body.edit.targetSeq)!!))
                        else -> emptySet()
                    }
                    Draft(target, { plain = body }, thread, countsAsMessage = body.hasMessage() && thread == null) { seq ->
                        if (mentioned.isNotEmpty()) {
                            val insert = dsl.insertInto(EVENT_MENTIONS, EVENT_MENTIONS.CONVERSATION_ID, EVENT_MENTIONS.SEQ, EVENT_MENTIONS.USER_ID)
                            mentioned.forEach { insert.values(c.id, seq, it) }
                            insert.execute()
                        }
                        if (body.hasMessage()) {
                            uploads.attach(dsl, p, c.id, uploads.ids(body.message.content), seq)
                            if (!p.user.isBot && c.kind.toInt() == Conversation.Kind.DM_VALUE && workspaceAssistant(dsl, c) != null) {
                                if (workspaceAgentSince(dsl, c.workspaceId) == 0L) throw forbidden("workspace agent unavailable")
                                if (!questions.take(p.userId)) throw rateLimited()
                                outbox.enqueue(dsl, Outbox.Kind.QUESTION, c.id, Outbox.pack(seq.toString()))
                            }
                        }
                        if (body.hasDelete()) redactMessage(dsl, c.id, body.delete.targetSeq) else emptyList()
                    }
                }
            }
            Send.BodyCase.CIPHERTEXT -> {
                val ids = r.uploadIdsList.toSet()
                uploads.check(p, r.conversationId, ids)
                append(p, r.conversationId, r.clientMsgId) { dsl, c ->
                    if (!c.e2ee) throw invalid("conversation is not encrypted")
                    requireDmAllowed(dsl, c, p.userId)
                    // A message for an older epoch may be undecryptable for members who already moved on.
                    if (r.ciphertext.epoch != c.mlsEpoch) throw ApiError(Error.Code.EPOCH_CONFLICT, "current epoch is ${c.mlsEpoch}")
                    Draft(null, { ciphertext = r.ciphertext }, countsAsMessage = r.countsAsUnread) { seq ->
                        uploads.attach(dsl, p, c.id, ids, seq)
                        emptyList()
                    }
                }
            }
            else -> throw invalid("body is required")
        }
    }

    /**
     * MLS delivery service ordering (D7): one commit per epoch. The commit becomes a timeline event, so members
     * apply commits in seq order; its Welcome waits in each new device's mailbox until acknowledged.
     */
    suspend fun commit(p: Principal, r: SubmitCommit): SendResult {
        if (r.clientMsgId == 0L) throw invalid("client_msg_id is required")
        if (r.commit.commit.isEmpty) throw invalid("commit is required")
        if (r.welcome.isEmpty != (r.welcomeDeviceIdsCount == 0)) throw invalid("welcome and welcome_device_ids go together")
        val devices = r.welcomeDeviceIdsList.toSet()
        if (devices.size > MAX_WELCOMES) throw invalid("too many welcome devices")
        val welcomes = mutableListOf<Triple<Long, Long, MlsWelcome>>() // user, device, welcome
        val result = append(p, r.conversationId, r.clientMsgId) { dsl, c ->
            welcomes.clear()
            if (!c.e2ee) throw invalid("conversation is not encrypted")
            val moved = dsl.update(CONVERSATIONS).set(CONVERSATIONS.MLS_EPOCH, CONVERSATIONS.MLS_EPOCH.plus(1))
                .where(CONVERSATIONS.ID.eq(c.id), CONVERSATIONS.MLS_EPOCH.eq(r.commit.epoch))
                .execute()
            if (moved == 0) throw ApiError(Error.Code.EPOCH_CONFLICT, "current epoch is ${c.mlsEpoch}")
            if (devices.isNotEmpty()) {
                val owners = dsl.select(DEVICES.ID, DEVICES.USER_ID).from(DEVICES)
                    .join(MEMBERS).on(MEMBERS.USER_ID.eq(DEVICES.USER_ID), MEMBERS.CONVERSATION_ID.eq(c.id))
                    .where(DEVICES.ID.`in`(devices))
                    .fetchMap(DEVICES.ID, DEVICES.USER_ID)
                if (owners.size != devices.size) throw invalid("welcome_device_ids must be devices of conversation members")
                // Their join requests are answered (docs/e2ee-devices.md 4.3).
                dsl.deleteFrom(me.startupme.orbits.db.Tables.JOIN_REQUESTS)
                    .where(me.startupme.orbits.db.Tables.JOIN_REQUESTS.CONVERSATION_ID.eq(c.id), me.startupme.orbits.db.Tables.JOIN_REQUESTS.DEVICE_ID.`in`(devices)).execute()
                for ((device, user) in owners) {
                    val id = dsl.insertInto(MLS_WELCOMES)
                        .set(MLS_WELCOMES.DEVICE_ID, device)
                        .set(MLS_WELCOMES.CONVERSATION_ID, c.id)
                        .set(MLS_WELCOMES.EPOCH, r.commit.epoch + 1)
                        .set(MLS_WELCOMES.DATA, r.welcome.toByteArray())
                        .set(MLS_WELCOMES.CREATED_AT, now())
                        .returning(MLS_WELCOMES.ID).fetchOne()!!.id
                    welcomes += Triple(user, device, MlsWelcome.newBuilder()
                        .setConversationId(c.id).setWelcome(r.welcome).setId(id).setEpoch(r.commit.epoch + 1).build())
                }
            }
            Draft(null, { mlsCommit = r.commit })
        }
        for ((user, device, welcome) in welcomes) hub.pushToDevice(user, device, ServerFrame.newBuilder().setMlsWelcome(welcome).build())
        return result
    }

    /** An author can wipe their own event. Removing someone else's message uses a recorded moderation event. */
    suspend fun redact(p: Principal, r: Redact) {
        if (r.moderationReason.isNotEmpty()) return moderate(p, r)
        val keys = db.tx { dsl ->
            val c = requireMember(dsl, r.conversationId, p.userId)
            val ev = eventForRedaction(dsl, c.id, r.seq)
            if (ev.hasMlsCommit() || ev.hasMembership()) throw invalid("this event cannot be redacted")
            if (ev.senderId != p.userId && !ownsThread(dsl, p.userId, c, ev)) throw forbidden("moderation requires a removal reason")
            if (ev.hasRedacted()) return@tx emptyList()
            wipe(dsl, c.id, ev)
            notifier.queueRetract(dsl, Notifier.Conv(c.id, c.workspaceId, c.kind.toInt(), c.name, c.e2ee), r.seq, memberIds(dsl, c.id))
            uploads.detach(dsl, c.id, ev.seq)
        }
        uploads.deleteObjects(keys)
    }

    /**
     * Support bots the operator listed (ORBITS_RETENTION_BOTS) expire whole inquiries, including the team's answers:
     * plain threads whose root the bot wrote, and groups whose first event is the bot's.
     */
    private fun ownsThread(dsl: DSLContext, bot: Long, c: ConversationsRecord, ev: Event): Boolean {
        if (bot !in retentionBots || !ev.hasPlain()) return false
        fun event(seq: Long) = dsl.select(EVENTS.PAYLOAD).from(EVENTS).where(EVENTS.CONVERSATION_ID.eq(c.id), EVENTS.SEQ.eq(seq))
            .fetchOne(EVENTS.PAYLOAD)?.let(Event::parseFrom)
        if (c.kind.toInt() == Conversation.Kind.GROUP_VALUE) return event(1)?.senderId == bot
        val message = if (ev.plain.hasEdit()) event(ev.plain.edit.targetSeq) else ev
        // A wiped message keeps its thread in the marker only when it was moderated, so erase edits before messages.
        val root = message?.takeIf { it.hasPlain() && it.plain.hasMessage() }?.plain?.message?.threadRootSeq ?: return false
        return root != 0L && event(root)?.senderId == bot
    }

    private fun eventForRedaction(dsl: DSLContext, conversationId: Long, seq: Long): Event =
        dsl.select(EVENTS.PAYLOAD).from(EVENTS).where(EVENTS.CONVERSATION_ID.eq(conversationId), EVENTS.SEQ.eq(seq))
            .forUpdate().fetchOne(EVENTS.PAYLOAD)?.let(Event::parseFrom) ?: throw notFound("event not found")

    private suspend fun moderate(p: Principal, r: Redact) {
        val reason = r.moderationReason.trim()
        if (reason.isEmpty() || reason.length > 240 || reason.any { it.isISOControl() }) throw invalid("moderation reason must be 1 to 240 characters on one line")
        val marker = Redacted.newBuilder().setTargetSeq(r.seq).setModerationReason(reason).build()
        append(p, r.conversationId, Random.nextLong(1, Long.MAX_VALUE)) { dsl, c ->
            requireWorkspaceScope(dsl, c.workspaceId, p.userId, Scopes.MESSAGES_MODERATE)
            val enabled = dsl.select(WORKSPACES.MODERATOR_DELETION_ENABLED).from(WORKSPACES)
                .where(WORKSPACES.ID.eq(c.workspaceId)).fetchOne(WORKSPACES.MODERATOR_DELETION_ENABLED) == true
            if (!moderatorDeletion.allows(enabled)) throw forbidden("moderator deletion is disabled")
            Draft(r.seq, { redacted = marker }) {
                val target = eventForRedaction(dsl, c.id, r.seq)
                if (target.senderId == p.userId) throw invalid("use author deletion for your own message")
                if (!target.hasCiphertext() && !(target.hasPlain() && target.plain.hasMessage())) throw invalid("only a live message can be moderated")
                wipe(dsl, c.id, target, marker.toBuilder().clearTargetSeq().setThreadRootSeq(target.plain.message.threadRootSeq).build())
                notifier.queueRetract(dsl, Notifier.Conv(c.id, c.workspaceId, c.kind.toInt(), c.name, c.e2ee), r.seq, memberIds(dsl, c.id))
                redactMessage(dsl, c.id, r.seq) // wipe plain edits and detach the original's uploads
            }
        }
    }

    /** What an append writes: the target seq, the event body, and work after insert that returns object keys to delete. */
    private class Draft(
        val target: Long?,
        val fill: Event.Builder.() -> Unit,
        val threadRoot: Long? = null,
        val countsAsMessage: Boolean = false, // for unread counts and previews
        val after: (Long) -> List<String> = { emptyList() },
    )

    /**
     * A server-written Membership event. [before] changes membership ahead of the insert (joins, so the new member
     * hears it), [after] behind it (leaves, so the event is written while the user is still a member).
     */
    suspend fun membership(
        p: Principal, conversationId: Long, change: Membership.Change, userId: Long,
        actorMustBeMember: Boolean = true,
        after: ((DSLContext, ConversationsRecord) -> Unit)? = null,
        before: (DSLContext, ConversationsRecord) -> Unit = { _, _ -> },
    ): SendResult = append(p, conversationId, Random.nextLong(1, Long.MAX_VALUE), actorMustBeMember) { dsl, c ->
        before(dsl, c)
        membershipDraft(change, userId, p.userId) { after?.invoke(dsl, c); emptyList() }
    }

    /** Proactive turns cannot supply mentions, attachments, actions or a different destination. */
    internal fun agentPost(dsl: DSLContext, p: Principal, id: Long, root: Long, text: String, stream: Long = 0): SendResult {
        val c = requireMember(dsl, id, p.userId)
        if (c.e2ee || c.archived || c.workspaceId != p.agentWorkspace) throw forbidden("agent access denied")
        requireDmAllowed(dsl, c, p.userId)
        val body = Plain.newBuilder().apply {
            messageBuilder.setThreadRootSeq(root).setStreamId(stream).contentBuilder.text = text
        }.build()
        validate(dsl, p, c, body)
        val draft = Draft(null, { plain = body }, root.takeIf { it != 0L }, countsAsMessage = root == 0L)
        val (event, members) = writeEvent(dsl, c, p.userId, p.deviceId, Random.nextLong(1, Long.MAX_VALUE), draft, mutableListOf())
        afterCommit { publishEvent(event, members) }
        return SendResult.newBuilder().setConversationId(id).setSeq(event.seq).setCreatedAt(event.createdAt).build()
    }

    /** Commit the event with the membership and publish only after commit. */
    internal fun channelJoined(dsl: DSLContext, channel: ConversationsRecord, actorId: Long, deviceId: Long, userId: Long) {
        val (event, members) = writeEvent(dsl, channel, actorId, deviceId, Random.nextLong(1, Long.MAX_VALUE),
            membershipDraft(Membership.Change.JOINED, userId, actorId), mutableListOf())
        afterCommit { publishEvent(event, members) }
    }

    private fun membershipDraft(change: Membership.Change, userId: Long, actorId: Long, after: (Long) -> List<String> = { emptyList() }) =
        Draft(null, { membership = Membership.newBuilder().setChange(change).setUserId(userId).setActorId(actorId).build() }, after = after)

    private suspend fun append(
        p: Principal, conversationId: Long, clientMsgId: Long, actorMustBeMember: Boolean = true,
        prepare: (DSLContext, ConversationsRecord) -> Draft,
    ): SendResult {
        // A concurrent retry with the same client_msg_id loses on the dedup index; the second attempt returns the winner.
        repeat(2) { attempt ->
            try {
                return appendOnce(p, conversationId, clientMsgId, actorMustBeMember, prepare)
            } catch (e: DataAccessException) {
                if (!e.isUniqueViolation() || attempt == 1) throw e
            }
        }
        error("unreachable")
    }

    private suspend fun appendOnce(
        p: Principal, conversationId: Long, clientMsgId: Long, actorMustBeMember: Boolean,
        prepare: (DSLContext, ConversationsRecord) -> Draft,
    ): SendResult {
        val deletedKeys = mutableListOf<String>()
        val queued = System.nanoTime()
        val (event, members) = db.tx { dsl ->
            Metrics.appendTime("db_wait", queued)
            deletedKeys.clear()
            val dup = dsl.select(EVENTS.CONVERSATION_ID, EVENTS.PAYLOAD).from(EVENTS)
                .where(EVENTS.SENDER_DEVICE_ID.eq(p.deviceId), EVENTS.CLIENT_MSG_ID.eq(clientMsgId))
                .fetchOne()
            if (dup != null) {
                if (dup.value1() != conversationId) throw invalid("client_msg_id was already used")
                return@tx Event.parseFrom(dup.value2()) to null
            }
            val c = if (actorMustBeMember) requireMember(dsl, conversationId, p.userId)
                else dsl.selectFrom(CONVERSATIONS).where(CONVERSATIONS.ID.eq(conversationId)).fetchOne() ?: throw notFound("conversation not found")
            if (c.archived) throw invalid("conversation is archived")
            writeEvent(dsl, c, p.userId, p.deviceId, clientMsgId, prepare(dsl, c), deletedKeys)
        }
        Metrics.appendTime("through_commit", queued)
        uploads.deleteObjects(deletedKeys)
        if (members != null) publishEvent(event, members)
        Metrics.appendTime("through_publish", queued)
        return SendResult.newBuilder()
            .setConversationId(event.conversationId).setSeq(event.seq).setCreatedAt(event.createdAt).build()
    }

    private fun writeEvent(dsl: DSLContext, c: ConversationsRecord, actorId: Long, deviceId: Long, clientMsgId: Long,
                           draft: Draft, deletedKeys: MutableList<String>): Pair<Event, List<Long>> {
        // The row lock taken here serializes appends per conversation until commit.
        val createdAt = now()
        val started = System.nanoTime()
        val seq = dsl.update(CONVERSATIONS).set(CONVERSATIONS.LAST_SEQ, CONVERSATIONS.LAST_SEQ.plus(1))
            .set(CONVERSATIONS.LAST_ACTIVITY_AT, createdAt)
            .where(CONVERSATIONS.ID.eq(c.id))
            .returning(CONVERSATIONS.LAST_SEQ).fetchOne()!!.lastSeq
        val numbered = System.nanoTime()
        afterCommit {
            Metrics.appendTime("number_to_commit", numbered)
            Metrics.appendTime("sequence_update", started, numbered)
        }
        val event = Event.newBuilder()
            .setConversationId(c.id)
            .setSeq(seq)
            .setSenderId(actorId)
            .setSenderDeviceId(deviceId)
            .setCreatedAt(createdAt)
            .setClientMsgId(clientMsgId)
            .apply(draft.fill)
            .build()
        val insert = dsl.insertInto(EVENTS)
            .set(EVENTS.CONVERSATION_ID, c.id)
            .set(EVENTS.SEQ, seq)
            .set(EVENTS.SENDER_DEVICE_ID, deviceId)
            .set(EVENTS.CLIENT_MSG_ID, clientMsgId)
            .set(EVENTS.TARGET_SEQ, draft.target)
            .set(EVENTS.THREAD_ROOT_SEQ, draft.threadRoot)
            .set(EVENTS.SENDER_ID, actorId)
            .set(EVENTS.CREATED_AT, createdAt)
            .set(EVENTS.MESSAGE, draft.countsAsMessage)
            .set(EVENTS.PAYLOAD, event.toByteArray())
        // A leave changes membership in draft.after; other events can return the audience with the insert.
        val audience = if (event.hasMembership()) {
            insert.execute()
            null
        } else {
            val users = DSL.select(MEMBERS.USER_ID).from(MEMBERS).where(MEMBERS.CONVERSATION_ID.eq(c.id))
            val push = DSL.exists(DSL.selectOne().from(PUSH_REGISTRATIONS).where(PUSH_REGISTRATIONS.USER_ID.`in`(users)))
            insert.returningResult(DSL.array(users), push).fetchSingle()
        }
        deletedKeys += draft.after(seq)
        val members = audience?.value1()?.asList() ?: memberIds(dsl, c.id)
        if (!c.e2ee) search.onAppend(c.id)
        // Outgoing work is queued in this transaction: it happens exactly when the event exists.
        webhooks.enqueue(dsl, members, actorId) { eventFrame(event) }
        // Membership changes can notify a user no longer in the audience.
        if (audience?.value2() != false) notifier.enqueue(dsl, event, c.id, draft.countsAsMessage)
        return event to members
    }

    private fun publishEvent(event: Event, members: List<Long>) {
        // Published after commit, so concurrent sends may arrive out of seq order; clients fill gaps with Sync.
        hub.publish(members, eventFrame(event))
        Metrics.count("orbits_events_total", "kind", event.bodyCase.name.lowercase())
    }

    /** Plain delete: wipes the message and its edits; returns the object keys of its attachments. */
    private fun redactMessage(dsl: DSLContext, conversationId: Long, targetSeq: Long): List<String> {
        val rows = dsl.select(EVENTS.PAYLOAD).from(EVENTS)
            .where(EVENTS.CONVERSATION_ID.eq(conversationId), EVENTS.SEQ.eq(targetSeq).or(EVENTS.TARGET_SEQ.eq(targetSeq)))
            .fetch(EVENTS.PAYLOAD)
        rows.map(Event::parseFrom).filter { it.hasPlain() && (it.plain.hasMessage() || it.plain.hasEdit()) }.forEach { wipe(dsl, conversationId, it) }
        return uploads.detach(dsl, conversationId, targetSeq)
    }

    private fun mentionedUsers(c: Content): Set<Long> = c.mentionsList.filter { it.hasUserId() }.map { it.userId }.toSet()

    private fun wipe(dsl: DSLContext, conversationId: Long, ev: Event, redacted: Redacted = Redacted.getDefaultInstance()) {
        dsl.deleteFrom(EVENT_MENTIONS).where(EVENT_MENTIONS.CONVERSATION_ID.eq(conversationId), EVENT_MENTIONS.SEQ.eq(ev.seq)).execute()
        dsl.update(EVENTS).set(EVENTS.PAYLOAD, ev.toBuilder().setRedacted(redacted).build().toByteArray())
            .set(EVENTS.MESSAGE, false) // a wiped message no longer counts as unread or shows as a preview
            .where(EVENTS.CONVERSATION_ID.eq(conversationId), EVENTS.SEQ.eq(ev.seq))
            .execute()
        Erased.MESSAGE.log(dsl, conversationId, ev.seq)
        search.forget(dsl, conversationId, ev.seq) // take the event lock before removing asynchronously indexed tokens
    }

    /** After a restore: wipes one message or edit again, with its attachments. */
    suspend fun eraseAgain(conversationId: Long, seq: Long) {
        val keys = db.tx { dsl ->
            val ev = dsl.select(EVENTS.PAYLOAD).from(EVENTS).where(EVENTS.CONVERSATION_ID.eq(conversationId), EVENTS.SEQ.eq(seq))
                .forUpdate().fetchOne(EVENTS.PAYLOAD)?.let(Event::parseFrom) ?: return@tx emptyList()
            if (!ev.hasRedacted()) wipe(dsl, conversationId, ev)
            uploads.detach(dsl, conversationId, seq)
        }
        uploads.deleteObjects(keys)
    }

    /** Events after each cursor, oldest first. has_more means: send Sync again with the new cursors. */
    suspend fun sync(p: Principal, r: Sync): Events {
        if (r.cursorsCount > MAX_CURSORS) throw invalid("too many cursors")
        val limit = if (r.limitPerConversation <= 0) 100 else minOf(r.limitPerConversation, 500)
        return db.tx { dsl ->
            val mine = dsl.select(MEMBERS.CONVERSATION_ID).from(MEMBERS)
                .where(MEMBERS.USER_ID.eq(p.userId)).fetchSet(MEMBERS.CONVERSATION_ID)
            val out = Events.newBuilder()
            var bytes = 0
            // shortcut: one query per cursor; batch with a LATERAL join if sync gets slow for users in many conversations.
            for (cursor in r.cursorsList) {
                if (cursor.conversationId !in mine) continue
                if (bytes > MAX_RESPONSE_BYTES) { out.hasMore = true; break }
                val rows = dsl.select(EVENTS.PAYLOAD).from(EVENTS)
                    .where(EVENTS.CONVERSATION_ID.eq(cursor.conversationId), EVENTS.SEQ.gt(cursor.lastSeq))
                    .orderBy(EVENTS.SEQ).limit(limit + 1)
                    .fetch(EVENTS.PAYLOAD)
                if (rows.size > limit) out.hasMore = true
                rows.take(limit).forEach { bytes += it.size; out.addEvents(Event.parseFrom(it)) }
            }
            out.build()
        }
    }

    /** Events before before_seq (0 = latest), or around around_seq, returned oldest first. */
    suspend fun history(p: Principal, r: GetHistory): Events {
        val limit = if (r.limit <= 0) 50 else minOf(r.limit, 200)
        if (r.aroundSeq > 0) return around(p, r.conversationId, r.aroundSeq, limit)
        val before = if (r.beforeSeq <= 0) Long.MAX_VALUE else r.beforeSeq
        return db.tx { dsl ->
            requireMember(dsl, r.conversationId, p.userId)
            val rows = dsl.select(EVENTS.PAYLOAD).from(EVENTS)
                .where(EVENTS.CONVERSATION_ID.eq(r.conversationId), EVENTS.SEQ.lt(before))
                .orderBy(EVENTS.SEQ.desc()).limit(limit + 1)
                .fetch(EVENTS.PAYLOAD)
            Events.newBuilder()
                .setHasMore(rows.size > limit)
                .addAllEvents(rows.take(limit).reversed().map(Event::parseFrom))
                .build()
        }
    }

    /** Validates a plain event against the timeline; returns the seq it targets, if any. */
    private fun validate(dsl: DSLContext, p: Principal, c: ConversationsRecord, plain: Plain): Long? = when (plain.kindCase) {
        Plain.KindCase.MESSAGE -> {
            val m = plain.message
            validate(m.content, editing = false, bot = p.user.isBot)
            checkMentions(dsl, c, p.userId, m.content)
            if (m.threadRootSeq != 0L) {
                val root = message(dsl, c.id, m.threadRootSeq) ?: throw invalid("thread root not found")
                if (root.plain.message.threadRootSeq != 0L) throw invalid("threads cannot nest")
            }
            if (m.replyToSeq != 0L) message(dsl, c.id, m.replyToSeq) ?: throw invalid("reply target not found")
            null
        }
        Plain.KindCase.EDIT -> {
            val target = message(dsl, c.id, plain.edit.targetSeq) ?: throw notFound("message not found")
            if (target.senderId != p.userId) throw forbidden("only the sender can edit a message")
            validate(plain.edit.content, editing = true, bot = p.user.isBot)
            checkMentions(dsl, c, p.userId, plain.edit.content)
            plain.edit.targetSeq
        }
        Plain.KindCase.DELETE -> {
            val target = message(dsl, c.id, plain.delete.targetSeq) ?: throw notFound("message not found")
            if (target.senderId != p.userId) throw forbidden("only the author can delete a message; use moderation with a reason")
            plain.delete.targetSeq
        }
        Plain.KindCase.REACTION -> {
            message(dsl, c.id, plain.reaction.targetSeq) ?: throw notFound("message not found")
            val emoji = plain.reaction.emoji
            if (emoji.isEmpty() || emoji.toByteArray().size > 64 || emoji.any { it.isWhitespace() }) throw invalid("emoji is invalid")
            plain.reaction.targetSeq
        }
        Plain.KindCase.ACTION -> {
            val a = plain.action
            val target = message(dsl, c.id, a.targetSeq) ?: throw notFound("message not found")
            val offered = currentContent(dsl, c.id, target).blocksList.any { b ->
                when {
                    b.hasButton() -> b.button.actionId == a.actionId && b.button.value == a.value
                    b.hasSelect() -> b.select.actionId == a.actionId && b.select.optionsList.any { it.value == a.value }
                    else -> false
                }
            }
            if (!offered) throw invalid("the message offers no such action")
            a.targetSeq
        }
        else -> throw invalid("kind is required")
    }

    internal fun reportEvidence(dsl: DSLContext, actor: Long, request: me.startupme.orbits.proto.v1.SubmitReport): String? {
        val c = requireMember(dsl, request.conversationId, actor)
        if (c.e2ee) throw forbidden("encrypted messages cannot be reported")
        val event = message(dsl, c.id, request.seq)?.takeIf { it.senderId == request.userId }
            ?: throw notFound("message not found")
        return if (request.includeText) currentContent(dsl, c.id, event).text else null
    }

    /** A message's content after its latest edit (bots edit messages to update their blocks). */
    private fun currentContent(dsl: DSLContext, conversationId: Long, message: Event): Content =
        dsl.select(EVENTS.PAYLOAD).from(EVENTS)
            .where(EVENTS.CONVERSATION_ID.eq(conversationId), EVENTS.TARGET_SEQ.eq(message.seq))
            .orderBy(EVENTS.SEQ.desc())
            .fetch(EVENTS.PAYLOAD)
            .asSequence().map(Event::parseFrom).firstOrNull { it.hasPlain() && it.plain.hasEdit() }
            ?.plain?.edit?.content
            ?: message.plain.message.content

    /** The live (not deleted) MessagePosted at seq, or null. */
    private fun message(dsl: DSLContext, conversationId: Long, seq: Long): Event? =
        dsl.select(EVENTS.PAYLOAD).from(EVENTS)
            .where(EVENTS.CONVERSATION_ID.eq(conversationId), EVENTS.SEQ.eq(seq))
            .fetchOne(EVENTS.PAYLOAD)
            ?.let(Event::parseFrom)
            ?.takeIf { it.hasPlain() && it.plain.hasMessage() }

    private suspend fun around(p: Principal, conversationId: Long, seq: Long, limit: Int): Events = db.tx { dsl ->
        requireMember(dsl, conversationId, p.userId)
        val half = limit / 2
        val older = dsl.select(EVENTS.PAYLOAD).from(EVENTS)
            .where(EVENTS.CONVERSATION_ID.eq(conversationId), EVENTS.SEQ.lt(seq))
            .orderBy(EVENTS.SEQ.desc()).limit(half + 1).fetch(EVENTS.PAYLOAD)
        val newer = dsl.select(EVENTS.PAYLOAD).from(EVENTS)
            .where(EVENTS.CONVERSATION_ID.eq(conversationId), EVENTS.SEQ.ge(seq))
            .orderBy(EVENTS.SEQ).limit(limit - half + 1).fetch(EVENTS.PAYLOAD)
        Events.newBuilder()
            .setHasMore(older.size > half)
            .setHasNewer(newer.size > limit - half)
            .addAllEvents((older.take(half).reversed() + newer.take(limit - half)).map(Event::parseFrom))
            .build()
    }

    /** The thread's root, replies, and events targeting them (edits, deletes, reactions, actions), oldest first. */
    suspend fun thread(p: Principal, r: GetThread): Events {
        val limit = if (r.limit <= 0) 100 else minOf(r.limit, 500)
        return db.tx { dsl ->
            val c = requireMember(dsl, r.conversationId, p.userId)
            if (c.e2ee) throw invalid("threads of e2ee conversations are only visible to clients")
            val replies = dsl.select(EVENTS.SEQ).from(EVENTS).where(EVENTS.CONVERSATION_ID.eq(c.id), EVENTS.THREAD_ROOT_SEQ.eq(r.rootSeq))
            val rows = dsl.select(EVENTS.PAYLOAD).from(EVENTS)
                .where(
                    EVENTS.CONVERSATION_ID.eq(c.id), EVENTS.SEQ.gt(r.afterSeq),
                    EVENTS.SEQ.eq(r.rootSeq).or(EVENTS.THREAD_ROOT_SEQ.eq(r.rootSeq))
                        .or(EVENTS.TARGET_SEQ.eq(r.rootSeq)).or(EVENTS.TARGET_SEQ.`in`(replies)),
                )
                .orderBy(EVENTS.SEQ).limit(limit + 1).fetch(EVENTS.PAYLOAD)
            Events.newBuilder().setHasMore(rows.size > limit).addAllEvents(rows.take(limit).map(Event::parseFrom)).build()
        }
    }

    /** Mentioned users must be in the workspace; channel links cannot probe channels the sender hasn't joined. */
    private fun checkMentions(dsl: DSLContext, c: ConversationsRecord, sender: Long, content: Content) {
        val users = content.mentionsList.filter { it.hasUserId() }.map { it.userId }.toSet()
        if (users.isNotEmpty()) {
            val found = dsl.fetchCount(WORKSPACE_MEMBERS, WORKSPACE_MEMBERS.WORKSPACE_ID.eq(c.workspaceId), WORKSPACE_MEMBERS.USER_ID.`in`(users))
            if (found != users.size) throw invalid("a mentioned user is not in this workspace")
        }
        val channels = content.mentionsList.filter { it.hasChannelId() }.map { it.channelId }.toSet()
        if (channels.isNotEmpty()) {
            val found = dsl.fetchCount(dsl.selectOne().from(CONVERSATIONS).join(MEMBERS).on(MEMBERS.CONVERSATION_ID.eq(CONVERSATIONS.ID))
                .where(CONVERSATIONS.WORKSPACE_ID.eq(c.workspaceId), CONVERSATIONS.KIND.eq(Conversation.Kind.CHANNEL_VALUE.toShort()),
                    CONVERSATIONS.ID.`in`(channels), MEMBERS.USER_ID.eq(sender)))
            if (found != channels.size) throw invalid("a mentioned channel is not available")
        }
    }

    private fun validate(c: Content, editing: Boolean, bot: Boolean) {
        val textBytes = c.textBytes.size()
        if (textBytes > MAX_TEXT_BYTES) throw invalid("text is too long")
        if (c.blocksCount > 0) validateBlocks(c, bot)
        if (editing && c.attachmentsCount > 0) throw invalid("attachments cannot be edited")
        if (c.text.isBlank() && c.attachmentsCount == 0 && c.blocksCount == 0) throw invalid("message is empty")
        if (c.mentionsList.any { it.offset.toLong() + it.length.toLong() > textBytes }) throw invalid("mention is out of range")
    }

    private fun validateBlocks(c: Content, bot: Boolean) {
        if (!bot) throw forbidden("only bots can send blocks")
        if (c.blocksCount > MAX_BLOCKS) throw invalid("at most $MAX_BLOCKS blocks")
        val ids = mutableSetOf<String>()
        fun check(ok: Boolean, what: String) { if (!ok) throw invalid("block: $what") }
        for (b in c.blocksList) {
            val actionId = when {
                b.hasButton() -> b.button.also {
                    check(it.label.length in 1..75, "button label must be 1 to 75 characters")
                    check(it.value.length <= 2000, "button value is too long")
                }.actionId
                b.hasSelect() -> b.select.also {
                    check(it.placeholder.length <= 75, "placeholder is too long")
                    check(it.optionsCount in 1..100, "a select needs 1 to 100 options")
                    check(it.optionsList.all { o -> o.label.length in 1..75 && o.value.length <= 2000 }, "option label or value out of range")
                }.actionId
                else -> throw invalid("block: kind is required")
            }
            check(actionId.length in 1..64, "action_id must be 1 to 64 characters")
            check(ids.add(actionId), "duplicate action_id $actionId")
        }
    }

    private companion object {
        const val MAX_WELCOMES = 1000
        const val MAX_BLOCKS = 25
        const val MAX_TEXT_BYTES = 16 * 1024
        const val MAX_CURSORS = 1000
        const val MAX_RESPONSE_BYTES = 1024 * 1024
    }
}
