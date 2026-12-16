package me.startupme.orbits

import java.net.InetAddress
import java.net.UnknownHostException
import java.net.spi.InetAddressResolver
import java.net.spi.InetAddressResolver.LookupPolicy
import java.net.spi.InetAddressResolverProvider
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.stream.Stream

/**
 * Closes the DNS-rebinding window of the SSRF guard. While a webhook or push host is in use ([during]), every lookup
 * of that host in this JVM drops private addresses, including the lookup the HTTP client makes when it connects. So
 * the address that is connected to is always one that passed the check, even if DNS answers differently each time.
 * Installed for the whole JVM through META-INF/services; hosts that are not guarded resolve as usual.
 */
object SsrfGuard {
    private val guarded = ConcurrentHashMap<String, AtomicInteger>()

    fun isGuarded(host: String) = (guarded[host.lowercase().trimEnd('.')]?.get() ?: 0) > 0

    fun <T> during(host: String, block: () -> T): T {
        val key = host.lowercase().trimEnd('.')
        guarded.computeIfAbsent(key) { AtomicInteger() }.incrementAndGet()
        try {
            return block()
        } finally {
            guarded.computeIfPresent(key) { _, n -> if (n.decrementAndGet() <= 0) null else n }
        }
    }
}

class GuardedResolver(private val delegate: InetAddressResolver) : InetAddressResolver {
    override fun lookupByName(host: String, policy: LookupPolicy): Stream<InetAddress> {
        val all = delegate.lookupByName(host, policy).toList()
        if (!SsrfGuard.isGuarded(host)) return all.stream()
        val public = all.filterNot(Webhooks::isPrivate)
        if (public.isEmpty()) throw UnknownHostException("$host resolves only to private addresses")
        return public.stream()
    }

    override fun lookupByAddress(addr: ByteArray): String = delegate.lookupByAddress(addr)
}

class GuardedResolverProvider : InetAddressResolverProvider() {
    override fun get(configuration: Configuration): InetAddressResolver = GuardedResolver(configuration.builtinResolver())
    override fun name() = "orbits-ssrf-guard"
}
