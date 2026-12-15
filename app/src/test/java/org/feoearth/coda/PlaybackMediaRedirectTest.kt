package org.feoearth.coda

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.UnknownHostException

class PlaybackMediaRedirectTest {

    @Test fun crossOriginRedirectReauthorizesAndKeepsOnlySafeMediaHeaders() {
        val context = PlaybackDataSourceContext("resource-1")
        val initial = Request.Builder()
            .url("https://source.example/audio.flac?sig=secret-one")
            .header("Authorization", "Bearer secret")
            .header("Cookie", "session=secret")
            .header("Referer", "https://source.example/private")
            .header("Range", "bytes=0-")
            .header("User-Agent", "Coda Android")
            .header("Accept", "audio/*")
            .header(PLAYBACK_DATA_SOURCE_CONTEXT_HEADER, encodePlaybackDataSourceContext(context))
            .build()
        val requests = mutableListOf<Request>()
        val authorizedHosts = mutableListOf<String>()
        val dnsHosts = mutableListOf<String>()
        val hopRecords = mutableListOf<String>()

        val finalResponse = followSafePlaybackRedirects(
            initial = initial,
            context = context,
            execute = { request ->
                requests += request
                if (requests.size == 1) response(request, 302, "https://cdn.example/audio.flac?sig=secret-two")
                else response(request, 206)
            },
            authorize = { actual, uri ->
                assertSame(context, actual)
                authorizedHosts += uri.host
            },
            reportHop = { _, uri, status, range ->
                hopRecords += "$status:${uri.host}:$range"
            },
            resolvePublicHost = { host ->
                dnsHosts += host
                listOf(InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8)))
            },
        )
        finalResponse.close()

        assertEquals(2, requests.size)
        assertEquals(listOf("source.example", "cdn.example"), dnsHosts)
        assertEquals(dnsHosts, authorizedHosts)
        assertEquals(listOf("302:source.example:bytes=0-", "206:cdn.example:bytes=0-"), hopRecords)
        assertEquals("sig=secret-two", requests[1].url.encodedQuery)
        assertFalse("diagnostics must not include query signatures", hopRecords.joinToString().contains("secret"))
        assertNull("private context must not reach the network", requests[0].header(PLAYBACK_DATA_SOURCE_CONTEXT_HEADER))
        assertNull(requests[1].header(PLAYBACK_DATA_SOURCE_CONTEXT_HEADER))
        assertEquals("bytes=0-", requests[1].header("Range"))
        assertEquals("Coda Android", requests[1].header("User-Agent"))
        assertEquals("audio/*", requests[1].header("Accept"))
        assertNull("authorization must not cross origins", requests[1].header("Authorization"))
        assertNull("cookies must not cross origins", requests[1].header("Cookie"))
        assertNull("referer must not cross origins", requests[1].header("Referer"))
    }

    @Test fun redirectToHttpIsRejectedBeforeTheTargetRequest() {
        val requests = mutableListOf<Request>()
        val error = assertThrows(IOException::class.java) {
            followSafePlaybackRedirects(
                initial = Request.Builder().url("https://source.example/audio").build(),
                context = null,
                execute = { request ->
                    requests += request
                    response(request, 302, "http://cdn.example/audio")
                },
                authorize = { _, _ -> },
                resolvePublicHost = { listOf(InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))) },
            )
        }
        assertTrue(error.message.orEmpty().contains("HTTPS"))
        assertEquals("only the initial request may be sent", 1, requests.size)
    }

    @Test fun customRedirectToHttpChecksTheBoundSourceOnEveryHop() {
        val context = PlaybackDataSourceContext("resource", SourceRequestScope(SourceResumeKind.Playback, "song", "id"))
        val sent = mutableListOf<Request>()
        var allowed = false
        fun play() = followSafePlaybackRedirects(
            initial = Request.Builder().url("https://media.example/song").header("Cookie", "private").build(),
            context = context,
            execute = { request ->
                sent += request
                if (request.url.isHttps) response(request, 307, "http://cdn.example/song") else response(request, 206)
            },
            authorize = { actual, uri ->
                assertEquals("id", actual.requestScope?.sourceId)
                if (uri.scheme == "http" && !allowed) throw SourceHttpBlocked(lxOrigin(uri))
            },
            resolvePublicHost = { listOf(InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))) },
        )
        assertThrows(SourceHttpBlocked::class.java) { play() }
        assertEquals(1, sent.size)
        allowed = true
        play().use { assertEquals(206, it.code) }
        assertEquals("http", sent.last().url.scheme)
        assertSame(SecureMediaOrigin, sent.last().tag(SecureMediaOrigin::class.java))
        assertNull(sent.last().header("Cookie"))
        allowed = false
        assertThrows(SourceHttpBlocked::class.java) { play() }
        assertEquals(1, sent.count { !it.url.isHttps })
    }

    @Test fun privateDnsAnswerIsRejectedBeforeAnyHttpRequest() {
        var executed = false
        assertThrows(UnknownHostException::class.java) {
            followSafePlaybackRedirects(
                initial = Request.Builder().url("https://source.example/audio").build(),
                context = null,
                execute = { request ->
                    executed = true
                    response(request, 200)
                },
                authorize = { _, _ -> },
                resolvePublicHost = { listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))) },
            )
        }
        assertFalse(executed)
    }

    @Test fun authorizationIsCheckedAgainBeforeFollowingTheNextHop() {
        var executions = 0
        val authorized = mutableListOf<String>()
        assertThrows(IOException::class.java) {
            followSafePlaybackRedirects(
                initial = Request.Builder().url("https://source.example/audio").build(),
                context = PlaybackDataSourceContext("resource-2"),
                execute = { request ->
                    executions++
                    response(request, 302, "https://cdn.example/audio")
                },
                authorize = { _, uri ->
                    authorized += uri.host
                    if (uri.host == "cdn.example") throw IOException("authorization revoked")
                },
                resolvePublicHost = { listOf(InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))) },
            )
        }
        assertEquals(listOf("source.example", "cdn.example"), authorized)
        assertEquals("the unapproved target must not be requested", 1, executions)
    }

    @Test fun redirectCountIsBoundedAndCancellationIsCheckedBeforeNetworkIo() {
        var requests = 0
        assertThrows(IOException::class.java) {
            followSafePlaybackRedirects(
                initial = Request.Builder().url("https://source.example/audio").build(),
                context = null,
                execute = { request ->
                    requests++
                    response(request, 302, "https://${if (requests == 1) "cdn" else "source"}.example/audio")
                },
                authorize = { _, _ -> },
                resolvePublicHost = { listOf(InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))) },
                maxRedirects = 1,
            )
        }
        assertEquals(2, requests)

        var executedAfterCancel = false
        assertThrows(InterruptedIOException::class.java) {
            followSafePlaybackRedirects(
                initial = Request.Builder().url("https://source.example/audio").build(),
                context = null,
                execute = { request ->
                    executedAfterCancel = true
                    response(request, 200)
                },
                authorize = { _, _ -> },
                resolvePublicHost = { listOf(InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))) },
                isCancelled = { true },
            )
        }
        assertFalse(executedAfterCancel)
    }

    private fun response(request: Request, status: Int, location: String? = null): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(status)
            .message(if (status in 300..399) "Redirect" else "OK")
            .apply { location?.let { header("Location", it) } }
            .body(ByteArray(0).toResponseBody("application/octet-stream".toMediaType()))
            .build()
}
