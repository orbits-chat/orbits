package me.startupme.orbits

import com.google.protobuf.InvalidProtocolBufferException
import com.google.protobuf.Struct
import com.google.protobuf.util.JsonFormat
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.readByteArray
import me.startupme.orbits.proto.v1.GatewayApp
import me.startupme.orbits.proto.v1.GatewayApps
import me.startupme.orbits.proto.v1.GatewayPush
import me.startupme.orbits.proto.v1.GatewayResult
import me.startupme.orbits.proto.v1.GatewayResult.Status
import me.startupme.orbits.proto.v1.PushPlatform
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Duration
import java.util.Base64

/**
 * The push-gateway role (docs/notifications.md section 4). Authenticates servers by key, rate-limits them, and relays
 * to APNs or FCM with the configured app credentials. Stores nothing and never logs payloads.
 */
class PushGateway(private val serverKeys: Set<String>, apps: List<GatewayApp>) {
    private val log = LoggerFactory.getLogger(PushGateway::class.java)
    private val apps = apps.groupBy { it.platform to it.id }.mapValues { (key, entries) ->
        require(entries.size == 1) { "duplicate push gateway entry for ${key.first} ${key.second}" }
        entries.single()
    }
    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).connectTimeout(Duration.ofSeconds(10)).build()
    private val perServer = TokenBucket(500.0, 2000.0)
    private val perToken = TokenBucket(5.0, 20.0)
    private val b64 = Base64.getUrlEncoder().withoutPadding()
    private val apnsTokens = mutableMapOf<String, Pair<String, Long>>() // app id -> (jwt, issued ms)
    private val fcmTokens = mutableMapOf<String, Pair<String, Long>>()  // app id -> (access token, expires ms)
    private val tokenLock = Mutex()

    init {
        require(serverKeys.isNotEmpty()) { "the push-gateway role needs at least one server key (ORBITS_GATEWAY_KEYS)" }
    }

    /** Which server key the caller used, by constant-time comparison; null if none matches. */
    fun authenticate(key: String?): String? = key?.let { k -> serverKeys.firstOrNull { MessageDigest.isEqual(it.toByteArray(), k.toByteArray()) } }

    suspend fun push(serverKey: String, p: GatewayPush): GatewayResult {
        if (!perServer.take(serverKey.hashCode().toLong())) return result(Status.RETRY_LATER, "server rate limit")
        if (!perToken.take(p.token.hashCode().toLong())) return result(Status.RETRY_LATER, "device rate limit")
        if (p.token.isEmpty() || p.token.length > 4096 || p.payload.size() > 4096) return result(Status.REJECTED, "bad token or payload size")
        val app = apps[p.platform to p.appId] ?: return result(Status.REJECTED, "unknown app ${p.appId}")
        return try {
            withContext(Dispatchers.IO) { if (p.platform == PushPlatform.APNS) apns(app, p) else fcm(app, p) }
        } catch (e: Exception) {
            log.info("relay to {} failed: {}", p.platform, e.message)
            result(Status.RETRY_LATER, "upstream unreachable")
        }
    }

    // ---- APNs: token-based auth (ES256 JWT), one HTTP/2 request per push

    private suspend fun apns(app: GatewayApp, p: GatewayPush): GatewayResult {
        val data = Base64.getEncoder().encodeToString(p.payload.toByteArray())
        val field = if (p.encrypted) "p" else "d" // p: RFC 8291 ciphertext for the Notification Service Extension
        val headers = apnsHeaders(app, p)
        val base = app.endpoint.ifEmpty { if (app.sandbox) "https://api.sandbox.push.apple.com" else "https://api.push.apple.com" }
        val request = HttpRequest.newBuilder(URI("$base/3/device/${URLEncoder.encode(p.token, Charsets.UTF_8)}"))
            .timeout(Duration.ofSeconds(15))
            .header("authorization", "bearer ${apnsJwt(app)}")
            .apply { headers.forEach { (name, value) -> header(name, value) } }
            .POST(HttpRequest.BodyPublishers.ofString(apnsPayload(p, field, data)))
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return when (response.statusCode()) {
            200 -> result(Status.DELIVERED)
            410 -> result(Status.INVALID_TOKEN, "unregistered")
            400 -> if ("BadDeviceToken" in response.body() || "DeviceTokenNotForTopic" in response.body()) result(Status.INVALID_TOKEN, "bad device token")
                   else result(Status.REJECTED, response.body().take(200))
            429, 500, 503 -> result(Status.RETRY_LATER, "apns ${response.statusCode()}")
            else -> result(Status.REJECTED, "apns ${response.statusCode()}")
        }
    }

    /** Apple accepts a provider token for up to an hour and refuses refreshing more than every 20 minutes; reuse ~50 min. */
    private suspend fun apnsJwt(app: GatewayApp): String = tokenLock.withLock {
        apnsTokens[app.id]?.takeIf { now() - it.second < 50 * 60_000 }?.first
            ?: run {
                val header = b64.encodeToString("""{"alg":"ES256","kid":"${app.keyId}"}""".toByteArray())
                val claims = b64.encodeToString("""{"iss":"${app.teamId}","iat":${now() / 1000}}""".toByteArray())
                val sig = sign("SHA256withECDSAinP1363Format", pem(app.privateKey, "EC"), "$header.$claims")
                "$header.$claims.$sig".also { apnsTokens[app.id] = it to now() }
            }
    }

    // ---- FCM HTTP v1: OAuth2 access token from the service account, then messages:send

    private suspend fun fcm(app: GatewayApp, p: GatewayPush): GatewayResult {
        val data = Base64.getEncoder().encodeToString(p.payload.toByteArray())
        val field = if (p.encrypted) "p" else "d"
        val envelope = """{"$field":"$data"}"""
        // Keep Android data messages non-collapsible so a newer push cannot replace a pending alert.
        val android = buildList {
            add("\"priority\":${json(if (p.silent) "NORMAL" else "HIGH")}")
            add("\"ttl\":${json("${ttl(p)}s")}")
            if (app.fcmApns) add("\"data\":$envelope")
        }.joinToString(",", prefix = "\"android\":{", postfix = "}")
        val platform = if (app.fcmApns) {
            // A bundle ID and package name can be identical in the same Firebase project.
            // FCM routes the appropriate block using the registration token's platform.
            val headers = apnsHeaders(app, p).entries.joinToString(",") { (name, value) -> "${json(name)}:${json(value)}" }
            """$android,"apns":{"headers":{$headers},"payload":${apnsPayload(p, field, data)}}"""
        } else {
            """"data":$envelope,$android"""
        }
        val body = """{"message":{"token":${json(p.token)},$platform}}"""
        val base = app.endpoint.ifEmpty { "https://fcm.googleapis.com" }
        val request = HttpRequest.newBuilder(URI("$base/v1/projects/${app.projectId}/messages:send"))
            .timeout(Duration.ofSeconds(15))
            .header("authorization", "Bearer ${fcmAccessToken(app)}")
            .header("content-type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return when {
            response.statusCode() == 200 -> result(Status.DELIVERED)
            response.statusCode() == 404 || "UNREGISTERED" in response.body() -> result(Status.INVALID_TOKEN, "unregistered")
            response.statusCode() == 429 || response.statusCode() >= 500 -> result(Status.RETRY_LATER, "fcm ${response.statusCode()}")
            else -> result(Status.REJECTED, "fcm ${response.statusCode()}")
        }
    }

    private suspend fun fcmAccessToken(app: GatewayApp): String = tokenLock.withLock {
        fcmTokens[app.id]?.takeIf { it.second - now() > 60_000 }?.first
            ?: run {
                val tokenUri = app.tokenUri.ifEmpty { "https://oauth2.googleapis.com/token" }
                val iat = now() / 1000
                val header = b64.encodeToString("""{"alg":"RS256","typ":"JWT"}""".toByteArray())
                val claims = b64.encodeToString(("""{"iss":${json(app.clientEmail)},"scope":"https://www.googleapis.com/auth/firebase.messaging",""" +
                    """"aud":${json(tokenUri)},"iat":$iat,"exp":${iat + 3600}}""").toByteArray())
                val assertion = "$header.$claims.${sign("SHA256withRSA", pem(app.privateKey, "RSA"), "$header.$claims")}"
                val response = http.send(HttpRequest.newBuilder(URI(tokenUri))
                    .header("content-type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&assertion=$assertion"))
                    .build(), HttpResponse.BodyHandlers.ofString())
                check(response.statusCode() == 200) { "token endpoint answered ${response.statusCode()}" }
                val fields = Struct.newBuilder().also { JsonFormat.parser().ignoringUnknownFields().merge(response.body(), it) }.fieldsMap
                val token = fields.getValue("access_token").stringValue
                val expires = now() + (fields["expires_in"]?.numberValue?.toLong() ?: 3600) * 1000
                token.also { fcmTokens[app.id] = it to expires }
            }
    }

    // ---- helpers

    private fun apnsHeaders(app: GatewayApp, p: GatewayPush) = buildMap {
        put("apns-topic", app.topic.ifEmpty { app.id })
        put("apns-push-type", if (p.silent) "background" else "alert")
        put("apns-priority", if (p.silent) "5" else "10")
        put("apns-expiration", (now() / 1000 + ttl(p)).toString())
        if (p.collapseKey.isNotEmpty()) put("apns-collapse-id", p.collapseKey.take(64))
    }

    private fun apnsPayload(p: GatewayPush, field: String, data: String): String {
        val aps = if (p.silent) """{"content-available":1}"""
        else """{"alert":{"title":"orbits","body":"New message"},"mutable-content":1,"sound":"default"}"""
        return """{"aps":$aps,"$field":"$data"}"""
    }

    private fun ttl(p: GatewayPush) = if (p.ttlSeconds > 0) p.ttlSeconds else if (p.silent) 3600 else 86400

    private fun sign(algorithm: String, key: PrivateKey, data: String): String =
        b64.encodeToString(Signature.getInstance(algorithm).run { initSign(key); update(data.toByteArray()); sign() })

    private fun pem(text: String, algorithm: String): PrivateKey {
        val der = Base64.getMimeDecoder().decode(text.replace(Regex("-----[A-Z ]+-----"), ""))
        return KeyFactory.getInstance(algorithm).generatePrivate(PKCS8EncodedKeySpec(der))
    }

    private fun json(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun result(status: Status, detail: String = "") = GatewayResult.newBuilder().setStatus(status).setDetail(detail).build()

    companion object {
        fun loadApps(path: String?): List<GatewayApp> {
            if (path == null) return emptyList()
            val text = java.io.File(path).readText()
            return GatewayApps.newBuilder().also { JsonFormat.parser().merge(text, it) }.build().appsList
        }
    }
}

fun Route.gatewayRoutes(gateway: PushGateway) {
    post("/gateway/v1/push") { call.gatewayPush(gateway) }
}

private suspend fun ApplicationCall.gatewayPush(gateway: PushGateway) {
    val serverKey = gateway.authenticate(request.header(HttpHeaders.Authorization)?.removePrefix("Bearer ")?.trim())
        ?: return respondText("unknown server key", status = HttpStatusCode.Unauthorized)
    val json = request.contentType().match(ContentType.Application.Json)
    val bytes = receiveChannel().readRemaining(16 * 1024 + 1).readByteArray()
    val push = try {
        if (bytes.size > 16 * 1024) throw InvalidProtocolBufferException("too large")
        if (json) GatewayPush.newBuilder().also { JsonFormat.parser().merge(bytes.decodeToString(), it) }.build() else GatewayPush.parseFrom(bytes)
    } catch (e: InvalidProtocolBufferException) {
        return respondText("malformed request", status = HttpStatusCode.BadRequest)
    }
    val result = gateway.push(serverKey, push)
    if (json) respondText(JsonFormat.printer().print(result), ContentType.Application.Json) else respondBytes(result.toByteArray(), ContentType("application", "x-protobuf"))
}

/** The core side: hands APNs/FCM pushes to an allowed gateway over its HTTP API (also when it runs in-process). */
class HttpGatewayClient(private val gateways: Map<String, String>, private val defaultUrl: String?) : GatewayClient {
    private val log = LoggerFactory.getLogger(HttpGatewayClient::class.java)
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build()

    override suspend fun send(reg: me.startupme.orbits.db.tables.records.PushRegistrationsRecord, payload: me.startupme.orbits.proto.v1.PushPayload): PushDelivery.Result {
        val url = reg.gatewayUrl.ifEmpty { defaultUrl ?: return PushDelivery.Result.REJECTED.also { log.info("no push gateway configured") } }
        val key = gateways[url] ?: return PushDelivery.Result.REJECTED.also { log.info("push gateway {} is not allowed", url) }
        val (bytes, encrypted) = PushBody.of(reg, payload)
        val push = GatewayPush.newBuilder()
            .setPlatform(if (reg.channel.toInt() == me.startupme.orbits.proto.v1.PushRegistration.Channel.APNS_VALUE) PushPlatform.APNS else PushPlatform.FCM)
            .setAppId(reg.appId).setToken(reg.address)
            .setPayload(com.google.protobuf.ByteString.copyFrom(bytes)).setEncrypted(encrypted)
            .setCollapseKey(payload.collapseKey).setHighPriority(payload.highPriority).setSilent(payload.silent)
            .build()
        val response = withContext(Dispatchers.IO) {
            http.send(HttpRequest.newBuilder(URI("${url.trimEnd('/')}/gateway/v1/push"))
                .timeout(Duration.ofSeconds(20))
                .header("authorization", "Bearer $key").header("content-type", "application/x-protobuf")
                .POST(HttpRequest.BodyPublishers.ofByteArray(push.toByteArray())).build(), HttpResponse.BodyHandlers.ofByteArray())
        }
        if (response.statusCode() != 200) return PushDelivery.Result.FAILED.also { log.info("push gateway answered {}", response.statusCode()) }
        return when (GatewayResult.parseFrom(response.body()).status) {
            Status.DELIVERED -> PushDelivery.Result.OK
            Status.INVALID_TOKEN -> PushDelivery.Result.GONE
            Status.REJECTED -> PushDelivery.Result.REJECTED
            else -> PushDelivery.Result.FAILED
        }
    }
}
