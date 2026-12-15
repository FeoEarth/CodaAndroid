// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Dns
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.UnknownHostException
import java.io.InterruptedIOException
import java.util.WeakHashMap

// PAC URLs and exclusions can change independently of the numeric endpoint.
// Compare the complete snapshot, but never expose its contents to diagnostics.
internal data class SourceLinkConfig(
    private val dns: List<InetAddress>,
    private val host: String?,
    private val port: Int?,
    private val exclusions: List<String>,
    private val pac: String?,
    private val privateDns: Boolean = false,
    private val privateServer: String? = null,
) {
    val hasProxy get() = port != null
    override fun toString() = "SourceLinkConfig"
}

internal data class SourceLinkId(
    val handle: Long,
    val vpn: Boolean,
    val proxy: InetSocketAddress?,
    val vpnProxy: Boolean,
    val config: SourceLinkConfig? = null,
)

internal interface SourceLink {
    val id: SourceLinkId
    fun resolve(host: String): List<InetAddress>
    fun retryResolve(host: String, systemDns: Boolean): List<InetAddress> = resolve(host)
    fun routes(address: InetAddress): Boolean
    fun bind(socket: Socket)
}

internal data class SourceRouteStatus(val link: SourceLinkId? = null, val approved: Boolean = false)

/**
 * A benchmark address is never a public address. Only a DNS name on the active
 * Android network can acquire a route to one. A system proxy selected by Wi-Fi
 * is not sufficient consent to delegate resolution to it.
 */
internal class SourceRoutes(
    private val current: () -> SourceLink?,
    private val system: Dns = Dns.SYSTEM,
) {
    private val mutable = MutableStateFlow(SourceRouteStatus())
    val status = mutable.asStateFlow()
    private val lock = Any()
    // Keep pooled sockets from crossing a VPN or system proxy change. Weak
    // entries do not own the lifetime of a call or retain its headers / URL.
    private data class Route(val http: Boolean, val lan: Boolean)
    private val publicSockets = WeakHashMap<Socket, Route>()
    private val virtualSockets = WeakHashMap<Socket, InetAddress?>() // null = delegated to proxy
    @Volatile private var generation = 0L
    val revision get() = generation

    // Default network and proxy broadcasts may run on different threads.
    // Apply snapshots in the same order they are read.
    @Synchronized fun refresh() {
        val link = current()
        val retired = synchronized(lock) {
            val previous = mutable.value.link
            val next = link?.id
            if (previous == next && virtualSockets.values.all { it == null || link?.routes(it) == true }) return
            val changed = previous != next
            val virtual = retire(SourceRouteStatus(next, next?.vpnProxy == true))
            if (changed) (virtual + publicSockets.keys).also { publicSockets.clear() } else virtual
        }
        retired.forEach { runCatching { it.close() } }
    }

    fun watchPublic(socket: Socket, http: Boolean = false, lan: Boolean = false) {
        synchronized(lock) { publicSockets[socket] = Route(http, lan) }
    }

    fun invalidate(all: Boolean, http: Boolean, lan: Boolean) {
        val retired = synchronized(lock) {
            val affected = publicSockets.filterValues { all || http && it.http || lan && it.lan }.keys
            affected.forEach(publicSockets::remove)
            if (all) affected + retire(SourceRouteStatus(mutable.value.link, mutable.value.link?.vpnProxy == true))
            else affected
        }
        retired.forEach { runCatching { it.close() } }
    }

    fun trust(expected: SourceLinkId, approved: Boolean): Boolean {
        if (expected.proxy == null || expected.vpnProxy || current()?.id != expected) return false
        val retired = synchronized(lock) {
            if (mutable.value.link != expected) return false
            retire(SourceRouteStatus(expected, approved))
        }
        retired.forEach { runCatching { it.close() } }
        return true
    }

    private fun retire(next: SourceRouteStatus): List<Socket> {
        generation++
        mutable.value = next
        return virtualSockets.keys.toList().also { virtualSockets.clear() }
    }

    // Missing selector is a valid platform default only if no proxy is configured.
    fun withoutSelector(): Proxy {
        val id = current()?.id ?: mutable.value.link
        if (id?.proxy != null || id?.config?.hasProxy == true) throw PluginTunnelFailure(PluginTunnelKind.Selection)
        return Proxy.NO_PROXY
    }

    // One recovery before any HTTP bytes are sent. A refusal, including a private
    // address or mixed Fake-IP answer, is never an invitation to try a different route.
    private fun resolve(host: String, step: DnsStep, link: SourceLink? = null): List<InetAddress> {
        val ticket = generation
        try {
            val addresses = link?.resolve(host) ?: system.lookup(host)
            if (ticket != generation) throw SourceDnsFailure(TransportFault.DnsChanged)
            if (addresses.isEmpty()) throw SourceDnsFailure(TransportFault.DnsNoAddress)
            return addresses
        } catch (failure: UnknownHostException) {
            if (failure is PluginDnsBlocked || !SourceAddresses.domain(host) ||
                link != null && failure is SourceDnsFailure && failure.fault == TransportFault.DnsChanged) throw failure
            val trace = PluginRouting.requestTrace()
            if (trace != null && !trace.retryDns(step)) throw failure
            fun checkActive() {
                if (Thread.currentThread().isInterrupted || CodaHostJob.cancellationReason() != null ||
                    !CodaHostJob.stillAwaited()) throw InterruptedIOException()
            }
            checkActive()
            try {
                Thread.sleep(160)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException()
            }
            checkActive()
            val retryTicket = generation
            val active = current()
            if (link != null && (active?.id != link.id || ticket != retryTicket))
                throw SourceDnsFailure(TransportFault.DnsChanged)
            // Refresh only on the default network. Never fall back to the system
            // resolver when validating a route that required a specific VPN.
            val fresh = active?.retryResolve(host, NetworkSettings.current.systemDns) ?: system.lookup(host)
            checkActive()
            if (retryTicket != generation || current()?.id != active?.id)
                throw SourceDnsFailure(TransportFault.DnsChanged)
            if (fresh.isEmpty()) throw SourceDnsFailure(TransportFault.DnsNoAddress)
            return fresh
        }
    }

    fun dns(secure: Boolean) = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val answers = resolve(hostname, DnsStep.System)
            val options = NetworkSettings.current
            if (answers.isEmpty() || !answers.all(SourceAddresses::synthetic))
                return PluginRouting.addresses(hostname, answers)
            // A stale process DNS cache can outlive a VPN. Retry only via the
            // SAME current default network, never an underlying Wi-Fi/cellular link.
            if (!options.fakeIp) throw PluginDnsBlocked(true, "Fake-IP 兼容已关闭")
            if (!SourceAddresses.domain(hostname)) throw PluginDnsBlocked(true)
            val link = current() ?: throw PluginDnsBlocked(true)
            val fresh = if (options.systemDns) answers else resolve(hostname, DnsStep.ActiveNetwork, link)
            if (fresh.isEmpty() || !fresh.all(SourceAddresses::synthetic))
                return PluginRouting.addresses(hostname, fresh)
            if (!secure) throw PluginDnsBlocked(true, "Fake-IP 仅支持 HTTPS，请使用真实 DNS")
            val approved = !options.direct && approved(link)
            if (!approved && !link.id.vpn) {
                if (link.id.proxy != null) throw PluginDnsBlocked(true, "请在「设置 → 网络」中确认当前系统代理")
                throw PluginDnsBlocked(true)
            }
            return fresh.distinct().filter { approved || link.routes(it) }
                .map { InetAddress.getByAddress(hostname, it.address) }
                .ifEmpty { throw PluginDnsBlocked(true, "当前 VPN 没有接管 Fake-IP 路由") }
        }
    }

    private fun approved(link: SourceLink): Boolean = link.id.vpnProxy ||
        mutable.value.let { it.approved && it.link == link.id }

    /** Called before TCP, including HttpCore GET-with-body and the TLS-only check. */
    fun bind(socket: Socket, scheme: String, target: InetSocketAddress, proxy: Proxy) {
        val address = target.address ?: throw PluginDnsBlocked(false)
        val host = target.hostString
        if (!NetworkSettings.current.fakeIp || !SourceAddresses.synthetic(address) || !SourceAddresses.domain(host) || scheme != "https")
            throw PluginDnsBlocked(true, "Fake-IP 仅支持 HTTPS 域名")
        val ticket = synchronized(lock) { generation }
        val link = current() ?: throw PluginDnsBlocked(true)
        when (proxy.type()) {
            Proxy.Type.DIRECT -> if (!link.id.vpn || !link.routes(address))
                throw PluginDnsBlocked(true, "当前 VPN 没有接管 Fake-IP 路由")
            Proxy.Type.HTTP -> if (NetworkSettings.current.direct || !approved(link) || !matches(proxy, link.id.proxy))
                throw PluginDnsBlocked(true, "请在「设置 → 网络」中确认当前系统代理")
            else -> throw PluginTunnelFailure(PluginTunnelKind.Unsupported)
        }
        // A numeric URL, stale DNS record or mixed private answer cannot use
        // this route even when the OS happens to be running a VPN.
        val resolved = resolve(host, DnsStep.FakeIpBinding, link)
        if (address !in resolved || !resolved.all(SourceAddresses::synthetic)) throw PluginDnsBlocked(true)
        link.bind(socket)
        val now = current()
        synchronized(lock) {
            if (generation != ticket || now?.id != link.id ||
                proxy.type() == Proxy.Type.DIRECT && !now.routes(address)) throw PluginDnsBlocked(true)
            virtualSockets[socket] = address.takeIf { proxy.type() == Proxy.Type.DIRECT }
        }
    }

    private fun matches(proxy: Proxy, expected: InetSocketAddress?): Boolean {
        val actual = proxy.address() as? InetSocketAddress ?: return false
        if (expected == null || expected.port != actual.port) return false
        return if (actual.isUnresolved) actual.hostString == expected.address.hostAddress
        else actual.address == expected.address
    }
}
