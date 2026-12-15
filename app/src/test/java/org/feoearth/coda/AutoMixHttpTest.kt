// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import okhttp3.OkHttpClient
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Loopback stands in for the CDN only. Keep the real Media3 range requests, resolver,
 * transfer listeners, cache, clocks, and both players. No licensed audio in the repo. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ClockedPcmTrack::class, MixWaveExtractor::class])
@androidx.annotation.OptIn(UnstableApi::class)
class AutoMixHttpTest {
    @Test fun coldRecordingsFixedWithoutOnlineAnalysis() = recordings(false)
    @Test fun coldRecordingsFullBeatNet() = recordings(true)

    @Test fun coldRecordingsAtDefaultConfidenceUseFallback() = recordings(true, defaultOptions = true)

    @Test fun bothDecksChangeTempoAndTheIncomingReturnsToUnity() = recordings(true, matchTempo = true)

    private fun recordings(smart: Boolean, defaultOptions: Boolean = false, matchTempo: Boolean = false) {
        val dir = System.getenv("CODA_MIX_RECORDINGS")
        assumeTrue(dir != null)
        val waves = listOf("1111", "2222").associateWith { id ->
            File(dir, if (matchTempo && id == "2222") "tempo.wav" else "$id.wav").readBytes().also { require(it.size == 44 + 48 * 176400) }
        }
        RecordingServer(waves).use { server ->
            MixStreamFixture.play(false, recordings = server, smart = smart,
                defaultOptions = defaultOptions, matchTempo = matchTempo)
            check(server.requests.sorted() == listOf("1111:0", "2222:0")) { server.requests }
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal class RecordingServer(val waves: Map<String, ByteArray>) : AutoCloseable {
    private val socket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    private val workers = Executors.newCachedThreadPool()
    val requests = CopyOnWriteArrayList<String>()
    val upstream: DataSource.Factory = OkHttpDataSource.Factory(OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build())
    fun uri(id: String) = android.net.Uri.parse("http://127.0.0.1:${socket.localPort}/$id")

    init {
        workers.execute {
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (_: java.net.SocketException) { break }
                workers.execute {
                    client.use {
                        it.soTimeout = 10000
                        val reader = it.getInputStream().bufferedReader()
                        val lines = generateSequence(reader::readLine).takeWhile(String::isNotEmpty).toList()
                        val id = lines.first().split(" ")[1].removePrefix("/")
                        val audio = waves.getValue(id)
                        val range = lines.find { line -> line.startsWith("Range: bytes=", true) }
                        val offset = range?.substringAfter('=')?.substringBefore('-')?.toInt() ?: 0
                        requests.add("$id:$offset")
                        val response = if (range == null) "200 OK" else
                            "206 Partial Content\r\nContent-Range: bytes $offset-${audio.lastIndex}/${audio.size}"
                        val out = it.getOutputStream()
                        out.write(("HTTP/1.1 $response\r\nAccept-Ranges: bytes\r\nContent-Type: audio/wav\r\n" +
                            "Content-Length: ${audio.size - offset}\r\nConnection: close\r\n\r\n").toByteArray())
                        out.write(audio, offset, audio.size - offset)
                    }
                }
            }
        }
    }

    override fun close() {
        socket.close()
        workers.shutdownNow()
    }
}
