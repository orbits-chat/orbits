package me.startupme.orbits

import java.text.Normalizer
import me.startupme.orbits.db.Tables.SERVER_POLICY
import me.startupme.orbits.db.Tables.USERS
import org.jooq.DSLContext

/** Refuses names and unencrypted messages with a word the server admin blocked. Refused text is not stored or logged. */
class WordFilter {
    private class Loaded(val at: Long, val words: String, val pattern: Regex?)
    @Volatile private var loaded: Loaded? = null

    fun check(dsl: DSLContext, userId: Long, vararg texts: String, locale: String? = null) {
        val pattern = pattern(dsl) ?: return
        if (texts.none { pattern.containsMatchIn(normalize(it)) }) return
        val tag = locale ?: dsl.select(USERS.LOCALE).from(USERS).where(USERS.ID.eq(userId)).fetchOne(USERS.LOCALE)
        throw invalid(I18n.t(I18n.localeOf(tag), "This contains a word that is not allowed on this server."))
    }

    fun update(dsl: DSLContext, input: String) {
        val words = input.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (input.length > 20_000 || '\u0000' in input) throw invalid("the blocked word list is too long")
        // A single character would refuse almost everything.
        words.find { normalize(it).trim().length < 2 }?.let { throw invalid("blocked words need at least 2 characters: $it") }
        dsl.update(SERVER_POLICY).set(SERVER_POLICY.BLOCKED_WORDS, words.joinToString("\n")).execute()
        afterCommit { loaded = null }
    }

    /** Messages are a hot path: read the list at most every 5 seconds, which is also how late another node may be. */
    private fun pattern(dsl: DSLContext): Regex? {
        val current = loaded
        if (current != null && now() - current.at < 5_000) return current.pattern
        val words = dsl.select(SERVER_POLICY.BLOCKED_WORDS).from(SERVER_POLICY).fetchSingle().value1()
        val pattern = if (current != null && words == current.words) current.pattern else compile(words)
        loaded = Loaded(now(), words, pattern)
        return pattern
    }

    companion object {
        private val invisible = Regex("""\p{Cf}+""")
        private val space = Regex("""\s+""")
        private val latin = Regex("""[\p{IsLatin}\p{N}]""")

        internal fun normalize(text: String) =
            Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase().replace(invisible, "").replace(space, " ")

        /** Latin entries match whole words ("ass" is not "class"); Korean and Japanese attach endings, so those match anywhere. */
        internal fun compile(words: String): Regex? = words.lines().map { normalize(it).trim() }.filter { it.isNotEmpty() }.map {
            (if (latin.matches(it.take(1))) """(?<![\p{IsLatin}\p{N}])""" else "") + Regex.escape(it) +
                if (latin.matches(it.takeLast(1))) """(?![\p{IsLatin}\p{N}])""" else ""
        }.takeIf { it.isNotEmpty() }?.joinToString("|")?.toRegex()
    }
}
