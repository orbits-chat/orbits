package me.startupme.orbits

import me.startupme.orbits.db.Tables.FEEDBACK
import me.startupme.orbits.db.Tables.USERS
import me.startupme.orbits.db.Tables.WORKSPACES
import me.startupme.orbits.db.Tables.WORKSPACE_PROFILES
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
 * "Send feedback" (auth.proto SendFeedback): stored with the signed-in sender, then relayed by the outbox as JSON to
 * ORBITS_FEEDBACK_URL with ORBITS_FEEDBACK_TOKEN as a Bearer token. The body fits the orbits dev console's
 * POST /api/vocs: {text, author_name, author_handle, meta}. Off (404) without a URL.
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
            val workspace = r.workspaceId.takeIf { it != 0L && workspaceScopes(dsl, it, p.userId) != null }
            val id = dsl.insertInto(FEEDBACK)
                .set(FEEDBACK.USER_ID, p.userId).set(FEEDBACK.WORKSPACE_ID, workspace).set(FEEDBACK.TEXT, text)
                .set(FEEDBACK.CLIENT, r.client).set(FEEDBACK.CLIENT_VERSION, r.clientVersion).set(FEEDBACK.CREATED_AT, now())
                .returning(FEEDBACK.ID).fetchOne()!!.id
            outbox.enqueue(dsl, Outbox.Kind.FEEDBACK, id, ByteArray(0))
        }
    }

    /** Outbox FEEDBACK job: [OutboxRecord.target] is the feedback id. */
    suspend fun run(job: OutboxRecord, @Suppress("UNUSED_PARAMETER") last: Boolean): Outbox.Outcome {
        val url = settings.feedbackUrl ?: return Outbox.Outcome.DROP // turned off since it was sent
        val body = db.tx { dsl ->
            val row = dsl.select(FEEDBACK.asterisk(), USERS.HANDLE, USERS.DISPLAY_NAME, WORKSPACES.NAME, WORKSPACE_PROFILES.DISPLAY_NAME)
                .from(FEEDBACK).join(USERS).on(USERS.ID.eq(FEEDBACK.USER_ID))
                .leftJoin(WORKSPACES).on(WORKSPACES.ID.eq(FEEDBACK.WORKSPACE_ID))
                .leftJoin(WORKSPACE_PROFILES).on(WORKSPACE_PROFILES.WORKSPACE_ID.eq(FEEDBACK.WORKSPACE_ID), WORKSPACE_PROFILES.USER_ID.eq(FEEDBACK.USER_ID))
                .where(FEEDBACK.ID.eq(job.target)).fetchOne() ?: return@tx null
            val name = row[WORKSPACE_PROFILES.DISPLAY_NAME]?.takeIf { it.isNotBlank() } ?: row[USERS.DISPLAY_NAME].ifBlank { row[USERS.HANDLE] }
            toJson(mapOf(
                "text" to row[FEEDBACK.TEXT], "author_name" to name, "author_handle" to row[USERS.HANDLE],
                "meta" to mapOf(
                    "server" to settings.publicUrl, "feedback_id" to row[FEEDBACK.ID].toString(), "user_id" to row[FEEDBACK.USER_ID].toString(),
                    "workspace" to (row[WORKSPACES.NAME] ?: ""), "client" to row[FEEDBACK.CLIENT], "version" to row[FEEDBACK.CLIENT_VERSION],
                ),
            ))
        } ?: return Outbox.Outcome.DROP // the account was deleted meanwhile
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
        // The URL is the operator's own setting, so private addresses are fine (no SSRF guard, unlike bot webhooks).
        val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build()
    }
}
