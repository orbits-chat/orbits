package me.startupme.orbits

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import me.startupme.orbits.proto.v1.MarkRead
import me.startupme.orbits.proto.v1.ReadState
import me.startupme.orbits.proto.v1.ServerFrame
import org.jooq.DSLContext
import org.jooq.exception.DataAccessException

internal data class ReadKey(val user: Long, val conversation: Long)

/** One worker bounds ordinary reads to one DB connection. A full queue backpressures the caller. */
internal class ReadBatch(private val db: Db, private val hub: Hub, private val notifier: Notifier) {
    private data class Request(val key: ReadKey, val principal: Principal, val seq: Long) {
        val done = CompletableDeferred<Unit>()
    }

    private val queue = Channel<Request>(1024, onUndeliveredElement = { it.done.cancel() })

    suspend fun submit(p: Principal, r: MarkRead) {
        val request = Request(ReadKey(p.userId, r.conversationId), p, r.seq)
        queue.send(request)
        request.done.await()
    }

    suspend fun run() {
        try {
            for (first in queue) {
                val batch = mutableListOf(first)
                try {
                    delay(100)
                    while (batch.size < 128) batch.add(queue.tryReceive().getOrNull() ?: break)
                    val latest = batch.groupBy { it.key }.mapValues { (_, requests) -> requests.maxBy { it.seq } }
                    val allowed = try {
                        db.tx { apply(it, latest) }
                    } catch (e: DataAccessException) {
                        // Only retry a transaction PostgreSQL explicitly rolled back.
                        if (e.sqlState() !in setOf("40P01", "40001")) throw e
                        db.tx { apply(it, latest) }
                    }
                    for (r in batch) {
                        if (r.key in allowed) r.done.complete(Unit)
                        else r.done.completeExceptionally(notFound("conversation not found"))
                    }
                } catch (e: Exception) {
                    batch.forEach { it.done.completeExceptionally(e) }
                    if (e is kotlinx.coroutines.CancellationException) throw e
                }
            }
        } finally {
            queue.cancel()
        }
    }

    private fun apply(dsl: DSLContext, latest: Map<ReadKey, Request>): Set<ReadKey> {
        val requests = latest.values
        val rows = dsl.fetch("""with requested as (
                select * from unnest(?::bigint[], ?::bigint[], ?::bigint[], ?::bigint[]) as r(uid,cid,seq,device)
            ), changed as (
                update members m set last_read_seq=least(r.seq,c.last_seq)
                from requested r join conversations c on c.id=r.cid
                where m.conversation_id=r.cid and m.user_id=r.uid and m.last_read_seq<least(r.seq,c.last_seq)
                returning r.uid,r.cid,m.last_read_seq,c.workspace_id,c.kind,c.name,c.e2ee,
                    exists(select 1 from push_registrations where user_id=r.uid and device_id<>r.device) as push
            ), audiences as materialized (
                select cid,array(select user_id from members where conversation_id=cid limit ?) as peers
                from (select distinct cid from changed) ids
            )
            select r.uid,r.cid,x.last_read_seq,x.workspace_id,x.kind,x.name,x.e2ee,x.push,
                case when cardinality(a.peers) <= ? then a.peers end as peers
            from requested r left join changed x using(uid,cid) left join audiences a on a.cid=x.cid
            where x.uid is not null or exists(select 1 from members m where m.user_id=r.uid and m.conversation_id=r.cid)""",
            requests.map { it.key.user }.toTypedArray(), requests.map { it.key.conversation }.toTypedArray(),
            requests.map { it.seq }.toTypedArray(), requests.map { it.principal.deviceId }.toTypedArray(),
            READ_RECEIPT_MAX_MEMBERS + 1, READ_RECEIPT_MAX_MEMBERS)
            .associateBy { ReadKey(it["uid"] as Long, it["cid"] as Long) }
        val changed = rows.filterValues { it["last_read_seq"] != null }
        if (changed.isEmpty()) return rows.keys
        val counts = readCounts(dsl, changed.keys)
        for ((key, row) in changed) {
            val seq = row["last_read_seq"] as Long
            if (row["push"] == true) {
                val c = Notifier.Conv(key.conversation, row["workspace_id"] as Long, (row["kind"] as Number).toInt(), row["name"] as String, row["e2ee"] as Boolean)
                notifier.enqueueRead(dsl, latest.getValue(key).principal, c, seq)
            }
            val peers = row.get("peers", Array<Long>::class.java)?.asList()
            val count = counts.getValue(key)
            afterCommit {
                val state = ReadState.newBuilder().setConversationId(key.conversation).setUserId(key.user).setLastReadSeq(seq)
                hub.publish(listOf(key.user), ServerFrame.newBuilder().setReadState(state.clone().setUnreadCount(count.unread).setBadge(count.badge)).build())
                if (peers != null) hub.publish(peers - key.user, ServerFrame.newBuilder().setReadState(state).build())
            }
        }
        return rows.keys
    }
}
