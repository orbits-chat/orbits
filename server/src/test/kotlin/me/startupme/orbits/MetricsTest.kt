package me.startupme.orbits

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MetricsTest {
    @Test
    fun `metrics need the configured token`() = orbitsTest(Settings(metricsToken = "scrape-me")) {
        signup("alice") // some traffic to count
        assertEquals(401, client.get("/metrics").status.value)
        assertEquals(401, client.get("/metrics") { header("Authorization", "Bearer wrong") }.status.value)
        val body = client.get("/metrics") { header("Authorization", "Bearer scrape-me") }.bodyAsText()
        assertTrue(body.contains("jvm_memory_used_bytes"))
        assertTrue(body.contains("orbits_connections"))
        assertTrue(body.contains("http_server_requests_seconds_count"))
    }

    @Test
    fun `metrics are off without a token`() = orbitsTest {
        assertEquals(404, client.get("/metrics").status.value)
    }
}
