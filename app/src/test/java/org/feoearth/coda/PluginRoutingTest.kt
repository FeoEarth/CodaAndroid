// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class PluginRoutingTest {
    @Test fun dualStackIsInterleavedAndSyntheticOrPrivateAnswersCannotBeDialed() {
        val host = "public.example.org"
        fun resolve(vararg ips: String) = PluginRouting.addresses(host, ips.map { InetAddress.getByName(it) })
        val addresses = resolve("192.168.1.2", "2606:4700:4700::1111", "2606:4700:4700::1001",
            "8.8.8.8", "198.18.1.2", "8.8.8.8")
        assertEquals(listOf(16, 4, 16), addresses.map { it.address.size })
        assertTrue(addresses.all { it.hostName == host })
        assertTrue(assertThrows(PluginDnsBlocked::class.java) { resolve("198.19.1.2") }.synthetic)
        assertFalse(assertThrows(PluginDnsBlocked::class.java) { resolve("fd00::1", "127.0.0.1") }.synthetic)
        for (ip in listOf("64:ff9b::a00:1", "64:ff9b::67ec:4b53", "64:ff9b::c612:1", "2002:7f00:1::"))
            assertThrows(PluginDnsBlocked::class.java) { resolve(ip) }
        assertEquals(1, resolve("64:ff9b::808:808").size)
    }

    @Test fun proxyReceivesOnlyCheckedLiteralAnd407NeverFallsBackToDirect() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
            listener.soTimeout = 3000
            val tunnel = FutureTask {
                listener.accept().use { socket ->
                    socket.soTimeout = 3000
                    val head = socket.getInputStream().bufferedReader().lineSequence().takeWhile { it.isNotEmpty() }.toList()
                    socket.getOutputStream().write("HTTP/1.1 407 Proxy Authentication Required\r\n\r\n".toByteArray())
                    head
                }
            }
            Thread(tunnel).start()
            val selector = object : ProxySelector() {
                override fun select(uri: URI): List<Proxy> {
                    assertEquals("https://api.example.org:443/", uri.toString())
                    return listOf(Proxy(Proxy.Type.HTTP, listener.localSocketAddress))
                }
                override fun connectFailed(uri: URI, sa: SocketAddress, ioe: java.io.IOException) = Unit
            }
            val address = PluginRouting.addresses("api.example.org", listOf(InetAddress.getByName("8.8.8.8"))).single()
            PluginRouting.RoutedSocket("https", selector).use { socket ->
                val failure = assertThrows(PluginTunnelFailure::class.java) {
                    socket.connect(InetSocketAddress(address, 443), 3000)
                }
                assertEquals(407, failure.status)
            }
            assertEquals(listOf("CONNECT 8.8.8.8:443 HTTP/1.1", "Host: 8.8.8.8:443"), tunnel.get(3, TimeUnit.SECONDS))
        }
    }

    private fun selector(select: () -> List<Proxy>) = object : ProxySelector() {
        override fun select(uri: URI) = select()
        override fun connectFailed(uri: URI, sa: SocketAddress, ioe: java.io.IOException) = Unit
    }

    private val target = InetSocketAddress(InetAddress.getByName("8.8.8.8"), 443)

    @Test fun selectionFailuresAndUnsupportedRoutesNeverFallBackToDirect() {
        val missing = selector { emptyList() }
        val broken = selector { throw IllegalStateException("private") }
        for (source in listOf(missing, broken)) {
            PluginRouting.RoutedSocket("https", source).use { socket ->
                val failure = assertThrows(PluginTunnelFailure::class.java) { socket.connect(target, 100) }
                assertEquals(PluginTunnelKind.Selection, failure.kind)
                assertFalse(failure.message.orEmpty().contains("private"))
            }
        }
        val unsupported = selector {
            listOf(Proxy(Proxy.Type.SOCKS, InetSocketAddress(InetAddress.getLoopbackAddress(), 8080)), Proxy.NO_PROXY)
        }
        var observed = 0
        fun attempt() = PluginRouting.RoutedSocket("https", unsupported).use { socket ->
            val failure = assertThrows(PluginTunnelFailure::class.java) { socket.connect(target, 100) }
            assertEquals(PluginTunnelKind.Unsupported, failure.kind)
        }
        PluginRouting.withRouteObserver({ _, _, _ -> observed++ }) {
            assertThrows(IllegalStateException::class.java) {
                PluginRouting.withRouteObserver({ _, _, _ -> fail() }) { error("abort") }
            }
            attempt()
        }
        attempt()
        assertEquals(1, observed)
    }

    @Test fun tunnelTimeoutEofAndMalformedReplyAreDistinct() {
        fun failure(reply: String?): PluginTunnelFailure {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                server.soTimeout = 3000
                val source = selector { listOf(Proxy(Proxy.Type.HTTP, server.localSocketAddress)) }
                val exchange = FutureTask {
                    server.accept().use { socket ->
                        socket.soTimeout = 3000
                        val reader = socket.getInputStream().bufferedReader()
                        while (!reader.readLine().isNullOrEmpty()) { /* consume CONNECT */ }
                        if (reply != null) socket.getOutputStream().write(reply.toByteArray())
                        else assertEquals(-1, reader.read())
                    }
                }
                Thread(exchange).start()
                val failure = PluginRouting.RoutedSocket("https", source).use { socket ->
                    assertThrows(PluginTunnelFailure::class.java) { socket.connect(target, if (reply == null) 300 else 3000) }
                }
                exchange.get(4, TimeUnit.SECONDS)
                return failure
            }
        }
        val timeout = failure(null)
        assertEquals(PluginTunnelKind.Timeout, timeout.kind)
        assertTrue(timeout.cause is SocketTimeoutException)
        assertEquals(PluginTunnelKind.Closed, failure("HTTP/1.1 200 OK\r\n").kind)
        val invalid = failure("BAD 407 reason\r\n\r\n")
        assertEquals(PluginTunnelKind.InvalidResponse, invalid.kind)
        assertNull(invalid.status)
    }

    @Test fun tracesDropUrlAndCauseMessagesAndRecoveryIsPerMember() {
        val health = PluginHealth()
        val trace = PluginRequestTrace("demo", "search@1.searchSongs")
        trace.target("https://example.org/secret?opaque=secret".toHttpUrl())
        trace.status = 200
        trace.stage = "读取响应"
        trace.failed(SocketTimeoutException("secret"))
        val failure = PluginFailure("timeout", "secret", "secret")
        health.record(trace.finish(failure))
        val event = health.state.value.events.single()
        assertEquals("example.org", event.host)
        assertEquals(200, event.status)
        assertEquals("SocketTimeoutException", event.exception)
        assertTrue(health.state.value.problems.isEmpty())
        assertThrows(PluginFailure::class.java) {
            health.invoke("demo", "search@1", "searchSongs") { throw failure }
        }
        health.invoke("demo", "auth@1", "validate") { "valid" }
        assertEquals(1, health.state.value.problems.size)
        assertEquals("验证有效", health.state.value.accounts["demo"])
        assertFalse(health.state.value.toString().contains("secret"))
        health.invoke("demo", "search@1", "searchSongs") { 1 }
        assertTrue(health.state.value.problems.isEmpty())
        assertThrows(PluginFailure::class.java) {
            health.invoke("demo", "search@1", "searchSongs") { throw PluginFailure("cancelled", "secret") }
        }
        assertTrue(health.state.value.problems.isEmpty())
    }
}
