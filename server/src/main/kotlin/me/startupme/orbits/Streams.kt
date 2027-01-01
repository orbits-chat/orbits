package me.startupme.orbits

import me.startupme.orbits.proto.v1.SendResult
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.StreamCancel
import me.startupme.orbits.proto.v1.StreamDelta
import me.startupme.orbits.proto.v1.StreamEnd
import me.startupme.orbits.proto.v1.StreamStart
import java.util.concurrent.ConcurrentHashMap

/**
 * Agent reply streaming (D8). Streams live in memory and belong to the WebSocket that started them; deltas are
 * relayed and never stored. StreamEnd turns the final text into an ordinary message.
 */
class Streams(private val db: Db, private val hub: Hub, private val timeline: Timeline, conversations: Conversations) {
    private class Live(val owner: Session, val members: List<Long>, val e2ee: Boolean, val dmPeer: Long?, val turn: AgentTurn?) {
        @Volatile var lastActivity = now()
        @Volatile var cancelled = false
    }

    private val budget = AgentBudget()
    internal val actions = AgentActions(db, conversations, timeline, budget)
    private val live = ConcurrentHashMap<Pair<Long, Long>, Live>() // (conversation, stream) -> stream

    suspend fun start(s: Session, r: StreamStart) {
        if (r.streamId == 0L) throw invalid("stream_id is required")
        if (live.values.count { it.owner === s } >= MAX_PER_CONNECTION) throw invalid("too many open streams")
        val stream = db.tx { dsl ->
            val c = requireMember(dsl, r.conversationId, s.principal.userId)
            val members = memberIds(dsl, c.id)
            val peer = if (c.kind.toInt() == me.startupme.orbits.proto.v1.Conversation.Kind.DM_VALUE) members.firstOrNull { it != s.principal.userId } else null
            if (peer != null) requireDmAllowed(dsl, s.principal.userId, peer)
            val turn = if (s.principal.user.isAgent) {
                if (c.e2ee || c.archived || c.workspaceId != s.principal.agentWorkspace) throw forbidden("agent access denied")
                AgentTurn.begin(dsl, s.principal, r, peer != null)
            } else null
            Live(s, members, c.e2ee, peer, turn)
        }
        val key = r.conversationId to r.streamId
        if (stream.turn == null) {
            if (live.putIfAbsent(key, stream) != null) throw invalid("stream_id is in use")
        } else synchronized(budget) {
            val workspace = live.values.filter { it.owner.principal.agentWorkspace == s.principal.agentWorkspace }
            if (live.values.count { it.turn != null } >= 128 || workspace.size >= 3 || workspace.any {
                    it.owner.principal.userId == s.principal.userId && it.turn?.start?.conversationId == r.conversationId
                }) throw rateLimited()
            budget.admit(s.principal, stream.turn)
            if (live.putIfAbsent(key, stream) != null) throw invalid("stream_id is in use")
        }
        hub.publish(stream.members - s.principal.userId, ServerFrame.newBuilder()
            .setStreamStart(r.toBuilder().setSenderId(s.principal.userId)).build())
    }

    suspend fun delta(s: Session, r: StreamDelta) {
        val stream = owned(s, r.conversationId, r.streamId)
        if (stream.cancelled) throw invalid("stream was cancelled")
        stream.dmPeer?.let { peer -> db.tx { requireDmAllowed(it, s.principal.userId, peer) } }
        // E2EE conversations relay each delta as its own MLS ciphertext.
        if (stream.e2ee != r.hasCiphertext() || (!r.hasText() && !r.hasCiphertext())) throw invalid(if (stream.e2ee) "ciphertext is required" else "text is required")
        val size = if (r.hasText()) r.textBytes.size() else r.ciphertext.mlsMessage.size()
        if (size > MAX_DELTA_BYTES) throw invalid("delta is too long")
        stream.turn?.delta(size)
        stream.lastActivity = now()
        hub.publish(stream.members - s.principal.userId, ServerFrame.newBuilder()
            .setStreamDelta(r.toBuilder().setSenderId(s.principal.userId)).build())
    }

    suspend fun end(s: Session, r: StreamEnd): SendResult {
        val final = r.final
        val stream = owned(s, final.conversationId, r.streamId)
        stream.turn?.let { turn -> db.tx { turn.checkFinal(it, s.principal, final, stream.cancelled) } }
        // The server can tag plain answers; inside ciphertext the agent sets stream_id itself.
        val tagged = when {
            final.hasCiphertext() -> final
            final.hasPlain() && final.plain.hasMessage() -> final.toBuilder().setPlain(final.plain.toBuilder()
                .setMessage(final.plain.message.toBuilder().setStreamId(r.streamId))).build()
            else -> throw invalid("final must be a message")
        }
        val result = timeline.send(s.principal, tagged)
        live.remove(final.conversationId to r.streamId)
        return result
    }

    /** Any member may stop a stream. Everyone, the agent included, is told. */
    suspend fun cancel(p: Principal, r: StreamCancel) {
        val stream = live[r.conversationId to r.streamId]
        db.tx { dsl ->
            requireMember(dsl, r.conversationId, p.userId)
            if (stream == null && !finishQuestion(dsl, r.conversationId, r.streamId)) throw notFound("stream not found")
        }
        stream?.cancelled = true
        hub.publish(stream?.members ?: listOf(p.userId), ServerFrame.newBuilder().setStreamCancel(r.toBuilder().setUserId(p.userId)).build())
    }

    /** The connection closed: its unfinished streams die. */
    fun closed(s: Session) = live.entries.filter { it.value.owner === s }.forEach { died(it.key) }

    /** Called periodically. */
    fun expireIdle() = live.entries.filter { it.value.turn?.expired() == true || now() - it.value.lastActivity > IDLE_MILLIS }.forEach { died(it.key) }

    private fun died(key: Pair<Long, Long>) {
        val stream = live.remove(key) ?: return
        hub.publish(stream.members, ServerFrame.newBuilder().setStreamCancel(
            StreamCancel.newBuilder().setConversationId(key.first).setStreamId(key.second)).build())
    }

    private fun owned(s: Session, conversationId: Long, streamId: Long): Live {
        val stream = live[conversationId to streamId]
        if (stream == null || stream.owner !== s) throw notFound("stream not found")
        return stream
    }

    private companion object {
        const val MAX_PER_CONNECTION = 16
        const val MAX_DELTA_BYTES = 8 * 1024 // ciphertext deltas carry MLS framing
        const val IDLE_MILLIS = 5 * 60_000L
    }
}
