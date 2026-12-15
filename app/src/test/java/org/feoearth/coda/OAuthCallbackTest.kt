// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger

class OAuthCallbackTest {
    private val local = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val origin = "https://auth.example.org/authorize".toHttpUrl()
    private fun login(redirect: String) = origin.newBuilder().addQueryParameter("redirect_uri", redirect)
        .addQueryParameter("response_type", "code").addQueryParameter("state", "secret+state")
    private fun callback(redirect: String, prefix: String = redirect) =
        WebSessionCallback(login(redirect).build(), listOf(prefix))

    @Test fun bindsExactExternalEndpointAndConsumesOnce() {
        for (endpoint in listOf("https://app.example.org:8443/oauth", "coda://signin/callback",
                "org.example.application:/callback", "http://[::1]:5588/login", "http://localhost:5588/login")) {
            val session = callback(endpoint, "$endpoint?")
            assertEquals(URI(endpoint), session.externalTarget)
            val suffix = "?state=secret%2Bstate&code=A%3D%2Bb"
            assertFalse(session.complete("$endpoint/more$suffix"))
            assertFalse(session.complete("$endpoint/../callback$suffix"))
            val rejected = AtomicInteger()
            session.onRejected = { rejected.incrementAndGet() }
            val bad = listOf("?state=wrong&code=X", "?code=X", "$suffix&st%61te=secret%2Bstate",
                "$suffix&access_token=unexpected", "$suffix&error=denied", "$suffix&code=y",
                "$suffix#fragment", "?state=secret%2Bstate&code=%0A", "?state=secret%2Bstate&error=")
            for (query in bad) {
                val failure = assertThrows(PluginFailure::class.java) { session.complete(endpoint + query) }
                assertEquals("refused", failure.code)
                assertFalse(failure.message.orEmpty().contains("secret"))
            }
            assertEquals(bad.size, rejected.get())
            assertTrue(session.complete(endpoint + suffix))
            assertThrows(PluginFailure::class.java) { session.complete(endpoint + suffix) }
        }
    }

    @Test fun qqMayOmitUndeclaredFieldsButCannotChangeThem() {
        val endpoint = "https://y.qq.com/portal/wx_redirect.html"
        val target = "$endpoint?login_type=1&surl=https://y.qq.com/"
        val session = callback(target, endpoint)
        val result = "error=access_denied&state=secret%2Bstate"
        assertFalse(session.complete("$endpoint.evil?$result"))
        assertTrue(callback(target, endpoint).complete("$endpoint?code=one&state=secret%2Bstate"))
        assertThrows(PluginFailure::class.java) { callback(target).complete("$endpoint?$result") }
        assertTrue(callback(target).complete("$target&$result"))
        assertThrows(PluginFailure::class.java) { session.complete("${target.replace("=1", "=2")}&$result") }
        assertTrue(session.complete("$endpoint?$result&surl=https%3A%2F%2Fy.qq.com%2F&login_type=1"))
    }

    @Test fun ordinaryPagesStayEmbeddedAndAmbiguousAuthorizationsFailClosed() {
        val target = "https://auth.example.org/done"
        val ordinary = WebSessionCallback(origin, listOf(target))
        assertNull(ordinary.externalTarget)
        assertFalse(ordinary.declared(target))
        assertNull(WebSessionCallback(origin, emptyList()).externalTarget)
        for (bad in listOf("http://0.0.0.0:5588/login", "http://127.0.0.1:05588/login", "http://localhost/login",
                "http://127.1:5588/login", "http://user@localhost:5588/login", "https://evil.org@auth.example.org/done",
                "$target/../done", "$target#fragment", "$target?state=injected", "file:///callback",
                "intent://callback", "javascript:alert(1)", "myapp:///ambiguous")) {
            assertThrows(IllegalArgumentException::class.java) { callback(bad) }
        }
        for (bad in listOf(login(target).removeAllQueryParameters("state"),
                login(target).addEncodedQueryParameter("st%61te", "other"),
                login(target).addQueryParameter("redirect_uri", target),
                login(target).addQueryParameter("response_type", "token"))) {
            assertThrows(IllegalArgumentException::class.java) { WebSessionCallback(bad.build(), listOf(target)) }
        }
        assertThrows(IllegalArgumentException::class.java) { callback(target, "$target/other") }
    }

    private fun freePort() = ServerSocket(0, 1, local).use { it.localPort }
    private fun send(port: Int, request: String, address: InetAddress = local) = Socket(address, port).use { client ->
        client.soTimeout = 3_000
        client.getOutputStream().write(request.toByteArray())
        client.getInputStream().bufferedReader().readText()
    }

    @Test fun numericLoopbacksPreserveSuccessfulUrlAndDoNotResolveDns() = runBlocking {
        val ipv6 = InetAddress.getByAddress(ByteArray(16).apply { this[15] = 1 })
        for (address in listOfNotNull(local, ipv6.takeIf { java.net.NetworkInterface.getByInetAddress(it) != null })) {
            val port = ServerSocket(0, 1, address).use { it.localPort }
            val host = if (address == local) "127.0.0.1:$port" else "[::1]:$port"
            val listening = CompletableDeferred<Unit>()
            val answer = async {
                listenForCallback(callback("http://$host/login"), 5_000) { listening.complete(Unit) }
            }
            listening.await()
            val path = "/login?code=A%2BB%3D&state=secret%2Bstate"
            val response = send(port, "GET $path HTTP/1.1\r\nHost: $host\r\n\r\n", address)
            assertTrue(response.startsWith("HTTP/1.1 200"))
            assertFalse(response.contains("secret") || response.contains("A%2BB"))
            assertEquals("http://$host$path", answer.await())
        }
    }

    @Test fun listenerSurvivesMalformedConnectionsAndReturnsExactDeclinedUrl() = runBlocking {
        val port = freePort()
        val target = "http://localhost:$port/login"
        val listening = CompletableDeferred<Unit>()
        val answer = async { listenForCallback(callback(target), 10_000) { listening.complete(Unit) } }
        listening.await()
        val path = "/login?error=access_denied&error_description=A%20B%2BC&state=secret%2Bstate"
        val request = "GET $path HTTP/1.1\r\nHost: localhost:$port\r\n\r\n"
        for (invalid in listOf(request.replace("GET", "POST"), request.replace("/login", "/login/"),
                request.replace("localhost", "127.0.0.1"), request.replace("Host:", "Host: evil\r\nHost:"),
                request.replace("Host:", "Transfer-Encoding: chunked\r\nHost:"), request.replace("secret", "other"),
                request.replace("Host:", "X-Long: ${"a".repeat(16_384)}\r\nHost:"))) {
            val response = send(port, invalid)
            assertTrue(response.startsWith("HTTP/1.1 400"))
            assertFalse(response.contains("access_denied"))
        }
        Socket(local, port).use { stalled ->
            stalled.getOutputStream().write("GET ".toByteArray())
            val response = send(port, request)
            assertTrue(response.startsWith("HTTP/1.1 200"))
            assertTrue(response.contains("Cache-Control: no-store"))
            assertTrue(response.contains("Referrer-Policy: no-referrer"))
            assertFalse(response.contains("secret") || response.contains("access_denied") || response.contains("<script"))
        }
        assertEquals("http://localhost:$port$path", answer.await())
        ServerSocket(port, 1, local).close()
    }

    @Test fun portConflictFailsBeforeLaunchAndTimeoutAndCancellationReleaseListener() = runBlocking {
        fun session(port: Int) = callback("http://127.0.0.1:$port/login")
        ServerSocket(0, 1, local).use { occupied ->
            val error = runCatching { listenForCallback(session(occupied.localPort), 2_000) { fail() } }.exceptionOrNull()
            assertEquals("callback-unavailable", (error as PluginFailure).code)
            assertFalse(error.message.orEmpty().contains("secret"))
        }
        val port = freePort()
        val timeout = runCatching { listenForCallback(session(port), 100) {} }.exceptionOrNull()
        assertEquals("timeout", (timeout as PluginFailure).code)
        for (connect in listOf(false, true)) {
            val listening = CompletableDeferred<Unit>()
            val waiting = async { listenForCallback(session(port), 30_000) { listening.complete(Unit) } }
            listening.await()
            (if (connect) Socket(local, port) else null).use {
                withTimeout(2_000) { waiting.cancelAndJoin() }
            }
            ServerSocket(port, 1, local).close()
        }
    }
}
