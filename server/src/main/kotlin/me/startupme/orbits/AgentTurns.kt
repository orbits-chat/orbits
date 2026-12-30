package me.startupme.orbits

import me.startupme.orbits.db.Tables.EVENTS
import me.startupme.orbits.db.Tables.USERS
import me.startupme.orbits.db.Tables.WORKSPACE_AGENTS as A
import me.startupme.orbits.proto.v1.AgentSpec
import me.startupme.orbits.proto.v1.Event
import me.startupme.orbits.proto.v1.Send
import me.startupme.orbits.proto.v1.StreamStart
import org.jooq.DSLContext

/** A runner may answer a real message, not initiate arbitrary traffic or invoke a regular app. */
internal class AgentTurn(val start: StreamStart, val delegated: Boolean) {
    val started = now()
    private var window = started
    private var count = 0
    private var bytes = 0

    fun expired() = now() - started > 120_000

    fun delta(size: Int) {
        if (now() - window >= 1000) { window = now(); count = 0 }
        if (expired() || ++count > 4 || bytes + size > 16_384) throw rateLimited()
        bytes += size
    }

    fun checkFinal(dsl: DSLContext, p: Principal, send: Send, cancelled: Boolean) {
        current(dsl, p)
        val message = send.plain.message
        val content = message.content
        if (expired() || !send.plain.hasMessage() || message.threadRootSeq != start.threadRootSeq || message.replyToSeq != 0L ||
            content.blocksCount > 0 || content.attachmentsCount > 0 || content.mentionsCount > 1) throw forbidden("invalid agent reply")
        val mention = content.mentionsList.firstOrNull() ?: return
        if (delegated || cancelled || !mention.hasUserId() || !peers(dsl, p, mention.userId) || mention.userId !in memberIds(dsl, send.conversationId))
            throw forbidden("agent handoff denied")
    }

    companion object {
        private fun current(dsl: DSLContext, p: Principal) {
            if (agentsDisabled(dsl) || !dsl.fetchExists(A, A.USER_ID.eq(p.userId), A.REVISION.eq(p.agentRevision), A.RUNNER_ID.isNotNull))
                throw forbidden("agent no longer active")
        }

        private fun peers(dsl: DSLContext, p: Principal, id: Long): Boolean {
            if (p.userId == id) return false
            val specs = dsl.select(A.USER_ID, A.SPEC).from(A).where(A.USER_ID.`in`(p.userId, id), A.WORKSPACE_ID.eq(p.agentWorkspace))
                .fetch().associate { it.value1() to AgentSpec.parseFrom(it.value2()) }
            val me = specs[p.userId] ?: return false
            val peer = specs[id] ?: return false
            return me.runnerId == peer.runnerId && !peer.paused && peer.handle in me.peersList && me.handle in peer.peersList
        }

        fun begin(dsl: DSLContext, p: Principal, r: StreamStart, dm: Boolean): AgentTurn {
            current(dsl, p)
            val event = dsl.select(EVENTS.PAYLOAD).from(EVENTS).where(EVENTS.CONVERSATION_ID.eq(r.conversationId), EVENTS.SEQ.eq(r.triggerSeq))
                .fetchOne(EVENTS.PAYLOAD)?.let(Event::parseFrom) ?: throw invalid("agent trigger not found")
            val m = event.plain.message
            val root = if (m.threadRootSeq != 0L || dm) m.threadRootSeq else event.seq
            if (!event.plain.hasMessage() || root != r.threadRootSeq || event.senderId == p.userId || now() - event.createdAt > 120_000)
                throw forbidden("invalid agent trigger")
            val bot = dsl.fetchExists(USERS, USERS.ID.eq(event.senderId), USERS.IS_BOT.isTrue)
            val mentioned = m.content.mentionsList.any { it.userId == p.userId }
            if (bot && (dm || !mentioned || !peers(dsl, p, event.senderId))) throw forbidden("not an allowed peer")
            if (!dm && !mentioned && (m.content.mentionsCount > 0 || m.threadRootSeq == 0L || !dsl.fetchExists(EVENTS,
                    EVENTS.CONVERSATION_ID.eq(r.conversationId), EVENTS.THREAD_ROOT_SEQ.eq(root), EVENTS.SENDER_ID.eq(p.userId), EVENTS.SEQ.lt(event.seq))))
                throw forbidden("agent was not addressed")
            return AgentTurn(r, bot)
        }
    }
}

/** Shared by all runners on this core, independent of per-account limits. No pending queue. */
internal class AgentBudget {
    private data class Start(val workspace: Long, val user: Long, val turn: AgentTurn)
    private val recent = ArrayDeque<Start>()

    fun admit(p: Principal, turn: AgentTurn) {
        while (recent.isNotEmpty() && recent.first().turn.expired()) recent.removeFirst()
        if (recent.size >= 6000 || recent.count { it.workspace == p.agentWorkspace && now() - it.turn.started < 60_000 } >= 30) throw rateLimited()
        if (recent.any { it.user == p.userId && it.turn.start.conversationId == turn.start.conversationId && it.turn.start.triggerSeq == turn.start.triggerSeq })
            throw invalid("trigger already answered")
        recent.addLast(Start(p.agentWorkspace, p.userId, turn))
    }
}
