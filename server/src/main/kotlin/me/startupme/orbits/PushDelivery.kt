package me.startupme.orbits

import com.google.protobuf.util.JsonFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.startupme.orbits.db.Tables.PUSH_REGISTRATIONS
import me.startupme.orbits.db.Tables.SERVER_KEYS
import me.startupme.orbits.db.tables.records.PushRegistrationsRecord
import me.startupme.orbits.proto.v1.PushPayload
import me.startupme.orbits.proto.v1.PushRegistration
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyPair
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.time.Duration

/** Loads the server's VAPID key pair, generating and storing it on first start (self-hosting: nothing to configure). */
fun loadVapid(db: Db, subject: String): Vapid = runBlocking {
    val stored = db.tx { dsl ->
        val fresh = P256.generate()
        // Insert-if-absent, then read back: concurrent first starts of several nodes agree on one key.
        dsl.insertInto(SERVER_KEYS)
            .set(SERVER_KEYS.NAME, "vapid")
            .set(SERVER_KEYS.PRIVATE_KEY, P256.raw(fresh.private as ECPrivateKey))
            .set(SERVER_KEYS.PUBLIC_KEY, P256.raw(fresh.public as ECPublicKey))
            .set(SERVER_KEYS.CREATED_AT, now())
            .onConflictDoNothing().execute()
        dsl.selectFrom(SERVER_KEYS).where(SERVER_KEYS.NAME.eq("vapid")).fetchOne()!!
    }
    Vapid(KeyPair(P256.publicKey(stored.publicKey), P256.privateKey(stored.privateKey)), subject)
}

/** What a push carries on the wire: RFC 8291 ciphertext when the device registered keys, otherwise a content-free payload. */
object PushBody {
    private val printer = JsonFormat.printer().omittingInsignificantWhitespace()

    /** Returns (bytes, encrypted). */
    fun of(reg: PushRegistrationsRecord, payload: PushPayload): Pair<ByteArray, Boolean> {
        val keys = reg.p256dh != null && reg.auth != null
        if (keys) return WebPushCrypto.encrypt(printer.print(payload).toByteArray(), reg.p256dh, reg.auth) to true
        val bare = payload.toBuilder().clearTitle().clearBody().clearSenderId().clearSenderName()
            .clearWorkspaceName().clearConversationName().clearDirectMessage().clearConversationKind()
            .clearSenderAvatarUploadId().clearReplyTargetSeq().clearAllowLocalEncryptedPreview()
            .build() // no preview or reply action without an authenticated envelope
        return printer.print(bare).toByteArray() to false
    }
}

/**
 * Sends decided pushes (docs/notifications.md step 3). Web Push and UnifiedPush go straight to the device's endpoint
 * with VAPID; APNs and FCM go to a push gateway (step 5). Endpoints that are gone are unregistered.
 */
class PushDelivery(private val db: Db, private val vapid: Vapid, private val webhooks: Webhooks, private val gateway: GatewayClient?) : PushDispatcher {
    /** FAILED is worth retrying later; REJECTED and GONE are not. */
    enum class Result { OK, GONE, FAILED, REJECTED }

    private val log = LoggerFactory.getLogger(PushDelivery::class.java)
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build()

    override suspend fun deliver(reg: PushRegistrationsRecord, payload: PushPayload): Result = when (reg.channel.toInt()) {
        PushRegistration.Channel.WEB_PUSH_VALUE, PushRegistration.Channel.UNIFIED_PUSH_VALUE -> webPush(reg, payload)
        else -> gateway?.send(reg, payload) ?: Result.REJECTED.also { log.info("no push gateway configured for {}", reg.appId) }
    }

    private suspend fun webPush(reg: PushRegistrationsRecord, payload: PushPayload): Result {
        withContext(Dispatchers.IO) { webhooks.validate(reg.address) } // DNS may have changed since registration
        val (bytes, encrypted) = PushBody.of(reg, payload)
        // Web Push carries a payload only when encrypted; UnifiedPush accepts a plain content-free one.
        val body = if (!encrypted && reg.channel.toInt() == PushRegistration.Channel.WEB_PUSH_VALUE) ByteArray(0) else bytes
        val request = HttpRequest.newBuilder(URI(reg.address))
            .timeout(Duration.ofSeconds(10))
            .header("TTL", if (payload.silent) "3600" else "86400")
            .header("Urgency", if (payload.highPriority) "high" else "normal")
            .header("Authorization", vapid.authorization(reg.address))
            .header("Content-Type", "application/octet-stream")
            .apply {
                topic(payload.collapseKey)?.let { header("Topic", it) }
                if (encrypted) header("Content-Encoding", "aes128gcm")
            }
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
            .build()
        val status = withContext(Dispatchers.IO) { webhooks.guarded(reg.address) { http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() } }
        return when {
            status in 200..299 -> Result.OK
            status == 404 || status == 410 -> Result.GONE
            status == 429 || status >= 500 -> Result.FAILED // the outbox retries with backoff
            else -> Result.REJECTED.also { log.info("push service answered {} for device {}", status, reg.deviceId) }
        }
    }

    /** RFC 8030 Topic: at most 32 URL-safe base64 characters. */
    private fun topic(collapseKey: String): String? =
        collapseKey.replace(':', '-').filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(32).ifEmpty { null }

    /** Unregisters a dead endpoint, unless the device registered a new one meanwhile. */
    suspend fun forget(reg: PushRegistrationsRecord) {
        db.tx { dsl ->
            dsl.deleteFrom(PUSH_REGISTRATIONS)
                .where(PUSH_REGISTRATIONS.DEVICE_ID.eq(reg.deviceId), PUSH_REGISTRATIONS.ADDRESS.eq(reg.address)).execute()
        }
    }
}

/** Hands APNs/FCM pushes to a push gateway. Implemented in step 5. */
interface GatewayClient {
    suspend fun send(reg: PushRegistrationsRecord, payload: PushPayload): PushDelivery.Result
}
