package me.startupme.orbits

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jooq.DSLContext
import org.slf4j.LoggerFactory
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** Written in the transaction that erases something. */
enum class Erased(val id: Short) {
    ACCOUNT(1), WORKSPACE(2), CONVERSATION(3), MESSAGE(4);

    fun log(dsl: DSLContext, target: Long, seq: Long = 0) {
        dsl.execute("insert into deletion_log (at, kind, target, seq) values (?, ?, ?, ?)", now(), id, target, seq)
    }
}

/**
 * Keeps a copy of the deletion log in object storage, apart from the database, and replays what a restored database
 * has not seen. Also deletes records whose retention period ended (docs/operations.md).
 */
class Deletions(
    private val db: Db, private val storage: Storage, private val accounts: AccountService,
    private val workspaces: WorkspaceService, private val conversations: Conversations, private val timeline: Timeline,
) {
    private data class Entry(val id: UUID, val at: Long, val kind: Short, val target: Long, val seq: Long) {
        override fun toString() = "$id $at $kind $target $seq"
    }

    private val log = LoggerFactory.getLogger(Deletions::class.java)
    private val lock = Mutex()
    private var replayed = false
    private var copied: String? = null

    /** Call before serving, then repeatedly. Never overwrites the copy before replaying it. */
    suspend fun sync() = lock.withLock {
        val origin = db.tx { it.fetchOne("select id from deletion_log_origin")!!.get(0, UUID::class.java) }.toString()
        if (!replayed) {
            val lines = storage.read(KEY)?.lines()?.filter { it.isNotBlank() }.orEmpty()
            if (lines.isNotEmpty() && lines.first() != origin) {
                log.error("the deletion log in object storage belongs to another database; not replaying or replacing it")
                return@withLock
            }
            replay(lines.drop(1).map(this::parse))
            replayed = true
        }
        val text = (listOf(origin) + db.tx(this::entries)).joinToString("\n")
        if (text == copied) return@withLock
        storage.write(KEY, text)
        copied = text
    }

    private fun parse(line: String) = line.split(' ').let { (id, at, kind, target, seq) -> Entry(UUID.fromString(id), at.toLong(), kind.toShort(), target.toLong(), seq.toLong()) }

    private fun entries(dsl: DSLContext) = dsl.fetch("select id, at, kind, target, seq from deletion_log order by at, id").map {
        Entry(it.get(0, UUID::class.java), it.get(1, Long::class.java), it.get(2, Short::class.java), it.get(3, Long::class.java), it.get(4, Long::class.java))
    }

    private suspend fun replay(copy: List<Entry>) {
        val known = db.tx(this::entries).mapTo(HashSet()) { it.id }
        val missing = copy.filter { it.id !in known }
        for (e in missing) {
            when (e.kind) {
                Erased.ACCOUNT.id -> accounts.eraseAgain(e.target)
                Erased.WORKSPACE.id -> workspaces.eraseAgain(e.target)
                Erased.CONVERSATION.id -> conversations.eraseAgain(e.target)
                Erased.MESSAGE.id -> timeline.eraseAgain(e.target, e.seq)
                else -> error("unknown deletion kind ${e.kind}")
            }
            // Marked last, so an interrupted replay starts over with this entry.
            db.tx { it.execute("insert into deletion_log (id, at, kind, target, seq) values (?, ?, ?, ?, ?)", e.id, e.at, e.kind, e.target, e.seq) }
        }
        if (missing.isNotEmpty()) log.warn("replayed {} deletions made after this database was backed up", missing.size)
    }

    suspend fun cleanup() = db.tx { dsl ->
        val today = Instant.ofEpochMilli(now()).atZone(ZoneOffset.UTC)
        fun before(time: java.time.ZonedDateTime) = time.toInstant().toEpochMilli()
        dsl.execute("delete from feedback where created_at < ?", before(today.minusYears(1)))
        dsl.execute("delete from login_log where at < ?", before(today.minusDays(90)))
        // Access records of administrators: two years covers both legal minimums.
        dsl.execute("delete from admin_audit where occurred_at < ?", before(today.minusYears(2)))
        dsl.execute("delete from workspace_email_codes where sent_at < ?", before(today.minusDays(1)))
        // Longer than any backup lives (28 days).
        dsl.execute("delete from deletion_log where at < ?", before(today.minusDays(35)))
        Unit
    }

    companion object { const val KEY = "deletion-log.txt" }
}
