package me.startupme.orbits

import io.ktor.http.HttpMethod
import io.ktor.websocket.CloseReason
import me.startupme.orbits.proto.v1.AuthResult
import me.startupme.orbits.proto.v1.ClientFrame
import me.startupme.orbits.proto.v1.Conversation
import me.startupme.orbits.proto.v1.CreateConversation
import me.startupme.orbits.proto.v1.CreateInvite
import me.startupme.orbits.proto.v1.CreateWorkspace
import me.startupme.orbits.proto.v1.Devices
import me.startupme.orbits.proto.v1.Error
import me.startupme.orbits.proto.v1.LoginRequest
import me.startupme.orbits.proto.v1.Me
import me.startupme.orbits.proto.v1.Members
import me.startupme.orbits.proto.v1.Ok
import me.startupme.orbits.proto.v1.ServerFrame
import me.startupme.orbits.proto.v1.SetPassword
import me.startupme.orbits.proto.v1.SetScopes
import me.startupme.orbits.proto.v1.Workspace
import me.startupme.orbits.proto.v1.Workspaces
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AccountTest {

    private fun login(handle: String, password: String = PASSWORD) =
        LoginRequest.newBuilder().setHandle(handle).setPassword(password).setDeviceName("other").build()

    private fun scopes(vararg s: String) = SetScopes.newBuilder().addAllScopes(s.toList()).build()

    @Test
    fun `first account is server admin and signup then needs an invite`() = orbitsTest {
        val admin = signup("admin")
        val me = rest(HttpMethod.Get, "/v1/me", admin.token).parse(Me.newBuilder())
        assertEquals(listOf(Scopes.SERVER_ADMIN), me.scopesList)
        assertEquals("admin@example.com", me.email)
        assertFalse(me.emailVerified)

        assertEquals(403, signupRaw("someone").status.value)
        assertEquals(404, signupRaw("someone", invite = "bogus").status.value)
    }

    @Test
    fun `open signup`() = orbitsTest(Settings(openSignup = true)) {
        signup("admin")
        val user = signup("someone")
        assertTrue(rest(HttpMethod.Get, "/v1/me", user.token).parse(Me.newBuilder()).scopesList.isEmpty())
    }

    @Test
    fun `handles and emails are unique and validated`() = orbitsTest(Settings(openSignup = true)) {
        signup("alice")
        assertEquals(400, signupRaw("Alice", email = "other@example.com").status.value)
        assertEquals(400, signupRaw("alice2", email = "ALICE@example.com").status.value)
        assertEquals(400, signupRaw("bob", email = "not-an-email").status.value)
        assertEquals(400, signupRaw("bob", email = "").status.value)
    }

    @Test
    fun `invites respect max uses and joining twice uses nothing`() = orbitsTest {
        val t = team("admin")
        val once = invite(t["admin"].token, t.workspace.id, maxUses = 1)
        val bob = signup("bob", once)
        assertEquals(404, signupRaw("carol", invite = once).status.value)

        // bob is already a member, so accepting another single-use invite leaves it usable
        val another = invite(t["admin"].token, t.workspace.id, maxUses = 1)
        val joined = rest(HttpMethod.Post, "/v1/invites/$another/accept", bob.token).parse(Workspace.newBuilder())
        assertEquals(listOf(Scopes.CHANNELS_CREATE), joined.scopesList)
        signup("carol", another)

        val mailed = rest(HttpMethod.Post, "/v1/workspaces/${t.workspace.id}/invites", t["admin"].token,
            CreateInvite.newBuilder().addEmails("x@example.com").build())
        assertEquals(400, mailed.status.value) // no mail configured

        val expired = rest(HttpMethod.Post, "/v1/workspaces/${t.workspace.id}/invites", t["admin"].token,
            CreateInvite.newBuilder().setExpiresInSeconds(31 * 24 * 3600).build())
        assertEquals(400, expired.status.value)
    }

    @Test
    fun `workspace scopes gate invites, removal and scope changes`() = orbitsTest {
        val t = team("admin", "bob", "carol")
        val ws = t.workspace.id
        val bob = t["bob"]

        assertEquals(403, rest(HttpMethod.Post, "/v1/workspaces/$ws/invites", bob.token, CreateInvite.getDefaultInstance()).status.value)
        assertEquals(403, rest(HttpMethod.Put, "/v1/workspaces/$ws/members/${bob.user.id}/scopes", bob.token,
            scopes(Scopes.WORKSPACE_ADMIN)).status.value)

        rest(HttpMethod.Put, "/v1/workspaces/$ws/members/${bob.user.id}/scopes", t["admin"].token,
            scopes(Scopes.MEMBERS_INVITE)).parse(Ok.newBuilder())
        invite(bob.token, ws)
        assertEquals(403, rest(HttpMethod.Delete, "/v1/workspaces/$ws/members/${t["carol"].user.id}", bob.token).status.value)

        assertEquals(400, rest(HttpMethod.Put, "/v1/workspaces/$ws/members/${bob.user.id}/scopes", t["admin"].token,
            scopes("made:up")).status.value)
        assertEquals(400, rest(HttpMethod.Put, "/v1/workspaces/$ws/members/${bob.user.id}/scopes", t["admin"].token,
            scopes(Scopes.SERVER_ADMIN)).status.value)

        // emails are only visible to admins
        val asBob = rest(HttpMethod.Get, "/v1/workspaces/$ws/members", bob.token).parse(Members.newBuilder())
        assertTrue(asBob.membersList.all { it.email.isEmpty() })
        val asAdmin = rest(HttpMethod.Get, "/v1/workspaces/$ws/members", t["admin"].token).parse(Members.newBuilder())
        assertEquals("bob@example.com", asAdmin.membersList.first { it.user.id == bob.user.id }.email)
        assertEquals(listOf(Scopes.MEMBERS_INVITE), asAdmin.membersList.first { it.user.id == bob.user.id }.scopesList)
    }

    @Test
    fun `workspace admins cannot drop their own admin scope`() = orbitsTest(Settings(openWorkspaceCreation = true)) {
        val t = team("admin", "bob")
        val bob = t["bob"]
        val me = rest(HttpMethod.Get, "/v1/me", bob.token).parse(Me.newBuilder())
        assertTrue(me.openWorkspaceCreation)
        assertFalse(Scopes.SERVER_ADMIN in me.scopesList)
        val own = rest(HttpMethod.Post, "/v1/workspaces", bob.token, CreateWorkspace.newBuilder().setName("bob's").build())
            .parse(Workspace.newBuilder())
        assertEquals(Scopes.ADMIN_PRESET.sorted(), own.scopesList)
        assertEquals(400, rest(HttpMethod.Put, "/v1/workspaces/${own.id}/members/${bob.user.id}/scopes", bob.token,
            scopes(Scopes.MEMBERS_INVITE)).status.value)
        val listed = rest(HttpMethod.Get, "/v1/workspaces", bob.token).parse(Workspaces.newBuilder())
        assertEquals(listOf(t.workspace.id, own.id), listed.workspacesList.map { it.id })
    }

    @Test
    fun `only server admins create workspaces by default`() = orbitsTest {
        val t = team("admin", "bob")
        assertFalse(rest(HttpMethod.Get, "/v1/me", t["bob"].token).parse(Me.newBuilder()).openWorkspaceCreation)
        assertEquals(403, rest(HttpMethod.Post, "/v1/workspaces", t["bob"].token,
            CreateWorkspace.newBuilder().setName("x").build()).status.value)
        assertEquals(403, rest(HttpMethod.Put, "/v1/users/${t["bob"].user.id}/scopes", t["bob"].token,
            scopes(Scopes.SERVER_ADMIN)).status.value)
        rest(HttpMethod.Put, "/v1/users/${t["bob"].user.id}/scopes", t["admin"].token, scopes(Scopes.SERVER_ADMIN)).parse(Ok.newBuilder())
        rest(HttpMethod.Post, "/v1/workspaces", t["bob"].token, CreateWorkspace.newBuilder().setName("x").build())
            .parse(Workspace.newBuilder())
        assertEquals(400, rest(HttpMethod.Put, "/v1/users/${t["admin"].user.id}/scopes", t["admin"].token, scopes()).status.value)
    }

    @Test
    fun `removed members lose access to the workspace's conversations`() = orbitsTest {
        val t = team("admin", "bob")
        val (a, _) = connect(t["admin"].token)
        val conv = a.request(ClientFrame.newBuilder().setCreateConversation(CreateConversation.newBuilder()
            .setWorkspaceId(t.workspace.id).setKind(Conversation.Kind.DM).addMemberIds(t["bob"].user.id)))
            .conversations.getConversations(0)

        rest(HttpMethod.Delete, "/v1/workspaces/${t.workspace.id}/members/${t["bob"].user.id}", t["admin"].token).parse(Ok.newBuilder())
        val (b, _) = connect(t["bob"].token)
        assertEquals(Error.Code.NOT_FOUND, b.request(ClientFrame.newBuilder().setGetHistory(
            me.startupme.orbits.proto.v1.GetHistory.newBuilder().setConversationId(conv.id))).error.code)
        assertEquals(404, rest(HttpMethod.Get, "/v1/workspaces/${t.workspace.id}/members", t["bob"].token).status.value)

        // leaving on your own needs no scope
        val carol = signup("carol", invite(t["admin"].token, t.workspace.id))
        rest(HttpMethod.Delete, "/v1/workspaces/${t.workspace.id}/members/${carol.user.id}", carol.token).parse(Ok.newBuilder())
    }

    @Test
    fun `logout and device revocation end sessions and sockets`() = orbitsTest {
        val alice = signup("alice")
        val second = rest(HttpMethod.Post, "/v1/auth/login", body = login("alice")).parse(AuthResult.newBuilder()).build()
        val devices = rest(HttpMethod.Get, "/v1/devices", alice.token).parse(Devices.newBuilder())
        assertEquals(listOf(alice.deviceId, second.deviceId), devices.devicesList.map { it.id })
        assertEquals(listOf(true, false), devices.devicesList.map { it.current })

        val (s, _) = connect(second.token)
        rest(HttpMethod.Delete, "/v1/devices/${second.deviceId}", alice.token).parse(Ok.newBuilder())
        assertEquals(CloseReason.Codes.VIOLATED_POLICY.code, s.closeReason()?.code)
        assertEquals(401, rest(HttpMethod.Get, "/v1/me", second.token).status.value)
        assertEquals(ServerFrame.BodyCase.ERROR, connect(second.token).second.bodyCase)

        rest(HttpMethod.Post, "/v1/auth/logout", alice.token).parse(Ok.newBuilder())
        assertEquals(401, rest(HttpMethod.Get, "/v1/me", alice.token).status.value)
    }

    @Test
    fun `admin password reset revokes sessions`() = orbitsTest {
        val t = team("admin", "bob")
        val bob = t["bob"]
        val reset = SetPassword.newBuilder().setPassword("new-password-1").build()
        assertEquals(403, rest(HttpMethod.Put, "/v1/users/${t["admin"].user.id}/password", bob.token, reset).status.value)

        rest(HttpMethod.Put, "/v1/users/${bob.user.id}/password", t["admin"].token, reset).parse(Ok.newBuilder())
        assertEquals(401, rest(HttpMethod.Get, "/v1/me", bob.token).status.value)
        assertEquals(401, rest(HttpMethod.Post, "/v1/auth/login", body = login("bob")).status.value)
        rest(HttpMethod.Post, "/v1/auth/login", body = login("bob", "new-password-1")).parse(AuthResult.newBuilder())
    }

    @Test
    fun `logins are rate limited per handle`() = orbitsTest {
        signup("alice")
        repeat(10) { assertEquals(401, rest(HttpMethod.Post, "/v1/auth/login", body = login("alice", "wrong-password")).status.value) }
        assertEquals(429, rest(HttpMethod.Post, "/v1/auth/login", body = login("alice")).status.value)
        assertEquals(401, rest(HttpMethod.Post, "/v1/auth/login", body = login("nobody")).status.value)
    }

    @Test
    fun `idle sessions expire`() = orbitsTest(Settings(sessionIdleDays = 0)) {
        val alice = signup("alice")
        assertEquals(401, rest(HttpMethod.Get, "/v1/me", alice.token).status.value)
    }
}
