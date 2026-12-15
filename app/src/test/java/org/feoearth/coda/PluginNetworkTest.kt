// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PluginNetworkTest {
    private val manifest = PluginManifest.parse(JSONObject("""
        {"coda":1,"id":"independent","version":"1.9.0","main":"index.js","name":"Signer","permissions":["net"],
        "hosts":["api.qishui.com","sign.example.org"],"sources":[{"id":"demo","requires":["auth@1"],"name":"D"}],
        "android":{"services":[{"id":"sign","source":"demo","protocol":"sodam@1",
           "route":"http://sign.example.org:8899/sign","target":"https://api.qishui.com/"}]}}
    """))
    private val spec = manifest.services.single()
    private val grant = ServiceBinding(spec, "approved", "https://sign.example/custom/path", PluginSecret("host-only"), true)

    private fun prepare(payload: ByteArray, binding: ServiceBinding = grant,
                        credentials: Map<String, String> = emptyMap(), id: String? = null): Request {
        val record = PluginRecord(manifest, "approved", null, "local", null, true, true,
            mapOf("demo" to SourceMode.Enabled), PluginHub.defaults(manifest), mapOf("sign" to binding),
            selected = id?.let { mapOf("demo" to it) }.orEmpty())
        val access = PluginAccess(record, "demo", id, credentials, PluginData(JSONObject()) {}) { true }
        val options = JSONObject().put("url", spec.route.toString()).put("method", "POST").put("cookies", false)
            .put("redirect", "manual").put("headers", JSONObject().put("Content-Type", "application/json")
                .put("Authorization", "old"))
        return PluginSignerRoute.prepare(access, spec, options, payload)
    }

    private var saved = JSONArray()
    private fun cookies() = PluginCookies({ saved }, { saved = it }, { it == "qq.com" || it.endsWith(".qq.com") })
    private val origin = "https://ssl.ptlogin2.qq.com/login"
    private val requests = mutableListOf<Request>()

    private fun http(reply: (Request) -> Response) = PluginHttp(cookies(), {
        PluginNetworkPolicy.url(it, { host -> host.endsWith(".qq.com") })
    }, {}) { _, _, check ->
        OkHttpClient.Builder().addInterceptor {
            check()
            requests += it.request()
            reply(it.request())
        }.build()
    }

    private fun Request.response(code: Int) = Response.Builder().request(this).protocol(Protocol.HTTP_1_1)
        .message("").code(code).body(byteArrayOf(0, -1, 42).toResponseBody())

    @Test fun denyPrivateNumericAliasesLocalHostsAndUngrantableSigner() {
        val bad = listOf("127.0.0.1", "127.1", "10.0.0.1", "169.254.169.254", "192.168.0.1",
            "100.64.0.1", "[::1]", "[::ffff:192.168.1.10]", "[fc00::1]", "103.236.75.83",
            "localhost", "server.local", "user:pwd@ssl.qq.com", "a.qq.com\\@b.qq.com")
        for (host in bad) assertThrows(Exception::class.java) {
            PluginNetworkPolicy.url("https://$host/", { true }, setOf(host.trim('[', ']')))
        }
        assertThrows(PluginFailure::class.java) { PluginNetworkPolicy.url("https://8.8.8.8", { true }) }
        assertEquals("8.8.8.8", PluginNetworkPolicy.url("https://8.8.8.8", { true }, setOf("8.8.8.8")).host)
        val legacy = PluginGrants(setOf("net"), setOf("a.qq.com"),
            migratePluginAddresses(setOf("a.qq.com"), setOf("a.qq.com"), emptySet()))
        assertThrows(PluginFailure::class.java) { PluginNetworkPolicy.url("http://a.qq.com", { true }) }
        assertThrows(PluginFailure::class.java) {
            PluginNetworkPolicy.url("http://a.qq.com:8080", { true }, grants = legacy)
        }
        assertFalse(PluginNetworkPolicy.url("http://a.qq.com", { true }, grants = legacy).isHttps)
    }

    @Test fun qqRepeatedCookiesBinaryAndHttpErrors() {
        val client = http { req ->
            req.response(403).addHeader("Set-Cookie", "qrsig=x=y; Domain=.ptlogin2.qq.com; Path=/; Secure")
                .addHeader("set-cookie", "login=a; Path=/login; HttpOnly")
                .addHeader("X-Repeat", "a").addHeader("x-repeat", "b").build()
        }
        val result = client.execute(Request.Builder().url(origin).build(), null, true, "manual", 5000)
        assertEquals(403, result.getInt("status"))
        assertEquals("Forbidden", result.getString("statusText"))
        assertArrayEquals(byteArrayOf(0, -1, 42), Base64.getDecoder().decode(result.getString("body")))
        assertEquals("a, b", result.getJSONObject("headers").getString("x-repeat"))
        assertFalse(result.getJSONObject("headers").getString("set-cookie").contains(", login="))
        assertEquals("""["qrsig=x=y","login=a"]""", result.getJSONArray("setCookies").toString())
        saved.put(JSONObject().put("domain", "qq.com").put("name", "broken"))
        val reopened = cookies()
        assertEquals("login=a; qrsig=x=y", reopened.header(origin.toHttpUrl()))
        assertEquals("qrsig=x=y", reopened.header("https://ptlogin2.qq.com".toHttpUrl()))
        assertNull(reopened.header("http://ptlogin2.qq.com".toHttpUrl()))
        assertNull(reopened.header("https://graph.qq.com".toHttpUrl()))
        reopened.call("cookies.remove", JSONArray().put("qrsig").put(".ptlogin2.qq.com"))
        assertEquals("login=a", cookies().header(origin.toHttpUrl()))
    }

    @Test fun cookieOperationsFilterDomainExpireClearAndIsolate() {
        val jar = cookies()
        val cookie = JSONObject().put("name", "id").put("value", "one").put("domain", ".qq.com")
        jar.call("cookies.set", JSONArray().put(cookie))
        val list = jar.call("cookies.list", JSONArray().put("x.qq.com")) as JSONArray
        assertEquals("one", list.getJSONObject(0).getString("value"))
        assertThrows(PluginFailure::class.java) { jar.call("cookies.list", JSONArray().put("evilqq.com")) }
        assertNull(PluginCookies({ JSONArray() }, {}, { true }).header(origin.toHttpUrl()))
        jar.call("cookies.set", JSONArray().put(cookie.put("expires", 10L)))
        assertNull(jar.header(origin.toHttpUrl()))
        jar.receive(origin.toHttpUrl(), listOf("session=a"))
        jar.call("cookies.remove", JSONArray().put(JSONObject.NULL).put(JSONObject.NULL))
        assertEquals(0, saved.length())
    }

    @Test fun redirectReauthorizesAndDropsCredentialsAtOriginChange() {
        val initial = Request.Builder().url(origin).header("Cookie", "explicit=1").header("Authorization", "private")
            .header("X-Token", "private").post("payload".toRequestBody()).build()
        val client = http { req ->
            if (req.url.host == "graph.qq.com") req.response(200).build() else
                req.response(302).header("Location", "https://graph.qq.com/").header("Set-Cookie", "test=1").build()
        }
        val result = client.execute(initial, null, false, "follow", 5000)
        assertTrue(result.getBoolean("redirected"))
        assertEquals(2, requests.size)
        assertEquals("GET", requests.last().method)
        assertEquals(0, requests.last().headers.size)
        assertEquals(0, saved.length())
        val blocked = http { req -> req.response(302).header("Location", "https://other.example").build() }
        assertThrows(PluginFailure::class.java) { blocked.execute(initial, null, false, "follow", 5000) }
        assertEquals(302, blocked.execute(initial, null, false, "manual", 5000).getInt("status"))
        assertThrows(PluginFailure::class.java) { blocked.execute(initial, null, false, "error", 5000) }
        assertEquals(5, requests.size)
    }

    @Test fun crossPortRedirectCannotRecreateStrippedCookiesFromTheJar() {
        cookies().receive(origin.toHttpUrl(), listOf("id=secret; Path=/; Secure"))
        val client = http { req ->
            if (req.url.port == 443) req.response(302).header("Location", "https://ssl.ptlogin2.qq.com:9443/").build()
            else req.response(200).build()
        }
        client.execute(Request.Builder().url(origin).build(), null, true, "follow", 5000)
        assertEquals("id=secret", requests.first().header("Cookie"))
        assertNull(requests.last().header("Cookie"))
    }

    @Test fun redirectsNeverReplayWritesOrSignerAndCancellationIsFinal() {
        val client = http { req -> req.response(307).header("Location", "/retry").build() }
        val request = Request.Builder().url(origin).post("x".toRequestBody()).build()
        assertThrows(PluginFailure::class.java) { client.execute(request, null, false, "follow", 5000) }
        assertThrows(PluginFailure::class.java) { client.execute(request, null, false, "manual", 5000, service = spec) }
        client.cancel()
        assertThrows(PluginFailure::class.java) { client.execute(request, null, false, "manual", 5000) }
        assertEquals(2, requests.size)
    }

    @Test fun cancellingOneInvocationClosesOnlyItsCall() {
        val started = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val client = PluginHttp(cookies(), { it.toHttpUrl() }, {}) { _, _, _ ->
            OkHttpClient.Builder().addInterceptor { chain ->
                if (started.count > 0) {
                    started.countDown()
                    val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
                    while (!chain.call().isCanceled() && System.nanoTime() < until) {
                        try { Thread.sleep(10) } catch (_: InterruptedException) { }
                    }
                    if (chain.call().isCanceled()) stopped.countDown()
                }
                chain.request().response(200).build()
            }.build()
        }
        val request = Request.Builder().url(origin).build()
        val job = CodaHostJob(1) { client.execute(request, null, false, "manual", 5000) }
        val thread = Thread(job.task)
        thread.start()
        assertTrue(started.await(3, TimeUnit.SECONDS))
        job.cancel()
        assertTrue(stopped.await(3, TimeUnit.SECONDS))
        thread.join(3000L)
        assertFalse(thread.isAlive)
        assertEquals(200, client.execute(request, null, false, "manual", 5000).getInt("status"))
    }

    @Test fun getBodyUsesOriginalVerbAndExactBytesOnPinnedSocket() {
        val sent = ByteArrayOutputStream()
        val socket = object : Socket() {
            override fun connect(endpoint: SocketAddress?, timeout: Int) = Unit
            override fun setSoTimeout(timeout: Int) = Unit
            override fun getInputStream() = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".byteInputStream()
            override fun getOutputStream() = sent
        }
        val first = object : Socket() {
            override fun connect(endpoint: SocketAddress?, timeout: Int) {
                assertTrue((endpoint as java.net.InetSocketAddress).address is java.net.Inet6Address)
                throw java.net.ConnectException("IPv6 unreachable")
            }
        }
        val dns = object : Dns {
            override fun lookup(hostname: String) = listOf(
                InetAddress.getByName("2606:4700:4700::1111"), InetAddress.getByName("8.8.8.8"))
        }
        val transport = SourceHttpTransport({ if (first.isClosed) socket else first }, dns,
            grant = { _, url -> AddressGrant.allow(url).copy(credentials = true) }) { _, _ -> }
        val client = OkHttpClient.Builder().addInterceptor {
            transport.pluginHop(it, PluginNetworkPolicy.client, "get-body".toRequestBody())
        }.build()
        client.newCall(Request.Builder().url("http://a.qq.com/path?q=1").build()).execute().close()
        val wire = sent.toString("UTF-8")
        assertTrue(wire.startsWith("GET /path?q=1 HTTP/1.1"))
        assertTrue(wire.contains("Content-Length: 8"))
        assertTrue(wire.endsWith("\r\n\r\nget-body"))
    }

    @Test fun uploadReadsOnlyRequestedSliceAndReportsProgress() {
        val file = PluginFile("abc.mp3", 8L, "audio/mpeg") { "abcdefgh".byteInputStream() }
        val progress = mutableListOf<Pair<Long, Long>>()
        val body = PluginUpload(file, 2, 4, {}) { sent, total -> progress.add(sent to total) }
        assertTrue(body.isOneShot())
        assertEquals(4L, body.contentLength())
        assertEquals("cdef", Buffer().also(body::writeTo).readUtf8())
        assertEquals(4L to 4L, progress.last())
        assertThrows(IllegalArgumentException::class.java) { PluginUpload(file, 7, 2, {}) { _, _ -> } }
    }

    // Generated offline by running the unmodified package against a capture-only coda.net
    // with a fixed clock and synthetic credentials. No plugin bearer token is in the fixtures.
    private fun fixture(name: String) = javaClass.getResourceAsStream("/plugin-network/$name.json")!!.use { it.readBytes() }

    @Test fun canonicalEnvelopeAndAccountSeparation() {
        val anon = fixture("anonymous-search")
        assertFalse(SodaMContract.validate(spec.target, anon, emptyMap()))
        val account = mapOf("userid" to "1", "sessionid" to "fixture", "cookie" to "uid_tt=sample; sessionid=fixture")
        for (file in listOf("account-search", "create-playlist")) {
            val payload = fixture(file)
            assertTrue(SodaMContract.validate(spec.target, payload, account))
            assertThrows(PluginFailure::class.java) { SodaMContract.validate(spec.target, payload, emptyMap()) }
            assertThrows(PluginFailure::class.java) { SodaMContract.validate(spec.target, payload, account + ("sessionid" to "other")) }
        }
        for (bad in listOf("api.qishui.com" to "other.example", "search/track" to "me/playlist", "GET" to "POST",
            "app_name=" to "cookie=", "User-Agent" to "Authorization", "count=20" to "count=20&cookie=1")) {
            val text = anon.decodeToString().replace(bad.first, bad.second)
            assertThrows(PluginFailure::class.java) { SodaMContract.validate(spec.target, text.toByteArray(), account) }
        }
    }

    @Test fun qishuiRequiresExplicitGrantBoundToCredentialOwner() {
        val payload = fixture("account-search")
        val credentials = mapOf("userid" to "1", "sessionid" to "fixture", "cookie" to "sessionid=fixture; uid_tt=sample")
        prepare(payload, grant.copy(accounts = setOf("1")), credentials, "1")
        assertThrows(PluginFailure::class.java) { prepare(payload, grant, credentials, "1") }
        assertThrows(PluginFailure::class.java) { prepare(payload, grant.copy(accounts = setOf("2")), credentials, "2") }
        assertThrows(PluginFailure::class.java) { prepare(payload, grant.copy(accounts = setOf("2")), credentials, "1") }
    }

    @Test fun signerResponseOnlyExposesSignedFields() {
        val payload = """{"headers":{"X-Helios":"one","X-Medusa":"two","Authorization":"echo"},"ms_token":"three","trace":"echo"}"""
        val client = http { req ->
            req.response(200).header("X-Debug", "echo").header("Set-Cookie", "ignored=echo")
                .body(payload.toByteArray().toResponseBody()).build()
        }
        val result = client.execute(Request.Builder().url(origin).build(), null, false, "manual", 5000, spec)
        assertFalse(result.toString().contains("echo"))
        assertEquals(spec.route.toString(), result.getString("url"))
        val body = JSONObject(Base64.getDecoder().decode(result.getString("body")).decodeToString())
        assertEquals(3, body.length())
        assertEquals("one", body.getString("x-helios"))
        assertEquals("two", body.getString("x-medusa"))
        assertEquals("three", body.getString("ms_token"))
        assertEquals(0, saved.length())
    }

    @Test fun failuresDifferentiateNetworkTimeoutAndSignerStatusWithoutDetails() {
        val request = Request.Builder().url(origin).build()
        val expected = mapOf(401 to "signer-token-required", 403 to "signer-forbidden", 302 to "signer-protocol",
            429 to "rate-limited", 503 to "signer-unavailable", 200 to "signer-protocol")
        val trace = PluginRequestTrace("test", "search@1.searchSongs").apply { serviceId = spec.id }
        val rejection = assertThrows(PluginFailure::class.java) {
            http { req -> req.response(401).build() }.execute(prepare(fixture("anonymous-search")),
                null, false, "manual", 5000, spec, trace)
        }
        assertEquals("signer-token-rejected", rejection.code)
        val log = PluginLogFields.create(manifest, PluginStage.Transfer, PluginOutcome.Failed, network = trace.finish(rejection))
        assertEquals("signer-token-rejected", PluginLogFields.read(log.json()).code)
        assertFalse(log.summary().contains("host-only"))
        for ((status, code) in expected) {
            val client = http { req -> req.response(status).build() }
            val error = assertThrows(PluginFailure::class.java) { client.execute(request, null, false, "manual", 5000, spec) }
            assertEquals(code, error.code)
        }
        for ((failure, code) in listOf(java.net.SocketTimeoutException("sensitive") to "timeout",
            java.net.UnknownHostException("sensitive") to "network")) {
            val client = http { throw failure }
            val error = assertThrows(PluginFailure::class.java) { client.execute(request, null, false, "manual", 5000) }
            assertEquals(code, error.code)
            assertFalse(error.message.orEmpty().contains("sensitive"))
        }
    }

    @Test fun qishuiEndpointIsCompleteAndOnlyReceivesNewToken() {
        val payload = fixture("anonymous-search")
        val request = prepare(payload)
        assertEquals(grant.endpoint, request.url.toString())
        assertEquals("POST", request.method)
        assertEquals("Bearer host-only", request.header("Authorization"))
        assertNull(request.header("Cookie"))
        assertArrayEquals(payload, Buffer().also(request.body!!::writeTo).readByteArray())
        assertNull(prepare(payload, grant.copy(token = null)).header("Authorization"))
        for (bad in listOf("http://sign.example", "https://127.0.0.1", "https://103.236.75.83/sign",
            "https://user:pw@sign.example", "https://sign.example/sign?token=test")) {
            assertThrows(PluginFailure::class.java) { prepare(payload, grant.copy(endpoint = bad)) }
        }
    }
}
