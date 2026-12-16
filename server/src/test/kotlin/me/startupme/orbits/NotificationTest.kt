package me.startupme.orbits

import com.google.protobuf.ByteString
import io.ktor.http.HttpMethod
import me.startupme.orbits.proto.v1.BadgeMode
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.CreateConversation
import me.startupme.orbits.proto.v1.Devices
import me.startupme.orbits.proto.v1.DoNotDisturb
import me.startupme.orbits.proto.v1.NotificationLevel
import me.startupme.orbits.proto.v1.NotificationSettings
import me.startupme.orbits.proto.v1.Ok
import me.startupme.orbits.proto.v1.PushRegistration
import me.startupme.orbits.proto.v1.UpdateNotificationSettings
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** P1 step 1: push registration and notification settings (docs/notifications.md). */
class NotificationTest {
    private val testKey = ByteString.copyFrom(P256.raw(P256.generate().public as java.security.interfaces.ECPublicKey))
    private val testAuth = ByteString.copyFrom(ByteArray(16) { 7 })

    private fun webPush(endpoint: String, keys: Boolean = true) = PushRegistration.newBuilder()
        .setChannel(PushRegistration.Channel.WEB_PUSH).setAddress(endpoint)
        .apply { if (keys) setP256Dh(testKey).setAuth(testAuth) }.build() // apply: `auth` alone would be the builder's own field

    private fun registrations(): Int = DriverManager.getConnection(System.getenv("ORBITS_TEST_DB_URL"), "orbits", "orbits").use {
        it.createStatement().executeQuery("select count(*) from push_registrations").use { rs -> rs.next(); rs.getInt(1) }
    }

    @Test
    fun `devices register one push target each, and lose it when signed out`() = orbitsTest(Settings(webhookAllowPrivate = true)) {
        val t = team("alice")
        val token = t["alice"].token
        rest(HttpMethod.Put, "/v1/devices/current/push", token, webPush("https://push.example.invalid/sub/1")).parse(Ok.newBuilder())
        assertEquals("WEB_PUSH", rest(HttpMethod.Get, "/v1/devices", token).parse(Devices.newBuilder()).devicesList.single().pushChannel)

        // replacing keeps one registration per device
        rest(HttpMethod.Put, "/v1/devices/current/push", token, PushRegistration.newBuilder().setChannel(PushRegistration.Channel.APNS)
            .setAddress("a1b2c3d4").setAppId("me.startupme.orbits.ios").build()).parse(Ok.newBuilder())
        assertEquals("APNS", rest(HttpMethod.Get, "/v1/devices", token).parse(Devices.newBuilder()).devicesList.single().pushChannel)
        assertEquals(1, registrations())

        rest(HttpMethod.Delete, "/v1/devices/current/push", token).parse(Ok.newBuilder())
        assertEquals("", rest(HttpMethod.Get, "/v1/devices", token).parse(Devices.newBuilder()).devicesList.single().pushChannel)

        rest(HttpMethod.Put, "/v1/devices/current/push", token, webPush("https://push.example.invalid/sub/2", keys = false)).parse(Ok.newBuilder())
        rest(HttpMethod.Post, "/v1/auth/logout", token).parse(Ok.newBuilder())
        assertEquals(0, registrations())
    }

    @Test
    fun `push targets are validated, including the SSRF guard`() = orbitsTest {
        val token = team("alice")["alice"].token
        fun put(r: PushRegistration) = suspend { rest(HttpMethod.Put, "/v1/devices/current/push", token, r).status.value }
        assertEquals(400, put(webPush("http://push.example.com/x"))())   // Web Push is https
        assertEquals(400, put(webPush("https://127.0.0.1/x"))())         // the server would POST into its own network
        assertEquals(400, put(webPush("https://10.0.0.5/x"))())
        assertEquals(400, put(PushRegistration.newBuilder().setChannel(PushRegistration.Channel.WEB_PUSH).setAddress("https://127.0.0.1/x")
            .setP256Dh(ByteString.copyFrom(byteArrayOf(4) + ByteArray(64) { it.toByte() })).setAuth(testAuth).build())())  // not on the curve
        assertEquals(400, put(PushRegistration.newBuilder().setChannel(PushRegistration.Channel.FCM).setAddress("tok").build())()) // no app_id
        assertEquals(400, put(PushRegistration.newBuilder().setChannel(PushRegistration.Channel.APNS).setAddress("tok").setAppId("x")
            .setGatewayUrl("http://169.254.169.254/latest").build())())  // cloud metadata address
        assertEquals(400, put(PushRegistration.getDefaultInstance())())
    }

    @Test
    fun `notification settings with defaults, overrides and validation`() = orbitsTest {
        val t = team("alice", "bob")
        val token = t["alice"].token
        val defaults = rest(HttpMethod.Get, "/v1/notification-settings", token).parse(NotificationSettings.newBuilder()).build()
        assertEquals(BadgeMode.DMS_AND_MENTIONS, defaults.badge)
        assertFalse(defaults.reactions)
        assertFalse(defaults.dnd.enabled)

        val (a, _) = connect(token)
        val conv = a.request(ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder().setWorkspaceId(t.workspace.id)
            .setKind(Conversation.Kind.CHANNEL).setName("noisy"))).conversations.getConversations(0).id

        val updated = rest(HttpMethod.Put, "/v1/notification-settings", token, UpdateNotificationSettings.newBuilder()
            .setBadge(BadgeMode.ALL_UNREAD)
            .setDnd(DoNotDisturb.newBuilder().setEnabled(true).setStartMinute(22 * 60).setEndMinute(7 * 60).setTimeZone("Asia/Seoul"))
            .putWorkspaceDefaults(t.workspace.id, NotificationLevel.MENTIONS)
            .putConversations(conv, NotificationLevel.NOTHING)
            .build()).parse(NotificationSettings.newBuilder()).build()
        assertEquals(BadgeMode.ALL_UNREAD, updated.badge)
        assertEquals("Asia/Seoul", updated.dnd.timeZone)
        assertEquals(NotificationLevel.NOTHING, updated.conversationsMap[conv])
        assertEquals(NotificationLevel.MENTIONS, updated.workspaceDefaultsMap[t.workspace.id])

        // unset fields stay; LEVEL_UNSPECIFIED removes an override
        val cleared = rest(HttpMethod.Put, "/v1/notification-settings", token, UpdateNotificationSettings.newBuilder()
            .setReactions(true).putConversations(conv, NotificationLevel.LEVEL_UNSPECIFIED).build()).parse(NotificationSettings.newBuilder())
        assertTrue(cleared.reactions)
        assertEquals(BadgeMode.ALL_UNREAD, cleared.badge)
        assertTrue(cleared.conversationsMap.isEmpty())

        assertEquals(400, rest(HttpMethod.Put, "/v1/notification-settings", token, UpdateNotificationSettings.newBuilder()
            .setDnd(DoNotDisturb.newBuilder().setTimeZone("Mars/Olympus")).build()).status.value)
        assertEquals(400, rest(HttpMethod.Put, "/v1/notification-settings", token, UpdateNotificationSettings.newBuilder()
            .setDnd(DoNotDisturb.newBuilder().setStartMinute(1440)).build()).status.value)
        // overrides only for conversations and workspaces you belong to
        val (b, _) = connect(t["bob"].token)
        val bobs = b.request(ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder().setWorkspaceId(t.workspace.id)
            .setKind(Conversation.Kind.CHANNEL).setName("bobs"))).conversations.getConversations(0).id
        assertEquals(404, rest(HttpMethod.Put, "/v1/notification-settings", token, UpdateNotificationSettings.newBuilder()
            .putConversations(bobs, NotificationLevel.ALL).build()).status.value)
        assertEquals(404, rest(HttpMethod.Put, "/v1/notification-settings", token, UpdateNotificationSettings.newBuilder()
            .putWorkspaceDefaults(424242, NotificationLevel.ALL).build()).status.value)
    }
}
