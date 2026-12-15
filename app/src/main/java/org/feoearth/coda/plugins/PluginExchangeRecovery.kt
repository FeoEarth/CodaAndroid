// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import java.io.EOFException
import java.io.IOException
import java.net.ProtocolException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException

/** Skip only the redundant compatibility negotiation, never the normal TLS handshake.
 * No URL path, credentials, socket or request is retained. */
internal class HandshakeBackoff(private val now: () -> Long = System::nanoTime) {
    data class Route(val host: String, val port: Int, val revision: Long, val path: TransportPath)
    private data class Failure(val at: Long, val delay: Long)
    private val failures = LinkedHashMap<Route, Failure>()
    private val forgetAfter = TimeUnit.MINUTES.toNanos(5)

    @Synchronized fun failed(route: Route) {
        val time = now()
        val prior = failures[route]?.takeIf { time - it.at in 0 until forgetAfter }
        // Simultaneous failures count once. Only a subsequent failed compatibility
        // probe increases the holdoff (30s, 60s, 120s), never an ordinary TLS EOF.
        if (prior != null && time - prior.at < prior.delay) return
        val delay = if (prior == null) TimeUnit.SECONDS.toNanos(30)
            else minOf(prior.delay * 2, TimeUnit.SECONDS.toNanos(120))
        failures.remove(route)
        failures[route] = Failure(time, delay)
        if (failures.size > 64) failures.remove(failures.keys.first())
    }

    @Synchronized fun active(route: Route): Boolean {
        val failure = failures[route] ?: return false
        val age = now() - failure.at
        if (age !in 0 until forgetAfter) failures.remove(route)
        return age in 0 until failure.delay
    }

    @Synchronized fun clear(route: Route) { failures.remove(route) }
}

private val sharedBackoff = HandshakeBackoff()

/** One replay budget for an entire plugin operation, including its redirects. */
internal class PluginExchangeRecovery(
    private var available: Boolean,
    private val deadline: Long,
    private val trace: PluginRequestTrace,
    private val check: () -> Unit,
    private val handshakeBackoff: HandshakeBackoff = sharedBackoff,
) {
    var enteredNetwork = false
        private set
    private var http11Only = false
    private var compatibilityRoute: HandshakeBackoff.Route? = null
    private var isolatedHop: Int? = null
    private var stale: IOException? = null

    private fun route(call: Call): HandshakeBackoff.Route? {
        val revision = trace.routeRevision ?: return null
        val path = trace.path ?: return null
        if (path != TransportPath.FakeProxy && path != TransportPath.VpnProxy && path != TransportPath.Proxy) return null
        val url = call.request().url
        return HandshakeBackoff.Route(url.host, url.port, revision, path)
    }

    // Two idle HTTP/1.1 connections can expire together. Re-enter the existing
    // authorization loop with the same deadline but without borrowing another one.
    fun isolate(call: Call, error: IOException): Boolean {
        if (error !== stale || call.isCanceled() || System.nanoTime() >= deadline) return false
        stale = null
        return true
    }

    // A TLS connection attempt has no HTTP semantics. Never enter this path
    // after the request (including a previous redirect hop) could have been sent.
    // OkHttp can attach earlier/other route failures as suppressed exceptions.
    // Require actual EOF evidence throughout, never provider message matching.
    fun reconnect(call: Call, transport: OkHttpClient, error: IOException): Boolean {
        if (enteredNetwork || !trace.handshaking || trace.status != null ||
            call.isCanceled() || System.nanoTime() >= deadline ||
            Protocol.HTTP_1_1 !in transport.protocols) return false
        fun closed(t: Throwable): Boolean {
            val eof = when (t) {
                is EOFException -> t
                is SSLHandshakeException -> t.cause as? EOFException ?: return false
                else -> return false
            }
            if (eof.cause != null || eof !== t && eof.suppressed.isNotEmpty()) return false
            return diagnoseTransport(t, handshaking = true).fault == TransportFault.HandshakeClosed
        }
        if (!closed(error) || !error.suppressed.all { closed(it) && it.suppressed.isEmpty() }) return false
        check()
        val route = route(call)
        if (http11Only) {
            if (route != null && compatibilityRoute == route) handshakeBackoff.failed(route)
            return false
        }
        if (Protocol.HTTP_2 !in transport.protocols) return false
        if (route != null && handshakeBackoff.active(route)) {
            trace.handshakeBackoff()
            return false
        }
        compatibilityRoute = route
        available = false
        http11Only = true
        trace.retry(TransportFault.HandshakeClosed)
        return true
    }

    // OkHttp may try other routes before reaching a network interceptor. From
    // here on, ProtocolException prevents its internal recovery from replaying
    // a write or competing with our one deliberate replay.
    private class SentFailure(val original: IOException) : ProtocolException() {
        init { initCause(original) }
    }

    fun install(builder: OkHttpClient.Builder, hop: Int) {
        var sent = false
        builder.eventListener(trace)
        val compatibility = http11Only && hop == 0
        // A pooled HTTP/1.1 connection would skip negotiation and could spend the
        // compatibility attempt on a stale socket. Keep the original TLS and routing policy.
        if (isolatedHop == hop || compatibility) {
            trace.isolatedReplay()
            builder.connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        }
        if (compatibility) builder.protocols(listOf(Protocol.HTTP_1_1)).retryOnConnectionFailure(false)
        // Include the policy interceptor so an authorization error cannot
        // trigger a second connection via OkHttp's built-in recovery.
        builder.networkInterceptors().add(0, Interceptor { chain ->
            if (sent) throw ProtocolException("禁止重复发送插件请求")
            sent = true
            enteredNetwork = true
            // A reused connection says nothing about the current ability to establish TLS.
            if (chain.request().url.isHttps) route(chain.call())?.let(handshakeBackoff::clear)
            try {
                chain.proceed(chain.request())
            } catch (failure: IOException) {
                throw SentFailure(failure)
            }
        })
        // HttpCore short circuits before this interceptor. Only a stale pooled
        // HTTP/1.1 exchange leaves the Call to get a fresh connection.
        fun exchange(chain: Interceptor.Chain): Response {
            while (true) {
                try {
                    return chain.proceed(chain.request())
                } catch (wrapped: SentFailure) {
                    val error = wrapped.original
                    if (!available || trace.status != null || chain.call().isCanceled() ||
                        System.nanoTime() >= deadline || error is PluginFailure || error is ProtocolException ||
                        error is javax.net.ssl.SSLException) throw error
                    val fault = diagnoseTransport(error).fault
                    when (fault) {
                        TransportFault.Closed, TransportFault.Reset, TransportFault.Http2Closed, TransportFault.RefusedStream -> Unit
                        else -> throw error
                    }
                    check()
                    available = false
                    sent = false
                    trace.retry(fault)
                    if (trace.reusedHttp11) {
                        isolatedHop = hop
                        stale = error
                        throw error
                    }
                }
            }
        }
        builder.addInterceptor(::exchange)
    }
}
