package me.startupme.orbits

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Request shapes for every mail API provider (against a fake server), retries and the fallback provider. */
class MailProviderTest {
    class Hit(val path: String, val headers: Map<String, String>, val body: String)

    private class FakeApi : AutoCloseable {
        val hits = LinkedBlockingQueue<Hit>()
        val status = ConcurrentHashMap<String, Int>() // path prefix -> status, default 200
        var body = """{"id":"1","MessageId":"m-1"}"""
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                val hit = Hit(ex.requestURI.path, ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }, ex.requestBody.readAllBytes().decodeToString())
                val code = status.entries.firstOrNull { hit.path.startsWith(it.key) }?.value ?: 200 // read before recording
                hits.add(hit)
                val bytes = body.toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(code, bytes.size.toLong()); ex.responseBody.write(bytes); ex.close()
            }
            start()
        }
        val base = "http://127.0.0.1:${server.address.port}"
        fun next() = assertNotNull(hits.poll(10, TimeUnit.SECONDS))
        override fun close() = server.stop(0)
    }

    private val message = MailMessage("Orbits <noreply@orbits.test>", "bob@example.com", "Hello", "plain text", "<p>html</p>", "idem-1")

    private fun send(cfg: TransportConfig) = runBlocking { cfg.build().send(message) }

    @Test
    fun `each provider gets its documented request`() = FakeApi().use { api ->
        data class Case(val cfg: TransportConfig, val path: String, val auth: (Map<String, String>) -> Boolean, val body: List<String>)
        val b64 = { s: String -> Base64.getEncoder().encodeToString(s.toByteArray()) }
        val cases = listOf(
            Case(TransportConfig("resend", apiKey = "re_k", endpoint = api.base), "/emails",
                { it["authorization"] == "Bearer re_k" && it["idempotency-key"] == "idem-1" }, listOf("\"to\":[\"bob@example.com\"]", "\"html\":\"<p>html</p>\"")),
            Case(TransportConfig("sendgrid", apiKey = "SG.k", endpoint = api.base), "/v3/mail/send",
                { it["authorization"] == "Bearer SG.k" }, listOf("\"personalizations\":[{\"to\":[{\"email\":\"bob@example.com\"}]}]", "\"from\":{\"email\":\"noreply@orbits.test\",\"name\":\"Orbits\"}", "\"type\":\"text/plain\"")),
            Case(TransportConfig("mailgun", apiKey = "key-1", domain = "mg.orbits.test", endpoint = api.base), "/v3/mg.orbits.test/messages",
                { it["authorization"] == "Basic " + b64("api:key-1") && it["content-type"]!!.startsWith("application/x-www-form-urlencoded") }, listOf("to=bob%40example.com", "html=%3Cp%3Ehtml%3C%2Fp%3E")),
            Case(TransportConfig("postmark", apiKey = "pm-token", endpoint = api.base), "/email",
                { it["x-postmark-server-token"] == "pm-token" }, listOf("\"To\":\"bob@example.com\"", "\"MessageStream\":\"outbound\"", "\"TextBody\":\"plain text\"")),
            Case(TransportConfig("brevo", apiKey = "xkeysib", endpoint = api.base), "/v3/smtp/email",
                { it["api-key"] == "xkeysib" }, listOf("\"sender\":{\"email\":\"noreply@orbits.test\",\"name\":\"Orbits\"}", "\"htmlContent\":\"<p>html</p>\"")),
            Case(TransportConfig("mailjet", apiKey = "pub", apiSecret = "priv", endpoint = api.base), "/v3.1/send",
                { it["authorization"] == "Basic " + b64("pub:priv") }, listOf("\"Messages\":[{", "\"To\":[{\"Email\":\"bob@example.com\"}]", "\"HTMLPart\":\"<p>html</p>\"")),
            Case(TransportConfig("sparkpost", apiKey = "sp-key", endpoint = api.base), "/api/v1/transmissions",
                { it["authorization"] == "sp-key" }, listOf("\"recipients\":[{\"address\":{\"email\":\"bob@example.com\"}}]", "\"content\":{")),
            Case(TransportConfig("mandrill", apiKey = "md-key", endpoint = api.base), "/api/1.0/messages/send",
                { true }, listOf("\"key\":\"md-key\"", "\"to\":[{\"email\":\"bob@example.com\",\"type\":\"to\"}]", "\"from_email\":\"noreply@orbits.test\"")),
            Case(TransportConfig("mailersend", apiKey = "mlsn.k", endpoint = api.base), "/v1/email",
                { it["authorization"] == "Bearer mlsn.k" }, listOf("\"to\":[{\"email\":\"bob@example.com\"}]", "\"text\":\"plain text\"")),
            Case(TransportConfig("mailtrap", apiKey = "mt-token", endpoint = api.base), "/api/send",
                { it["authorization"] == "Bearer mt-token" }, listOf("\"to\":[{\"email\":\"bob@example.com\"}]")),
            Case(TransportConfig("ses", apiKey = "AKIAEXAMPLE", apiSecret = "secret", region = "eu-west-1", endpoint = api.base), "/v2/email/outbound-emails",
                { it["authorization"]!!.startsWith("AWS4-HMAC-SHA256 Credential=AKIAEXAMPLE/") }, listOf("\"ToAddresses\":[\"bob@example.com\"]", "\"Html\":{")),
        )
        for (c in cases) {
            assertEquals(SendResult.OK, send(c.cfg), c.cfg.provider)
            val hit = api.next()
            assertEquals(c.path, hit.path, c.cfg.provider)
            assertTrue(c.auth(hit.headers), "${c.cfg.provider} auth: ${hit.headers}")
            c.body.forEach { assertTrue(hit.body.contains(it), "${c.cfg.provider} body lacks $it: ${hit.body}") }
        }
        assertEquals(MailSettings.PROVIDERS, cases.map { it.cfg.provider }.toSet() + "smtp")
    }

    @Test
    fun `status codes map to retry, failure and Mandrill's per-recipient rejections`() = FakeApi().use { api ->
        api.status["/emails"] = 503
        assertEquals(SendResult.RETRY, send(TransportConfig("resend", apiKey = "k", endpoint = api.base)))
        api.status["/emails"] = 422
        assertEquals(SendResult.FAILED, send(TransportConfig("resend", apiKey = "k", endpoint = api.base)))
        api.body = """[{"email":"bob@example.com","status":"rejected","reject_reason":"hard-bounce"}]"""
        assertEquals(SendResult.FAILED, send(TransportConfig("mandrill", apiKey = "k", endpoint = api.base)))
    }

    @Test
    fun `transient failures are retried, then the fallback provider takes over`() = FakeApi().use { api ->
        api.status["/emails"] = 500 // Resend keeps failing
        val settings = MailSettings(
            from = "noreply@orbits.test",
            primary = TransportConfig("resend", apiKey = "k", endpoint = api.base),
            fallback = TransportConfig("mailtrap", apiKey = "t", endpoint = api.base),
            retryBaseMillis = 1,
        )
        val mailer = Mailer(settings, "https://orbits.test")
        assertEquals(Outbox.Outcome.DONE, runBlocking { mailer.deliver(mailer.render("bob@example.com", MailTemplates.Kind.PASSWORD_CHANGED)!!) })
        val paths = generateSequence { api.hits.poll() }.map { it.path }.toList()
        assertEquals(listOf("/emails", "/emails", "/emails", "/api/send"), paths)
    }

    @Test
    fun `configuration is checked at startup`() {
        assertFailsWith<IllegalStateException> { TransportConfig("resend").build() }
        assertFailsWith<IllegalStateException> { TransportConfig("mailgun", apiKey = "k").build() }      // no domain
        assertFailsWith<IllegalStateException> { TransportConfig("pigeon", apiKey = "k").build() }
        val legacy = MailSettings.fromEnv(mapOf("ORBITS_SMTP_HOST" to "smtp.example.com", "ORBITS_SMTP_FROM" to "a@b.c"))!!
        assertEquals("smtp", legacy.primary.provider)
        val api = MailSettings.fromEnv(mapOf("ORBITS_MAIL_PROVIDER" to "Postmark", "ORBITS_MAIL_API_KEY" to "t", "ORBITS_MAIL_FROM" to "a@b.c",
            "ORBITS_MAIL_FALLBACK_SMTP_HOST" to "smtp.example.com"))!!
        assertEquals("postmark", api.primary.provider)
        assertEquals("smtp", api.fallback!!.provider)
        assertEquals(null, MailSettings.fromEnv(emptyMap()))
    }
}
