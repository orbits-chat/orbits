package me.startupme.orbits

import me.startupme.orbits.proto.v1.ClientFrame
import java.util.concurrent.ConcurrentHashMap

/** Token bucket per key: [ratePerSecond] sustained, bursts up to [burst]. */
// shortcut: in-process, so limits are per node; move to PostgreSQL or a shared store when running multi-node (D2).
class TokenBucket(private val ratePerSecond: Double, private val burst: Double) {
    private class State(var tokens: Double, var at: Long)
    private val states = ConcurrentHashMap<Long, State>()

    fun take(key: Long): Boolean {
        val now = System.nanoTime()
        var ok = false
        states.compute(key) { _, s ->
            val state = s ?: State(burst, now)
            state.tokens = minOf(burst, state.tokens + (now - state.at) / 1e9 * ratePerSecond)
            state.at = now
            if (state.tokens >= 1) { state.tokens -= 1; ok = true }
            state
        }
        if (states.size > 100_000) states.values.removeIf { now - it.at > 60_000_000_000L }
        return ok
    }
}

/** API rate limits per account (people and bots alike), so one client or app cannot flood a server. */
class Limits {
    private val writes = TokenBucket(10.0, 30.0)   // anything that appends to a timeline or changes state
    private val ephemeral = TokenBucket(50.0, 200.0) // typing, stream deltas, read marks
    private val reads = TokenBucket(30.0, 100.0)   // everything else, REST included

    fun check(userId: Long, op: ClientFrame.OpCase) {
        val bucket = when (op) {
            ClientFrame.OpCase.TYPING, ClientFrame.OpCase.STREAM_DELTA, ClientFrame.OpCase.MARK_READ,
            ClientFrame.OpCase.PING, ClientFrame.OpCase.SET_PRESENCE -> ephemeral
            ClientFrame.OpCase.SEND, ClientFrame.OpCase.AGENT_ACTION, ClientFrame.OpCase.STREAM_START, ClientFrame.OpCase.STREAM_END, ClientFrame.OpCase.SUBMIT_COMMIT,
            ClientFrame.OpCase.REDACT, ClientFrame.OpCase.CREATE_CONVERSATION, ClientFrame.OpCase.ADD_MEMBERS,
            ClientFrame.OpCase.REMOVE_MEMBER, ClientFrame.OpCase.UPDATE_CONVERSATION, ClientFrame.OpCase.DELETE_CONVERSATION,
            ClientFrame.OpCase.JOIN_CHANNEL, ClientFrame.OpCase.UPLOAD_KEY_PACKAGES,
            ClientFrame.OpCase.PUBLISH_IDENTITY_KEY, ClientFrame.OpCase.REQUEST_JOIN, ClientFrame.OpCase.SET_MESSAGE_STYLE -> writes
            else -> reads
        }
        if (!bucket.take(userId)) throw rateLimited()
    }

    fun rest(userId: Long) {
        if (!reads.take(userId)) throw rateLimited()
    }
}
