package me.startupme.orbits

import com.google.protobuf.util.JsonFormat
import me.startupme.orbits.proto.v1.PwaReleaseAnnouncement
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PwaVersionTest {
    @Test
    fun `advertises the configured PWA version before sign in without caching`() = orbitsTest(Settings(pwaLatestVersion = "0.9.4")) {
        val response = client.get("/v1/pwa/version")
        assertEquals(200, response.status.value)
        assertEquals("0.9.4", response.bodyAsText())
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
    }

    @Test
    fun `does not advertise a version by default`() = orbitsTest {
        val response = client.get("/v1/pwa/version")
        assertEquals(204, response.status.value)
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
    }

    @Test
    fun `webhook is disabled without a token`() = orbitsTest {
        assertEquals(404, client.post("/v1/webhooks/pwa-release").status.value)
    }

    @Test
    fun `authenticated webhooks persist only newer announcements`() = orbitsTest(Settings(pwaReleaseToken = "release-secret", pwaLatestVersion = "0.9.4")) {
        suspend fun send(version: String, token: String? = "release-secret", notes: String = "") = client.post("/v1/webhooks/pwa-release") {
            contentType(ContentType.Application.Json)
            token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            setBody(JsonFormat.printer().print(PwaReleaseAnnouncement.newBuilder().setVersion(version).setNotes(notes).build()))
        }.status.value
        assertEquals(401, send("0.10.0", null))
        assertEquals(401, send("0.10.0", "wrong"))
        assertEquals(400, send("edge"))
        assertEquals("0.9.4", client.get("/v1/pwa/version").bodyAsText())
        val notes = "Faster search\nClearer notifications"
        assertEquals(400, send("0.10.0", notes = "x".repeat(501)))
        assertEquals(400, send("0.10.0", notes = "bad\u0000text"))
        assertEquals(200, send("0.10.0"))
        assertEquals(200, send("0.10.0", notes = notes)) // fill in previously missing notes
        assertEquals(200, send("0.10.0", notes = "duplicate"))
        assertEquals(200, send("0.9.99", notes = "stale"))
        val expected = PwaReleaseAnnouncement.newBuilder().setVersion("0.10.0").setNotes(notes).build()
        assertEquals(expected, PwaRelease(currentServices!!.db, Settings()).latest())
        val json = client.get("/v1/pwa/version") { header(HttpHeaders.Accept, "application/json") }
        assertEquals("Accept", json.headers[HttpHeaders.Vary])
        assertEquals(expected, PwaReleaseAnnouncement.newBuilder().also { JsonFormat.parser().merge(json.bodyAsText(), it) }.build())
        assertEquals("0.10.0", client.get("/v1/pwa/version").bodyAsText())
    }

    @Test
    fun `rejects non release versions`() {
        assertFailsWith<IllegalArgumentException> { Settings(pwaLatestVersion = "edge") }
    }
}
