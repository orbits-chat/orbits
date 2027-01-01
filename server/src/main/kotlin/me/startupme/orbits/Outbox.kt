package me.startupme.orbits

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import me.startupme.orbits.db.Tables.OUTBOX
import me.startupme.orbits.db.tables.records.OutboxRecord
import org.jooq.DSLContext
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Durable outgoing work: notification decisions, pushes, mail and webhook deliveries. A job is written in the
 * transaction that causes it, so it exists exactly when that change committed. Workers claim due jobs with
 * FOR UPDATE SKIP LOCKED under a lease, so jobs survive restarts and several nodes can share the table. Delivery is
 * at least once: a job whose worker dies runs again when its lease ends.
 */
class Outbox(val db: Db) : AutoCloseable {
    enum class Kind(val id: Short, val maxAttempts: Int) {
        NOTIFY(1, 5),   // decide who gets pushes for an event; fans out into PUSH jobs
        PUSH(2, 5),     // one device; pushes are stale after a few minutes anyway
        MAIL(3, 6),
        WEBHOOK(4, 8),
        TRIGGER(5, 5),  // decide pushes for retract, read elsewhere, app installed, scopes changed, new device
        REPORT(7, 8), // receipt number only, to the configured local channel
        FEEDBACK(6, 8), // relay one feedback to ORBITS_FEEDBACK_URL (Feedback.kt)
        RECAP(8, 1), // conversation ID and revisions only; never retry paid inference
        QUESTION(9, 1), // workspace assistant DM and trigger sequence only
    }

    enum class Outcome { DONE, RETRY, DROP }

    /** [last]: no retry follows, whatever the outcome. */
    fun interface Handler {
        suspend fun run(job: OutboxRecord, last: Boolean): Outcome
    }

    private val log = LoggerFactory.getLogger(Outbox::class.java)
    private val handlers = ConcurrentHashMap<Short, Pair<Kind, Handler>>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val permits = Semaphore(64)
    private val inFlight = AtomicInteger()
    private val signal = Channel<Unit>(Channel.CONFLATED)

    fun handle(kind: Kind, handler: Handler) { handlers[kind.id] = kind to handler }

    /** In the causing transaction. The workers are woken once it commits. */
    fun enqueue(dsl: DSLContext, kind: Kind, target: Long, payload: ByteArray, delayMillis: Long = 0) {
        val now = now()
        dsl.insertInto(OUTBOX).set(OUTBOX.KIND, kind.id).set(OUTBOX.TARGET, target).set(OUTBOX.PAYLOAD, payload)
            .set(OUTBOX.DUE_AT, now + delayMillis).set(OUTBOX.CREATED_AT, now).execute()
        afterCommit { signal.trySend(Unit) }
    }

    suspend fun enqueue(kind: Kind, target: Long, payload: ByteArray) = db.tx { enqueue(it, kind, target, payload) }

    // Use outbox_due_idx. Keep leased work visible until it finishes; scheduled retries aren't overdue.
    suspend fun oldestOverdueSeconds(): Long = db.tx { dsl ->
        val due = dsl.select(OUTBOX.DUE_AT).from(OUTBOX).orderBy(OUTBOX.DUE_AT).limit(1).fetchOne(OUTBOX.DUE_AT)
        if (due == null) 0L else (now() - due).coerceAtLeast(0L) / 1000
    }

    /** The worker loop: on every commit that queued work, and every second for retries and other nodes' leases. */
    fun start() {
        scope.launch {
            while (true) {
                runCatching { while (claimAndRun() > 0) yield() }.onFailure { log.warn("outbox worker failed", it) }
                withTimeoutOrNull(1000) { signal.receive() }
            }
        }
    }

    /** Claims up to a batch of due jobs and starts them; returns how many. */
    private suspend fun claimAndRun(): Int {
        inFlight.incrementAndGet() // a claim in progress counts, so drain() never sees "idle" while jobs are being taken
        try {
            return claimAndRunNow()
        } finally {
            inFlight.decrementAndGet()
        }
    }

    private suspend fun claimAndRunNow(): Int {
        val now = now()
        val jobs = db.tx { dsl ->
            val rows = dsl.selectFrom(OUTBOX).where(OUTBOX.DUE_AT.le(now), OUTBOX.LOCKED_UNTIL.lt(now))
                .orderBy(OUTBOX.DUE_AT).limit(BATCH).forUpdate().skipLocked().fetch()
            if (rows.isNotEmpty()) {
                dsl.update(OUTBOX).set(OUTBOX.LOCKED_UNTIL, now + LEASE).set(OUTBOX.ATTEMPTS, OUTBOX.ATTEMPTS.plus(1))
                    .where(OUTBOX.ID.`in`(rows.map { it.id })).execute()
            }
            rows.onEach { it.attempts += 1 }
        }
        for (job in jobs) {
            inFlight.incrementAndGet()
            scope.launch {
                try { permits.withPermit { runCatching { run(job) }.onFailure { log.warn("outbox job {} failed", job.id, it) } } }
                finally { inFlight.decrementAndGet() } // the lease runs out and the job is retried
            }
        }
        return jobs.size
    }

    private suspend fun run(job: OutboxRecord) {
        val (kind, handler) = handlers[job.kind] ?: run { log.warn("no handler for outbox kind {}", job.kind); return }
        val last = job.attempts >= kind.maxAttempts
        val outcome = runCatching { handler.run(job, last) }.getOrElse {
            log.info("outbox {} job {} failed: {}", kind, job.id, it.message)
            job.lastError = (it.message ?: it::class.simpleName ?: "error").take(300)
            Outcome.RETRY
        }
        if (outcome == Outcome.RETRY && !last) {
            db.tx { dsl ->
                dsl.update(OUTBOX).set(OUTBOX.DUE_AT, now() + backoff(job.attempts)).set(OUTBOX.LOCKED_UNTIL, 0L)
                    .set(OUTBOX.LAST_ERROR, job.lastError).where(OUTBOX.ID.eq(job.id)).execute()
            }
            return
        }
        if (outcome != Outcome.DONE) {
            Metrics.count("orbits_outbox_dropped_total", "kind", kind.name.lowercase())
            log.info("outbox {} job {} dropped after {} attempt(s)", kind, job.id, job.attempts)
        }
        db.tx { dsl -> dsl.deleteFrom(OUTBOX).where(OUTBOX.ID.eq(job.id)).execute() }
    }

    /** Runs every due job, including those they queue, until nothing is due or running. Tests and shutdown. */
    suspend fun drain() {
        while (true) {
            val started = claimAndRun()
            if (started == 0 && inFlight.get() == 0) return
            delay(10)
        }
    }

    override fun close() = scope.cancel()

    companion object {
        private const val BATCH = 100
        private const val LEASE = 5 * 60_000L

        /** 2 s, 8 s, 32 s, about 2 and 8.5 minutes, then hourly at most. */
        fun backoff(attempts: Int): Long = minOf(2_000L shl (2 * (attempts - 1)).coerceIn(0, 20), 3_600_000L)

        /** Small length-prefixed payloads for jobs that carry several strings. */
        fun pack(vararg fields: String): ByteArray = ByteArrayOutputStream().also { out ->
            DataOutputStream(out).use { d -> fields.forEach { val b = it.toByteArray(); d.writeInt(b.size); d.write(b) } }
        }.toByteArray()

        fun unpack(bytes: ByteArray): List<String> = DataInputStream(ByteArrayInputStream(bytes)).use { d ->
            buildList { while (d.available() > 0) add(String(ByteArray(d.readInt()).also(d::readFully))) }
        }
    }
}
