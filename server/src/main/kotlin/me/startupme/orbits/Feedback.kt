package me.startupme.orbits

import me.startupme.orbits.db.Tables.FEEDBACK
import me.startupme.orbits.db.tables.records.OutboxRecord
import me.startupme.orbits.proto.v1.SendFeedback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Authenticate and rate limit locally. A random receipt identifies the submission across retries, not its sender.
 */
class FeedbackService(private val db: Db, private val outbox: Outbox, private val settings: Settings) {
    private val log = LoggerFactory.getLogger(FeedbackService::class.java)
    private val perUser = TokenBucket(1.0 / 60, 5.0) // five at once, then one a minute

    val enabled get() = settings.feedbackUrl != null

    suspend fun send(p: Principal, r: SendFeedback) {
        if (!enabled) throw notFound("feedback is not enabled on this server")
        val text = r.text.trim()
        if (text.isEmpty() || text.length > 5000) throw invalid("text must be 1 to 5000 characters")
        if (r.client.length > 40 || r.clientVersion.length > 40) throw invalid("client is too long")
        if (!perUser.take(p.userId)) throw rateLimited()
        db.tx { dsl ->
            val id = dsl.insertInto(FEEDBACK)
                .set(FEEDBACK.TEXT, text)
                .set(FEEDBACK.CLIENT, platform(r.client)).set(FEEDBACK.CLIENT_VERSION, version(r.clientVersion)).set(FEEDBACK.CREATED_AT, now())
                .returning(FEEDBACK.ID).fetchOne()!!.id
            outbox.enqueue(dsl, Outbox.Kind.FEEDBACK, id, ByteArray(0))
        }
    }

    /** Outbox FEEDBACK job: [OutboxRecord.target] is the feedback id. */
    suspend fun run(job: OutboxRecord, @Suppress("UNUSED_PARAMETER") last: Boolean): Outbox.Outcome {
        val url = settings.feedbackUrl ?: return Outbox.Outcome.DROP // turned off since it was sent
        val body = db.tx { dsl ->
            val row = dsl.selectFrom(FEEDBACK).where(FEEDBACK.ID.eq(job.target)).fetchOne() ?: return@tx null
            toJson(mapOf("text" to row.text, "meta" to mapOf(
                "feedback_id" to row.receiptId, "client" to platform(row.client), "version" to version(row.clientVersion),
            )))
        } ?: return Outbox.Outcome.DROP
        val request = HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/json").header("Accept", "application/json")
            .apply { settings.feedbackToken?.let { header("Authorization", "Bearer $it") } }
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
        val status = withContext(Dispatchers.IO) { http.send(request, HttpResponse.BodyHandlers.discarding()) }.statusCode()
        return when {
            status in 200..299 -> {
                db.tx { dsl -> dsl.update(FEEDBACK).set(FEEDBACK.RELAYED_AT, now()).where(FEEDBACK.ID.eq(job.target)).execute() }
                Outbox.Outcome.DONE
            }
            status == 429 || status >= 500 -> Outbox.Outcome.RETRY
            else -> { // a wrong URL or token will not fix itself; the feedback stays in the table
                log.warn("feedback {}: {} answered {}; not retrying", job.target, url, status)
                Outbox.Outcome.DROP
            }
        }
    }

    private companion object {
        fun platform(value: String) = when (value) {
            "android", "ios", "web", "desktop" -> value
            else -> ""
        }
        val release = Regex("[0-9]+(?:\\.[0-9]+){1,3}")
        fun version(value: String) = value.takeIf(release::matches).orEmpty()

        // The URL is the operator's own setting, so private addresses are fine (no SSRF guard, unlike bot webhooks).
        val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build()
    }
}
