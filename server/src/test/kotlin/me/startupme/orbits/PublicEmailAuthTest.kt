package me.startupme.orbits

import io.ktor.http.HttpMethod
import me.startupme.orbits.proto.v1.AuthResult
import me.startupme.orbits.proto.v1.LoginRequest
import me.startupme.orbits.proto.v1.ServerPolicy
import me.startupme.orbits.proto.v1.SignupRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PublicEmailAuthTest {
    @Test fun `only official signup requires both current documents including invited accounts`() =
        orbitsTest(Settings(publicUrl = "https://web.orbits-chat.team", openSignup = true)) {
            val version = "terms:v1,acceptable-use:v1"
            suspend fun create(handle: String, accepted: String, invite: String = "") =
                rest(HttpMethod.Post, "/v1/auth/signup", body = SignupRequest.newBuilder()
                    .setHandle(handle).setDisplayName(handle).setEmail("$handle@example.com").setPassword(PASSWORD)
                    .setAcceptedAgreement(accepted).setInviteCode(invite).build())
            assertEquals(400, signupRaw("owner").status.value)
            assertEquals(400, create("owner", "terms:v1,acceptable-use:v0").status.value)
            val owner = create("owner", version).parse(AuthResult.newBuilder()).build()
            val db = currentServices!!.db
            db.tx { dsl ->
                val row = dsl.fetchSingle("select signup_agreement, created_at from users where id=?", owner.user.id)
                assertEquals(version, row[0])
                assertTrue((row[1] as Long) > 0)
                dsl.execute("update users set signup_agreement=null where id=?", owner.user.id)
            }
            val login = LoginRequest.newBuilder().setHandle("owner").setPassword(PASSWORD).build()
            assertEquals(200, rest(HttpMethod.Post, "/v1/auth/login", body = login).status.value)
            val ws = rest(HttpMethod.Post, "/v1/workspaces", owner.token, me.startupme.orbits.proto.v1.CreateWorkspace.newBuilder().setName("team").build())
                .parse(me.startupme.orbits.proto.v1.Workspace.newBuilder())
            val code = invite(owner.token, ws.id, maxUses = 1)
            assertEquals(400, create("guest", "", code).status.value)
            assertEquals(200, create("guest", version, code).status.value)
        }

    @Test fun `public accounts need no handle and private servers only accept handle login`() = orbitsTest(Settings(openSignup = true)) {
        val admin = signup("admin")
        val email = "private.address@example.com"
        suspend fun login(id: String) = rest(HttpMethod.Post, "/v1/auth/login", body = LoginRequest.newBuilder().setHandle(id).setPassword(PASSWORD).build())
        suspend fun policy(enabled: Boolean) {
            val p = ServerPolicy.newBuilder().setPublicServer(enabled).build()
            assertEquals(200, rest(HttpMethod.Put, "/v1/admin/server-policy", admin.token, p).status.value)
            assertEquals(enabled, rest(HttpMethod.Get, "/v1/auth/policy").parse(ServerPolicy.newBuilder()).publicServer)
        }
        assertEquals(400, signupRaw("", email = email).status.value)
        policy(true)
        assertEquals(400, signupRaw("", email = email).status.value)
        assertEquals(400, signupRaw("legacy", email = email, displayName = "  ").status.value)
        val user = signupRaw("", email = email, displayName = " 민지 ").parse(AuthResult.newBuilder()).user
        val other = signupRaw("", email = "other@example.com", displayName = "민지").parse(AuthResult.newBuilder()).user
        assertEquals("민지", user.displayName)
        assertEquals(user.displayName, other.displayName)
        assertTrue(user.handle != other.handle)
        val generated = Regex("[a-z]+_[a-z]+_[1-9][0-9]{3}")
        assertTrue(generated.matches(user.handle) && generated.matches(other.handle))
        assertTrue(HANDLE.matches(user.handle))
        val custom = signupRaw("custom", displayName = "Custom").parse(AuthResult.newBuilder()).user
        assertEquals("custom", custom.handle)
        assertEquals(400, signupRaw(user.handle, email = "taken@example.com", displayName = "Taken").status.value)
        assertFalse(user.handle.contains("private"))
        assertEquals(user.id, login(email.uppercase()).parse(AuthResult.newBuilder()).user.id)
        assertEquals(400, signupRaw("", email = email, displayName = "민지").status.value)
        policy(false)
        assertEquals(401, login(email).status.value)
        assertEquals(user.id, login(user.handle).parse(AuthResult.newBuilder()).user.id)
    }
}
