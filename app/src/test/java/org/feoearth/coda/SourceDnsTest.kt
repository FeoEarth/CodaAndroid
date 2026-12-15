// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.Dns
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.UnknownHostException

class SourceDnsTest {
    private val host = "profile.example.org"
    private val real = InetAddress.getByName("8.8.8.8")
    private val fake = InetAddress.getByName("198.18.0.45")
    private var attempts = 0
    private var retried = 0
    private var useSystem = false
    private var answer: () -> List<InetAddress> = { throw UnknownHostException("hidden") }
    private var fresh: () -> List<InetAddress> = { listOf(real) }
    private val link = object : SourceLink {
        override var id = SourceLinkId(42, true, null, false)
        override fun resolve(host: String) = listOf(fake)
        override fun routes(address: InetAddress) = address == fake
        override fun bind(socket: Socket) = Unit
        override fun retryResolve(host: String, systemDns: Boolean): List<InetAddress> {
            retried++
            useSystem = systemDns
            return fresh()
        }
    }
    private val routes = SourceRoutes({ link }, object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            attempts++
            return answer()
        }
    }).apply { refresh() }
    private val dns = routes.dns(true)

    @Test fun aCachedFailureCanRecoverOnTheCurrentNetworkWithoutChangingProxyOrDnsMode() {
        val original = NetworkSettings.current
        try {
            for (system in listOf(false, true)) {
                NetworkSettings.update(original.copy(systemDns = system, http = HttpPolicy.Strict))
                val trace = PluginRequestTrace("demo", "auth@1.webLogin")
                val address = PluginRouting.withRouteObserver(trace::routeSelected, trace) { dns.lookup(host).single() }
                assertEquals(real, address)
                assertEquals(host, address.hostName)
                assertEquals(system, useSystem)
                val row = PluginLogFields.create(null, PluginStage.Transfer, PluginOutcome.OK, network = trace.finish())
                assertEquals(DnsStep.System, PluginLogFields.read(row.json()).dnsRetry)
                assertFalse(row.json().toString().contains("hidden"))
            }
            assertEquals(2, attempts)
            assertEquals(2, retried)
            answer = { listOf(real) }
            assertEquals(real, dns.lookup(host).single())
            assertEquals(2, retried)
        } finally { NetworkSettings.update(original) }
    }

    @Test fun aFreshFakeIpStillRequiresTheApprovedProxyOrVpn() {
        val endpoint = InetSocketAddress(InetAddress.getLoopbackAddress(), 3128)
        link.id = SourceLinkId(42, true, endpoint, true)
        routes.refresh()
        fresh = { listOf(fake) }
        val target = InetSocketAddress(dns.lookup(host).single(), 443)
        assertEquals(1, retried)
        Socket().use {
            routes.bind(it, "https", target, Proxy(Proxy.Type.HTTP, endpoint))
            assertThrows(PluginDnsBlocked::class.java) { routes.bind(it, "http", target, Proxy.NO_PROXY) }
        }
        fresh = { listOf(InetAddress.getByName("192.168.0.1")) }
        assertThrows(PluginDnsBlocked::class.java) { dns.lookup(host) }
    }

    @Test fun negativeRepliesDoNotLoopAndPolicyRejectionsAreNotRetried() {
        fresh = { throw SourceDnsFailure(TransportFault.DnsNotFound) }
        val failure = assertThrows(UnknownHostException::class.java) { dns.lookup(host) }
        assertEquals(TransportFault.DnsNotFound, diagnoseTransport(failure).fault)
        answer = { throw PluginDnsBlocked(true) }
        assertThrows(PluginDnsBlocked::class.java) { dns.lookup(host) }
        answer = { listOf(InetAddress.getLoopbackAddress()) }
        assertThrows(PluginDnsBlocked::class.java) { dns.lookup(host) }
        assertEquals(3, attempts)
        assertEquals(1, retried)
    }

    @Test fun changingNetworksDiscardsTheOldAnswer() {
        fresh = {
            link.id = link.id.copy(handle = 43)
            routes.refresh()
            listOf(real)
        }
        val failure = assertThrows(SourceDnsFailure::class.java) { dns.lookup(host) }
        assertEquals(TransportFault.DnsChanged, failure.fault)
        assertEquals(1, retried)
    }
}
