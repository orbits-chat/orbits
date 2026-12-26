package me.startupme.orbits

import me.startupme.orbits.proto.v1.PresenceStatus
import me.startupme.orbits.proto.v1.Presences
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.SetPresence
import me.startupme.orbits.proto.v1.SubscribePresence
import me.startupme.orbits.proto.v1.Typing
import java.util.concurrent.ConcurrentHashMap

/** Typing and presence: fanned out to connected clients, never stored (D5). */
class Ephemeral(private val db: Db, private val hub: Hub) {
    private val lastTyping = ConcurrentHashMap<Pair<Long, Long>, Pair<Long, Typing.Kind>>() // (device, conversation) -> (ms, kind)

    suspend fun typing(p: Principal, r: Typing) {
        val now = now()
        val key = p.deviceId to r.conversationId
        // Repeats of the same kind are dropped; a change (e.g. an agent going THINKING -> TOOL_USE) always passes.
        val last = lastTyping[key]
        if (last != null && last.second == r.kind && now - last.first < TYPING_INTERVAL) return
        lastTyping[key] = now to r.kind
        if (lastTyping.size > 100_000) lastTyping.values.removeIf { now - it.first > TYPING_INTERVAL }

        val others = db.tx { dsl ->
            val c = requireMember(dsl, r.conversationId, p.userId)
            requireDmAllowed(dsl, c, p.userId)
            memberIds(dsl, r.conversationId)
        } - p.userId
        hub.publish(others, ServerFrame.newBuilder().setTyping(r.toBuilder().setUserId(p.userId)).build())
    }

    fun setPresence(session: Session, r: SetPresence) = when (r.status) {
        PresenceStatus.ONLINE -> hub.setAway(session, false)
        PresenceStatus.AWAY -> hub.setAway(session, true)
        else -> throw invalid("status must be ONLINE or AWAY")
    }

    /** Only users who share a workspace with the caller can be watched. */
    suspend fun subscribe(s: Session, r: SubscribePresence): Presences {
        if (r.userIdsCount > MAX_WATCHED) throw invalid("at most $MAX_WATCHED users")
        val allowed = db.tx { dsl -> sharedWorkspaceUsers(dsl, s.principal.userId, r.userIdsList.toSet()) }
        return Presences.newBuilder().addAllPresences(hub.watch(s, allowed)).build()
    }

    private companion object {
        const val TYPING_INTERVAL = 2_500L
        const val MAX_WATCHED = 500
    }
}
