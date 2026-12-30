package me.startupme.orbits

import com.google.protobuf.util.JsonFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.startupme.orbits.db.Tables.BOTS
import me.startupme.orbits.db.tables.records.OutboxRecord
import org.jooq.DSLContext
import me.startupme.orbits.proto.v1.Pong
import kotlinx.coroutines.withContext
import me.startupme.orbits.db.Tables.WEBHOOK_DELIVERIES
import me.startupme.orbits.proto.v1.WebhookDeliveries
import me.startupme.orbits.proto.v1.WebhookDelivery
import org.jooq.impl.DSL
import me.startupme.orbits.proto.v1.ServerFrame
import org.slf4j.LoggerFactory
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pushes bots' events to their webhook URLs (bot.proto). Each delivery is an outbox job queued in the event's
 * transaction: at least once, retried with backoff for about 1.5 hours, then dropped and logged.
 */
// shortcut: targets are cached per node (set() on change); with several nodes, reload them from BOTS on each job.
class Webhooks(private val db: Db, private val allowPrivate: Boolean, private val outbox: Outbox, private val trustedHosts: Set<String> = emptySet()) : AutoCloseable {
    private class Target(val url: String, val secret: String)

    private val log = LoggerFactory.getLogger(Webhooks::class.java)
    private val targets = ConcurrentHashMap<Long, Target>() // bot user id -> target
    private val printer = JsonFormat.printer().omittingInsignificantWhitespace()
    private val http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NEVER) // a redirect could point at an internal address
        .build()

    init {
        runBlocking {
            db.tx { dsl ->
                dsl.select(BOTS.USER_ID, BOTS.WEBHOOK_URL, BOTS.WEBHOOK_SECRET).from(BOTS).where(BOTS.WEBHOOK_URL.isNotNull, DSL.notExists(suspendedAppBot(BOTS.USER_ID))).fetch()
            }.forEach { targets[it.value1()] = Target(it.value2(), it.value3()) }
        }
    }

    fun set(botId: Long, url: String?, secret: String?) {
        if (url == null || secret == null) targets.remove(botId) else targets[botId] = Target(url, secret)
    }

    /** Rejects non-http(s) URLs, and private/loopback addresses unless the server allows them (SSRF). */
    fun validate(url: String) {
        val uri = runCatching { URI(url) }.getOrNull()
        if (uri?.scheme !in setOf("http", "https") || uri?.host.isNullOrEmpty()) throw invalid("webhook_url must be an http(s) URL")
        if (url.length > 2000) throw invalid("webhook_url is too long")
        checkAddress(uri!!.host)
    }

    /** ORBITS_TRUSTED_HOSTS: hosts the operator vouches for, reached even on a private address (split DNS, hairpin NAT). */
    fun isTrusted(host: String?) = host != null && host.lowercase().trimEnd('.') in trustedHosts

    private fun checkAddress(host: String) {
        if (allowPrivate || isTrusted(host)) return
        // Unguarded on purpose: a host with any private address is refused outright, not just filtered.
        val addresses = runCatching { InetAddress.getAllByName(host).toList() }.getOrElse { throw invalid("webhook host does not resolve") }
        if (addresses.any(::isPrivate)) throw invalid("webhook_url points to a private address")
    }

    /** Runs a request to [url] with its host guarded (SsrfGuard): the connection cannot land on a private address. */
    fun <T> guarded(url: String, block: () -> T): T = if (allowPrivate || isTrusted(URI(url).host)) block() else SsrfGuard.during(URI(url).host, block)

    /** In the event's transaction: one job per recipient bot with a webhook, except the sender. */
    fun enqueue(dsl: DSLContext, recipients: Collection<Long>, senderId: Long, frame: () -> ServerFrame) {
        if (targets.isEmpty()) return
        val bots = recipients.filter { it != senderId && targets.containsKey(it) }
        if (bots.isEmpty()) return
        val body = printer.print(frame()).toByteArray()
        bots.forEach { outbox.enqueue(dsl, Outbox.Kind.WEBHOOK, it, body) }
    }

    /** The WEBHOOK job. The final outcome (delivered, or dropped after the last attempt) goes to the delivery log. */
    suspend fun run(job: OutboxRecord, last: Boolean): Outbox.Outcome {
        val t = targets[job.target] ?: return Outbox.Outcome.DONE // the webhook was removed, or its app suspended
        val (status, error) = withContext(Dispatchers.IO) { attempt(t, String(job.payload)) }
        if (error.isEmpty()) {
            Metrics.count("orbits_webhook_total", "result", "delivered")
            record(job.target, t.url, true, status, job.attempts, "")
            return Outbox.Outcome.DONE
        }
        job.lastError = error
        if (!last) return Outbox.Outcome.RETRY
        Metrics.count("orbits_webhook_total", "result", "dropped")
        record(job.target, t.url, false, status, job.attempts, error)
        return Outbox.Outcome.DROP
    }

    /** One signed POST: (HTTP status or 0, error or "" on 2xx). Blocking. */
    private fun attempt(t: Target, body: String): Pair<Int, String> = try {
        // Checked again at send time (DNS may have changed since the URL was saved), and the connect is guarded too.
        checkAddress(URI(t.url).host)
        val ts = now().toString()
        val req = HttpRequest.newBuilder(URI(t.url))
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/json")
            .header("X-Orbits-Timestamp", ts)
            .header("X-Orbits-Signature", "sha256=" + sign(t.secret, "$ts.$body"))
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val status = guarded(t.url) { http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode() }
        status to (if (status in 200..299) "" else "HTTP $status")
    } catch (e: Exception) {
        0 to (e.message ?: e::class.simpleName ?: "error").take(200)
    }

    /** A single test delivery of a Pong frame, answered at once and not recorded. */
    suspend fun test(url: String, secret: String): WebhookDelivery = withContext(Dispatchers.IO) {
        val (status, error) = attempt(Target(url, secret), printer.print(ServerFrame.newBuilder().setPong(Pong.getDefaultInstance()).build()))
        WebhookDelivery.newBuilder().setUrl(url).setDelivered(error.isEmpty()).setHttpStatus(status).setAttempts(1).setError(error).setCreatedAt(now()).build()
    }

    private suspend fun record(botId: Long, url: String, delivered: Boolean, status: Int, attempts: Int, error: String) {
        runCatching {
            db.tx { dsl ->
                dsl.insertInto(WEBHOOK_DELIVERIES)
                    .set(WEBHOOK_DELIVERIES.BOT_USER_ID, botId).set(WEBHOOK_DELIVERIES.URL, url).set(WEBHOOK_DELIVERIES.DELIVERED, delivered)
                    .set(WEBHOOK_DELIVERIES.HTTP_STATUS, status).set(WEBHOOK_DELIVERIES.ATTEMPTS, attempts).set(WEBHOOK_DELIVERIES.ERROR, error)
                    .set(WEBHOOK_DELIVERIES.CREATED_AT, now()).execute()
            }
        }.onFailure { log.warn("could not record a webhook delivery", it) }
    }

    /** Periodic: delivery records live 7 days. */
    suspend fun cleanup() = db.tx { dsl -> dsl.deleteFrom(WEBHOOK_DELIVERIES).where(WEBHOOK_DELIVERIES.CREATED_AT.lt(now() - 7L * 24 * 3600 * 1000)).execute() }

    /** Newest first, for the given bots. */
    suspend fun deliveries(botIds: Collection<Long>, beforeId: Long, limit: Int): WebhookDeliveries = db.tx { dsl ->
        val n = if (limit <= 0) 50 else minOf(limit, 200)
        val rows = dsl.selectFrom(WEBHOOK_DELIVERIES)
            .where(WEBHOOK_DELIVERIES.BOT_USER_ID.`in`(botIds), if (beforeId > 0) WEBHOOK_DELIVERIES.ID.lt(beforeId) else DSL.noCondition())
            .orderBy(WEBHOOK_DELIVERIES.ID.desc()).limit(n + 1).fetch()
        WebhookDeliveries.newBuilder().addAllDeliveries(rows.take(n).map {
            WebhookDelivery.newBuilder().setId(it.id).setBotUserId(it.botUserId).setUrl(it.url).setDelivered(it.delivered)
                .setHttpStatus(it.httpStatus).setAttempts(it.attempts).setError(it.error).setCreatedAt(it.createdAt).build()
        }).setNextBeforeId(if (rows.size > n) rows[n - 1].id else 0).build()
    }

    override fun close() {}

    companion object {
        fun sign(secret: String, payload: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
            return HexFormat.of().formatHex(mac.doFinal(payload.toByteArray()))
        }

        fun isPrivate(a: InetAddress): Boolean {
            if (a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress || a.isAnyLocalAddress || a.isMulticastAddress) return true
            val b = a.address
            if (a is Inet6Address) return (b[0].toInt() and 0xfe) == 0xfc // fc00::/7 unique local
            return b[0].toInt() == 100 && (b[1].toInt() and 0xc0) == 64    // 100.64.0.0/10 carrier-grade NAT
        }
    }
}
