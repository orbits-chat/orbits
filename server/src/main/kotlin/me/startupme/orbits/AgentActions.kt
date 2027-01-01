package me.startupme.orbits

import me.startupme.orbits.db.Tables.AGENT_ACTIVITY as ACT
import me.startupme.orbits.db.Tables.CONVERSATIONS as C
import me.startupme.orbits.db.Tables.EVENTS
import me.startupme.orbits.db.Tables.USERS
import me.startupme.orbits.db.Tables.WORKSPACE_MEMBERS as WM
import me.startupme.orbits.db.tables.records.PersonalAgentGrantsRecord
import me.startupme.orbits.proto.v1.AgentAction
import me.startupme.orbits.proto.v1.AgentBuiltins
import me.startupme.orbits.proto.v1.AgentSchedule
import me.startupme.orbits.proto.v1.PersonalAgent
import me.startupme.orbits.proto.v1.AgentSpec
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.Event
import me.startupme.orbits.proto.v1.SendResult
import org.jooq.DSLContext

internal fun AgentSpec.automaticChannels() = proactiveChannelIdsList.toSet() +
    schedulesList.filter { !it.paused && it.channelId != 0L }.map { it.channelId }

private fun human(dsl: DSLContext, workspace: Long, handle: String) = dsl.select(USERS.ID).from(USERS)
    .join(WM).on(WM.USER_ID.eq(USERS.ID)).where(WM.WORKSPACE_ID.eq(workspace), USERS.HANDLE.eq(handle),
        USERS.IS_BOT.isFalse, USERS.DELETED_AT.isNull, USERS.SUSPENDED_AT.isNull).fetchOne(USERS.ID)

/** Build from an allowlist instead of accepting a member-supplied AgentSpec or destination. */
internal fun personalSpec(request: PersonalAgent, handle: String, grant: PersonalAgentGrantsRecord, owner: String, dsl: DSLContext): AgentSpec {
    if (request.displayName.isBlank() || request.displayName.contains('\u0000')) throw invalid("choose a display name")
    val spec = AgentSpec.newBuilder().setHandle(handle).setDisplayName(request.displayName.trim()).setSystemPrompt(request.systemPrompt)
        .setRunnerId(grant.runnerId).setModel(grant.model).setModelUrl(grant.modelUrl).setPaused(request.paused).setAllowDms(true)
        .setBuiltins(AgentBuiltins.getDefaultInstance()).addDisabledTools("web_search")
    fun task(prompt: String) = AgentSchedule.newBuilder().setPrompt(prompt).setDmHandle(owner).setDmUserId(grant.ownerId)
    if (request.hasSchedule()) {
        val s = request.schedule
        if (s.dmHandle.isNotEmpty() || s.dmUserId != 0L || s.channelId != 0L || s.afterSilenceMinutes != 0 || s.paused || s.background)
            throw invalid("personal schedules can only reach the owner")
        spec.addSchedules(task(s.prompt).setStartAt(s.startAt).setRepeatMinutes(s.repeatMinutes))
    }
    val result = prepareAutomation(dsl, grant.workspaceId, spec.build())
    if (request.backgroundTask.isEmpty()) return result
    if (request.paused || request.backgroundTask.isBlank() || request.backgroundTask.length > 2048) throw invalid("invalid background task")
    return result.toBuilder().addSchedules(task(request.backgroundTask).setStartAt(now()).setBackground(true)).build()
}

internal fun prepareAutomation(dsl: DSLContext, workspace: Long, requested: AgentSpec): AgentSpec {
    val spec = requested.toBuilder()
    if (spec.replyIntervalSeconds !in 0..86400 || (!spec.replyInChannel && spec.replyIntervalSeconds != 0) ||
        spec.proactiveIntervalMinutes !in 0..1440 || (spec.proactiveIntervalMinutes == 0) != (spec.proactiveChannelIdsCount == 0) ||
        spec.proactiveChannelIdsCount > 20 || spec.proactiveChannelIdsList.toSet().size != spec.proactiveChannelIdsCount)
        throw invalid("choose a valid interval and up to 20 channels for participation")
    if (spec.schedulesCount > 10) throw invalid("at most 10 schedules per agent")
    val destinations = mutableSetOf<Pair<Boolean, String>>()
    for (s in spec.schedulesBuilderList) {
        if (s.background) throw invalid("background tasks require a personal agent")
        val follow = s.afterSilenceMinutes != 0
        val validTime = if (follow) s.afterSilenceMinutes in 1..10080 && s.startAt == 0L && s.repeatMinutes == 0
            else s.startAt in 1..253402300799999L && (s.repeatMinutes == 0 || s.repeatMinutes in 15..10080)
        if (!validTime || s.prompt.isBlank() || s.prompt.length > 2048) throw invalid("invalid schedule time, interval or prompt")
        val destination = if (s.channelId == 0L) {
            if (!spec.allowDms || !HANDLE.matches(s.dmHandle)) throw invalid("allow DMs and choose a workspace member")
            val uid = human(dsl, workspace, s.dmHandle) ?: throw invalid("choose an active human workspace member")
            if (s.dmUserId != 0L && s.dmUserId != uid) throw invalid("DM recipient changed")
            s.dmUserId = uid
            "dm:$uid"
        } else {
            if (s.channelId < 0L || s.dmHandle.isNotEmpty() || s.dmUserId != 0L) throw invalid("choose exactly one destination")
            "channel:${s.channelId}"
        }
        if (!destinations.add(follow to destination)) throw invalid("only one schedule and one follow-up per destination")
    }
    val result = spec.build()
    if (result.serializedSize > 48 * 1024) throw invalid("agent settings too large")
    if (!result.allChannels && !result.channelIdsList.containsAll(result.automaticChannels())) throw invalid("allow the selected channels first")
    return result
}

// Reserving before inference also charges the interval for a model that elects to stay silent.
internal fun reserveActivity(dsl: DSLContext, p: Principal, kind: String, target: Long, slot: Long, interval: Long) {
    val at = now()
    val claimed = dsl.insertInto(ACT, ACT.AGENT_ID, ACT.KIND, ACT.TARGET_ID, ACT.SLOT, ACT.CLAIMED_AT, ACT.REVISION)
        .values(p.userId, kind, target, slot, at, p.agentRevision)
        .onConflict(ACT.AGENT_ID, ACT.KIND, ACT.TARGET_ID).doUpdate()
        .set(ACT.SLOT, slot).set(ACT.CLAIMED_AT, at).set(ACT.REVISION, p.agentRevision).set(ACT.DELIVERED, false)
        .where(ACT.SLOT.lt(slot), ACT.CLAIMED_AT.le(at - interval)).execute()
    if (claimed != 1) throw rateLimited()
}

/** Unlike Send, a runner can only claim a specific eligible event or time slot. Recheck it on delivery. */
internal class AgentActions(private val db: Db, private val conversations: Conversations, private val timeline: Timeline, private val budget: AgentBudget) {
    suspend fun run(p: Principal, r: AgentAction): SendResult? = db.tx { dsl ->
        val spec = AgentTurn.current(dsl, p)
        val rule = if (r.scheduleNumber == 0) null else spec.schedulesList.getOrNull(r.scheduleNumber - 1)
            ?.takeUnless { it.paused } ?: throw forbidden("schedule not active")
        val claim = r.text.isEmpty()
        val grace = if (claim) 120_000L else 240_000L
        val peer = rule?.dmUserId ?: 0L
        val scheduled = rule?.takeIf { it.afterSilenceMinutes == 0 }
        val id = scheduled?.channelId ?: r.conversationId
        if (rule != null && peer != 0L) {
            if (!spec.allowDms || human(dsl, p.agentWorkspace, rule.dmHandle) != peer) throw forbidden("DM recipient unavailable")
            requireDmAllowed(dsl, p.userId, peer)
        } else {
            val c = requireMember(dsl, id, p.userId)
            if (c.workspaceId != p.agentWorkspace || c.kind.toInt() != Conversation.Kind.CHANNEL_VALUE || c.archived ||
                !spec.allows(id, c.kind.toInt(), c.e2ee) || (rule != null && rule.channelId != id)) throw forbidden("channel unavailable")
        }
        val kind: String
        val interval: Long
        var root = 0L
        if (scheduled != null) {
            val elapsed = r.scheduledAt - scheduled.startAt
            val every = scheduled.repeatMinutes * 60_000L
            if (r.conversationId != 0L || r.triggerSeq != 0L || r.scheduledAt <= 0 || now() - r.scheduledAt !in 0..grace ||
                elapsed < 0 || (if (every == 0L) elapsed != 0L else elapsed % every != 0L)) throw forbidden("not a due schedule")
            kind = if (scheduled.background) "background" else if (peer == 0L) "channel" else "dm"
            interval = 0L // slot is the exact due time, not the runner's polling time
        } else {
            if (r.scheduledAt != 0L || r.triggerSeq <= 0L) throw invalid("expected a message trigger")
            if (rule != null) {
                val c = dsl.selectFrom(C).where(C.ID.eq(id), C.WORKSPACE_ID.eq(p.agentWorkspace), C.LAST_SEQ.eq(r.triggerSeq),
                    C.ARCHIVED.isFalse, C.E2EE.isFalse).forUpdate().fetchOne() ?: throw forbidden("conversation is no longer quiet")
                if (peer != 0L && (c.kind.toInt() != Conversation.Kind.DM_VALUE || memberIds(dsl, id).toSet() != setOf(p.userId, peer)))
                    throw forbidden("wrong DM")
            }
            val event = dsl.select(EVENTS.PAYLOAD).from(EVENTS).where(EVENTS.CONVERSATION_ID.eq(id), EVENTS.SEQ.eq(r.triggerSeq))
                .fetchOne(EVENTS.PAYLOAD)?.let(Event::parseFrom) ?: throw invalid("trigger not found")
            val m = event.plain.message
            if (!event.plain.hasMessage() || m.content.text.isBlank() || m.content.mentionsCount != 0) throw forbidden("invalid trigger")
            if (rule == null) {
                if (id !in spec.proactiveChannelIdsList || m.threadRootSeq != 0L || now() - event.createdAt !in 0..grace ||
                    !dsl.fetchExists(USERS, USERS.ID.eq(event.senderId), USERS.IS_BOT.isFalse, USERS.DELETED_AT.isNull, USERS.SUSPENDED_AT.isNull))
                    throw forbidden("not an eligible channel message")
                kind = "participate"
                interval = spec.proactiveIntervalMinutes * 60_000L
                if (!spec.replyInChannel) root = event.seq
            } else {
                interval = rule.afterSilenceMinutes * 60_000L
                if (event.senderId != p.userId || m.streamId == 0L || now() - event.createdAt - interval !in 0..grace)
                    throw forbidden("not an unanswered agent reply")
                kind = "follow"
                root = m.threadRootSeq
            }
        }
        val newDm = scheduled != null && peer != 0L
        val target = if (newDm) peer else id
        val slot = if (scheduled != null) r.scheduledAt else r.triggerSeq
        if (claim) {
            reserveActivity(dsl, p, kind, target, slot, interval)
            budget.admit(p)
            return@tx null
        }
        val consumed = dsl.update(ACT).set(ACT.DELIVERED, true).where(ACT.AGENT_ID.eq(p.userId), ACT.KIND.eq(kind),
            ACT.TARGET_ID.eq(target), ACT.SLOT.eq(slot), ACT.REVISION.eq(p.agentRevision), ACT.DELIVERED.isFalse,
            ACT.CLAIMED_AT.ge(now() - 120_000L)).execute()
        if (consumed != 1) throw forbidden("missing, expired or consumed reservation")
        val destination = if (newDm) conversations.agentDm(dsl, p, peer) else id
        timeline.agentPost(dsl, p, destination, root, r.text)
    }
}
