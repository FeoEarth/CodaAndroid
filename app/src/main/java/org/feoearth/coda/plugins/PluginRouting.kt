// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.OkHttpClient
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import javax.net.SocketFactory

internal class PluginDnsBlocked(val synthetic: Boolean, val reason: String =
    if (synthetic) "Fake-IP 需要当前 VPN 接管或可信系统代理" else "DNS 未返回可访问的公网地址"
) : UnknownHostException(reason)
internal enum class PluginTunnelKind { Selection, Unsupported, Resolution, Connect, Timeout, Closed, InvalidResponse, Rejected }

internal class PluginTunnelFailure(
    val kind: PluginTunnelKind, val status: Int? = null, cause: Throwable? = null,
) : IOException("系统代理无法建立公网隧道", cause)

/**
 * Keep the Android network and VPN selected by the OS. OkHttp's default HTTP
 * proxy mode resolves the proxy *instead* of the origin, which cannot enforce
 * the plugin's destination policy. Resolve the origin first, tunnel only the
 * checked literal. Only a trusted Fake-IP tunnel may delegate DNS for HTTPS.
 */
internal object PluginRouting {
    // OkHttp 4 synchronous calls and HttpCore connect on the calling thread.
    // Neither the shared factory nor pooled sockets retain a request observer.
    private class Observer(val route: (InetSocketAddress, Boolean, Boolean) -> Unit, val trace: PluginRequestTrace?)
    private val routeObserver = ThreadLocal<Observer>()
    fun requestTrace() = routeObserver.get()?.trace

    fun <T> withRouteObserver(observer: (InetSocketAddress, Boolean, Boolean) -> Unit,
                              trace: PluginRequestTrace? = null, block: () -> T): T {
        val previous = routeObserver.get()
        routeObserver.set(Observer(observer, trace))
        return try {
            block()
        } finally {
            if (previous == null) routeObserver.remove() else routeObserver.set(previous)
        }
    }

    val dns = AndroidSourceNetworks.routes.dns(secure = true)
    val publicDns = AndroidSourceNetworks.routes.dns(secure = false)

    /** Route policy must run for each new origin. OkHttp otherwise allows
     * cross-host HTTP/2 coalescing when two domains have a matching certificate. */
    fun secure(builder: OkHttpClient.Builder): OkHttpClient.Builder = builder
        .dns(dns).proxy(Proxy.NO_PROXY).socketFactory(sockets)
        .hostnameVerifier { host, session -> SharedHttp.verifier.verify(host, session) }

    val sockets = object : SocketFactory() {
        override fun createSocket(): Socket = RoutedSocket("https")
        override fun createSocket(host: String, port: Int): Socket = unsupported()
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = unsupported()
        override fun createSocket(address: InetAddress, port: Int): Socket = unsupported()
        override fun createSocket(address: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = unsupported()
        private fun unsupported(): Nothing = throw IOException("插件连接需要已校验的目标")
    }

    fun addresses(host: String, resolved: List<InetAddress>): List<InetAddress> {
        val public = resolved.distinct().filter(SourceAddresses::publicAddress)
        if (public.isEmpty()) throw PluginDnsBlocked(resolved.any(SourceAddresses::synthetic))
        // Don't spend the whole call budget walking an unreachable family.
        val (first, second) = public.partition { it.address.size == public.first().address.size }
        return buildList {
            for (i in 0 until maxOf(first.size, second.size)) {
                first.getOrNull(i)?.let { add(InetAddress.getByAddress(host, it.address)) }
                second.getOrNull(i)?.let { add(InetAddress.getByAddress(host, it.address)) }
            }
        }
    }

    /** Never infer a proxy from a script-provided header, URL or system property in JS. */
    internal class RoutedSocket(
        private val scheme: String,
        private val selector: ProxySelector? = null,
        private val routes: SourceRoutes = AndroidSourceNetworks.routes,
        private val localTarget: InetSocketAddress? = null,
    ) : Socket(Proxy.NO_PROXY) {
        override fun connect(endpoint: SocketAddress, timeout: Int) {
            val target = endpoint as? InetSocketAddress ?: throw PluginDnsBlocked(false)
            val address = target.address ?: throw PluginDnsBlocked(false)
            val synthetic = SourceAddresses.synthetic(address)
            val local = localTarget != null && localTarget == target && NetworkSettings.current.local &&
                SourceAddresses.lan(address)
            if (!synthetic && !local && !SourceAddresses.publicAddress(address)) throw PluginDnsBlocked(false)
            if (!synthetic) routes.watchPublic(this, scheme == "http", local)
            val origin = URI(scheme, null, target.hostString, target.port, "/", null, null)
            val proxy = if (NetworkSettings.current.direct) Proxy.NO_PROXY else try {
                val system = selector ?: ProxySelector.getDefault()
                if (system == null) routes.withoutSelector()
                else system.select(origin)?.firstOrNull() ?: throw PluginTunnelFailure(PluginTunnelKind.Selection)
            } catch (e: RuntimeException) {
                throw PluginTunnelFailure(PluginTunnelKind.Selection, cause = e)
            }
            routeObserver.get()?.route?.invoke(target, proxy.type() != Proxy.Type.DIRECT, routes.status.value.link?.vpn == true)
            if (synthetic) routes.bind(this, scheme, target, proxy)
            if (proxy.type() == Proxy.Type.DIRECT) {
                super.connect(target, timeout)
                return
            }
            if (proxy.type() != Proxy.Type.HTTP) throw PluginTunnelFailure(PluginTunnelKind.Unsupported)
            val configured = proxy.address() as? InetSocketAddress ?: throw PluginTunnelFailure(PluginTunnelKind.Unsupported)
            val upstream = if (configured.isUnresolved) InetSocketAddress(configured.hostString, configured.port) else configured
            if (upstream.isUnresolved) throw PluginTunnelFailure(PluginTunnelKind.Resolution)
            val limit = if (timeout == 0) 10000 else timeout
            val previous = soTimeout
            try {
                super.connect(upstream, limit)
                soTimeout = limit
                val host = if (synthetic) target.hostString else requireNotNull(address.hostAddress)
                tunnel(this, host, target.port)
            } catch (e: IOException) {
                runCatching { close() }
                if (e is PluginTunnelFailure) throw e
                val kind = if (e is SocketTimeoutException) PluginTunnelKind.Timeout else PluginTunnelKind.Connect
                throw PluginTunnelFailure(kind, cause = e)
            } finally {
                if (!isClosed) soTimeout = previous
            }
        }
    }

    private fun tunnel(socket: Socket, host: String, port: Int) {
        val peer = if (':' in host) "[$host]:$port" else "$host:$port"
        // No API headers, cookies, client tokens, request path or query in the CONNECT.
        socket.getOutputStream().apply {
            write("CONNECT $peer HTTP/1.1\r\nHost: $peer\r\n\r\n".toByteArray(Charsets.US_ASCII))
            flush()
        }
        val input = socket.getInputStream()
        var bytes = 0
        fun line(): String {
            val value = StringBuilder()
            while (++bytes <= 16384) {
                val c = input.read()
                if (c == -1) throw PluginTunnelFailure(PluginTunnelKind.Closed)
                if (c == 10) return value.toString().removeSuffix("\r")
                value.append(c.toChar())
            }
            throw PluginTunnelFailure(PluginTunnelKind.InvalidResponse)
        }
        val response = line().split(' ', limit = 3)
        val status = response.getOrNull(1)?.takeIf { it.length == 3 }?.toIntOrNull()
        if (response.first() !in setOf("HTTP/1.0", "HTTP/1.1") || status == null || status !in 100..599)
            throw PluginTunnelFailure(PluginTunnelKind.InvalidResponse)
        if (status != 200) throw PluginTunnelFailure(PluginTunnelKind.Rejected, status)
        while (line().isNotEmpty()) { /* stop exactly before TLS bytes */ }
    }
}
