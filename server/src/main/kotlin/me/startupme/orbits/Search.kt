package me.startupme.orbits

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import me.startupme.orbits.db.Tables.CONVERSATIONS
import me.startupme.orbits.db.Tables.EVENTS
import me.startupme.orbits.db.Tables.MEMBERS
import me.startupme.orbits.db.Tables.SEARCH_DOCS
import me.startupme.orbits.proto.v1.Content
import me.startupme.orbits.proto.v1.Event
import me.startupme.orbits.proto.v1.SearchHit
import me.startupme.orbits.proto.v1.SearchResults
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.slf4j.LoggerFactory
import java.text.Normalizer
import java.util.Locale

/**
 * Search tokens (docs/search.md). One function for documents and queries, so the two always agree.
 * - CJK scripts have no spaces between words, and Korean glues particles to them, so CJK runs become characters and
 *   character bigrams: any substring of two or more characters is the conjunction of its bigrams.
 * - Other scripts are words. Latin letters lose their accents and ß becomes ss ("für" = "fur", "Straße" = "strasse").
 *   Words of 10+ characters also index their tails, so parts of compounds are found ("besprechung" in
 *   "Projektbesprechung"). Query words match by prefix, after dropping one common English or German ending
 *   ("deployed" finds "deploy", "Besprechungen" finds "Besprechung"). That only widens a prefix, so nothing the plain
 *   word would find is lost.
 */
object SearchText {
    private const val MAX_WORD = 64
    private const val MAX_QUERY_TERMS = 32
    private const val TAILS_FROM = 10 // words this long index their tails (compounds)
    private const val MIN_TAIL = 4
    private const val MIN_STEM = 4 // shorter stems widen too much ("speed" -> "spe")

    // Longest first; one is dropped from a query word if at least MIN_STEM characters remain.
    private val ENDINGS = listOf("ungen" to "ung", "ies" to "", "ing" to "", "ern" to "", "ed" to "", "es" to "", "en" to "", "er" to "", "em" to "", "s" to "", "e" to "", "n" to "")

    private fun isCjk(cp: Int) = when (Character.UnicodeScript.of(cp)) {
        Character.UnicodeScript.HANGUL, Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> true
        else -> cp == 0x30FC // the long vowel mark in katakana words ("タワー") is in the Common script
    }

    private fun isMark(cp: Int) = when (Character.getType(cp).toByte()) {
        Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK -> true
        else -> false
    }

    /** Latin letters without accents; other characters unchanged. */
    private fun fold(cp: Int): String {
        if (cp == 'ß'.code) return "ss"
        val s = String(Character.toChars(cp))
        if (Character.UnicodeScript.of(cp) != Character.UnicodeScript.LATIN) return s
        return Normalizer.normalize(s, Normalizer.Form.NFD).filterNot { Character.getType(it).toByte() == Character.NON_SPACING_MARK }
    }

    /** Maximal runs of word characters, each either all CJK or all other letters and digits, as characters. */
    private fun runs(text: String): List<Pair<Boolean, List<String>>> {
        val s = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        val out = mutableListOf<Pair<Boolean, List<String>>>()
        var cur = mutableListOf<String>()
        var curCjk = false
        fun flush() { if (cur.isNotEmpty()) { out += curCjk to cur; cur = mutableListOf() } }
        s.codePoints().forEach { cp ->
            val cjk = isCjk(cp)
            when {
                cjk || Character.isLetterOrDigit(cp) -> {
                    if (cur.isNotEmpty() && cjk != curCjk) flush()
                    curCjk = cjk
                    if (cjk) cur += String(Character.toChars(cp)) else fold(cp).forEach { cur += it.toString() }
                }
                isMark(cp) && cur.isNotEmpty() && !curCjk -> cur += String(Character.toChars(cp)) // e.g. Devanagari vowel signs
                else -> flush()
            }
        }
        flush()
        return out
    }

    private fun word(cps: List<String>) = cps.take(MAX_WORD).joinToString("")

    fun documentTokens(text: String): Set<String> {
        val out = LinkedHashSet<String>()
        for ((cjk, cps) in runs(text)) {
            if (cjk) { out += cps; cps.zipWithNext { a, b -> out += a + b }; continue }
            val w = cps.take(MAX_WORD)
            out += word(w)
            if (w.size >= TAILS_FROM) for (i in 1..w.size - MIN_TAIL) out += word(w.drop(i))
        }
        return out
    }

    /** A tsquery in Postgres' input syntax (lexemes taken literally), or null when the text has no usable words. */
    fun query(text: String, matchAny: Boolean = false): String? {
        val terms = LinkedHashSet<String>()
        for ((cjk, cps) in runs(text)) {
            if (!cjk) { if (cps.size >= 2) terms += quote(stem(word(cps))) + ":*" } // one letter would match nearly everything
            else if (cps.size == 1) terms += quote(cps[0])
            else cps.zipWithNext { a, b -> terms += quote(a + b) }
        }
        return terms.take(MAX_QUERY_TERMS).joinToString(if (matchAny) " | " else " & ").ifEmpty { null }
    }

    /** Drops one common ending, and a doubled final consonant after -ing/-ed ("running" -> "run"). */
    fun stem(w: String): String {
        for ((ending, replacement) in ENDINGS) {
            if (!w.endsWith(ending) || w.length - ending.length + replacement.length < MIN_STEM) continue
            val s = w.dropLast(ending.length) + replacement
            val doubled = (ending == "ing" || ending == "ed") && s.length >= 2 && s.last() == s[s.length - 2] && s.last() !in "aeiou"
            return if (doubled) s.dropLast(1) else s
        }
        return w
    }

    private fun quote(t: String) = "'" + t.replace("\\", "\\\\").replace("'", "''") + "'" // tokens hold neither; kept safe anyway
}

internal fun matchesSearch(query: String) =
    DSL.condition("array_to_tsvector(string_to_array({0}, ' ')) @@ {1}::tsquery", SEARCH_DOCS.TOKENS, DSL.`val`(query))

/** Plain-message search. The durable work list is search_seq < last_seq, not the in-memory hints. */
class Search(private val db: Db, val enabled: Boolean) {
    private val log = LoggerFactory.getLogger(Search::class.java)

    private val pending = Channel<Long>(1024)

    fun onAppend(conversationId: Long) {
        if (enabled) afterCommit { pending.trySend(conversationId) }
    }

    suspend fun run() {
        if (!enabled) return
        var nextScan = 0L
        while (true) {
            try {
                if (now() >= nextScan) {
                    nextScan = now() + 30_000
                    catchUp() // startup, dropped hints and retries
                }
                val first = withTimeoutOrNull(nextScan - now()) { pending.receive() } ?: continue
                val ids = linkedSetOf(first)
                for (i in 1..127) ids.add(pending.tryReceive().getOrNull() ?: break)
                for (id in ids) if (!indexBatch(id)) pending.trySend(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("search indexing failed; will retry from the last committed cursor", e)
                delay(1000)
            }
        }
    }

    /** A message was wiped (deleted or redacted). Always, so a later switch-on does not resurrect it. */
    fun forget(dsl: DSLContext, conversationId: Long, seq: Long) {
        dsl.deleteFrom(SEARCH_DOCS).where(SEARCH_DOCS.CONVERSATION_ID.eq(conversationId), SEARCH_DOCS.SEQ.eq(seq)).execute()
    }

    private fun apply(dsl: DSLContext, workspaceId: Long, e: Event) {
        if (!e.hasPlain()) return
        val p = e.plain
        when {
            p.hasMessage() -> dsl.insertInto(SEARCH_DOCS)
                .set(SEARCH_DOCS.CONVERSATION_ID, e.conversationId).set(SEARCH_DOCS.SEQ, e.seq).set(SEARCH_DOCS.WORKSPACE_ID, workspaceId)
                .set(SEARCH_DOCS.SENDER_ID, e.senderId).set(SEARCH_DOCS.CREATED_AT, e.createdAt)
                .set(SEARCH_DOCS.THREAD_ROOT_SEQ, p.message.threadRootSeq).set(SEARCH_DOCS.TOKENS, tokens(p.message.content))
                .onConflictDoNothing().execute()
            p.hasEdit() -> dsl.update(SEARCH_DOCS).set(SEARCH_DOCS.TOKENS, tokens(p.edit.content))
                .where(SEARCH_DOCS.CONVERSATION_ID.eq(e.conversationId), SEARCH_DOCS.SEQ.eq(p.edit.targetSeq)).execute()
            p.hasDelete() -> forget(dsl, e.conversationId, p.delete.targetSeq)
        }
    }

    private fun tokens(c: Content) =
        SearchText.documentTokens(c.text + "\n" + c.attachmentsList.joinToString("\n") { it.name }).joinToString(" ")

    /** Recover missed work and backfill after search was disabled. */
    suspend fun catchUp() {
        if (!enabled) return
        while (true) {
            val pending = db.tx { dsl ->
                dsl.select(CONVERSATIONS.ID).from(CONVERSATIONS)
                    .where(CONVERSATIONS.E2EE.isFalse, CONVERSATIONS.SEARCH_SEQ.lt(CONVERSATIONS.LAST_SEQ)).limit(100).fetch(CONVERSATIONS.ID)
            }
            if (pending.isEmpty()) break
            pending.forEach { indexBatch(it) }
            yield()
        }
    }

    private class Busy : RuntimeException()

    private suspend fun indexBatch(id: Long): Boolean = try {
        db.tx { dsl ->
            val c = dsl.selectFrom(CONVERSATIONS).where(CONVERSATIONS.ID.eq(id)).fetchOne() ?: return@tx true
            if (c.e2ee || c.searchSeq >= c.lastSeq) return@tx true
            val upTo = minOf(c.searchSeq + BATCH, c.lastSeq)
            dsl.select(EVENTS.PAYLOAD).from(EVENTS)
                .where(EVENTS.CONVERSATION_ID.eq(id), EVENTS.SEQ.gt(c.searchSeq), EVENTS.SEQ.le(upTo)).orderBy(EVENTS.SEQ)
                .forShare() // a wipe must not race the insertion of its tokens
                .fetch(EVENTS.PAYLOAD).forEach { apply(dsl, c.workspaceId, Event.parseFrom(it)) }
            // Lock the sequence row only at commit. Never wait behind a delete that itself needs our event locks.
            val available = DSL.select(CONVERSATIONS.ID).from(CONVERSATIONS)
                .where(CONVERSATIONS.ID.eq(id), CONVERSATIONS.SEARCH_SEQ.eq(c.searchSeq)).forNoKeyUpdate().skipLocked()
            if (dsl.update(CONVERSATIONS).set(CONVERSATIONS.SEARCH_SEQ, upTo)
                    .where(CONVERSATIONS.ID.`in`(available)).execute() != 1) throw Busy()
            upTo >= c.lastSeq
        }
    } catch (_: Busy) {
        delay(20)
        false
    }

    data class Query(
        val text: String, val workspaceId: Long = 0, val conversationId: Long = 0, val senderId: Long = 0,
        val after: Long = 0, val before: Long = 0, val cursor: String = "", val limit: Int = 0,
    )

    /** The caller's current conversations only, newest first. */
    suspend fun search(p: Principal, q: Query): SearchResults {
        if (!enabled) throw invalid("search is off on this server")
        val tsquery = SearchText.query(q.text) ?: throw invalid("query needs at least one word")
        val n = if (q.limit <= 0) 20 else minOf(q.limit, 100)
        val conditions = mutableListOf<Condition>(
            matchesSearch(tsquery),
            SEARCH_DOCS.CONVERSATION_ID.`in`(DSL.select(MEMBERS.CONVERSATION_ID).from(MEMBERS).where(MEMBERS.USER_ID.eq(p.userId))),
        )
        if (q.workspaceId > 0) conditions += SEARCH_DOCS.WORKSPACE_ID.eq(q.workspaceId)
        if (q.conversationId > 0) conditions += SEARCH_DOCS.CONVERSATION_ID.eq(q.conversationId)
        if (q.senderId > 0) conditions += SEARCH_DOCS.SENDER_ID.eq(q.senderId)
        if (q.after > 0) conditions += SEARCH_DOCS.CREATED_AT.gt(q.after)
        if (q.before > 0) conditions += SEARCH_DOCS.CREATED_AT.lt(q.before)
        if (q.cursor.isNotEmpty()) {
            val parts = q.cursor.split('.').map { it.toLongOrNull() ?: throw invalid("bad cursor") }
            if (parts.size != 3) throw invalid("bad cursor")
            conditions += DSL.row(SEARCH_DOCS.CREATED_AT, SEARCH_DOCS.CONVERSATION_ID, SEARCH_DOCS.SEQ).lt(parts[0], parts[1], parts[2])
        }
        return db.tx { dsl ->
            val rows = dsl.select(SEARCH_DOCS.CONVERSATION_ID, SEARCH_DOCS.SEQ, SEARCH_DOCS.WORKSPACE_ID, SEARCH_DOCS.CREATED_AT).from(SEARCH_DOCS)
                .where(conditions).orderBy(SEARCH_DOCS.CREATED_AT.desc(), SEARCH_DOCS.CONVERSATION_ID.desc(), SEARCH_DOCS.SEQ.desc())
                .limit(n + 1).fetch()
            val page = rows.take(n)
            val keys = page.map { DSL.row(it.value1(), it.value2()) }
            val events = if (keys.isEmpty()) emptyMap() else dsl.select(EVENTS.PAYLOAD).from(EVENTS)
                .where(DSL.row(EVENTS.CONVERSATION_ID, EVENTS.SEQ).`in`(keys)).fetch(EVENTS.PAYLOAD)
                .map(Event::parseFrom).associateBy { it.conversationId to it.seq }
            val edits = mutableMapOf<Pair<Long, Long>, Content>() // latest edit wins: ordered by seq
            if (keys.isNotEmpty()) dsl.select(EVENTS.PAYLOAD).from(EVENTS)
                .where(DSL.row(EVENTS.CONVERSATION_ID, EVENTS.TARGET_SEQ).`in`(keys)).orderBy(EVENTS.SEQ).fetch(EVENTS.PAYLOAD)
                .map(Event::parseFrom).filter { it.hasPlain() && it.plain.hasEdit() }
                .forEach { edits[it.conversationId to it.plain.edit.targetSeq] = it.plain.edit.content }
            SearchResults.newBuilder().addAllHits(page.mapNotNull { r ->
                val key = r.value1() to r.value2()
                val event = events[key]?.takeIf { it.hasPlain() && it.plain.hasMessage() } ?: return@mapNotNull null
                SearchHit.newBuilder().setEvent(event).setContent(edits[key] ?: event.plain.message.content)
                    .setEdited(key in edits).setWorkspaceId(r.value3()).build()
            }).setNextCursor(if (rows.size > n) page.last().let { "${it.value4()}.${it.value1()}.${it.value2()}" } else "").build()
        }
    }

    private companion object {
        const val BATCH = 32
    }
}
