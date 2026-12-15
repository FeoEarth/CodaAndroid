// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.Dns
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.UnknownHostException

class SourceHttpTransportTest {
    private class FixtureSocket : Socket() {
        val output = ByteArrayOutputStream()
        private val input = ("HTTP/1.1 206 Partial Content\r\nContent-Type: audio/mpeg\r\n" +
            "Transfer-Encoding: chunked\r\n\r\n4\r\nsong\r\n0\r\n\r\n").byteInputStream()
        override fun connect(endpoint: SocketAddress?, timeout: Int) = Unit
        override fun getInputStream() = input
        override fun getOutputStream() = output
        override fun setSoTimeout(timeout: Int) = Unit
    }

    private fun dns(vararg addresses: String) = object : Dns {
        override fun lookup(hostname: String) = addresses.map(InetAddress::getByName)
    }

    private val request = Request.Builder().url("http://cdn.example:8080/song?x=1")
        .header("Cookie", "secret").header("Authorization", "secret")
        .header(PLAYBACK_DATA_SOURCE_CONTEXT_HEADER, "secret").header("Range", "bytes=0-")
        .post("data".toRequestBody()).build()

    private val consent = { _: String, url: okhttp3.HttpUrl ->
        AddressGrant.allow(url).copy(credentials = true)
    }

    @Test fun httpFramingUsesThePinnedHostAndDoesNotForwardCredentials() {
        val socket = FixtureSocket()
        val transport = SourceHttpTransport({ socket }, dns("8.8.8.8"), consent) { id, _ -> assertEquals("a", id) }
        val client = OkHttpClient.Builder().addInterceptor(transport.interceptor("a")).build()
        client.newCall(request).execute().use { response ->
            assertEquals(206, response.code)
            assertEquals("song", response.body!!.string())
        }
        val wire = socket.output.toString("UTF-8")
        assertTrue(wire, wire.startsWith("POST /song?x=1 HTTP/1.1"))
        assertTrue(wire.contains("Host: cdn.example:8080"))
        assertTrue(wire.contains("Range: bytes=0-"))
        assertTrue(wire.endsWith("\r\n\r\ndata"))
        assertFalse(wire.contains("secret"))
        assertTrue(socket.isClosed)
    }

    @Test fun revokeStopsAnOpenBodyAndRejectsTheNextCallBeforeDns() {
        val socket = FixtureSocket()
        var allowed = true
        val transport = SourceHttpTransport({ socket }, dns("8.8.8.8"), consent) { _, uri ->
            if (!allowed) throw SourceHttpBlocked(lxOrigin(uri))
        }
        val client = OkHttpClient.Builder().addInterceptor(transport.interceptor("a")).build()
        client.newCall(request).execute().use { response ->
            transport.cancel("b")
            assertFalse(socket.isClosed)
            allowed = false
            transport.cancel("a")
            assertTrue(socket.isClosed)
            assertThrows(SourceHttpBlocked::class.java) { response.body!!.bytes() }
        }
        assertThrows(SourceHttpBlocked::class.java) { client.newCall(request).execute() }
    }

    @Test fun downloadChecksHttpRedirectBeforeSending() {
        val directory = java.nio.file.Files.createTempDirectory("source-transfer").toFile()
        val resource = DownloadResource(java.net.URI("https://origin.example/song"), 4, scriptId = "a")
        val sent = mutableListOf<String>()
        val client = lxMediaClient.newBuilder().addInterceptor { chain ->
            val next = chain.request()
            sent += next.url.host
            okhttp3.Response.Builder().request(next).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(302).message("redirect").header("Location", "http://cdn.example/song")
                .body(ByteArray(0).toResponseBody()).build()
        }.build()
        try {
            val transfer = AudioTransfer(resource, java.io.File(directory, "song.part"),
                authorize = { if (it.scheme == "http") throw SourceHttpBlocked(lxOrigin(it)) }, mediaHttpClient = client)
            assertThrows(SourceHttpBlocked::class.java) {
                kotlinx.coroutines.runBlocking { transfer.downloadDetailed {} }
            }
            assertEquals(listOf("origin.example"), sent)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun cleartextCredentialRejectionPrecedesDnsAndOnlyReportsOrigin() {
        val blocked = mutableListOf<String>()
        val transport = SourceHttpTransport(dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = error("unexpected DNS")
        }, blocked = { id, origin -> blocked += "$id $origin" }) { _, _ -> }
        val client = OkHttpClient.Builder().addInterceptor(transport.interceptor("source")).build()
        assertThrows(CustomSourceAccessDenied::class.java) { client.newCall(request).execute() }
        assertEquals(listOf("source http://cdn.example:8080"), blocked)
    }

    @Test fun mediaAuthorizationIsRecheckedAfterOneDnsLookupAndBeforeSending() {
        var checks = 0
        var lookups = 0
        var revoked = false
        val socket = FixtureSocket()
        val transport = SourceHttpTransport({ socket }, object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                lookups++
                return listOf(InetAddress.getByName("8.8.8.8"))
            }
        }, authorizeMedia = { _, uri, downgrade ->
            checks++
            if (revoked || downgrade) throw SourceHttpBlocked(lxOrigin(uri))
        }) { _, _ -> error("unexpected script authorization") }
        val client = OkHttpClient.Builder().addInterceptor(transport.interceptor("source", media = true)).build()
        val read = request.newBuilder().get().url("http://edge.example.org/file").build()
        client.newCall(read).execute().use { assertEquals("song", it.body!!.string()) }
        assertEquals(1, lookups)
        assertTrue(checks >= 3)
        assertFalse(socket.output.toString("UTF-8").contains("secret"))
        assertThrows(SourceHttpBlocked::class.java) {
            client.newCall(read.newBuilder().afterSecureMedia(true).build()).execute()
        }
        revoked = true
        assertThrows(SourceHttpBlocked::class.java) { client.newCall(read).execute() }
        assertEquals(1, lookups)
    }

    @Test fun mixedPrivateDnsResultsCannotOpenASocket() {
        val socket = FixtureSocket()
        val transport = SourceHttpTransport({ socket }, dns("8.8.8.8", "10.0.0.1"), consent) { _, _ -> }
        val client = OkHttpClient.Builder().addInterceptor(transport.interceptor("a")).build()
        assertThrows(UnknownHostException::class.java) { client.newCall(request).execute() }
        val media = OkHttpClient.Builder().addInterceptor(transport.interceptor("a", media = true)).build()
        assertThrows(UnknownHostException::class.java) { media.newCall(request.newBuilder().get().build()).execute() }
        assertEquals(0, socket.output.size())
    }
}
