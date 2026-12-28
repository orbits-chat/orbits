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
        assertTrue(body.contains("ktor_http_server_requests_seconds_count"))
        assertTrue(body.contains("orbits_outbox_dropped_total{kind=\"mail\"}"))
        assertTrue(body.contains("orbits_mail_total{kind="))
        assertTrue(body.contains("orbits_push_total{channel=\"FCM\",result=\"FAILED\"}"))
    }

    @Test
    fun `outbox age measures overdue work not scheduled retries`() = orbitsTest(Settings(metricsToken = "scrape-me")) {
        val queue = currentServices!!.outbox
        queue.close()
        suspend fun age() = client.get("/metrics") { header("Authorization", "Bearer scrape-me") }.bodyAsText()
            .lineSequence().single { it.startsWith("orbits_outbox_overdue_seconds ") }.substringAfter(' ').toLong()
        assertEquals(0L, age())
        queue.db.tx { queue.enqueue(it, Outbox.Kind.MAIL, 0, byteArrayOf(), 60_000) }
        assertEquals(0L, age())
        queue.db.tx { queue.enqueue(it, Outbox.Kind.MAIL, 0, byteArrayOf(), -360_000) }
        assertTrue(age() >= 360)
    }

    @Test
    fun `metrics are off without a token`() = orbitsTest {
        assertEquals(404, client.get("/metrics").status.value)
    }
}
