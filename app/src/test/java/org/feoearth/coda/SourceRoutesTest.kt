// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.Dns
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class SourceRoutesTest {
    private val host = "interface.music.163.com"
    private val fake = InetAddress.getByName("198.18.1.34")
    private val real = InetAddress.getByName("8.8.8.8")
    private val local = InetAddress.getByName("10.1.2.3")
    private val endpoint = InetSocketAddress(InetAddress.getLoopbackAddress(), 7531)
    private var system = listOf(fake)
    private val link = Link()
    private var active: Link? = link
    private val routes = SourceRoutes({ active }, object : Dns {
        override fun lookup(hostname: String) = system
    }).apply { refresh() }
    private val dns = routes.dns(true)
    private val plain = routes.dns(false)

    private inner class Link : SourceLink {
        override var id = SourceLinkId(1, true, null, false)
        var answers = listOf(fake)
        var covered = true
        var binds = 0
        var lookups = 0
        var duringBind = {}
        override fun resolve(host: String) = answers.also { lookups++ }
        override fun routes(address: InetAddress) = covered && address == fake
        override fun bind(socket: Socket) { binds++; duringBind() }
    }

    @Test fun realAnswersWinAndStaleFakeIpCanRecoverOnTheSameNetwork() {
        system = listOf(real, fake)
        assertEquals(listOf(real), dns.lookup(host))
        assertEquals(0, link.lookups)
        system = listOf(fake)
        link.id = SourceLinkId(2, false, null, false)
        link.answers = listOf(real)
        assertEquals(listOf(real), dns.lookup(host))
        assertEquals(listOf(real), plain.lookup(host))
        assertEquals(0, link.binds)
        active = null
        assertThrows(PluginDnsBlocked::class.java) { dns.lookup(host) }
    }

    @Test fun directModeDoesNotBypassVpnAndSystemDnsDisablesStaleAnswerRecovery() {
        val original = NetworkSettings.current
        try {
            link.id = SourceLinkId(1, true, endpoint, true)
            routes.refresh()
            NetworkSettings.update(original.copy(direct = true))
            val target = InetSocketAddress(dns.lookup(host).single(), 8443)
            Socket().use { socket ->
                assertThrows(PluginDnsBlocked::class.java) {
                    routes.bind(socket, "https", target, Proxy(Proxy.Type.HTTP, endpoint))
                }
                routes.bind(socket, "https", target, Proxy.NO_PROXY)
                assertEquals(1, link.binds)
            }
            link.covered = false
            assertThrows(PluginDnsBlocked::class.java) { dns.lookup(host) }
            link.answers = listOf(real)
            assertEquals(listOf(real), dns.lookup(host))
            NetworkSettings.update(original.copy(direct = true, systemDns = true))
            val before = link.lookups
            assertThrows(PluginDnsBlocked::class.java) { dns.lookup(host) }
            assertEquals(before, link.lookups)
            NetworkSettings.update(original.copy(fakeIp = false))
            assertThrows(PluginDnsBlocked::class.java) { dns.lookup(host) }
            system = listOf(real)
            assertEquals(listOf(real), dns.lookup(host))
        } finally {
            NetworkSettings.update(original)
        }
    }

    @Test fun onlyTheActiveVpnCanBindTheNamesConfirmedHttpsRoute() {
        val target = InetSocketAddress(dns.lookup(host).single(), 443)
        assertEquals(host, target.hostString)
        Socket().use { socket ->
            routes.bind(socket, "https", target, Proxy.NO_PROXY)
            assertEquals(1, link.binds)
            assertFalse(socket.isClosed)
            link.covered = false
            routes.refresh()
            assertTrue(socket.isClosed)
        }
        assertThrows(PluginDnsBlocked::class.java) { dns.lookup(host) }
        link.covered = true
        link.duringBind = { active = null }
        Socket().use { socket ->
            assertThrows(PluginDnsBlocked::class.java) { routes.bind(socket, "https", target, Proxy.NO_PROXY) }
        }
    }

    @Test fun fakeLiteralPrivateRebindingAndCleartextNeverReachTheTunnel() {
        val target = InetSocketAddress(dns.lookup(host).single(), 443)
        assertThrows(PluginDnsBlocked::class.java) { plain.lookup(host) }
        assertThrows(PluginFailure::class.java) { pluginMediaUrl("https://198.18.1.34/a", exact = setOf("198.18.1.34")) }
        assertFalse(AudioTransfer.isSafeRedirectTarget(URI("https://198.19.0.5/audio"), true))
        for (bad in listOf("localhost", "198.18.1.34", "corp.local", "metadata.google.internal", "bad\r\nhost.com"))
            assertThrows(PluginDnsBlocked::class.java) { dns.lookup(bad) }
        Socket().use { socket ->
            assertThrows(PluginDnsBlocked::class.java) { routes.bind(socket, "http", target, Proxy.NO_PROXY) }
            routes.bind(socket, "https", InetSocketAddress(target.address, 9443), Proxy.NO_PROXY)
            for (unsafe in listOf(InetSocketAddress(fake, 443)))
                assertThrows(PluginDnsBlocked::class.java) { routes.bind(socket, "https", unsafe, Proxy.NO_PROXY) }
            link.answers = listOf(fake, local)
            assertThrows(PluginDnsBlocked::class.java) { dns.lookup(host) }
            assertThrows(PluginDnsBlocked::class.java) { routes.bind(socket, "https", target, Proxy.NO_PROXY) }
            link.answers = listOf(InetAddress.getByName("198.18.2.1"))
            assertThrows(PluginDnsBlocked::class.java) { routes.bind(socket, "https", target, Proxy.NO_PROXY) }
        }
        assertEquals(1, link.binds)
    }

    @Test fun enteringVpnRetiresExistingPooledConnections() {
        link.id = SourceLinkId(21, false, null, false)
        routes.refresh()
        Socket().use { socket ->
            routes.watchPublic(socket)
            routes.refresh()
            assertFalse(socket.isClosed)
            link.id = SourceLinkId(22, true, null, false)
            routes.refresh()
            assertTrue(socket.isClosed)
        }
    }

    @Test fun missingSelectorCannotBypassStaticOrAutomaticProxy() {
        assertEquals(Proxy.NO_PROXY, routes.withoutSelector())
        link.id = link.id.copy(proxy = endpoint)
        assertThrows(PluginTunnelFailure::class.java) { routes.withoutSelector() }
        link.id = link.id.copy(proxy = null, config = SourceLinkConfig(emptyList(), "", -1, emptyList(), "https://example.org/"))
        assertThrows(PluginTunnelFailure::class.java) { routes.withoutSelector() }
    }

    @Test fun sameNetworkProxyEditsRetireBothPoolsAndRevokeTrust() {
        val config = SourceLinkConfig(listOf(real), "127.0.0.1", endpoint.port, emptyList(), null)
        link.id = SourceLinkId(21, false, endpoint, false, config)
        routes.refresh()
        assertTrue(routes.trust(link.id, true))
        val target = InetSocketAddress(dns.lookup(host).single(), 443)
        Socket().use { delegated ->
            routes.bind(delegated, "https", target, Proxy(Proxy.Type.HTTP, endpoint))
            Socket().use { pooled ->
                routes.watchPublic(pooled)
                routes.refresh()
                assertFalse(delegated.isClosed)
                assertFalse(pooled.isClosed)
                val old = link.id
                link.id = old.copy(config = SourceLinkConfig(listOf(real), "127.0.0.1", endpoint.port, listOf(host), null))
                routes.refresh()
                assertTrue(delegated.isClosed)
                assertTrue(pooled.isClosed)
                assertFalse(routes.status.value.approved)
                assertFalse(routes.trust(old, true))
                assertThrows(PluginDnsBlocked::class.java) { dns.lookup(host) }
            }
        }
    }

    @Test fun proxyTrustFollowsTheActiveNetworkAndNeverGrantsDirectAccess() {
        link.id = SourceLinkId(10, false, endpoint, false)
        routes.refresh()
        assertThrows(PluginDnsBlocked::class.java) { dns.lookup(host) }
        assertTrue(routes.trust(link.id, true))
        val target = InetSocketAddress(dns.lookup(host).single(), 443)
        val proxy = Proxy(Proxy.Type.HTTP, endpoint)
        Socket().use { socket ->
            val wrongProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(endpoint.address, endpoint.port + 1))
            for (refused in listOf(Proxy.NO_PROXY, wrongProxy, Proxy(Proxy.Type.SOCKS, endpoint)))
                assertThrows(java.io.IOException::class.java) { routes.bind(socket, "https", target, refused) }
            routes.bind(socket, "https", target, proxy)
            assertFalse(socket.isClosed)
            assertTrue(routes.trust(link.id, false))
            assertTrue(socket.isClosed)
        }
        assertTrue(routes.trust(link.id, true))
        val previous = link.id
        link.id = previous.copy(handle = 11)
        assertThrows(PluginDnsBlocked::class.java) { dns.lookup(host) }
        routes.refresh()
        assertFalse(routes.trust(previous, true))
        assertFalse(routes.status.value.approved)
    }

    @Test fun vpnProxyGetsOnlyTheTlsAuthorityAndNoDirectRetryOnRejection() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            server.soTimeout = 4000
            val upstream = server.localSocketAddress as InetSocketAddress
            link.id = SourceLinkId(11, true, upstream, true)
            link.covered = false
            routes.refresh()
            val incoming = FutureTask {
                server.accept().use { socket ->
                    socket.soTimeout = 4000
                    val lines = socket.getInputStream().bufferedReader().lineSequence().takeWhile { it.isNotEmpty() }.toList()
                    socket.getOutputStream().write("HTTP/1.1 407 Unauthorized\r\n\r\n".toByteArray())
                    lines
                }
            }
            Thread(incoming).start()
            var selections = 0
            val selector = object : ProxySelector() {
                override fun select(uri: URI) = listOf(Proxy(Proxy.Type.HTTP, upstream)).also { selections++ }
                override fun connectFailed(uri: URI, sa: SocketAddress, ioe: java.io.IOException) = Unit
            }
            PluginRouting.RoutedSocket("https", selector, routes).use { socket ->
                val target = InetSocketAddress(dns.lookup(host).single(), 443)
                val observed = mutableListOf<Triple<InetSocketAddress, Boolean, Boolean>>()
                val failure = assertThrows(PluginTunnelFailure::class.java) {
                    PluginRouting.withRouteObserver({ selected, proxy, vpn ->
                        observed.add(Triple(selected, proxy, vpn))
                    }) { socket.connect(target, 4000) }
                }
                assertEquals(listOf(Triple(target, true, true)), observed)
                assertEquals(1, selections)
                assertEquals(PluginTunnelKind.Rejected, failure.kind)
                assertEquals(407, failure.status)
            }
            assertEquals(listOf("CONNECT $host:443 HTTP/1.1", "Host: $host:443"), incoming.get(4, TimeUnit.SECONDS))
        }
    }
}
