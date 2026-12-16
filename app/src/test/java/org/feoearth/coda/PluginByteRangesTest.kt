// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class PluginByteRangesTest {
    private val file = ByteArray(930_013) { ((it * 31) xor (it shr 11)).toByte() }
    private val ranges = PluginByteRanges(file.size.toLong())
    private val spec = DataSpec.Builder().setUri("https://media.example.org/track").build()
    private val requests = mutableListOf<IntRange>()
    private var granted = true
    private var status = 206
    private var tag = "\"one\""
    private var shift = 0
    private var truncate = false

    private fun reply(request: Request): Response {
        val raw = request.header("Range")
        val match = Regex("bytes=(\\d+)-(\\d+)").matchEntire(raw.orEmpty())
        val interval = match?.let { it.groupValues[1].toInt()..it.groupValues[2].toInt() }
        val code = if (interval == null) 403 else status
        if (interval != null) requests.add(interval)
        val bytes = if (interval != null && code == 206)
            file.copyOfRange(interval.first, interval.last + if (truncate) 0 else 1) else ByteArray(0)
        return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
            .header("ETag", tag).body(bytes.toResponseBody()).apply {
                if (interval != null) header("Content-Range", "bytes ${interval.first + shift}-${interval.last}/${file.size}")
            }.build().also { ranges.validate(raw, it) }
    }

    private fun upstream() = OkHttpDataSource.Factory(
        OkHttpClient.Builder().addInterceptor { reply(it.request()) }.build(),
    ).createDataSource()

    private val reader = PluginRangeDataSource(upstream(), ranges) {
        if (!granted || it != spec.uri) throw IOException("Permission revoked")
    }

    private fun read(spec: DataSpec): ByteArray = try {
        val expected = reader.open(spec)
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(7919)
        while (true) {
            val n = reader.read(buffer, 0, buffer.size)
            if (n == C.RESULT_END_OF_INPUT) break
            output.write(buffer, 0, n)
        }
        assertEquals(expected, output.size().toLong())
        output.toByteArray()
    } finally { reader.close() }

    @Test fun aProbeAndOpenEndedMedia3RequestAreDifferentOperations() {
        val old = upstream()
        val failure = try {
            assertThrows(HttpDataSource.InvalidResponseCodeException::class.java) { old.open(spec) }
        } finally { old.close() }
        assertEquals(403, failure.responseCode)
        ranges.seed(file.copyOf(ranges.initialBytes))
        assertEquals(file.size.toLong(), reader.open(spec))
        assertEquals(2000, reader.read(ByteArray(2000), 0, 2000))
        assertTrue(requests.isEmpty())
        reader.close()
        ranges.seed(file.copyOf(ranges.initialBytes))
        assertArrayEquals(file, read(spec))
        assertEquals(ranges.initialBytes, requests.first().first)
        assertEquals(file.lastIndex, requests.last().last)
        assertTrue(requests.zipWithNext().all { (a, b) -> a.last + 1 == b.first })
        assertTrue(requests.all { it.last - it.first < 256 * 1024 })
        requests.clear()
        assertArrayEquals(file.copyOfRange(701_232, file.size), read(spec.subrange(701_232)))
        assertArrayEquals(file.copyOfRange(293, 301_702), read(spec.subrange(293, 301_409)))
        assertEquals(701_232, requests.first().first)
        assertEquals(301_701, requests.last().last)
        assertEquals(0, read(spec.subrange(file.size.toLong())).size)
    }

    @Test fun strictWindowsRejectTruncationStatusChangesAndRevocation() {
        shift = 1
        assertThrows(IOException::class.java) { read(spec) }
        shift = 0
        truncate = true
        assertThrows(IOException::class.java) { read(spec) }
        truncate = false
        status = 200
        assertThrows(IOException::class.java) { read(spec) }
        status = 206
        tag = "\"two\""
        assertThrows(IOException::class.java) { read(spec) }
        status = 403
        val failure = assertThrows(HttpDataSource.InvalidResponseCodeException::class.java) { read(spec) }
        assertEquals(403, failure.responseCode)
        requests.clear()
        granted = false
        ranges.seed(file.copyOf(ranges.initialBytes))
        assertThrows(IOException::class.java) { read(spec) }
        assertTrue(requests.isEmpty())
    }
}
