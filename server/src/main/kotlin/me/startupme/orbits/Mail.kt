package me.startupme.orbits

import io.ktor.websocket.CloseReason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import me.startupme.orbits.db.Tables.CONVERSATIONS
import me.startupme.orbits.db.Tables.EMAIL_TOKENS
import me.startupme.orbits.db.Tables.EVENTS
import me.startupme.orbits.db.Tables.EVENT_MENTIONS
import me.startupme.orbits.db.Tables.MEMBERS
import me.startupme.orbits.db.Tables.NOTIFICATION_SETTINGS
import me.startupme.orbits.db.Tables.PUSH_REGISTRATIONS
import me.startupme.orbits.db.Tables.SESSIONS
import me.startupme.orbits.db.Tables.USERS
import me.startupme.orbits.db.tables.records.OutboxRecord
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.PasswordResetConfirm
import me.startupme.orbits.proto.v1.PasswordResetRequest
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.slf4j.LoggerFactory

/**
 * Renders mail from templates and queues it in the outbox, in the caller's transaction when there is one. Delivery
 * tries the configured provider (up to three quick tries for transient failures), then the fallback provider, and
 * the outbox retries the whole thing later. Disabled (every send is a no-op) when mail is not configured.
 */
class Mailer(private val settings: MailSettings?, publicUrl: String, private val outbox: Outbox? = null) {
    private val log = LoggerFactory.getLogger(Mailer::class.java)
    private val primary = settings?.primary?.build()
    private val fallback = settings?.fallback?.build()
    private val templates = settings?.let {
        MailTemplates(it.templatesDir, mapOf("product_name" to it.productName, "public_url" to publicUrl, "logo_url" to it.logoUrl, "brand_color" to it.brandColor))
    }
    val enabled = primary != null

    fun render(to: String, kind: MailTemplates.Kind, vars: Map<String, Any> = emptyMap(), locale: String = I18n.defaultLocale): MailMessage? {
        val r = templates?.render(kind, vars, locale) ?: return null
        return MailMessage(settings!!.from, to, r.subject, r.text, r.html, java.util.UUID.randomUUID().toString())
    }

    /** In the caller's transaction: the mail goes out only if it commits. */
    fun send(dsl: DSLContext, to: String, kind: MailTemplates.Kind, vars: Map<String, Any> = emptyMap(), locale: String = I18n.defaultLocale) {
        val m = render(to, kind, vars, locale) ?: return
        outbox!!.enqueue(dsl, Outbox.Kind.MAIL, 0, Outbox.pack(kind.id, m.from, m.to, m.subject, m.text, m.html, m.idempotencyKey))
    }

    suspend fun send(to: String, kind: MailTemplates.Kind, vars: Map<String, Any> = emptyMap(), locale: String = I18n.defaultLocale) {
        if (enabled) outbox!!.db.tx { send(it, to, kind, vars, locale) }
    }

    /** The MAIL job. */
    suspend fun run(job: OutboxRecord, last: Boolean): Outbox.Outcome {
        val f = Outbox.unpack(job.payload)
        val outcome = deliver(MailMessage(f[1], f[2], f[3], f[4], f[5], f[6]))
        if (outcome == Outbox.Outcome.DONE || last || outcome == Outbox.Outcome.DROP) {
            Metrics.count("orbits_mail_total", "kind", f[0], "result", if (outcome == Outbox.Outcome.DONE) "sent" else "failed")
            if (outcome != Outbox.Outcome.DONE) log.warn("mail {} could not be sent", f[0])
        }
        return outcome
    }

    /** One delivery round: the provider, then the fallback. DROP only when both refused for good. */
    suspend fun deliver(m: MailMessage): Outbox.Outcome {
        val p = attempt(primary ?: return Outbox.Outcome.DROP, m)
        if (p == SendResult.OK) return Outbox.Outcome.DONE
        val f = fallback?.let { attempt(it, m) }
        return when {
            f == SendResult.OK -> Outbox.Outcome.DONE
            p == SendResult.FAILED && (f == null || f == SendResult.FAILED) -> Outbox.Outcome.DROP
            else -> Outbox.Outcome.RETRY
        }
    }

    /** Up to three tries with exponential backoff for transient failures; a permanent failure stops at once. */
    private suspend fun attempt(t: MailTransport, m: MailMessage): SendResult {
        repeat(3) { i ->
            val result = runCatching { t.send(m) }.getOrElse { log.info("{} failed: {}", t.name, it.message); SendResult.RETRY }
            when (result) {
                SendResult.OK -> return result
                SendResult.FAILED -> { log.info("{} refused the mail", t.name); return result }
                SendResult.RETRY -> if (i < 2) delay(settings!!.retryBaseMillis shl (2 * i))
            }
        }
        return SendResult.RETRY
    }

    /** Waits until queued mail (and everything else in the outbox) is done; tests. */
    suspend fun drain() = outbox!!.drain()
}

/** Mail flows of D10/D12: verification, password reset, security notices (D1, D2) and the digest (F1). */
class AccountMail(private val db: Db, private val hub: Hub, private val mailer: Mailer, private val publicUrl: String, private val digestDelayMillis: Long) {
    private val resetsPerIp = RateLimiter(max = 10, windowMillis = 3_600_000)
    private val resetsPerEmail = RateLimiter(max = 3, windowMillis = 3_600_000)
    private val verificationsPerUser = RateLimiter(max = 3, windowMillis = 3_600_000)

    // ---- D3: verification

    /** After signup: a link that proves the address. No-op without SMTP. */
    fun sendVerification(dsl: DSLContext, userId: Long, email: String) {
        if (!mailer.enabled) return
        val token = issue(dsl, userId, VERIFY, 24 * HOUR)
        mailer.send(dsl, email, MailTemplates.Kind.VERIFY_EMAIL, mapOf("link" to "$publicUrl/v1/auth/verify-email?token=$token", "hours" to 24), localeOf(dsl, userId))
    }

    suspend fun resendVerification(p: Principal) {
        if (!mailer.enabled) throw invalid("email is not configured on this server")
        if (!verificationsPerUser.hit(p.userId.toString())) throw rateLimited()
        db.tx { dsl ->
            val u = dsl.selectFrom(USERS).where(USERS.ID.eq(p.userId)).fetchOne()!!
            if (u.emailVerified || u.email == null) throw invalid("nothing to verify")
            sendVerification(dsl, u.id, u.email)
        }
    }

    /** The link from the mail. Returns the text of a small HTML page. */
    suspend fun verify(token: String): Boolean = db.tx { dsl ->
        val row = consume(dsl, token, VERIFY) ?: return@tx false
        dsl.update(USERS).set(USERS.EMAIL_VERIFIED, true).where(USERS.ID.eq(row.userId)).execute()
        true
    }

    // ---- D3: password reset

    /** Always looks the same to the caller, whether or not the address belongs to an account. */
    suspend fun requestReset(r: PasswordResetRequest, ip: String) {
        if (!mailer.enabled) throw invalid("password reset by email is not configured; ask an admin")
        val email = r.email.trim().lowercase()
        if (!resetsPerIp.hit(ip) || !resetsPerEmail.hit(email)) throw rateLimited()
        db.tx { dsl ->
            val u = dsl.selectFrom(USERS).where(USERS.EMAIL.eq(email), USERS.IS_BOT.isFalse, USERS.PASSWORD_HASH.isNotNull).fetchOne() ?: return@tx
            val token = issue(dsl, u.id, RESET, HOUR)
            mailer.send(dsl, email, MailTemplates.Kind.PASSWORD_RESET, mapOf("link" to "$publicUrl/reset-password?token=$token", "handle" to u.handle), I18n.localeOf(u.locale))
        }
    }

    /** Sets the new password, marks the email verified (the link proved it), and signs out every device. */
    suspend fun confirmReset(r: PasswordResetConfirm, ip: String) {
        if (r.newPassword.length !in 8..256) throw invalid("password must be 8 to 256 characters")
        val hash = withContext(Dispatchers.Default) { Passwords.hash(r.newPassword) }
        var ended: AfterCommit? = null
        val (userId, email) = db.tx { dsl ->
            val row = consume(dsl, r.token, RESET) ?: throw invalid("the link is invalid or expired")
            dsl.update(USERS).set(USERS.PASSWORD_HASH, hash).set(USERS.EMAIL_VERIFIED, true).where(USERS.ID.eq(row.userId)).execute()
            dsl.deleteFrom(PUSH_REGISTRATIONS).where(PUSH_REGISTRATIONS.USER_ID.eq(row.userId)).execute()
            ended = endSessions(dsl, SESSIONS.USER_ID.eq(row.userId))
            row.userId to dsl.select(USERS.EMAIL).from(USERS).where(USERS.ID.eq(row.userId)).fetchOne(USERS.EMAIL)
        }
        db.logAttempt("password_reset", "ok", userId, ip)
        hub.kick(userId, CloseReason(CloseReason.Codes.VIOLATED_POLICY, "password reset")) { true }
        ended?.publish(hub)
        email?.let { mailer.send(it, MailTemplates.Kind.PASSWORD_RESET_DONE, locale = db.tx { dsl -> localeOf(dsl, userId) }) }
    }

    // ---- D1, D2: security notices, to verified addresses only

    /** [vars] get the user's language, for values that need translating. */
    suspend fun securityNotice(userId: Long, kind: MailTemplates.Kind, vars: (String) -> Map<String, Any> = { emptyMap() }) {
        if (!mailer.enabled) return
        val row = db.tx { dsl -> dsl.select(USERS.EMAIL, USERS.LOCALE).from(USERS).where(USERS.ID.eq(userId), USERS.EMAIL_VERIFIED.isTrue).fetchOne() } ?: return
        val locale = I18n.localeOf(row.value2())
        mailer.send(row.value1(), kind, vars(locale), locale)
    }

    private fun localeOf(dsl: DSLContext, userId: Long) =
        I18n.localeOf(dsl.select(USERS.LOCALE).from(USERS).where(USERS.ID.eq(userId)).fetchOne(USERS.LOCALE))

    // ---- F1: digest

    /**
     * One mail per opted-in, verified, inactive user with DMs, group messages or mentions that arrived in
     * (last digest, now - delay] and are still unread. Counts and conversation names only, never message content.
     */
    suspend fun digest() {
        if (!mailer.enabled) return
        val windowEnd = now() - digestDelayMillis
        val candidates = db.tx { dsl ->
            dsl.select(USERS.ID, USERS.EMAIL, NOTIFICATION_SETTINGS.LAST_DIGEST_AT, USERS.LOCALE).from(NOTIFICATION_SETTINGS)
                .join(USERS).on(USERS.ID.eq(NOTIFICATION_SETTINGS.USER_ID))
                .where(NOTIFICATION_SETTINGS.EMAIL_DIGEST.isTrue, USERS.EMAIL_VERIFIED.isTrue, USERS.EMAIL.isNotNull)
                .fetch()
        }
        for (c in candidates) {
            val (userId, email, since) = Triple(c.value1(), c.value2(), c.value3())
            val locale = I18n.localeOf(c.value4())
            if (hub.isActive(userId)) continue
            val lines = db.tx { dsl -> digestLines(dsl, userId, since, windowEnd, locale) }
            db.tx { dsl -> // the window moves and the mail is queued together: exactly one digest per window
                dsl.update(NOTIFICATION_SETTINGS).set(NOTIFICATION_SETTINGS.LAST_DIGEST_AT, windowEnd).where(NOTIFICATION_SETTINGS.USER_ID.eq(userId)).execute()
                if (lines.isNotEmpty()) mailer.send(dsl, email, MailTemplates.Kind.DIGEST, mapOf("items" to lines), locale)
            }
        }
    }

    private fun digestLines(dsl: DSLContext, userId: Long, since: Long, until: Long, locale: String): List<String> {
        val inWindow = EVENTS.CREATED_AT.gt(since).and(EVENTS.CREATED_AT.le(until))
        val direct = dsl.select(CONVERSATIONS.ID, CONVERSATIONS.KIND, CONVERSATIONS.NAME, DSL.count()).from(EVENTS)
            .join(MEMBERS).on(MEMBERS.CONVERSATION_ID.eq(EVENTS.CONVERSATION_ID), MEMBERS.USER_ID.eq(userId))
            .join(CONVERSATIONS).on(CONVERSATIONS.ID.eq(EVENTS.CONVERSATION_ID))
            .where(inWindow, EVENTS.SEQ.gt(MEMBERS.LAST_READ_SEQ), EVENTS.MESSAGE.isTrue, EVENTS.SENDER_ID.ne(userId),
                CONVERSATIONS.KIND.`in`(Conversation.Kind.DM_VALUE.toShort(), Conversation.Kind.GROUP_VALUE.toShort()))
            .groupBy(CONVERSATIONS.ID, CONVERSATIONS.KIND, CONVERSATIONS.NAME).fetch()
        val mentions = dsl.select(CONVERSATIONS.NAME, DSL.count()).from(EVENT_MENTIONS)
            .join(EVENTS).on(EVENTS.CONVERSATION_ID.eq(EVENT_MENTIONS.CONVERSATION_ID), EVENTS.SEQ.eq(EVENT_MENTIONS.SEQ))
            .join(MEMBERS).on(MEMBERS.CONVERSATION_ID.eq(EVENT_MENTIONS.CONVERSATION_ID), MEMBERS.USER_ID.eq(userId))
            .join(CONVERSATIONS).on(CONVERSATIONS.ID.eq(EVENT_MENTIONS.CONVERSATION_ID))
            .where(EVENT_MENTIONS.USER_ID.eq(userId), inWindow, EVENT_MENTIONS.SEQ.gt(MEMBERS.LAST_READ_SEQ),
                CONVERSATIONS.KIND.eq(Conversation.Kind.CHANNEL_VALUE.toShort()))
            .groupBy(CONVERSATIONS.NAME).fetch()
        // One source text per form (I18n): plurals differ by language, so "1 ..." and "{n} ..." are separate texts.
        fun line(n: Int, one: String, many: String, vararg vars: Pair<String, Any>) =
            if (n == 1) I18n.t(locale, one, *vars) else I18n.t(locale, many, "n" to n, *vars)
        return direct.map { r ->
            val n = r.value4()
            when {
                r.value2().toInt() == Conversation.Kind.DM_VALUE -> line(n, "1 new message in a direct message", "{n} new messages in a direct message")
                r.value3().isEmpty() -> line(n, "1 new message in a group", "{n} new messages in a group")
                else -> line(n, "1 new message in #{channel}", "{n} new messages in #{channel}", "channel" to r.value3())
            }
        } + mentions.map { r -> line(r.value2(), "1 mention in #{channel}", "{n} mentions in #{channel}", "channel" to r.value1()) }
    }

    // ---- tokens

    private fun issue(dsl: DSLContext, userId: Long, kind: Short, ttl: Long): String {
        val token = Tokens.new()
        dsl.insertInto(EMAIL_TOKENS)
            .set(EMAIL_TOKENS.TOKEN_HASH, Tokens.hash(token)).set(EMAIL_TOKENS.USER_ID, userId).set(EMAIL_TOKENS.KIND, kind)
            .set(EMAIL_TOKENS.EXPIRES_AT, now() + ttl).set(EMAIL_TOKENS.CREATED_AT, now())
            .execute()
        return token
    }

    /** Single use: the row is deleted when read. */
    private fun consume(dsl: DSLContext, token: String, kind: Short) =
        dsl.deleteFrom(EMAIL_TOKENS).where(EMAIL_TOKENS.TOKEN_HASH.eq(Tokens.hash(token)), EMAIL_TOKENS.KIND.eq(kind)).returning().fetchOne()
            ?.takeIf { it.expiresAt > now() }

    suspend fun cleanup() = db.tx { dsl -> dsl.deleteFrom(EMAIL_TOKENS).where(EMAIL_TOKENS.EXPIRES_AT.lt(now())).execute() }

    private companion object {
        const val VERIFY: Short = 1
        const val RESET: Short = 2
        const val HOUR = 3_600_000L
    }
}
