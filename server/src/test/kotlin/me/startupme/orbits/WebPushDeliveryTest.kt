package me.startupme.orbits

import com.google.protobuf.ByteString
import com.sun.net.httpserver.HttpServer
import io.ktor.http.HttpMethod
import io.ktor.server.testing.ApplicationTestBuilder
import me.startupme.orbits.proto.v1.AuthResult
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.Content
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.CreateConversation
import me.startupme.orbits.proto.v1.Devices
import me.startupme.orbits.proto.v1.Mention
import me.startupme.orbits.proto.v1.MessagePosted
import me.startupme.orbits.proto.v1.Ok
import me.startupme.orbits.proto.v1.Plain
import me.startupme.orbits.proto.v1.PushPayload
import me.startupme.orbits.proto.v1.PushRegistration
import me.startupme.orbits.proto.v1.Send
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.VapidKey
import java.net.InetSocketAddress
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** P1 step 3: real Web Push / UnifiedPush delivery against a fake push service. */
class WebPushDeliveryTest {
    private val ids = AtomicLong(80_000)

    class Received(val path: String, val headers: Map<String, String>, val body: ByteArray)

    /** A push service that records requests and answers [status]. */
    private class FakePushService : AutoCloseable {
        val received = LinkedBlockingQueue<Received>()
        val status = AtomicInteger(201)
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                val code = status.get() // read before recording: a test that sees this request may change status at once
                received.add(Received(ex.requestURI.path, ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }, ex.requestBody.readAllBytes()))
                ex.sendResponseHeaders(code, -1); ex.close()
            }
            start()
        }
        val base = "http://127.0.0.1:${server.address.port}"
        fun next() = assertNotNull(received.poll(5, TimeUnit.SECONDS), "no push arrived")
        override fun close() = server.stop(0)
    }

    private class DeviceKeys {
        val pair = P256.generate()
        val public = P256.raw(pair.public as ECPublicKey)
        val private = P256.raw(pair.private as ECPrivateKey)
        val auth = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
    }

    private suspend fun ApplicationTestBuilder.register(who: AuthResult, channel: PushRegistration.Channel, endpoint: String, keys: DeviceKeys?) =
        rest(HttpMethod.Put, "/v1/devices/current/push", who.token, PushRegistration.newBuilder().setChannel(channel).setAddress(endpoint)
            .apply { if (keys != null) setP256Dh(ByteString.copyFrom(keys.public)).setAuth(ByteString.copyFrom(keys.auth)) }.build()).parse(Ok.newBuilder())

    private suspend fun ApplicationTestBuilder.rpc(who: AuthResult, f: ClientFrame.Builder) =
        rest(HttpMethod.Post, "/v1/rpc", who.token, f.setReqId(1).build()).parse(ServerFrame.newBuilder()).build()

    private fun post(conv: Long, text: String, mentions: List<Mention> = emptyList()) = ClientFrame.newBuilder().setSend(Send.newBuilder()
        .setConversationId(conv).setClientMsgId(ids.incrementAndGet()).setPlain(Plain.newBuilder().setMessage(MessagePosted.newBuilder()
            .setContent(Content.newBuilder().setText(text).addAllMentions(mentions)))))

    private fun payload(json: ByteArray) = PushPayload.newBuilder().also { jsonParser.merge(json.decodeToString(), it) }.build()

    @Test
    fun `encrypted Web Push with VAPID, and dead endpoints are unregistered`() = FakePushService().use { push ->
        orbitsTest(Settings(webhookAllowPrivate = true), dispatcher = null) {
            val t = team("alice", "bob")
            val (alice, bob) = t["alice"] to t["bob"]
            val keys = DeviceKeys()
            register(bob, PushRegistration.Channel.WEB_PUSH, "${push.base}/wp/bob", keys)
            val vapidKey = Base64.getUrlDecoder().decode(rest(HttpMethod.Get, "/v1/push/vapid-public-key").parse(VapidKey.newBuilder()).publicKey)

            val dm = rpc(alice, ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder()
                .setWorkspaceId(t.workspace.id).setKind(Conversation.Kind.DM).addMemberIds(bob.user.id))).conversations.getConversations(0).id
            rpc(alice, post(dm, "lunch? 🍜"))
            val r = push.next()
            assertEquals("/wp/bob", r.path)
            assertEquals("aes128gcm", r.headers["content-encoding"])
            assertEquals("normal", r.headers["urgency"])
            assertEquals("c-$dm", r.headers["topic"])
            assertEquals("86400", r.headers["ttl"])

            // VAPID: the JWT verifies with the key the server publishes, for this push service's origin
            val auth = r.headers.getValue("authorization")
            assertContentEquals(vapidKey, Base64.getUrlDecoder().decode(auth.substringAfter("k=")))
            val (h, c, s) = auth.substringAfter("t=").substringBefore(",").split('.')
            assertTrue(Base64.getUrlDecoder().decode(c).decodeToString().contains("\"aud\":\"${push.base}\""))
            assertTrue(Signature.getInstance("SHA256withECDSAinP1363Format").run {
                initVerify(P256.publicKey(vapidKey)); update("$h.$c".toByteArray()); verify(Base64.getUrlDecoder().decode(s))
            })

            // only bob's device can read it
            val delivered = payload(WebPushCrypto.decrypt(r.body, keys.private, keys.public, keys.auth))
            assertEquals(PushPayload.Kind.MESSAGE, delivered.kind)
            assertEquals("alice", delivered.title)
            assertEquals("lunch? 🍜", delivered.body)
            assertEquals(1, delivered.badge)
            assertTrue(!r.body.decodeToString(throwOnInvalidSequence = false).contains("lunch"))

            val ch = rpc(alice, ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder()
                .setWorkspaceId(t.workspace.id).setKind(Conversation.Kind.CHANNEL).setName("ops").addMemberIds(bob.user.id))).conversations.getConversations(0).id
            rpc(alice, post(ch, "@bob", listOf(Mention.newBuilder().setUserId(bob.user.id).setLength(4).build())))
            assertEquals("high", push.next().headers["urgency"])

            // the push service says the subscription is gone: it is unregistered
            push.status.set(410)
            rpc(alice, post(dm, "anyone?"))
            push.next()
            currentServices!!.notifier.drain()
            assertEquals("", rest(HttpMethod.Get, "/v1/devices", bob.token).parse(Devices.newBuilder()).devicesList.single().pushChannel)
        }
    }

    @Test
    fun `devices without keys get content-free pushes`() = FakePushService().use { push ->
        orbitsTest(Settings(webhookAllowPrivate = true), dispatcher = null) {
            val t = team("alice", "bob", "carol")
            val (alice, bob, carol) = Triple(t["alice"], t["bob"], t["carol"])
            register(bob, PushRegistration.Channel.UNIFIED_PUSH, "${push.base}/up/bob", null)
            register(carol, PushRegistration.Channel.WEB_PUSH, "${push.base}/wp/carol", null)
            val group = rpc(alice, ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder().setWorkspaceId(t.workspace.id)
                .setKind(Conversation.Kind.GROUP).setName("private group").addMemberIds(bob.user.id).addMemberIds(carol.user.id))).conversations.getConversations(0).id
            rpc(alice, post(group, "a secret plan"))

            val pushes = listOf(push.next(), push.next()).associateBy { it.path }
            val up = pushes.getValue("/up/bob")
            assertEquals(null, up.headers["content-encoding"])
            val bare = payload(up.body) // UnifiedPush: plain, but nothing that reveals content
            assertEquals(PushPayload.Kind.MESSAGE, bare.kind)
            assertEquals(group, bare.conversationId)
            assertEquals("", bare.title)
            assertEquals("", bare.body)
            assertEquals("", bare.workspaceName)
            assertEquals("", bare.conversationName)
            assertEquals("", bare.senderName)
            assertEquals(0, pushes.getValue("/wp/carol").body.size) // Web Push: no payload without encryption
        }
    }
}
