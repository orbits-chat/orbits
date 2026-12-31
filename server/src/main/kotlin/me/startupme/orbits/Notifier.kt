package me.startupme.orbits

import me.startupme.orbits.db.Tables.CONVERSATIONS
import me.startupme.orbits.db.Tables.EVENTS
import me.startupme.orbits.db.Tables.EVENT_MENTIONS
import me.startupme.orbits.db.Tables.MEMBERS
import me.startupme.orbits.db.Tables.NOTIFICATION_LEVELS
import me.startupme.orbits.db.Tables.NOTIFICATION_SETTINGS
import me.startupme.orbits.db.Tables.PUSH_REGISTRATIONS
import me.startupme.orbits.db.Tables.SESSIONS
import me.startupme.orbits.db.Tables.THREAD_READS
import me.startupme.orbits.db.Tables.USERS
import me.startupme.orbits.db.Tables.WORKSPACE_GRANTS
import me.startupme.orbits.db.Tables.WORKSPACE_PROFILES
import me.startupme.orbits.db.Tables.WORKSPACES
import me.startupme.orbits.db.tables.records.NotificationSettingsRecord
import me.startupme.orbits.db.tables.records.PushRegistrationsRecord
import me.startupme.orbits.proto.v1.PushRegistration.Channel
import me.startupme.orbits.proto.v1.BadgeMode
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.Event
import me.startupme.orbits.proto.v1.Membership
import me.startupme.orbits.proto.v1.NotificationLevel
import me.startupme.orbits.proto.v1.PushPayload
import me.startupme.orbits.proto.v1.PushPayload.Kind
import org.jooq.DSLContext
import org.jooq.SelectField
import org.jooq.impl.DSL
import org.slf4j.LoggerFactory
import java.time.ZoneId
import java.time.ZonedDateTime

/** Delivers one decided push to one device (PushDelivery: Web Push, UnifiedPush, gateway). Called by the outbox. */
fun interface PushDispatcher {
    suspend fun deliver(reg: PushRegistrationsRecord, payload: PushPayload): PushDelivery.Result
}

class LoggingDispatcher : PushDispatcher {
    private val log = LoggerFactory.getLogger(LoggingDispatcher::class.java)
    override suspend fun deliver(reg: PushRegistrationsRecord, payload: PushPayload): PushDelivery.Result {
        log.debug("push {} to device {}", payload.kind, reg.deviceId)
        return PushDelivery.Result.OK
    }
}

/**
 * Decides who gets which push (docs/notifications.md section 1 and 2), off the request path. Events are queued as a
 * NOTIFY job in their own transaction; the decision turns it into one PUSH job per device in one transaction, so a
 * crash neither loses nor doubles pushes. Other triggers decide after their commit. Users without a push registration
 * cost one query and nothing else.
 */
class Notifier(
    private val db: Db, private val hub: Hub, private val outbox: Outbox, private val previews: Boolean,
    private val pushDelayMillis: Long = 0, // message pushes wait this long, and are dropped if read meanwhile
) : AutoCloseable {
    data class Conv(val id: Long, val workspaceId: Long, val kind: Int, val name: String, val e2ee: Boolean)
    data class Push(val deviceId: Long, val payload: PushPayload, val immediate: Boolean = false)

    private fun PushRegistrationsRecord.isFcm() = channel.toInt() == Channel.FCM_VALUE

    private val log = LoggerFactory.getLogger(Notifier::class.java)

    private fun enqueue(dsl: DSLContext, push: Push) =
        outbox.enqueue(dsl, Outbox.Kind.PUSH, push.deviceId, push.payload.toByteArray(), if (!push.immediate && push.payload.kind in DELAYED) pushDelayMillis else 0)

    /** Waits until queued decisions and the pushes they queued are done (tests). */
    suspend fun drain() = outbox.drain()

    override fun close() {}

    // ---- triggers

    /** In the event's transaction. Events that never notify queue nothing. */
    fun enqueue(dsl: DSLContext, e: Event, conversationId: Long, countsAsMessage: Boolean) {
        val notifies = e.hasMembership() || e.hasCiphertext() ||
            (e.hasPlain() && (e.plain.hasMessage() || e.plain.hasEdit() || e.plain.hasDelete() || (e.plain.hasReaction() && !e.plain.reaction.removed)))
        if (notifies) outbox.enqueue(dsl, Outbox.Kind.NOTIFY, conversationId, Outbox.pack(e.seq.toString(), countsAsMessage.toString()))
    }

    /** The NOTIFY job: decide, then queue the pushes and finish the job in one transaction. */
    suspend fun runNotify(job: me.startupme.orbits.db.tables.records.OutboxRecord): Outbox.Outcome {
        val (seq, counts) = Outbox.unpack(job.payload)
        val loaded = db.tx { dsl ->
            val row = dsl.select(CONVERSATIONS.WORKSPACE_ID, CONVERSATIONS.KIND, CONVERSATIONS.NAME, CONVERSATIONS.E2EE, EVENTS.PAYLOAD)
                .from(CONVERSATIONS).join(EVENTS).on(EVENTS.CONVERSATION_ID.eq(CONVERSATIONS.ID))
                .where(CONVERSATIONS.ID.eq(job.target), EVENTS.SEQ.eq(seq.toLong())).fetchOne() ?: return@tx null
            val c = Conv(job.target, row.value1(), row.value2().toInt(), row.value3(), row.value4())
            val event = Event.parseFrom(row.value5())
            val members = when {
                event.hasMembership() -> emptyList() // targets the affected user directly
                event.hasCiphertext() -> dsl.select(MEMBERS.USER_ID).from(MEMBERS)
                    .where(MEMBERS.CONVERSATION_ID.eq(c.id)).limit(E2EE_PUSH_MAX_MEMBERS + 1).fetch(MEMBERS.USER_ID)
                // Filter online non-Android users before fetching addresses or resolving mentions.
                // Silent retractions still target every registered member, including the author.
                else -> dsl.select(MEMBERS.USER_ID, PUSH_REGISTRATIONS.CHANNEL).from(MEMBERS)
                    .join(PUSH_REGISTRATIONS).on(PUSH_REGISTRATIONS.USER_ID.eq(MEMBERS.USER_ID))
                    .where(MEMBERS.CONVERSATION_ID.eq(c.id)).fetch().mapNotNull { device ->
                        device.value1().takeIf { event.plain.hasDelete() || device.value2().toInt() == Channel.FCM_VALUE || !hub.isActive(it) }
                    }.distinct()
            }
            Triple(c, event, members)
        } ?: return Outbox.Outcome.DONE // the conversation or event is gone
        val (c, e, members) = loaded
        return finish(job, decide(e, c, members, counts.toBoolean()))
    }

    // Other triggers are queued in their own transaction too (TRIGGER jobs), and only when someone could get a push.

    fun queueRetract(dsl: DSLContext, c: Conv, seq: Long, users: List<Long>) {
        if (users.isNotEmpty() && hasPushTargets(dsl, users)) trigger(dsl, "retract", *c.fields(), seq.toString(), users.joinToString(","))
    }

    /** E2: the reader's other devices clear the conversation (or only [threadRoot]'s thread) and update their badge. */
    fun queueRead(dsl: DSLContext, p: Principal, c: Conv, seq: Long, threadRoot: Long = 0) {
        if (hasPushTargets(dsl, listOf(p.userId), exceptDevice = p.deviceId)) {
            enqueueRead(dsl, p, c, seq, threadRoot)
        }
    }

    internal fun enqueueRead(dsl: DSLContext, p: Principal, c: Conv, seq: Long, threadRoot: Long = 0) =
        trigger(dsl, "read", *c.fields(), seq.toString(), p.userId.toString(), p.deviceId.toString(), threadRoot.toString())

    fun queueAppInstalled(dsl: DSLContext, workspaceId: Long, appName: String) = trigger(dsl, "app", workspaceId.toString(), appName)

    fun queueScopesChanged(dsl: DSLContext, userId: Long, workspaceId: Long) {
        if (hasPushTargets(dsl, listOf(userId))) trigger(dsl, "scopes", userId.toString(), workspaceId.toString())
    }

    /** D1: tell the user's other devices; cannot be turned off. */
    fun queueNewDevice(dsl: DSLContext, userId: Long, deviceId: Long, deviceName: String) {
        if (hasPushTargets(dsl, listOf(userId), exceptDevice = deviceId)) trigger(dsl, "device", userId.toString(), deviceId.toString(), deviceName)
    }

    private fun trigger(dsl: DSLContext, vararg fields: String) = outbox.enqueue(dsl, Outbox.Kind.TRIGGER, 0, Outbox.pack(*fields))

    private fun hasPushTargets(dsl: DSLContext, users: List<Long>, exceptDevice: Long? = null) = dsl.fetchExists(PUSH_REGISTRATIONS,
        PUSH_REGISTRATIONS.USER_ID.`in`(users), if (exceptDevice != null) PUSH_REGISTRATIONS.DEVICE_ID.ne(exceptDevice) else DSL.noCondition())

    private fun Conv.fields() = arrayOf(id.toString(), workspaceId.toString(), kind.toString(), name, e2ee.toString())
    private fun conv(f: List<String>, at: Int) = Conv(f[at].toLong(), f[at + 1].toLong(), f[at + 2].toInt(), f[at + 3], f[at + 4].toBoolean())
    private fun at(c: Conv, seq: String) = Event.newBuilder().setConversationId(c.id).setSeq(seq.toLong()).build()

    /** The TRIGGER job: decide, then queue the pushes and finish the job in one transaction. */
    suspend fun runTrigger(job: me.startupme.orbits.db.tables.records.OutboxRecord): Outbox.Outcome {
        val f = Outbox.unpack(job.payload)
        val pushes = when (f[0]) {
            "retract" -> conv(f, 1).let { c -> send(f[7].split(',').associate { it.toLong() to Kind.RETRACT }, c, at(c, f[6])) }
            // Jobs queued before thread reads have no ninth field.
            "read" -> conv(f, 1).let { c -> send(mapOf(f[7].toLong() to Kind.READ), c, at(c, f[6]), exceptDevice = f[8].toLong(), readThread = f.getOrNull(9)?.toLong() ?: 0) }
            "app" -> {
                val workspaceId = f[1].toLong()
                val admins = db.tx { dsl ->
                    dsl.selectDistinct(WORKSPACE_GRANTS.USER_ID).from(WORKSPACE_GRANTS)
                        .where(WORKSPACE_GRANTS.WORKSPACE_ID.eq(workspaceId), WORKSPACE_GRANTS.SCOPE.eq(Scopes.WORKSPACE_ADMIN))
                        .fetch(WORKSPACE_GRANTS.USER_ID)
                }
                account(admins, Kind.APP_INSTALLED, workspaceId, "App installed", "{app} was added to your workspace", "app" to f[2])
            }
            "scopes" -> account(listOf(f[1].toLong()), Kind.SCOPES_CHANGED, f[2].toLong(), "", "")
            "device" -> if (f[3].isEmpty()) account(listOf(f[1].toLong()), Kind.NEW_DEVICE, 0, "New sign-in", "Your account was signed in on a new device", exceptDevice = f[2].toLong())
                else account(listOf(f[1].toLong()), Kind.NEW_DEVICE, 0, "New sign-in", "Your account was signed in on {device}", "device" to f[3], exceptDevice = f[2].toLong())
            else -> emptyList<Push>().also { log.warn("unknown notification trigger {}", f[0]) }
        }
        return finish(job, pushes)
    }

    private suspend fun finish(job: me.startupme.orbits.db.tables.records.OutboxRecord, pushes: List<Push>): Outbox.Outcome {
        if (pushes.isEmpty()) return Outbox.Outcome.DONE // the worker removes it; no atomic handoff needed
        db.tx { dsl ->
            pushes.forEach { enqueue(dsl, it) }
            dsl.deleteFrom(me.startupme.orbits.db.Tables.OUTBOX).where(me.startupme.orbits.db.Tables.OUTBOX.ID.eq(job.id)).execute()
        }
        return Outbox.Outcome.DONE
    }

    // ---- deciding

    private suspend fun decide(e: Event, c: Conv, members: List<Long>, countsAsMessage: Boolean): List<Push> {
        if (!e.hasMembership() && members.isEmpty()) return emptyList()
        val others = members - e.senderId
        val intents = LinkedHashMap<Long, Kind>()
        when {
            e.hasMembership() -> {
                val m = e.membership
                when (m.change) {
                    Membership.Change.JOINED -> if (m.actorId != m.userId) intents[m.userId] = Kind.ADDED_TO_CONVERSATION
                    Membership.Change.LEFT, Membership.Change.REMOVED -> intents[m.userId] = Kind.RETRACT
                    else -> {}
                }
            }
            // E2EE: content-free, the device decrypts and decides (mentions are invisible here). Small conversations only.
            e.hasCiphertext() -> if (countsAsMessage && members.size <= E2EE_PUSH_MAX_MEMBERS) others.forEach { intents[it] = Kind.MESSAGE }
            e.hasPlain() && e.plain.hasMessage() -> {
                val m = e.plain.message
                val (mentioned, root) = if (m.content.mentionsCount == 0 && m.threadRootSeq == 0L) emptySet<Long>() to emptySet<Long>()
                else db.tx { dsl -> mentionsOf(dsl, c.id, e.seq) to (if (m.threadRootSeq != 0L) threadParticipants(dsl, c.id, m.threadRootSeq) else emptySet()) }
                val everyone = m.content.mentionsList.any { it.hasChannel() && it.channel }
                val small = c.kind != Conversation.Kind.CHANNEL_VALUE
                for (u in others) {
                    var kind: Kind? = when {
                        m.threadRootSeq != 0L -> if (u in root) Kind.THREAD_REPLY else null
                        small -> Kind.MESSAGE
                        else -> A5 // a channel message: only for users whose level is ALL (checked in send)
                    }
                    if (u in mentioned || everyone) kind = Kind.MENTION
                    // Only bots can send blocks (Timeline enforces it): "a bot asks you to choose".
                    if (m.content.blocksCount > 0 && (kind == Kind.MENTION || (small && kind == Kind.MESSAGE))) kind = Kind.ACTION_REQUIRED
                    if (kind != null) intents[u] = kind
                }
            }
            e.hasPlain() && e.plain.hasEdit() -> db.tx { dsl -> mentionsOf(dsl, c.id, e.seq) }.filter { it in others }.forEach { intents[it] = Kind.MENTION }
            e.hasPlain() && e.plain.hasDelete() -> members.forEach { intents[it] = Kind.RETRACT }
            e.hasPlain() && e.plain.hasReaction() && !e.plain.reaction.removed -> {
                val author = db.tx { dsl -> senderOf(dsl, c.id, e.plain.reaction.targetSeq) }
                if (author != null && author != e.senderId && author in members) intents[author] = Kind.REACTION
            }
        }
        return if (intents.isEmpty()) emptyList() else send(intents, c, e)
    }

    /** Applies registrations, levels, pause, DND and activity, then builds and dispatches each user's payload. */
    private suspend fun send(intents: Map<Long, Kind>, c: Conv, e: Event, exceptDevice: Long? = null, readThread: Long = 0): List<Push> {
        // Avoid loading preferences and previews when every device will suppress this push.
        val regs = registrations(intents.keys, exceptDevice).filter { (user, devices) ->
            val kind = intents.getValue(user)
            kind == Kind.RETRACT || kind == Kind.READ || devices.any { it.isFcm() } || !hub.isActive(user)
        }
        if (regs.isEmpty()) return emptyList()
        val out = mutableListOf<Push>()
        val users = regs.keys
        val (settings, levels, sender) = db.tx { dsl -> Triple(settingsOf(dsl, users), levelsOf(dsl, users, c), senderPreview(dsl, c.workspaceId, e.senderId)) }
        val locales = db.tx { dsl -> localesOf(dsl, users) }
        val workspaceName = if (previews && !c.e2ee) db.tx { dsl ->
            dsl.select(WORKSPACES.NAME).from(WORKSPACES).where(WORKSPACES.ID.eq(c.workspaceId)).fetchOne(WORKSPACES.NAME).orEmpty()
        } else ""
        for (user in users) {
            val kind = intents.getValue(user)
            val s = settings[user]
            val silent = kind == Kind.RETRACT || kind == Kind.READ
            if (!silent) {
                val channel = c.kind == Conversation.Kind.CHANNEL_VALUE
                val level = when (val set = levels[user]) {
                    null -> if (channel) NotificationLevel.MENTIONS_VALUE else NotificationLevel.ALL_VALUE
                    NotificationLevel.DMS_ONLY_VALUE -> if (channel) NotificationLevel.NOTHING_VALUE else NotificationLevel.ALL_VALUE
                    else -> set
                }
                if (level == NotificationLevel.NOTHING_VALUE) continue
                if (kind == A5 && level != NotificationLevel.ALL_VALUE) continue
                if (kind == Kind.REACTION && s?.reactions != true) continue
                if (quiet(s)) continue
            }
            // Android decides whether this conversation is actually visible. Presence alone can't tell.
            val targets = regs.getValue(user).filter { silent || it.isFcm() || !hub.isActive(user) }
            if (targets.isEmpty()) continue
            val payload = payload(user, locales.getValue(user), if (kind == A5) Kind.MESSAGE else kind, c, e,
                sender, workspaceName, showPreview = previews && s?.hidePreviews != true, silent, readThread)
            targets.forEach { out += Push(it.deviceId, payload, immediate = it.isFcm()) }
        }
        return out
    }

    /** [title] and [body] are English source texts (I18n), filled with [vars] in each user's language. */
    private suspend fun account(users: List<Long>, kind: Kind, workspaceId: Long, title: String, body: String, vararg vars: Pair<String, Any>, exceptDevice: Long? = null): List<Push> {
        val regs = registrations(users.toSet(), exceptDevice)
        val locales = if (regs.isEmpty()) emptyMap() else db.tx { dsl -> localesOf(dsl, regs.keys) }
        return regs.flatMap { (user, targets) ->
            val locale = locales.getValue(user)
            val badge = db.tx { dsl -> badgeOf(dsl, user) }
            val payload = PushPayload.newBuilder()
                .setKind(kind).setWorkspaceId(workspaceId).setBadge(badge)
                .setTitle(if (title.isEmpty()) "" else I18n.t(locale, title, *vars)).setBody(if (body.isEmpty()) "" else I18n.t(locale, body, *vars))
                .setCollapseKey("account").setSilent(kind == Kind.SCOPES_CHANGED).build()
            targets.map { Push(it.deviceId, payload) }
        }
    }

    /** The PUSH job: one device, its current registration. */
    suspend fun runPush(job: me.startupme.orbits.db.tables.records.OutboxRecord, dispatcher: PushDispatcher, onGone: suspend (PushRegistrationsRecord) -> Unit): Outbox.Outcome {
        val reg = db.tx { dsl -> dsl.selectFrom(PUSH_REGISTRATIONS).where(PUSH_REGISTRATIONS.DEVICE_ID.eq(job.target)).fetchOne() }
            ?: return Outbox.Outcome.DONE // unregistered meanwhile
        var payload = PushPayload.parseFrom(job.payload)
        if (!payload.silent && payload.senderId != 0L && db.tx { dsl ->
                blocks(dsl, reg.userId, payload.senderId) ||
                    (payload.conversationKind == Conversation.Kind.DM && blocks(dsl, payload.senderId, reg.userId))
            }) return Outbox.Outcome.DONE
        val checkRead = payload.kind in DELAYED && (reg.isFcm() || pushDelayMillis > 0)
        if (checkRead || payload.allowLocalEncryptedPreview) {
            if (checkRead && !reg.isFcm() && hub.isActive(reg.userId)) return Outbox.Outcome.DONE
            val (lastRead, currentBadge, previewAllowed) = db.tx { dsl ->
                val seen = dsl.select(MEMBERS.LAST_READ_SEQ).from(MEMBERS)
                    .where(MEMBERS.CONVERSATION_ID.eq(payload.conversationId), MEMBERS.USER_ID.eq(reg.userId)).fetchOne(MEMBERS.LAST_READ_SEQ)
                // A thread reply read in its thread is read, even though the conversation's watermark did not move.
                val inThread = if (seen == null || payload.threadRootSeq == 0L) null else dsl.select(THREAD_READS.LAST_READ_SEQ).from(THREAD_READS)
                    .where(THREAD_READS.CONVERSATION_ID.eq(payload.conversationId), THREAD_READS.USER_ID.eq(reg.userId), THREAD_READS.ROOT_SEQ.eq(payload.threadRootSeq))
                    .fetchOne(THREAD_READS.LAST_READ_SEQ)
                val settings = settingsOf(dsl, setOf(reg.userId))[reg.userId]
                Triple(seen?.let { maxOf(it, inThread ?: 0) }, if (checkRead) badgeOf(dsl, reg.userId) else payload.badge, previews && settings?.hidePreviews != true)
            }
            val stillUnread = lastRead != null && lastRead < payload.seq
            if (checkRead && !stillUnread) {
                Metrics.count("orbits_push_total", "channel", "any", "result", "read_before_sent")
                return Outbox.Outcome.DONE
            }
            // A queued grant can be revoked by a preference change or by loss of membership before delivery.
            payload = payload.toBuilder().setBadge(currentBadge).apply {
                if (!previewAllowed || !stillUnread) clearAllowLocalEncryptedPreview()
            }.build()
        }
        val result = runCatching { dispatcher.deliver(reg, payload) }.getOrElse { log.info("push to device {} failed: {}", reg.deviceId, it.message); PushDelivery.Result.FAILED }
        Metrics.count("orbits_push_total", "channel", Channel.forNumber(reg.channel.toInt())?.name ?: "?", "result", result.name)
        return when (result) {
            PushDelivery.Result.OK -> Outbox.Outcome.DONE
            PushDelivery.Result.GONE -> { onGone(reg); Outbox.Outcome.DONE }
            PushDelivery.Result.REJECTED -> Outbox.Outcome.DROP
            PushDelivery.Result.FAILED -> Outbox.Outcome.RETRY
        }
    }

    private suspend fun payload(user: Long, locale: String, kind: Kind, c: Conv, e: Event, senderPreview: SenderPreview,
        workspaceName: String, showPreview: Boolean, silent: Boolean, readThread: Long = 0): PushPayload {
        val badge = db.tx { dsl -> badgeOf(dsl, user) }
        val b = PushPayload.newBuilder()
            .setKind(kind).setWorkspaceId(c.workspaceId).setConversationId(c.id).setSeq(e.seq).setSenderId(e.senderId)
            .setConversationKindValue(c.kind).setBadge(badge).setCollapseKey("c:${c.id}").setSilent(silent).setE2Ee(c.e2ee)
            .setHighPriority(kind == Kind.MENTION || kind == Kind.ACTION_REQUIRED)
        val posted = !c.e2ee && e.hasPlain() && e.plain.hasMessage()
        if (posted && !silent) b.threadRootSeq = e.plain.message.threadRootSeq
        if (kind == Kind.READ) b.threadRootSeq = readThread
        // Grant permission, never supply content. The receiving app must already have decrypted this event.
        b.allowLocalEncryptedPreview = showPreview && !silent && c.e2ee && e.hasCiphertext() && kind == Kind.MESSAGE
        if (showPreview && !c.e2ee && !silent) {
            val sender = senderPreview.name
            b.workspaceName = workspaceName
            b.senderName = sender.take(80)
            b.directMessage = c.kind == Conversation.Kind.DM_VALUE
            if (b.directMessage && posted && kind in REPLYABLE) {
                b.senderAvatarUploadId = senderPreview.avatarUploadId
                b.replyTargetSeq = e.seq
            }
            b.conversationName = when {
                c.kind == Conversation.Kind.CHANNEL_VALUE && c.name.isNotBlank() -> "#${c.name.take(80)}"
                c.kind == Conversation.Kind.DM_VALUE -> sender.take(80)
                else -> c.name.take(80)
            }
            val named = c.kind != Conversation.Kind.DM_VALUE && c.name.isNotEmpty()
            b.title = when {
                kind == Kind.ADDED_TO_CONVERSATION -> if (named) I18n.t(locale, "Added to #{channel}", "channel" to c.name) else I18n.t(locale, "Added to a conversation")
                named -> I18n.t(locale, "{sender} in #{channel}", "sender" to sender, "channel" to c.name)
                else -> sender
            }
            b.body = when {
                kind == Kind.REACTION -> I18n.t(locale, "reacted {emoji} to your message", "emoji" to e.plain.reaction.emoji)
                kind == Kind.ADDED_TO_CONVERSATION -> I18n.t(locale, "{sender} added you", "sender" to sender)
                e.hasPlain() && e.plain.hasMessage() -> e.plain.message.content.text.take(200)
                e.hasPlain() && e.plain.hasEdit() -> e.plain.edit.content.text.take(200)
                else -> ""
            }
        }
        return b.build()
    }

    // ---- lookups

    private suspend fun registrations(users: Set<Long>, exceptDevice: Long?): Map<Long, List<PushRegistrationsRecord>> {
        if (users.isEmpty()) return emptyMap()
        return db.tx { dsl ->
            dsl.selectFrom(PUSH_REGISTRATIONS)
                .where(
                    PUSH_REGISTRATIONS.USER_ID.`in`(users),
                    PUSH_REGISTRATIONS.DEVICE_ID.`in`(dsl.select(SESSIONS.DEVICE_ID).from(SESSIONS)), // signed-in devices only
                    if (exceptDevice != null) PUSH_REGISTRATIONS.DEVICE_ID.ne(exceptDevice) else DSL.noCondition(),
                )
                .fetchGroups(PUSH_REGISTRATIONS.USER_ID)
        }
    }

    /** Each user's language, for every user asked about. */
    private fun localesOf(dsl: DSLContext, users: Set<Long>): Map<Long, String> {
        val set = dsl.select(USERS.ID, USERS.LOCALE).from(USERS).where(USERS.ID.`in`(users)).fetchMap(USERS.ID, USERS.LOCALE)
        return users.associateWith { I18n.localeOf(set[it]) }
    }

    private fun settingsOf(dsl: DSLContext, users: Set<Long>): Map<Long, NotificationSettingsRecord> =
        dsl.selectFrom(NOTIFICATION_SETTINGS).where(NOTIFICATION_SETTINGS.USER_ID.`in`(users)).fetchMap(NOTIFICATION_SETTINGS.USER_ID)

    /** Effective level per user: the conversation override, else the workspace default. */
    private fun levelsOf(dsl: DSLContext, users: Set<Long>, c: Conv): Map<Long, Int> {
        val rows = dsl.selectFrom(NOTIFICATION_LEVELS).where(
            NOTIFICATION_LEVELS.USER_ID.`in`(users),
            DSL.row(NOTIFICATION_LEVELS.SCOPE, NOTIFICATION_LEVELS.SCOPE_ID).`in`(DSL.row(2.toShort(), c.id), DSL.row(1.toShort(), c.workspaceId)),
        ).fetch()
        return rows.groupBy { it.userId }.mapValues { (_, r) -> (r.firstOrNull { it.scope == 2.toShort() } ?: r.first()).level.toInt() }
    }

    private fun quiet(s: NotificationSettingsRecord?): Boolean {
        if (s == null) return false
        if (s.pausedUntil > now()) return true
        if (!s.dndEnabled || s.dndStart == s.dndEnd) return false
        val t = ZonedDateTime.now(runCatching { ZoneId.of(s.dndTimeZone) }.getOrDefault(ZoneId.of("UTC")))
        val minute = t.hour * 60 + t.minute
        return if (s.dndStart < s.dndEnd) minute >= s.dndStart && minute < s.dndEnd else minute >= s.dndStart || minute < s.dndEnd
    }

    private data class SenderPreview(val name: String, val avatarUploadId: Long)

    private fun senderPreview(dsl: DSLContext, workspaceId: Long, userId: Long): SenderPreview =
        dsl.select(WORKSPACE_PROFILES.DISPLAY_NAME, USERS.DISPLAY_NAME, USERS.HANDLE, WORKSPACE_PROFILES.AVATAR_UPLOAD_ID).from(USERS)
            .leftJoin(WORKSPACE_PROFILES).on(WORKSPACE_PROFILES.USER_ID.eq(USERS.ID), WORKSPACE_PROFILES.WORKSPACE_ID.eq(workspaceId))
            .where(USERS.ID.eq(userId)).fetchOne()?.let {
                SenderPreview(it.value1()?.takeIf(String::isNotEmpty) ?: it.value2().orEmpty().ifEmpty { it.value3().orEmpty() }, it.value4() ?: 0L)
            } ?: SenderPreview("", 0L)

    private fun mentionsOf(dsl: DSLContext, conversationId: Long, seq: Long): Set<Long> =
        dsl.select(EVENT_MENTIONS.USER_ID).from(EVENT_MENTIONS)
            .where(EVENT_MENTIONS.CONVERSATION_ID.eq(conversationId), EVENT_MENTIONS.SEQ.eq(seq)).fetchSet(EVENT_MENTIONS.USER_ID)

    /** The root's author and everyone who replied in the thread. */
    private fun threadParticipants(dsl: DSLContext, conversationId: Long, root: Long): Set<Long> =
        dsl.selectDistinct(EVENTS.SENDER_ID).from(EVENTS)
            .where(EVENTS.CONVERSATION_ID.eq(conversationId), EVENTS.SEQ.eq(root).or(EVENTS.THREAD_ROOT_SEQ.eq(root)))
            .fetch(EVENTS.SENDER_ID).filterNotNull().toSet()

    private fun senderOf(dsl: DSLContext, conversationId: Long, seq: Long): Long? =
        dsl.select(EVENTS.SENDER_ID).from(EVENTS).where(EVENTS.CONVERSATION_ID.eq(conversationId), EVENTS.SEQ.eq(seq)).fetchOne(EVENTS.SENDER_ID)

    private companion object {
        /** Internal marker for A5 (a channel message without a mention): only for users whose level is ALL. */
        val A5: Kind = Kind.KIND_UNSPECIFIED

        const val E2EE_PUSH_MAX_MEMBERS = 50
        val REPLYABLE = setOf(Kind.MESSAGE, Kind.MENTION, Kind.THREAD_REPLY)

        /** Kinds about one message that reading it makes moot (notifications.md 2.1). */
        val DELAYED = REPLYABLE + setOf(Kind.REACTION, Kind.ACTION_REQUIRED)
    }
}

fun badgeOf(dsl: DSLContext, userId: Long): Int = readCounts(dsl, setOf(ReadKey(userId, 0))).values.single().badge

data class ReadCounts(val unread: Int, val badge: Int)

/** One snapshot for the conversation and the account badge, including thread-only mentions. */
internal fun readCounts(dsl: DSLContext, keys: Set<ReadKey>): Map<ReadKey, ReadCounts> {
    return dsl.fetch("""with requested as (
            select * from unnest(?::bigint[], ?::bigint[]) as r(uid,cid)
        ), counts as materialized (select m.user_id as uid, c.id as cid,
            case when r.cid is not null or c.kind<>? or s.badge=? then (
                select count(*) from events e where e.conversation_id=c.id and e.seq>m.last_read_seq
                    and e.message and e.sender_id<>m.user_id) end as unread,
            case when c.kind=? and s.badge is distinct from ? then (
                select count(*) from event_mentions em join events e on e.conversation_id=em.conversation_id and e.seq=em.seq
                left join thread_reads t on t.conversation_id=c.id and t.user_id=m.user_id and t.root_seq=e.thread_root_seq
                where em.conversation_id=c.id and em.user_id=m.user_id and em.seq>m.last_read_seq
                    and (t.last_read_seq is null or em.seq>t.last_read_seq)) end as mentions
        from members m join conversations c on c.id=m.conversation_id
        left join notification_settings s on s.user_id=m.user_id
        left join requested r on r.uid=m.user_id and r.cid=c.id
        where m.user_id in (select uid from requested) and c.last_seq>m.last_read_seq),
        badges as (select uid, sum(coalesce(mentions,unread))::int as badge from counts group by uid)
        select r.uid,r.cid,coalesce(c.unread,0)::int as unread,coalesce(b.badge,0) as badge
        from requested r left join counts c using(uid,cid) left join badges b using(uid)""",
        keys.map { it.user }.toTypedArray(), keys.map { it.conversation }.toTypedArray(),
        Conversation.Kind.CHANNEL_VALUE, BadgeMode.ALL_UNREAD_VALUE,
        Conversation.Kind.CHANNEL_VALUE, BadgeMode.ALL_UNREAD_VALUE).associate {
        ReadKey(it["uid"] as Long, it["cid"] as Long) to ReadCounts(it["unread"] as Int, it["badge"] as Int)
    }
}

/** Mentions of [userId] after their watermark and, in a thread, after their mark for that thread (MarkRead.thread_root_seq). */
fun unreadMentions(dsl: DSLContext, userId: Long, fields: List<SelectField<*>>) =
    dsl.select(fields).from(EVENT_MENTIONS)
        .join(MEMBERS).on(MEMBERS.CONVERSATION_ID.eq(EVENT_MENTIONS.CONVERSATION_ID), MEMBERS.USER_ID.eq(userId))
        .join(EVENTS).on(EVENTS.CONVERSATION_ID.eq(EVENT_MENTIONS.CONVERSATION_ID), EVENTS.SEQ.eq(EVENT_MENTIONS.SEQ))
        .leftJoin(THREAD_READS).on(THREAD_READS.CONVERSATION_ID.eq(EVENT_MENTIONS.CONVERSATION_ID), THREAD_READS.USER_ID.eq(userId),
            THREAD_READS.ROOT_SEQ.eq(EVENTS.THREAD_ROOT_SEQ))
        .where(EVENT_MENTIONS.USER_ID.eq(userId), EVENT_MENTIONS.SEQ.gt(MEMBERS.LAST_READ_SEQ),
            THREAD_READS.LAST_READ_SEQ.isNull.or(EVENT_MENTIONS.SEQ.gt(THREAD_READS.LAST_READ_SEQ)))
