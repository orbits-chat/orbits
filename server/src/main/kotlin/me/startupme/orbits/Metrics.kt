package me.startupme.orbits

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import java.security.MessageDigest

/**
 * Operational metrics in Prometheus format at /metrics, only when ORBITS_METRICS_TOKEN is set (Bearer). One registry per
 * process: JVM (heap, GC pauses, threads), HTTP timings, connections, and outcomes of messages, pushes, mails, webhooks.
 */
object Metrics {
    val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)

    fun count(name: String, vararg tags: String) = Counter.builder(name).tags(*tags).register(registry).increment()

    fun connections(hub: Hub) {
        Gauge.builder("orbits_connections", hub) { it.connectionCount().toDouble() }.description("open WebSockets").register(registry)
    }
}

fun Route.metricsRoute(token: String?) {
    get("/metrics") {
        if (token == null) return@get call.respondText("metrics are off (set ORBITS_METRICS_TOKEN)", status = HttpStatusCode.NotFound)
        val given = call.request.header("Authorization")?.removePrefix("Bearer ")?.trim().orEmpty()
        if (!MessageDigest.isEqual(given.toByteArray(), token.toByteArray())) return@get call.respondText("", status = HttpStatusCode.Unauthorized)
        call.respondText(Metrics.registry.scrape(), ContentType.parse("text/plain; version=0.0.4"))
    }
}
