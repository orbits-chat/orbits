package me.startupme.orbits

import com.google.protobuf.ByteString
import io.ktor.http.HttpMethod
import io.ktor.server.testing.ApplicationTestBuilder
import me.startupme.orbits.proto.v1.AuthResult
import me.startupme.orbits.proto.v1.ChangePassword
import me.startupme.orbits.proto.v1.ClaimKeyPackages
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.CreateConversation
import me.startupme.orbits.proto.v1.Error
import me.startupme.orbits.proto.v1.ListUserDevices
import me.startupme.orbits.proto.v1.LoginRequest
import me.startupme.orbits.proto.v1.MlsCommit
import me.startupme.orbits.proto.v1.Ok
import me.startupme.orbits.proto.v1.Ping
import me.startupme.orbits.proto.v1.PublishIdentityKey
import me.startupme.orbits.proto.v1.RequestJoin
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.SetSuspension
import me.startupme.orbits.proto.v1.SubmitCommit
import me.startupme.orbits.proto.v1.UploadKeyPackages
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** docs/e2ee-devices.md, section 5: seeing, announcing and adding E2EE devices. */
class E2eeDevicesTest {
    private fun bytes(s: String) = ByteString.copyFromUtf8(s)
    private fun key(s: String) = ClientFrame.newBuilder().setPublishIdentityKey(PublishIdentityKey.newBuilder().setSignatureKey(bytes(s)))
    private fun list(vararg users: Long) = ClientFrame.newBuilder().setListUserDevices(ListUserDevices.newBuilder().addAllUserIds(users.toList()))
    private fun ping() = ClientFrame.newBuilder().setPing(Ping.getDefaultInstance())

    private suspend fun ApplicationTestBuilder.login(handle: String) = rest(HttpMethod.Post, "/v1/auth/login",
        body = LoginRequest.newBuilder().setHandle(handle).setPassword(PASSWORD).setDeviceName("$handle laptop").build()).parse(AuthResult.newBuilder()).build()

    private suspend fun ApplicationTestBuilder.e2eeDm(t: Team, from: AuthResult, to: AuthResult): Long = connect(from.token).first
        .request(ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder().setWorkspaceId(t.workspace.id)
            .setKind(Conversation.Kind.DM).addMemberIds(to.user.id).setE2Ee(true))).conversations.getConversations(0).id

    /** Pushes of [kind] that arrived by now (a ping flushes what the server sent before it). */
    private suspend fun Conn.received(kind: ServerFrame.BodyCase): List<ServerFrame> { request(ping()); return pending().filter { it.bodyCase == kind } }

    @Test
    fun `devices are listed with identity keys, announced once, and never change keys`() = orbitsTest {
        val t = team("alice", "bob", "carol")
        val (alice, bob) = t["alice"] to t["bob"]
        e2eeDm(t, alice, bob)
        val (a, _) = connect(alice.token)
        val (b, _) = connect(bob.token)
        val (c, _) = connect(t["carol"].token) // shares a workspace, but no E2EE conversation with bob
        assertTrue(b.request(ClientFrame.newBuilder().setUploadKeyPackages(UploadKeyPackages.newBuilder()
            .addKeyPackages(bytes("kp1")).addKeyPackages(bytes("kp2")))).hasOk())

        val laptop = login("bob")
        val (l, _) = connect(laptop.token)
        assertTrue(l.request(key("bob-laptop-key")).hasOk())
        val added = a.push(ServerFrame.BodyCase.DEVICE_ADDED).deviceAdded
        assertEquals(Triple(bob.user.id, laptop.deviceId, "bob-laptop-key"), Triple(added.userId, added.deviceId, added.signatureKey.toStringUtf8()))
        assertEquals(laptop.deviceId, b.push(ServerFrame.BodyCase.DEVICE_ADDED).deviceAdded.deviceId) // bob's other device
        assertEquals(emptyList(), c.received(ServerFrame.BodyCase.DEVICE_ADDED))

        repeat(2) { // listing consumes nothing
            val devices = a.request(list(bob.user.id)).userDevices.devicesList
            assertEquals(listOf(bob.deviceId to 2, laptop.deviceId to 0), devices.map { it.deviceId to it.keyPackages })
            assertEquals(listOf("", "bob-laptop-key"), devices.map { it.signatureKey.toStringUtf8() })
        }
        assertEquals("kp1", a.request(ClientFrame.newBuilder().setClaimKeyPackages(ClaimKeyPackages.newBuilder().addUserIds(bob.user.id)))
            .keyPackages.itemsList.single { it.deviceId == bob.deviceId }.keyPackage.toStringUtf8())

        assertTrue(l.request(key("bob-laptop-key")).hasOk()) // the same key again is fine and announces nothing
        assertEquals(Error.Code.INVALID, l.request(key("another-key")).error.code)
        assertEquals(emptyList(), a.received(ServerFrame.BodyCase.DEVICE_ADDED))
    }

    @Test
    fun `signing a device out removes its MLS material and tells its E2EE peers`() = orbitsTest {
        val t = team("alice", "bob")
        val (alice, bob) = t["alice"] to t["bob"]
        e2eeDm(t, alice, bob)
        val (a, _) = connect(alice.token)
        suspend fun keyedLogin(): AuthResult = login("bob").also { d ->
            connect(d.token).first.apply {
                request(key("key-${d.deviceId}"))
                request(ClientFrame.newBuilder().setUploadKeyPackages(UploadKeyPackages.newBuilder().addKeyPackages(bytes("kp-${d.deviceId}"))))
            }
            a.push(ServerFrame.BodyCase.DEVICE_ADDED)
        }
        suspend fun removed() = a.push(ServerFrame.BodyCase.DEVICE_REMOVED).deviceRemoved.deviceId

        val laptop = keyedLogin()
        rest(HttpMethod.Post, "/v1/auth/logout", laptop.token).parse(Ok.newBuilder())
        assertEquals(laptop.deviceId, removed())
        assertEquals(listOf(bob.deviceId), a.request(list(bob.user.id)).userDevices.devicesList.map { it.deviceId })

        val tablet = keyedLogin()
        rest(HttpMethod.Delete, "/v1/devices/${tablet.deviceId}", bob.token).parse(Ok.newBuilder())
        assertEquals(tablet.deviceId, removed())

        val phone = keyedLogin()
        rest(HttpMethod.Put, "/v1/me/password", bob.token, ChangePassword.newBuilder().setCurrentPassword(PASSWORD).setNewPassword("another-password").build()).parse(Ok.newBuilder())
        assertEquals(phone.deviceId, removed()) // the other devices are signed out

        connect(bob.token).first.request(key("bob-main"))
        a.push(ServerFrame.BodyCase.DEVICE_ADDED)
        rest(HttpMethod.Put, "/v1/admin/users/${bob.user.id}/suspension", alice.token, SetSuspension.newBuilder().setSuspended(true).build())
            .parse(me.startupme.orbits.proto.v1.AdminUser.newBuilder())
        assertEquals(bob.deviceId, removed())
        val left = currentServices!!.db.tx { it.fetchCount(me.startupme.orbits.db.Tables.KEY_PACKAGES) }
        assertEquals(0, left) // every removed device's KeyPackages went with it
    }

    @Test
    fun `a device outside the group asks to join, is reminded after Auth, and the Welcome answers it`() = orbitsTest {
        val t = team("alice", "bob", "carol")
        val (alice, bob) = t["alice"] to t["bob"]
        val conv = e2eeDm(t, alice, bob)
        val (a, _) = connect(alice.token)
        val laptop = login("bob")
        val (l, _) = connect(laptop.token)

        val join = ClientFrame.newBuilder().setRequestJoin(RequestJoin.newBuilder().setConversationId(conv))
        assertEquals(Error.Code.NOT_FOUND, connect(t["carol"].token).first.request(join).error.code) // not a member
        assertTrue(l.request(join).hasOk())
        val asked = a.push(ServerFrame.BodyCase.JOIN_REQUESTED).joinRequested
        assertEquals(Triple(conv, bob.user.id, laptop.deviceId), Triple(asked.conversationId, asked.userId, asked.deviceId))

        val (again, _) = connect(alice.token) // reminded after every Auth
        assertEquals(listOf(laptop.deviceId), again.received(ServerFrame.BodyCase.JOIN_REQUESTED).map { it.joinRequested.deviceId })
        assertTrue(again.request(ClientFrame.newBuilder().setSubmitCommit(SubmitCommit.newBuilder().setConversationId(conv).setClientMsgId(77)
            .setCommit(MlsCommit.newBuilder().setEpoch(0).setCommit(bytes("add laptop"))).setWelcome(bytes("welcome")).addWelcomeDeviceIds(laptop.deviceId))).hasSendResult())
        assertEquals(emptyList(), connect(alice.token).first.received(ServerFrame.BodyCase.JOIN_REQUESTED)) // answered

        val plain = connect(alice.token).first.request(ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder()
            .setWorkspaceId(t.workspace.id).setKind(Conversation.Kind.DM).addMemberIds(bob.user.id))).conversations.getConversations(0).id
        assertEquals(Error.Code.INVALID, l.request(ClientFrame.newBuilder().setRequestJoin(RequestJoin.newBuilder().setConversationId(plain))).error.code)
    }
}
