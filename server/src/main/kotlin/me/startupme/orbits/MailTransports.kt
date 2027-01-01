package me.startupme.orbits

import jakarta.mail.Message
import jakarta.mail.Session
import jakarta.mail.Transport
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeBodyPart
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeMultipart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.sesv2.SesV2Client
import software.amazon.awssdk.services.sesv2.model.SesV2Exception
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64
import java.util.Properties

data class MailMessage(val from: String, val to: String, val subject: String, val text: String, val html: String, val idempotencyKey: String)

enum class SendResult { OK, RETRY, FAILED }

/** One way of handing mail to the world. Implementations never log keys or message bodies. */
interface MailTransport {
    val name: String
    suspend fun send(m: MailMessage): SendResult
}

data class SmtpConfig(
    val host: String,
    val port: Int = 587,
    val user: String? = null,
    val password: String? = null,
    val security: String = "starttls", // starttls, tls, or none
)

/** A mail provider and its settings; which fields matter depends on [provider] (see PROVIDERS). */
data class TransportConfig(
    val provider: String,
    val apiKey: String? = null,
    val apiSecret: String? = null, // Mailjet secret key; SES secret access key
    val domain: String? = null,    // Mailgun sending domain
    val region: String? = null,    // Mailgun/SendGrid/SparkPost "eu"; SES AWS region
    val endpoint: String? = null,  // overrides the provider's base URL (tests, proxies, compatible services)
    val stream: String? = null,    // Postmark message stream
    val smtp: SmtpConfig? = null,
)

data class MailSettings(
    val from: String,                    // "Name <address>" or an address
    val primary: TransportConfig,
    val fallback: TransportConfig? = null, // used when the primary keeps failing
    val templatesDir: String? = null,    // custom templates override the built-in ones file by file
    val productName: String = "orbits",
    val logoUrl: String = "",
    val brandColor: String = "#4a154b",
    val retryBaseMillis: Long = 1000,
) {
    companion object {
        val PROVIDERS = setOf("smtp", "resend", "sendgrid", "mailgun", "postmark", "ses", "brevo", "mailjet", "sparkpost", "mandrill", "mailersend", "mailtrap")

        /** ORBITS_MAIL_* (and ORBITS_MAIL_FALLBACK_*); the older ORBITS_SMTP_* still configures an SMTP primary. */
        fun fromEnv(env: Map<String, String>): MailSettings? {
            val primary = transport(env, "ORBITS_MAIL_") ?: env["ORBITS_SMTP_HOST"]?.let { TransportConfig("smtp", smtp = smtp(env, "ORBITS_SMTP_")) } ?: return null
            return MailSettings(
                from = env["ORBITS_MAIL_FROM"] ?: env["ORBITS_SMTP_FROM"] ?: error("ORBITS_MAIL_FROM is required when mail is configured"),
                primary = primary,
                fallback = transport(env, "ORBITS_MAIL_FALLBACK_"),
                templatesDir = env["ORBITS_MAIL_TEMPLATES_DIR"],
                productName = env["ORBITS_MAIL_PRODUCT_NAME"] ?: "orbits",
                logoUrl = env["ORBITS_MAIL_LOGO_URL"] ?: "",
                brandColor = env["ORBITS_MAIL_BRAND_COLOR"] ?: "#4a154b",
            )
        }

        private fun transport(env: Map<String, String>, p: String): TransportConfig? {
            val provider = env["${p}PROVIDER"]?.lowercase() ?: (if (env["${p}SMTP_HOST"] != null) "smtp" else return null)
            return TransportConfig(
                provider = provider,
                apiKey = env["${p}API_KEY"], apiSecret = env["${p}API_SECRET"], domain = env["${p}DOMAIN"],
                region = env["${p}REGION"], endpoint = env["${p}ENDPOINT"], stream = env["${p}STREAM"],
                smtp = if (provider == "smtp") smtp(env, "${p}SMTP_") else null,
            )
        }

        private fun smtp(env: Map<String, String>, p: String) = SmtpConfig(
            host = env["${p}HOST"] ?: error("${p}HOST is required for SMTP"),
            port = env["${p}PORT"]?.toInt() ?: 587,
            user = env["${p}USER"], password = env["${p}PASSWORD"],
            security = env["${p}SECURITY"] ?: "starttls",
        )
    }
}

/** Builds the transport for a provider, refusing missing settings at startup rather than at the first mail. */
fun TransportConfig.build(): MailTransport {
    fun need(v: String?, what: String) = v?.takeIf { it.isNotBlank() } ?: error("mail provider $provider needs $what")
    val eu = region.equals("eu", ignoreCase = true)
    return when (provider) {
        "smtp" -> SmtpTransport(smtp ?: error("mail provider smtp needs SMTP settings"))
        "resend" -> HttpMailTransport.resend(need(apiKey, "an API key"), endpoint ?: "https://api.resend.com")
        "sendgrid" -> HttpMailTransport.sendgrid(need(apiKey, "an API key"), endpoint ?: if (eu) "https://api.eu.sendgrid.com" else "https://api.sendgrid.com")
        "mailgun" -> HttpMailTransport.mailgun(need(apiKey, "an API key"), need(domain, "a sending domain"), endpoint ?: if (eu) "https://api.eu.mailgun.net" else "https://api.mailgun.net")
        "postmark" -> HttpMailTransport.postmark(need(apiKey, "a server token"), stream ?: "outbound", endpoint ?: "https://api.postmarkapp.com")
        "ses" -> SesTransport(need(region, "an AWS region"), apiKey, apiSecret, endpoint)
        "brevo" -> HttpMailTransport.brevo(need(apiKey, "an API key"), endpoint ?: "https://api.brevo.com")
        "mailjet" -> HttpMailTransport.mailjet(need(apiKey, "an API key"), need(apiSecret, "a secret key"), endpoint ?: "https://api.mailjet.com")
        "sparkpost" -> HttpMailTransport.sparkpost(need(apiKey, "an API key"), endpoint ?: if (eu) "https://api.eu.sparkpost.com" else "https://api.sparkpost.com")
        "mandrill" -> HttpMailTransport.mandrill(need(apiKey, "an API key"), endpoint ?: "https://mandrillapp.com")
        "mailersend" -> HttpMailTransport.mailersend(need(apiKey, "an API token"), endpoint ?: "https://api.mailersend.com")
        "mailtrap" -> HttpMailTransport.mailtrap(need(apiKey, "an API token"), endpoint ?: "https://send.api.mailtrap.io")
        else -> error("unknown mail provider $provider; supported: ${MailSettings.PROVIDERS.joinToString()}")
    }
}

/** "Name <a@b.c>" -> (a@b.c, Name); "a@b.c" -> (a@b.c, null). */
fun parseAddress(s: String): Pair<String, String?> {
    val m = Regex("""^\s*(.*?)\s*<([^>]+)>\s*$""").find(s) ?: return s.trim() to null
    return m.groupValues[2].trim() to m.groupValues[1].trim().trim('"').ifEmpty { null }
}

/** Minimal JSON writer for provider requests (including protobuf JSON values; null map values are dropped). */
fun toJson(v: Any?): String = when (v) {
    null -> "null"
    is String -> buildString {
        append('"')
        for (c in v) when {
            c == '"' -> append("\\\""); c == '\\' -> append("\\\\"); c == '\n' -> append("\\n"); c == '\r' -> append("\\r"); c == '\t' -> append("\\t")
            c < ' ' -> append("\\u%04x".format(c.code))
            else -> append(c)
        }
        append('"')
    }
    is Number, is Boolean -> v.toString()
    is com.google.protobuf.Value -> com.google.protobuf.util.JsonFormat.printer().omittingInsignificantWhitespace().print(v)
    is Map<*, *> -> v.entries.filter { it.value != null }.joinToString(",", "{", "}") { toJson(it.key.toString()) + ":" + toJson(it.value) }
    is List<*> -> v.joinToString(",", "[", "]") { toJson(it) }
    else -> error("cannot write ${v::class} as JSON")
}

class SmtpTransport(private val cfg: SmtpConfig) : MailTransport {
    override val name = "smtp"
    private val session = Session.getInstance(Properties().apply {
        put("mail.smtp.host", cfg.host)
        put("mail.smtp.port", cfg.port.toString())
        put("mail.smtp.auth", (cfg.user != null).toString())
        put("mail.smtp.starttls.enable", (cfg.security == "starttls").toString())
        put("mail.smtp.starttls.required", (cfg.security == "starttls").toString())
        put("mail.smtp.ssl.enable", (cfg.security == "tls").toString())
        put("mail.smtp.connectiontimeout", "10000")
        put("mail.smtp.timeout", "10000")
    })

    override suspend fun send(m: MailMessage): SendResult = withContext(Dispatchers.IO) {
        val message = MimeMessage(session).apply {
            setFrom(InternetAddress(m.from))
            setRecipient(Message.RecipientType.TO, InternetAddress(m.to))
            setSubject(m.subject, "UTF-8")
            // text first, HTML last: clients show the last alternative they understand
            setContent(MimeMultipart("alternative").apply {
                addBodyPart(MimeBodyPart().apply { setText(m.text, "UTF-8") })
                addBodyPart(MimeBodyPart().apply { setContent(m.html, "text/html; charset=UTF-8") })
            })
        }
        if (cfg.user != null) Transport.send(message, cfg.user, cfg.password) else Transport.send(message)
        SendResult.OK
    }
}

/** Amazon SES v2 through the AWS SDK (SigV4). Without keys it uses the default AWS credential chain. */
class SesTransport(region: String, accessKey: String?, secretKey: String?, endpoint: String?) : MailTransport {
    override val name = "ses"
    private val client = SesV2Client.builder()
        .region(Region.of(region))
        .httpClient(UrlConnectionHttpClient.create())
        .credentialsProvider(if (accessKey != null && secretKey != null) StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey))
            else DefaultCredentialsProvider.builder().build())
        .apply { endpoint?.let { endpointOverride(URI(it)) } }
        .build()

    override suspend fun send(m: MailMessage): SendResult = withContext(Dispatchers.IO) {
        try {
            client.sendEmail { r ->
                r.fromEmailAddress(m.from).destination { it.toAddresses(m.to) }.content { c ->
                    c.simple { s ->
                        s.subject { it.data(m.subject).charset("UTF-8") }
                            .body { b -> b.text { it.data(m.text).charset("UTF-8") }.html { it.data(m.html).charset("UTF-8") } }
                    }
                }
            }
            SendResult.OK
        } catch (e: SesV2Exception) {
            if (e.statusCode() == 429 || e.statusCode() >= 500) SendResult.RETRY else SendResult.FAILED
        }
    }
}

/** The HTTP mail APIs: one request per mail, mapped from the provider's documented request format. */
class HttpMailTransport private constructor(
    override val name: String,
    private val request: (MailMessage) -> HttpRequest,
    private val accepted: (Int, String) -> Boolean = { status, _ -> status in 200..299 },
) : MailTransport {
    override suspend fun send(m: MailMessage): SendResult {
        val response = withContext(Dispatchers.IO) { http.send(request(m), HttpResponse.BodyHandlers.ofString()) }
        val status = response.statusCode()
        return when {
            accepted(status, response.body()) -> SendResult.OK
            status == 429 || status >= 500 -> SendResult.RETRY
            else -> SendResult.FAILED
        }
    }

    companion object {
        private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build()

        private fun post(url: String, body: String, contentType: String = "application/json", vararg headers: Pair<String, String>): HttpRequest =
            HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(20))
                .header("Content-Type", contentType).header("Accept", "application/json")
                .apply { headers.forEach { (k, v) -> header(k, v) } }
                .POST(HttpRequest.BodyPublishers.ofString(body)).build()

        private fun basic(user: String, password: String) = "Basic " + Base64.getEncoder().encodeToString("$user:$password".toByteArray())
        private fun sender(from: String) = parseAddress(from).let { (email, name) -> mapOf("email" to email, "name" to name) }

        fun resend(key: String, base: String) = HttpMailTransport("resend", { m ->
            post("$base/emails", toJson(mapOf("from" to m.from, "to" to listOf(m.to), "subject" to m.subject, "text" to m.text, "html" to m.html)),
                "application/json", "Authorization" to "Bearer $key", "Idempotency-Key" to m.idempotencyKey)
        })

        fun sendgrid(key: String, base: String) = HttpMailTransport("sendgrid", { m ->
            post("$base/v3/mail/send", toJson(mapOf(
                "personalizations" to listOf(mapOf("to" to listOf(mapOf("email" to m.to)))),
                "from" to sender(m.from), "subject" to m.subject,
                "content" to listOf(mapOf("type" to "text/plain", "value" to m.text), mapOf("type" to "text/html", "value" to m.html)),
            )), "application/json", "Authorization" to "Bearer $key")
        })

        fun mailgun(key: String, domain: String, base: String) = HttpMailTransport("mailgun", { m ->
            val form = listOf("from" to m.from, "to" to m.to, "subject" to m.subject, "text" to m.text, "html" to m.html)
                .joinToString("&") { (k, v) -> "$k=" + URLEncoder.encode(v, Charsets.UTF_8) }
            post("$base/v3/$domain/messages", form, "application/x-www-form-urlencoded", "Authorization" to basic("api", key))
        })

        fun postmark(token: String, stream: String, base: String) = HttpMailTransport("postmark", { m ->
            post("$base/email", toJson(mapOf("From" to m.from, "To" to m.to, "Subject" to m.subject, "TextBody" to m.text, "HtmlBody" to m.html, "MessageStream" to stream)),
                "application/json", "X-Postmark-Server-Token" to token)
        })

        fun brevo(key: String, base: String) = HttpMailTransport("brevo", { m ->
            post("$base/v3/smtp/email", toJson(mapOf("sender" to sender(m.from), "to" to listOf(mapOf("email" to m.to)),
                "subject" to m.subject, "textContent" to m.text, "htmlContent" to m.html)), "application/json", "api-key" to key)
        })

        fun mailjet(key: String, secret: String, base: String) = HttpMailTransport("mailjet", { m ->
            val (email, name) = parseAddress(m.from)
            post("$base/v3.1/send", toJson(mapOf("Messages" to listOf(mapOf(
                "From" to mapOf("Email" to email, "Name" to name), "To" to listOf(mapOf("Email" to m.to)),
                "Subject" to m.subject, "TextPart" to m.text, "HTMLPart" to m.html, "CustomID" to m.idempotencyKey,
            )))), "application/json", "Authorization" to basic(key, secret))
        })

        fun sparkpost(key: String, base: String) = HttpMailTransport("sparkpost", { m ->
            post("$base/api/v1/transmissions", toJson(mapOf("recipients" to listOf(mapOf("address" to mapOf("email" to m.to))),
                "content" to mapOf("from" to sender(m.from), "subject" to m.subject, "text" to m.text, "html" to m.html))),
                "application/json", "Authorization" to key)
        })

        /** Mailchimp Transactional answers 200 with a per-recipient status; rejected/invalid means it was not sent. */
        fun mandrill(key: String, base: String) = HttpMailTransport("mandrill", { m ->
            val (email, name) = parseAddress(m.from)
            post("$base/api/1.0/messages/send", toJson(mapOf("key" to key, "message" to mapOf(
                "from_email" to email, "from_name" to name, "to" to listOf(mapOf("email" to m.to, "type" to "to")),
                "subject" to m.subject, "text" to m.text, "html" to m.html,
            ))))
        }, accepted = { status, body -> status == 200 && "\"rejected\"" !in body && "\"invalid\"" !in body })

        fun mailersend(token: String, base: String) = HttpMailTransport("mailersend", { m ->
            post("$base/v1/email", toJson(mapOf("from" to sender(m.from), "to" to listOf(mapOf("email" to m.to)),
                "subject" to m.subject, "text" to m.text, "html" to m.html)), "application/json", "Authorization" to "Bearer $token")
        })

        fun mailtrap(token: String, base: String) = HttpMailTransport("mailtrap", { m ->
            post("$base/api/send", toJson(mapOf("from" to sender(m.from), "to" to listOf(mapOf("email" to m.to)),
                "subject" to m.subject, "text" to m.text, "html" to m.html)), "application/json", "Authorization" to "Bearer $token")
        })
    }
}
