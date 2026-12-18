package me.startupme.orbits

import com.google.protobuf.ByteString
import com.google.protobuf.Struct
import com.sun.net.httpserver.HttpServer
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.testing.ApplicationTestBuilder
import kotlinx.coroutines.runBlocking
import me.startupme.orbits.proto.v1.AuthResult
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.Content
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.CreateConversation
import me.startupme.orbits.proto.v1.Devices
import me.startupme.orbits.proto.v1.GatewayApp
import me.startupme.orbits.proto.v1.GatewayPush
import me.startupme.orbits.proto.v1.GatewayResult
import me.startupme.orbits.proto.v1.MessagePosted
import me.startupme.orbits.proto.v1.Ok
import me.startupme.orbits.proto.v1.Plain
import me.startupme.orbits.proto.v1.PushPayload
import me.startupme.orbits.proto.v1.PushPlatform
import me.startupme.orbits.proto.v1.PushRegistration
import me.startupme.orbits.proto.v1.Send
import me.startupme.orbits.proto.v1.ServerFrame
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** P1 step 5: core -> push gateway (its own process, over HTTP) -> fake APNs / FCM. */
class PushGatewayTest {
    private val ids = AtomicLong(90_000)

    class Hit(val path: String, val headers: Map<String, String>, val body: String)

    /** One fake upstream for APNs, FCM messages and Google's token endpoint. */
    private class Upstream : AutoCloseable {
        val hits = LinkedBlockingQueue<Hit>()
        val apnsStatus = AtomicInteger(200)
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                val hit = Hit(ex.requestURI.path, ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }, ex.requestBody.readAllBytes().decodeToString())
                val (status, body) = when {
                    hit.path == "/token" -> 200 to """{"access_token":"ya29.fake","expires_in":3599,"token_type":"Bearer"}"""
                    hit.path.startsWith("/3/device/") -> apnsStatus.get().let { code -> hits.add(hit); code to (if (code == 410) """{"reason":"Unregistered"}""" else "") } // status read first
                    else -> { hits.add(hit); 200 to """{"name":"projects/p/messages/1"}""" }
                }
                val bytes = body.toByteArray()
                ex.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                if (bytes.isNotEmpty()) ex.responseBody.write(bytes)
                ex.close()
            }
            start()
        }
        val base = "http://127.0.0.1:${server.address.port}"
        fun next() = assertNotNull(hits.poll(10, TimeUnit.SECONDS), "nothing reached the upstream")
        override fun close() = server.stop(0)
    }

    private fun pem(der: ByteArray) = "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder().encodeToString(der) + "\n-----END PRIVATE KEY-----\n"

    private val apnsKey = P256.generate()
    private val fcmKey = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun apps(upstream: String) = listOf(
        GatewayApp.newBuilder().setId("me.orbits.ios").setPlatform(PushPlatform.APNS).setTeamId("TEAM123").setKeyId("KEY456")
            .setPrivateKey(pem(apnsKey.private.encoded)).setEndpoint(upstream).build(),
        GatewayApp.newBuilder().setId("me.orbits.android").setPlatform(PushPlatform.FCM).setProjectId("orbits-proj")
            .setClientEmail("push@orbits-proj.iam.gserviceaccount.com").setPrivateKey(pem(fcmKey.private.encoded))
            .setTokenUri("$upstream/token").setEndpoint(upstream).build(),
        GatewayApp.newBuilder().setId("me.orbits.ios").setPlatform(PushPlatform.FCM).setProjectId("orbits-proj")
            .setFcmApns(true).setClientEmail("push@orbits-proj.iam.gserviceaccount.com").setPrivateKey(pem(fcmKey.private.encoded))
            .setTokenUri("$upstream/token").setEndpoint(upstream).build(),
    )

    /** Runs a gateway-only server (no database, no storage) on a free port. */
    private fun <T> withGateway(upstream: String, block: (url: String) -> T): T {
        val port = ServerSocket(0).use { it.localPort }
        val server = embeddedServer(Netty, port = port) { module(null, PushGateway(setOf("server-key-1"), apps(upstream))) }.start(wait = false)
        try { return block("http://127.0.0.1:$port") } finally { server.stop(100, 1000) }
    }

    private class DeviceKeys {
        val pair = P256.generate()
        val public = P256.raw(pair.public as ECPublicKey)
        val private = P256.raw(pair.private as ECPrivateKey)
        val auth = ByteArray(16) { 3 }
    }

    private suspend fun ApplicationTestBuilder.register(who: AuthResult, channel: PushRegistration.Channel, token: String, app: String, keys: DeviceKeys?) =
        rest(HttpMethod.Put, "/v1/devices/current/push", who.token, PushRegistration.newBuilder().setChannel(channel).setAddress(token).setAppId(app)
            .apply { if (keys != null) setP256Dh(ByteString.copyFrom(keys.public)).setAuth(ByteString.copyFrom(keys.auth)) }.build())

    private suspend fun ApplicationTestBuilder.dmAndSend(t: Team, from: AuthResult, to: AuthResult, text: String) {
        val dm = rest(HttpMethod.Post, "/v1/rpc", from.token, ClientFrame.newBuilder().setReqId(1).setCreateConversation(CreateConversation.newBuilder()
            .setWorkspaceId(t.workspace.id).setKind(Conversation.Kind.DM).addMemberIds(to.user.id)).build()).parse(ServerFrame.newBuilder()).conversations.getConversations(0).id
        rest(HttpMethod.Post, "/v1/rpc", from.token, ClientFrame.newBuilder().setReqId(2).setSend(Send.newBuilder().setConversationId(dm).setClientMsgId(ids.incrementAndGet())
            .setPlain(Plain.newBuilder().setMessage(MessagePosted.newBuilder().setContent(Content.newBuilder().setText(text))))).build()).parse(ServerFrame.newBuilder())
    }

    private fun decryptField(json: String, field: String, keys: DeviceKeys): PushPayload {
        val fields = Struct.newBuilder().also { jsonParser.merge(json, it) }.build()
        fun find(s: Struct): String? = s.fieldsMap[field]?.stringValue ?: s.fieldsMap.values.firstNotNullOfOrNull { if (it.hasStructValue()) find(it.structValue) else null }
        val cipher = Base64.getDecoder().decode(find(fields)!!)
        return PushPayload.newBuilder().also { jsonParser.merge(WebPushCrypto.decrypt(cipher, keys.private, keys.public, keys.auth).decodeToString(), it) }.build()
    }

    @Test
    fun `health reports the serving build without changing the response body`() = orbitsTest {
        val response = rest(HttpMethod.Get, "/health")
        assertEquals(200, response.status.value)
        assertEquals("ok", response.bodyAsText())
        assertEquals(VERSION, response.headers["X-Orbits-Version"])
        assertEquals("no-store", response.headers["Cache-Control"])
    }

    @Test
    fun `APNs and FCM pushes go through the gateway, encrypted end to end`() = Upstream().use { upstream ->
        withGateway(upstream.base) { gw ->
            orbitsTest(Settings(webhookAllowPrivate = true, pushGateways = mapOf(gw to "server-key-1")), dispatcher = null) {
                val t = team("alice", "bob", "carol", "devandroid", "devios")
                val (alice, bob, carol) = Triple(t["alice"], t["bob"], t["carol"])
                val bobKeys = DeviceKeys()
                val carolKeys = DeviceKeys()
                register(bob, PushRegistration.Channel.APNS, "apns-token-bob", "me.orbits.ios", bobKeys).parse(Ok.newBuilder())
                register(carol, PushRegistration.Channel.FCM, "fcm-token-carol", "me.orbits.android", carolKeys).parse(Ok.newBuilder())

                dmAndSend(t, alice, bob, "hello from alice")
                val apns = upstream.next()
                assertEquals("/3/device/apns-token-bob", apns.path)
                assertEquals("me.orbits.ios", apns.headers["apns-topic"])
                assertEquals("alert", apns.headers["apns-push-type"])
                assertTrue(apns.body.contains("\"mutable-content\":1"))
                assertTrue(!apns.body.contains("hello from alice")) // the gateway and Apple see ciphertext only
                // provider token: ES256 with the team's key
                val (h, c, s) = apns.headers.getValue("authorization").removePrefix("bearer ").split('.')
                assertTrue(Base64.getUrlDecoder().decode(c).decodeToString().contains("\"iss\":\"TEAM123\""))
                assertTrue(Signature.getInstance("SHA256withECDSAinP1363Format").run {
                    initVerify(apnsKey.public); update("$h.$c".toByteArray()); verify(Base64.getUrlDecoder().decode(s))
                })
                val toBob = decryptField(apns.body, "p", bobKeys)
                assertEquals("alice", toBob.title)
                assertEquals("hello from alice", toBob.body)
                assertEquals(Conversation.Kind.DM, toBob.conversationKind)
                assertTrue(toBob.seq > 0 && toBob.replyTargetSeq == toBob.seq)
                assertTrue(apns.body.contains("\"sound\":\"default\""))

                dmAndSend(t, alice, carol, "hi carol")
                val fcm = upstream.next()
                assertEquals("/v1/projects/orbits-proj/messages:send", fcm.path)
                assertEquals("Bearer ya29.fake", fcm.headers["authorization"])
                assertTrue(fcm.body.contains("\"token\":\"fcm-token-carol\""))
                assertTrue(fcm.body.contains("\"android\"") && !fcm.body.contains("\"apns\""))
                assertTrue(fcm.body.contains("\"priority\":\"HIGH\""))
                assertTrue(!fcm.body.contains("\"collapse_key\""))
                assertEquals("hi carol", decryptField(fcm.body, "p", carolKeys).body)

                // The actual DEV/STG layout: an Android package and iOS bundle can share the same ID.
                val sharedAppId = "me.orbits.ios"
                for ((name, platform) in listOf("devandroid" to "android", "devios" to "apns")) {
                    val device = t[name]
                    val deviceKeys = DeviceKeys()
                    val token = "$platform-shared-id-token"
                    register(device, PushRegistration.Channel.FCM, token, sharedAppId, deviceKeys).parse(Ok.newBuilder())
                    dmAndSend(t, alice, device, "hello $platform")
                    val hit = upstream.next()
                    assertEquals("/v1/projects/orbits-proj/messages:send", hit.path)
                    assertEquals("Bearer ya29.fake", hit.headers["authorization"])
                    val message = Struct.newBuilder().also { jsonParser.merge(hit.body, it) }.build().getFieldsOrThrow("message").structValue
                    assertEquals(token, message.getFieldsOrThrow("token").stringValue)
                    assertTrue(!message.containsFields("notification")) // The app, not Firebase, opens the encrypted preview.
                    val envelope = message.getFieldsOrThrow(platform).structValue
                        .getFieldsOrThrow(if (platform == "android") "data" else "payload").structValue
                    val received = decryptField(jsonPrinter.print(envelope), "p", deviceKeys)
                    assertEquals("hello $platform", received.body)
                    assertEquals(Conversation.Kind.DM, received.conversationKind)
                    assertTrue(received.seq > 0 && received.replyTargetSeq == received.seq)
                }

                // Apple says the token is dead: the core unregisters the device
                upstream.apnsStatus.set(410)
                dmAndSend(t, alice, bob, "still there?")
                upstream.next()
                currentServices!!.notifier.drain()
                assertEquals("", rest(HttpMethod.Get, "/v1/devices", bob.token).parse(Devices.newBuilder()).devicesList.single().pushChannel)
            }
        }
    }

    @Test
    fun `shared FCM app ID preserves both Android data and APNs alert or silent envelopes`() = Upstream().use { upstream ->
        val gateway = PushGateway(setOf("test"), apps(upstream.base))
        val base = GatewayPush.newBuilder().setPlatform(PushPlatform.FCM).setAppId("me.orbits.ios").setToken("ios-token")
            .setPayload(ByteString.copyFromUtf8("fixture")).setCollapseKey("c42").build()
        fun envelope(silent: Boolean, encrypted: Boolean): Struct {
            val result = runBlocking { gateway.push("test", base.toBuilder()
                .setSilent(silent).setEncrypted(encrypted).setHighPriority(!silent).build()) }
            assertEquals(GatewayResult.Status.DELIVERED, result.status)
            val hit = upstream.next()
            assertEquals("/v1/projects/orbits-proj/messages:send", hit.path)
            assertEquals("Bearer ya29.fake", hit.headers["authorization"])
            val root = Struct.newBuilder().also { jsonParser.merge(hit.body, it) }.build()
            val message = root.getFieldsOrThrow("message").structValue
            assertEquals("ios-token", message.getFieldsOrThrow("token").stringValue)
            assertTrue(!message.containsFields("data"))
            val android = message.getFieldsOrThrow("android").structValue
            assertEquals(if (silent) "NORMAL" else "HIGH", android.getFieldsOrThrow("priority").stringValue)
            assertEquals(if (silent) "3600s" else "86400s", android.getFieldsOrThrow("ttl").stringValue)
            assertTrue(!android.containsFields("collapse_key"))
            val key = if (encrypted) "p" else "d"
            val androidData = android.getFieldsOrThrow("data").structValue
            assertEquals("fixture", Base64.getDecoder().decode(androidData.getFieldsOrThrow(key).stringValue).decodeToString())
            val apns = message.getFieldsOrThrow("apns").structValue
            val headers = apns.getFieldsOrThrow("headers").structValue
            assertEquals("me.orbits.ios", headers.getFieldsOrThrow("apns-topic").stringValue)
            assertEquals(if (silent) "background" else "alert", headers.getFieldsOrThrow("apns-push-type").stringValue)
            assertEquals(if (silent) "5" else "10", headers.getFieldsOrThrow("apns-priority").stringValue)
            assertEquals("c42", headers.getFieldsOrThrow("apns-collapse-id").stringValue)
            return apns.getFieldsOrThrow("payload").structValue
        }
        val alert = envelope(silent = false, encrypted = true)
        assertEquals("fixture", Base64.getDecoder().decode(alert.getFieldsOrThrow("p").stringValue).decodeToString())
        val alertAps = alert.getFieldsOrThrow("aps").structValue
        assertEquals(1.0, alertAps.getFieldsOrThrow("mutable-content").numberValue)
        assertTrue(alertAps.containsFields("alert"))
        val silent = envelope(silent = true, encrypted = false)
        assertEquals("fixture", Base64.getDecoder().decode(silent.getFieldsOrThrow("d").stringValue).decodeToString())
        val silentAps = silent.getFieldsOrThrow("aps").structValue
        assertEquals(1.0, silentAps.getFieldsOrThrow("content-available").numberValue)
        assertTrue(!silentAps.containsFields("alert") && !silentAps.containsFields("mutable-content"))
    }

    @Test
    fun `duplicate FCM entries for the same app cannot silently override one another`() {
        val configured = apps("http://127.0.0.1:1")
        val appleAndAndroid = configured.last()
        assertFailsWith<IllegalArgumentException> {
            PushGateway(setOf("test"), configured + appleAndAndroid.toBuilder().setFcmApns(false).build())
        }
    }

    @Test
    fun `only enabled Apple app IDs advertise iOS FCM`() = orbitsTest(Settings(
        pushGateways = mapOf("https://push.example.org" to "test"), iosFcmApps = setOf("me.orbits.ios"),
    )) {
        val alice = signup("alice")
        val route = "/v1/push/ios-fcm?app_id="
        assertEquals(401, rest(HttpMethod.Get, route + "me.orbits.ios").status.value)
        assertEquals(404, rest(HttpMethod.Get, route + "me.orbits.android", alice.token).status.value)
        rest(HttpMethod.Get, route + "me.orbits.ios", alice.token).parse(Ok.newBuilder())
    }

    @Test
    fun `gateways authenticate servers, and devices can only name allowed gateways`() = Upstream().use { upstream ->
        withGateway(upstream.base) { gw ->
            val http = HttpClient.newHttpClient()
            fun post(key: String?, push: GatewayPush) = http.send(HttpRequest.newBuilder(URI("$gw/gateway/v1/push"))
                .apply { if (key != null) header("Authorization", "Bearer $key") }
                .header("content-type", "application/x-protobuf").POST(HttpRequest.BodyPublishers.ofByteArray(push.toByteArray())).build(),
                HttpResponse.BodyHandlers.ofByteArray())
            val push = GatewayPush.newBuilder().setPlatform(PushPlatform.APNS).setAppId("me.orbits.ios").setToken("t").setPayload(ByteString.copyFromUtf8("{}")).build()
            assertEquals(401, post(null, push).statusCode())
            assertEquals(401, post("stolen-guess", push).statusCode())
            val unknown = post("server-key-1", push.toBuilder().setAppId("com.evil.app").build())
            assertEquals(GatewayResult.Status.REJECTED, GatewayResult.parseFrom(unknown.body()).status)
            assertEquals(GatewayResult.Status.DELIVERED, GatewayResult.parseFrom(post("server-key-1", push).body()).status)

            orbitsTest(Settings(pushGateways = mapOf(gw to "server-key-1"))) {
                val alice = signup("alice")
                // the server's key would be sent to this URL, so a device cannot pick an arbitrary one
                val evil = rest(HttpMethod.Put, "/v1/devices/current/push", alice.token, PushRegistration.newBuilder().setChannel(PushRegistration.Channel.APNS)
                    .setAddress("t").setAppId("me.orbits.ios").setGatewayUrl("https://attacker.example.com").build())
                assertEquals(400, evil.status.value)
                rest(HttpMethod.Put, "/v1/devices/current/push", alice.token, PushRegistration.newBuilder().setChannel(PushRegistration.Channel.APNS)
                    .setAddress("t").setAppId("me.orbits.ios").setGatewayUrl("$gw/").build()).parse(Ok.newBuilder())
            }
        }
    }
}
