package me.startupme.orbits

import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import kotlinx.coroutines.channels.Channel
import me.startupme.orbits.proto.v1.Presence
import me.startupme.orbits.proto.v1.PresenceStatus
import me.startupme.orbits.proto.v1.ServerFrame
import java.util.concurrent.ConcurrentHashMap

/** Share immutable payloads across writers, never the transport frame itself. */
class Outbound(private val message: ServerFrame) {
    private val binary by lazy { message.toByteArray() }
    private val json by lazy { Codec.Json.encode(message).data }

    fun encode(codec: Codec): Frame = when (codec) {
        Codec.Binary -> Frame.Binary(true, binary)
        Codec.Json -> Frame.Text(true, json)
    }
}

/** One authenticated WebSocket connection. */
class Session(val principal: Principal) {
    val out = Channel<Outbound>(OUT_BUFFER)

    /** Users whose presence this connection is subscribed to. Guarded by the Hub. */
    internal var watching: Set<Long> = emptySet()
    @Volatile internal var away = false

    /** Why the server ends this connection; the writer closes the socket with it. */
    @Volatile var closeReason: CloseReason? = null
        private set

    /** Never blocks. A client that cannot keep up is disconnected and must Sync on reconnect (D4). */
    fun push(frame: ServerFrame) = push(Outbound(frame))

    fun push(frame: Outbound) {
        if (out.trySend(frame).isFailure) close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "client too slow"))
    }

    fun close(reason: CloseReason) {
        if (closeReason == null) closeReason = reason
        out.close()
    }

    private companion object {
        const val OUT_BUFFER = 1024
    }
}

/** In-process fan-out to connected sessions (D2), and the presence that follows from them (D5). */
class Hub {
    private val byUser = ConcurrentHashMap<Long, MutableSet<Session>>()
    private val watchers = ConcurrentHashMap<Long, MutableSet<Session>>() // watched user -> subscribed sessions
    private val presenceLock = Any()

    fun add(s: Session) = presenceChange(s.principal.userId) {
        byUser.compute(s.principal.userId) { _, set ->
            if (s.principal.user.isAgent) set?.forEach { it.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "runner replaced")) }
            (set ?: ConcurrentHashMap.newKeySet()).apply { add(s) }
        }
    }

    fun remove(s: Session) = presenceChange(s.principal.userId) {
        val userId = s.principal.userId
        byUser.computeIfPresent(userId) { _, set -> set.remove(s); set.ifEmpty { null } }
        s.watching.forEach { unwatch(it, s) }
        s.watching = emptySet()
    }

    fun connectionCount() = byUser.values.sumOf { it.size }

    fun disconnectAgents() {
        byUser.forEach { (id, sessions) -> if (sessions.any { it.principal.user.isAgent }) disconnectAgent(id) }
    }

    fun publish(userIds: Iterable<Long>, frame: ServerFrame) {
        val shared = Outbound(frame)
        for (id in userIds) byUser[id]?.forEach { it.push(shared) }
    }

    fun pushToDevice(userId: Long, deviceId: Long, frame: ServerFrame) {
        byUser[userId]?.forEach { if (it.principal.deviceId == deviceId) it.push(frame) }
    }

    /** Disconnects the user's sessions that match, e.g. after their device was revoked. */
    fun kick(userId: Long, reason: CloseReason, which: (Principal) -> Boolean) {
        byUser[userId]?.forEach { if (which(it.principal)) it.close(reason) }
    }

    fun setAway(session: Session, isAway: Boolean) = presenceChange(session.principal.userId) {
        session.away = isAway
    }

    /** Replaces the session's presence subscription and returns the current status of those users. */
    fun watch(s: Session, userIds: Set<Long>): List<Presence> = synchronized(presenceLock) {
        (s.watching - userIds).forEach { unwatch(it, s) }
        (userIds - s.watching).forEach { id -> watchers.compute(id) { _, set -> (set ?: ConcurrentHashMap.newKeySet()).apply { add(s) } } }
        s.watching = userIds
        userIds.map { presence(it) }
    }

    private fun unwatch(userId: Long, s: Session) {
        watchers.computeIfPresent(userId) { _, set -> set.remove(s); set.ifEmpty { null } }
    }

    /** Connected and not AWAY: they see things live, so no push (docs/notifications.md 2.1). */
    fun isActive(userId: Long) = status(userId) == PresenceStatus.ONLINE

    private fun status(userId: Long): PresenceStatus {
        val sessions = byUser[userId] ?: return PresenceStatus.OFFLINE
        return if (sessions.any { !it.away }) PresenceStatus.ONLINE else PresenceStatus.AWAY
    }

    private fun presence(userId: Long) = Presence.newBuilder().setUserId(userId).setStatus(status(userId)).build()

    /** Runs a change and tells the user's watchers if their status moved. Serialized so transitions are not lost. */
    private fun presenceChange(userId: Long, change: () -> Unit) = synchronized(presenceLock) {
        val before = status(userId)
        change()
        if (status(userId) != before) {
            val frame = ServerFrame.newBuilder().setPresence(presence(userId)).build()
            watchers[userId]?.forEach { it.push(frame) }
        }
    }
}
