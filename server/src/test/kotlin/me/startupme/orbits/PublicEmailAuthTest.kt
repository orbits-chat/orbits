package me.startupme.orbits

import io.ktor.http.HttpMethod
import me.startupme.orbits.proto.v1.AuthResult
import me.startupme.orbits.proto.v1.LoginRequest
import me.startupme.orbits.proto.v1.ServerPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PublicEmailAuthTest {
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
