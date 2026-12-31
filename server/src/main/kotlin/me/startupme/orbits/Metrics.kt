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
import me.startupme.orbits.proto.v1.PushRegistration.Channel
import java.security.MessageDigest

/**
 * Operational metrics in Prometheus format at /metrics, only when ORBITS_METRICS_TOKEN is set (Bearer). One registry per
 * process: JVM (heap, GC pauses, threads), HTTP timings, connections, and outcomes of messages, pushes, mails, webhooks.
 */
object Metrics {
    val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)

    // Prometheus increase() needs a zero sample before the first delivery failure.
    fun deliveryCounters() {
        Outbox.Kind.entries.forEach { registry.counter("orbits_outbox_dropped_total", "kind", it.name.lowercase()) }
        for (kind in MailTemplates.Kind.entries) for (result in listOf("sent", "failed")) {
            registry.counter("orbits_mail_total", "kind", kind.id, "result", result)
        }
        for (channel in listOf(Channel.WEB_PUSH, Channel.UNIFIED_PUSH, Channel.APNS, Channel.FCM)) {
            for (result in listOf("FAILED", "REJECTED")) registry.counter("orbits_push_total", "channel", channel.name, "result", result)
        }
    }

    fun count(name: String, vararg tags: String) = Counter.builder(name).tags(*tags).register(registry).increment()

    fun appendTime(stage: String, start: Long, end: Long = System.nanoTime()) {
        registry.timer("orbits_append", "stage", stage).record(end - start, java.util.concurrent.TimeUnit.NANOSECONDS)
    }

    fun connections(hub: Hub) {
        Gauge.builder("orbits_connections", hub) { it.connectionCount().toDouble() }.description("open WebSockets").register(registry)
    }
}

fun Route.metricsRoute(token: String?, outbox: Outbox?) {
    if (token != null && outbox != null) Metrics.deliveryCounters()
    get("/metrics") {
        if (token == null) return@get call.respondText("metrics are off (set ORBITS_METRICS_TOKEN)", status = HttpStatusCode.NotFound)
        val given = call.request.header("Authorization")?.removePrefix("Bearer ")?.trim().orEmpty()
        if (!MessageDigest.isEqual(given.toByteArray(), token.toByteArray())) return@get call.respondText("", status = HttpStatusCode.Unauthorized)
        val metrics = Metrics.registry.scrape()
        val queue = if (outbox == null) "" else
            "# TYPE orbits_outbox_overdue_seconds gauge\norbits_outbox_overdue_seconds ${outbox.oldestOverdueSeconds()}\n"
        call.respondText(metrics + queue, ContentType.parse("text/plain; version=0.0.4"))
    }
}
