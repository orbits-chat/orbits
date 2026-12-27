package me.startupme.orbits

import com.google.protobuf.StringValue
import io.ktor.http.HttpMethod
import kotlin.test.Test
import kotlin.test.assertEquals

class ServerNoticeTest {
    @Test fun `only server admins can publish or hide a notice independent of signup policy`() = orbitsTest {
        val users = team("alice", "bob")
        suspend fun read() = rest(HttpMethod.Get, "/v1/server-notice").parse(StringValue.newBuilder()).value
        suspend fun save(url: String, token: String? = users["alice"].token) = rest(HttpMethod.Put, "/v1/admin/server-notice", token, StringValue.of(url)).status.value
        val url = "https://intranet.example/notices"
        assertEquals("", read())
        assertEquals(401, save(url, null))
        assertEquals(403, save(url, users["bob"].token))
        assertEquals(200, save(url))
        for (bad in listOf("http://host", "javascript:alert(1)", "https://user@host", "/relative", "https://a/" + "x".repeat(2048))) assertEquals(400, save(bad))
        assertEquals(url, read())
        assertEquals(200, save(""))
        assertEquals("", read())
    }
    @Test fun `official site has a notice before configuration`() = orbitsTest(Settings(publicUrl = "https://web.orbits-chat.team")) {
        assertEquals("https://orbits-chat.team/legal/ko/", rest(HttpMethod.Get, "/v1/server-notice").parse(StringValue.newBuilder()).value)
    }
}
