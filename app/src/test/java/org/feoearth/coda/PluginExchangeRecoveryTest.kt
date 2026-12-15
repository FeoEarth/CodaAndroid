// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.io.EOFException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

class PluginExchangeRecoveryTest {
    private val attempts = AtomicInteger()
    private val base = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false)
        .dns(object : Dns {
            override fun lookup(hostname: String) = if (hostname == "fallback.invalid") {
                listOf(InetAddress.getByName("127.0.0.2"), InetAddress.getByName("127.0.0.1"))
            } else listOf(InetAddress.getByName("127.0.0.1"))
        }).build()
    private val http = PluginHttp(PluginCookies({ JSONArray() }, {}, { true }), { it.toHttpUrl() }, {}) { _, _, check ->
        base.newBuilder().addNetworkInterceptor {
            check()
            attempts.incrementAndGet()
            it.proceed(it.request())
        }.build()
    }

    private fun Socket.request(): String {
        soTimeout = 3000
        val input = getInputStream().bufferedReader()
        val method = input.readLine().substringBefore(' ')
        var length = 0
        while (true) {
            val line = input.readLine()
            if (line.isEmpty()) break
            if (line.startsWith("Content-Length:")) length = line.substringAfter(':').trim().toInt()
        }
        repeat(length) { assertNotEquals(-1, input.read()) }
        return method
    }

    private fun Socket.reply(status: Int = 200, headers: String = "", size: Int = 0) {
        getOutputStream().write("HTTP/1.1 $status Response\r\nContent-Length: $size\r\n$headers\r\n".toByteArray())
    }

    private fun serve(script: ServerSocket.() -> Unit, run: (Request) -> Unit) {
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 4000
            val worker = FutureTask { server.script() }
            Thread(worker).start()
            run(Request.Builder().url("http://127.0.0.1:${server.localPort}/").build())
            worker.get(5, TimeUnit.SECONDS)
        }
    }

    // Read one TLS record locally, then close before any application data.
    private fun Socket.clientHello(): String {
        soTimeout = 3000
        val input = DataInputStream(getInputStream())
        assertEquals(22, input.readUnsignedByte())
        input.readUnsignedShort()
        val hello = ByteArray(input.readUnsignedShort())
        input.readFully(hello)
        assertEquals(1, hello.first().toInt())
        return hello.toString(Charsets.ISO_8859_1)
    }

    @Test fun handshakeEofCanChangeAlpnOnceBeforePostWithoutChangingSni() {
        val host = "api.example.org"
        val hellos = mutableListOf<String>()
        serve({
            repeat(2) { accept().use { hellos += it.clientHello() } }
        }) { request ->
            val target = request.url.newBuilder().scheme("https").host(host).build()
            val post = request.newBuilder().url(target).post("x".toRequestBody()).build()
            val trace = PluginRequestTrace("demo", "test")
            val failure = assertThrows(PluginFailure::class.java) {
                http.execute(post, null, false, "manual", 3000, trace = trace)
            }
            assertEquals(TransportFault.HandshakeClosed, failure.transport)
            assertEquals(TransportFault.HandshakeClosed, trace.finish().replay)
            assertEquals(0, attempts.get())
        }
        assertTrue(hellos.first().contains("\u0002h2\u0008http/1.1"))
        assertFalse(hellos.last().contains("\u0002h2\u0008http/1.1"))
        assertTrue(hellos.all { it.contains(host) && it.contains("\u0008http/1.1") })
    }

    @Test fun explicitTlsAlertAndSignerEofNeverTriggerCompatibilityAttempt() {
        serve({
            accept().use {
                it.clientHello()
                it.getOutputStream().write(byteArrayOf(21, 3, 3, 0, 2, 2, 40)) // fatal handshake_failure
            }
            accept().use { it.clientHello() }
        }) { request ->
            val target = request.url.newBuilder().scheme("https").host("api.example.org").build()
            val get = request.newBuilder().url(target).build()
            for (service in listOf(null, ServiceSpec("sign", "demo", "test", target, target))) {
                val trace = PluginRequestTrace("demo", "test")
                val failure = assertThrows(PluginFailure::class.java) {
                    http.execute(get, null, false, "manual", 3000, service, trace)
                }
                assertEquals(if (service == null) TransportFault.TlsNegotiation else TransportFault.HandshakeClosed,
                    failure.transport)
                assertNull(trace.finish().replay)
            }
            assertEquals(0, attempts.get())
        }
    }

    @Test fun brokenPooledSocketRecoversOnceWithinTheSameCall() {
        serve({
            accept().use {
                assertEquals("GET", it.request())
                it.reply()
                assertEquals("GET", it.request()) // This exchange reused the first connection.
            }
            accept().use {
                assertEquals("GET", it.request())
                it.reply()
            }
        }) { request ->
            http.execute(request, null, false, "manual", 3000)
            val trace = PluginRequestTrace("demo", "test")
            val result = http.execute(request, null, false, "manual", 3000, trace = trace)
            assertEquals(200, result.getInt("status"))
            assertEquals(3, attempts.get())
            assertNull(trace.finish().exception)
        }
    }

    @Test fun twoIdleSocketsCannotConsumeTheOnlyReplayAndHealthyPoolSurvives() {
        serve({
            accept().use { first ->
                first.request()
                first.reply(size = 1)
                first.getOutputStream().write(65)
                accept().use { spare ->
                    spare.request()
                    spare.reply()
                    assertEquals("GET", first.request())
                    first.close()
                    accept().use { fresh ->
                        assertEquals("GET", fresh.request())
                        fresh.reply()
                    }
                    // The healthy idle connection was neither replayed on nor evicted.
                    assertEquals("GET", spare.request())
                    spare.reply()
                }
            }
        }) { request ->
            base.newCall(request).execute().use { first ->
                base.newCall(request).execute().close()
                assertEquals("A", first.body!!.string())
            }
            val trace = PluginRequestTrace("demo", "test")
            assertEquals(200, http.execute(request, null, false, "manual", 3000, trace = trace).getInt("status"))
            val event = trace.finish()
            assertEquals(TransportFault.Closed, event.replay)
            val row = PluginLogFields.create(null, PluginStage.Transfer, PluginOutcome.OK, network = event)
            assertEquals("直连 IPv4 隔离新建 使用 http/1.1", PluginLogFields.read(row.json()).route)
            assertEquals(200, http.execute(request, null, false, "manual", 3000).getInt("status"))
            assertEquals(3, attempts.get())
        }
    }

    @Test fun compatibilityBackoffOnlyAfterBothProxyHandshakesClose() {
        val request = Request.Builder().url("https://backoff.invalid:8443/secret").build()
        val target = InetSocketAddress(InetAddress.getByName("198.18.1.2"), 8443)
        val gate = HandshakeBackoff()
        var trace = PluginRequestTrace("demo", "test")
        fun closed(client: OkHttpClient, recovery: PluginExchangeRecovery): Boolean {
            val call = client.newCall(request)
            trace.target(request.url)
            trace.protocols = client.protocols
            trace.routeSelected(target, true, true)
            trace.secureConnectStart(call)
            return recovery.reconnect(call, client, EOFException())
        }
        fun recovery() = PluginExchangeRecovery(true, System.nanoTime() + TimeUnit.SECONDS.toNanos(3), trace, {}, gate)
        val first = recovery()
        assertTrue(closed(base, first))
        val compatibility = base.newBuilder().apply { first.install(this, 0) }.build()
        assertNotSame(base.connectionPool, compatibility.connectionPool)
        assertEquals(listOf(Protocol.HTTP_1_1), compatibility.protocols)
        assertFalse(compatibility.retryOnConnectionFailure)
        assertSame(base.hostnameVerifier, compatibility.hostnameVerifier)
        assertSame(base.sslSocketFactory, compatibility.sslSocketFactory)
        assertEquals(base.certificatePinner, compatibility.certificatePinner)
        assertSame(base.dns, compatibility.dns)
        assertSame(base.proxy, compatibility.proxy)
        assertFalse(closed(compatibility, first))
        trace = PluginRequestTrace("demo", "test")
        assertFalse(closed(base, recovery()))
        val event = trace.finish(EOFException())
        assertNull(event.replay)
        val log = PluginLogFields.create(null, PluginStage.Transfer, PluginOutcome.Failed, network = event)
        assertEquals("可信代理 Fake-IP IPv4 新建 配置 h2+http/1.1 协商退避", PluginLogFields.read(log.json()).route)
        assertFalse(log.json().toString().contains("secret"))
    }

    @Test fun backoffIsScopedBoundedAndExpiresWithoutBlockingNormalTls() {
        var now = 0L
        val gate = HandshakeBackoff { now }
        val route = HandshakeBackoff.Route("example.org", 443, 7, TransportPath.FakeProxy)
        gate.failed(route)
        assertTrue(gate.active(route))
        assertFalse(gate.active(route.copy(host = "other.example.org")))
        assertFalse(gate.active(route.copy(revision = 8)))
        assertFalse(gate.active(route.copy(path = TransportPath.Proxy)))
        assertFalse(gate.active(route.copy(port = 8443)))
        now += TimeUnit.SECONDS.toNanos(30)
        assertFalse(gate.active(route))
        gate.failed(route)
        gate.clear(route)
        assertFalse(gate.active(route))
        gate.failed(route)
        repeat(64) { gate.failed(route.copy(port = 1000 + it)) }
        assertFalse(gate.active(route))
    }

    @Test fun repeatedProxyFailuresBackOffOnlyTheCompatibilityProbeAndForgetOldFailures() {
        var seconds = 0L
        val gate = HandshakeBackoff { TimeUnit.SECONDS.toNanos(seconds) }
        val route = HandshakeBackoff.Route("example.org", 443, 7, TransportPath.FakeProxy)
        for (interval in listOf(30L, 60L, 120L, 120L)) {
            gate.failed(route)
            seconds += interval - 1
            gate.failed(route) // An overlapping operation cannot extend an existing holdoff.
            assertTrue(gate.active(route))
            seconds++
            assertFalse(gate.active(route))
        }
        seconds += 300
        gate.failed(route)
        seconds += 30
        assertFalse(gate.active(route))
        gate.failed(route)
        assertTrue(gate.active(route))
        gate.clear(route)
        gate.failed(route)
        seconds += 30
        assertFalse(gate.active(route))
    }

    @Test fun rawHandshakeEofKeepsItsPhaseWithoutAHealthLog() {
        val client = PluginHttp(PluginCookies({ JSONArray() }, {}, { true }), { it.toHttpUrl() }, {}) { _, _, _ ->
            base.newBuilder().addInterceptor { chain ->
                attempts.incrementAndGet()
                requireNotNull(PluginRouting.requestTrace()).secureConnectStart(chain.call())
                throw EOFException()
            }.build()
        }
        val request = Request.Builder().url("https://example.org/").build()
        val error = assertThrows(PluginFailure::class.java) {
            client.execute(request, null, false, "manual", 3000)
        }
        assertEquals(TransportFault.HandshakeClosed, error.transport)
        assertEquals(2, attempts.get())
    }

    @Test fun nestedTlsErrorsCannotBeTreatedAsCleanEof() {
        val call = base.newCall(Request.Builder().url("https://example.org/").build())
        val trace = PluginRequestTrace("demo", "test")
        trace.secureConnectStart(call)
        val recovery = PluginExchangeRecovery(true, System.nanoTime() + TimeUnit.SECONDS.toNanos(3), trace, {})
        val cause = EOFException().apply { addSuppressed(SSLPeerUnverifiedException("private")) }
        val error = SSLHandshakeException("private").apply { initCause(cause) }
        assertFalse(recovery.reconnect(call, base, error))
        assertNull(trace.finish(error).replay)
    }

    @Test fun replayThatReturnsHeadersButTruncatesBodyRemainsAFailure() {
        serve({
            accept().use { it.request() }
            accept().use {
                it.request()
                it.reply(size = 5)
            }
        }) { request ->
            val trace = PluginRequestTrace("demo", "test")
            val error = assertThrows(PluginFailure::class.java) {
                http.execute(request, null, false, "manual", 3000, trace = trace)
            }
            val event = trace.finish(error)
            assertEquals(TransportFault.Closed, event.replay)
            assertEquals(200, event.status)
            assertEquals("读取响应", event.stage)
            assertNotNull(event.exception)
            assertNotNull(event.diagnosis)
            assertEquals(2, attempts.get())
        }
    }

    @Test fun repeatedEofStopsAtTwoAndPreservesTheOriginalDiagnosis() {
        serve({ repeat(2) { accept().use { assertEquals("HEAD", it.request()) } } }) { request ->
            val trace = PluginRequestTrace("demo", "test")
            val error = assertThrows(PluginFailure::class.java) {
                http.execute(request.newBuilder().head().build(), null, false, "manual", 3000, trace = trace)
            }
            assertEquals("network", error.code)
            assertEquals(TransportFault.Closed, trace.diagnosis?.fault)
            assertEquals(2, attempts.get())
        }
    }

    @Test fun writesExtraBodiesAndSignerNeverReplay() {
        serve({ repeat(3) { accept().use { it.request() } } }) { request ->
            val spec = ServiceSpec("sign", "demo", "test", request.url, request.url)
            val body = "x".toRequestBody()
            val post = request.newBuilder().post(body).build()
            for (i in 0..2) {
                val error = assertThrows(PluginFailure::class.java) {
                    http.execute(if (i == 0) post else request, body.takeIf { i == 1 }, false, "manual", 3000,
                        service = spec.takeIf { i == 2 })
                }
                assertEquals("network", error.code)
                assertEquals(i + 1, attempts.get())
            }
        }
    }

    @Test fun alternateAddressBeforeSendDoesNotReplayTheWrite() {
        serve({
            accept().use {
                assertEquals("POST", it.request())
                it.reply()
            }
        }) { request ->
            val target = request.url.newBuilder().host("fallback.invalid").build()
            val post = request.newBuilder().url(target).post("x".toRequestBody()).build()
            assertEquals(200, http.execute(post, null, false, "manual", 3000).getInt("status"))
            assertEquals(1, attempts.get())
        }
    }

    @Test fun deadlineExpiryDoesNotReplayWhenThePeerStaysSilent() {
        serve({
            accept().use {
                it.request()
                assertEquals(-1, it.getInputStream().read())
            }
        }) { request ->
            val failure = assertThrows(PluginFailure::class.java) {
                http.execute(request, null, false, "manual", 500)
            }
            assertEquals("timeout", failure.code)
            assertEquals(1, attempts.get())
        }
    }

    @Test fun cancellationWinsOverAnEofAndNeverReplays() {
        serve({
            accept().use {
                it.request()
                http.cancel()
            }
        }) { request ->
            val failure = assertThrows(PluginFailure::class.java) {
                http.execute(request, null, false, "manual", 3000)
            }
            assertEquals("cancelled", failure.code)
            assertEquals(1, attempts.get())
        }
    }

    @Test fun neitherHttpStatusNorTruncatedBodyCanTriggerReplay() {
        serve({
            accept().use { socket ->
                for (status in listOf(408, 503)) {
                    socket.request()
                    socket.reply(status, "Retry-After: 0\r\n")
                }
                socket.request()
                socket.reply(size = 3)
            }
        }) { request ->
            for (status in listOf(408, 503)) {
                val result = http.execute(request, null, false, "manual", 3000)
                assertEquals(status, result.getInt("status"))
                assertEquals("0", result.getJSONObject("headers").getString("retry-after"))
            }
            assertThrows(PluginFailure::class.java) { http.execute(request, null, false, "manual", 3000) }
            assertEquals(3, attempts.get())
        }
    }
}
