// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.media.MediaFormat
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaExtractor
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URI
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import org.robolectric.shadows.util.DataSource as ShadowDataSource

/**
 * The whole-file fallback of an authorized Qishui resource, exercised through the real
 * [QishuiAudioCache.resolve] instead of the layout function alone.
 *
 * A resource whose piecewise read is unavailable — an unmappable layout, a retired session, a
 * server that will not serve a range, a read that fails — must end up as a downloaded, decrypted
 * and verified file, and the bytes of one resource must never be transferred twice.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(UnstableApi::class)
class QishuiPlaybackFallbackTest {
    private val key = ByteArray(16) { (it * 17 + 3).toByte() }
    private lateinit var transport: OkHttpClient
    private val mediaUrl = URI("https://v1.douyinvod.com/hires.m4a")
    private val durationMs = 200_000L
    private val playAuth = playAuthFor(key)

    private val probeRequests = CopyOnWriteArrayList<Request>()
    private val downloadRequests = CopyOnWriteArrayList<Request>()

    private lateinit var cacheDir: File
    private lateinit var cache: QishuiAudioCache

    @Before
    fun setUp() {
        cacheDir = Files.createTempDirectory("qishui-fallback").toFile()
        cache = QishuiAudioCache(cacheDir) { EncryptedAudioAccess("fixture", transport) {} }
        registerExtractorTrack(decryptedPath())
    }

    @After
    fun tearDown() {
        cacheDir.deleteRecursively()
    }

    @Test
    fun aResourceWhoseLayoutCannotBeMappedFallsBackToTheWholeFileDownload() {
        val fixture = encryptedMp4(plainSamples(24), boxBetweenMovieAndMedia = true)
        serve(fixture)
        assertNull("the fixture must not be streamable", QishuiAudio.layout(fixture.header, fixture.file.size.toLong()))

        val resolved = resolve()

        assertEquals("file", resolved.url.scheme)
        assertEquals(1, probeRequests.size)
        assertEquals("the fallback downloads the resource exactly once", 1, downloadRequests.size)
        assertTrue("the fallback must hand out the decrypted file", File(resolved.url).length() > 0L)
    }

    @Test
    fun aPrefetchLookupDoesNotDownloadAResourceWhoseLayoutCannotBeMapped() {
        val fixture = encryptedMp4(plainSamples(24), boxBetweenMovieAndMedia = true)
        serve(fixture)

        val failure = runCatching {
            cache.resolve(stream(), streaming = true, allowWholeFile = false)
        }.exceptionOrNull()

        assertTrue("an unstreamable prefetch is skipped", failure is TrackUnavailable)
        assertTrue("prefetch must not start the whole-file transfer", downloadRequests.isEmpty())
        assertFalse("no incomplete or unbudgeted decrypted file may be published", File(decryptedPath()).exists())
    }

    @Test
    fun aFailedStreamingReadRetiresTheSessionAndTheNextResolutionDownloadsTheWholeFile() {
        val fixture = encryptedMp4(plainSamples(24))
        serve(fixture)
        val streamed = resolve()
        assertEquals(QISHUI_STREAM_SCHEME, streamed.url.scheme)
        assertEquals(0, downloadRequests.size)

        val failure = runCatching { drain(streamed.url, ReadingUpstream { IOException("fixture read failed") }) }
            .exceptionOrNull()
        assertTrue("a broken upstream must fail the read", failure is IOException)

        val resolved = resolve()

        assertEquals("file", resolved.url.scheme)
        assertEquals("a retired session must not be probed again", 1, probeRequests.size)
        assertEquals(1, downloadRequests.size)
    }

    @Test
    fun aServerThatRefusesRangedReadsFallsBackToTheWholeFileDownload() {
        val fixture = encryptedMp4(plainSamples(24))
        serve(fixture)
        val streamed = resolve()
        assertEquals(QISHUI_STREAM_SCHEME, streamed.url.scheme)

        val failure = runCatching {
            drain(streamed.url, ReadingUpstream { IOException("range request refused") })
        }.exceptionOrNull()
        assertTrue("an upstream without range support must fail the read", failure is IOException)

        val resolved = resolve()

        assertEquals("file", resolved.url.scheme)
        assertEquals("a retired session must not be probed again", 1, probeRequests.size)
        assertEquals(1, downloadRequests.size)
    }

    @Test
    fun aCancelledStreamingReadDoesNotRetireTheSession() {
        val fixture = encryptedMp4(plainSamples(24))
        serve(fixture)
        val streamed = resolve()
        assertEquals(QISHUI_STREAM_SCHEME, streamed.url.scheme)

        val failure = runCatching {
            drain(streamed.url, ReadingUpstream { InterruptedIOException("fixture read cancelled") })
        }.exceptionOrNull()
        assertTrue("the fixture must cancel the read", failure is InterruptedIOException)

        val resolved = resolve()

        assertEquals("a cancelled read says nothing about the resource", QISHUI_STREAM_SCHEME, resolved.url.scheme)
        assertEquals("a cancelled read must not cost a whole-file download", 0, downloadRequests.size)
    }

    @Test
    fun aPrefetchDoesNotDownloadWhatPlaybackIsAlreadyStreaming() {
        val fixture = encryptedMp4(plainSamples(24))
        serve(fixture)
        val streamed = resolve()
        val source = QishuiStreamDataSource(RecordingUpstream(fixture.file), cache::streamingSession)
        source.open(streamSpec(streamed.url))
        try {
            assertEquals("playback already transfers these bytes", 0L, cache.warmStreaming(streamUri(streamed.url)))
            assertTrue(downloadRequests.isEmpty())
        } finally {
            source.close()
        }

        val warmed = cache.warmStreaming(streamUri(streamed.url))

        assertTrue("an idle session may still be warmed", warmed > 0L)
        assertEquals(1, downloadRequests.size)
    }

    @Test
    fun streamingWarmupOverItsByteBudgetDoesNotPublishAPartialFile() {
        val fixture = encryptedMp4(plainSamples(24))
        serve(fixture)
        val streamed = resolve()

        val warmed = cache.warmStreaming(streamUri(streamed.url), maxBytes = 32L)

        assertEquals(0L, warmed)
        assertEquals("the server is consulted once, but the over-budget body is rejected before reading", 1, downloadRequests.size)
        assertFalse("a rejected prefetch must not publish partial bytes as a cached audio file", File(decryptedPath()).exists())
    }

    @Test
    fun aResourceAlreadyDownloadingIsNotTransferredTwice() {
        val fixture = encryptedMp4(plainSamples(24))
        serve(fixture)
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        transport = gatedDownloadClient(fixture.file, entered, gate)
        val downloader = thread { runCatching { cache.prepare(stream()) } }
        try {
            assertTrue("the download must start", entered.await(10, TimeUnit.SECONDS))
            assertFalse("a running download owns the resource", cache.streamingAvailable(stream()))
            assertNull(
                "a running download owns the resource",
                cache.prepareStreaming(stream(), fixture.header, fixture.file.size.toLong(), mediaUrl),
            )

            var resolved: OfficialAudio? = null
            val resolver = thread { resolved = runCatching { resolve() }.getOrNull() }
            awaitBlocked(resolver)
            gate.countDown()
            downloader.join(10_000)
            resolver.join(10_000)

            assertNotNull("the resolution must join the running download", resolved)
            assertEquals("file", resolved!!.url.scheme)
            assertEquals("no header request may be paid for a resource being downloaded", 0, probeRequests.size)
            assertEquals("the resource must be transferred exactly once", 1, downloadRequests.size)
        } finally {
            gate.countDown()
            downloader.join(10_000)
        }
        assertTrue("the download is over, so the resource may stream again", cache.streamingAvailable(stream()))
    }

    private fun resolve() = cache.resolve(stream(), streaming = true, allowWholeFile = true)

    private fun stream() = QishuiStream(
        url = mediaUrl, bitrate = 900_000L, playAuth = playAuth, quality = AudioQuality.Lossless,
        durationMs = durationMs, format = "flac", qualityName = "lossless",
    )

    private fun serve(fixture: Fixture) {
        transport = rangedMediaClient(fixture.file)
    }

    private fun rangedMediaClient(bytes: ByteArray): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request()
            if (request.header("Range") == null) return@addInterceptor wholeFileClient(bytes).newCall(request).execute()
            probeRequests += request
            val range = request.header("Range").orEmpty().removePrefix("bytes=")
            val start = range.substringBefore('-').toIntOrNull() ?: 0
            val wanted = range.substringAfter('-').toIntOrNull() ?: (bytes.size - 1)
            val end = minOf(wanted, bytes.size - 1)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(206).message("Partial Content")
                .header("Content-Range", "bytes $start-$end/${bytes.size}")
                .body(bytes.copyOfRange(start, end + 1).toResponseBody("audio/mp4".toMediaType()))
                .build()
        }.build()

    private fun wholeFileClient(bytes: ByteArray): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request()
            downloadRequests += request
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(bytes.toResponseBody("audio/mp4".toMediaType()))
                .build()
        }.build()

    private fun gatedDownloadClient(bytes: ByteArray, entered: CountDownLatch, gate: CountDownLatch): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            downloadRequests += request
            entered.countDown()
            gate.await(10, TimeUnit.SECONDS)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(bytes.toResponseBody("audio/mp4".toMediaType()))
                .build()
        }.build()

    private fun decryptedPath(): String =
        File(File(cacheDir, "qishui-audio"), "$resourceId.m4a").path

    private val resourceId: String get() = Hashing.sha256Hex(
        "fixture".toByteArray() + key
    )

    private fun registerExtractorTrack(path: String) {
        val format = MediaFormat().apply {
            setString(MediaFormat.KEY_MIME, "audio/raw")
            setInteger(MediaFormat.KEY_SAMPLE_RATE, 44_100)
            setInteger(MediaFormat.KEY_CHANNEL_COUNT, 2)
            setInteger("bits-per-sample", 16)
            setLong(MediaFormat.KEY_DURATION, durationMs * 1_000L)
        }
        ShadowMediaExtractor.addTrack(ShadowDataSource.toDataSource(path), format, ByteArray(0))
    }

    private fun streamUri(url: URI): Uri = Uri.parse(url.toASCIIString())

    private fun streamSpec(url: URI): DataSpec = DataSpec.Builder()
        .setUri(streamUri(url))
        .setPosition(0L)
        .setLength(C.LENGTH_UNSET.toLong())
        .build()

    private fun drain(url: URI, upstream: DataSource.Factory) {
        val source = QishuiStreamDataSource(upstream, cache::streamingSession)
        try {
            source.open(streamSpec(url))
            val buffer = ByteArray(64 * 1024)
            while (source.read(buffer, 0, buffer.size) != C.RESULT_END_OF_INPUT) Unit
        } finally {
            source.close()
        }
    }

    private fun awaitBlocked(target: Thread, timeoutMs: Long = 10_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var blockedSince = 0L
        while (System.currentTimeMillis() < deadline) {
            if (target.state == Thread.State.BLOCKED) {
                if (blockedSince == 0L) blockedSince = System.currentTimeMillis()
                else if (System.currentTimeMillis() - blockedSince >= 150L) return
            } else {
                blockedSince = 0L
            }
            Thread.sleep(5)
        }
        fail("the resolution never waited for the download that was already running")
    }

    /** An upstream that fails every network read, so a streaming window cannot be produced. */
    private class ReadingUpstream(private val error: () -> IOException) : DataSource.Factory {
        override fun createDataSource(): DataSource = object : DataSource {
            override fun addTransferListener(transferListener: TransferListener) = Unit
            override fun open(dataSpec: DataSpec): Long = throw error()
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = throw error()
            override fun getUri(): Uri? = null
            override fun getResponseHeaders(): Map<String, List<String>> = emptyMap()
            override fun close() = Unit
        }
    }

    private class Fixture(val file: ByteArray, val header: ByteArray)

    private fun plainSamples(count: Int): List<ByteArray> = List(count) { sample ->
        ByteArray(900 + (sample * 37) % 1_300) { index -> ((sample * 131 + index * 17) and 0xff).toByte() }
    }

    private fun encryptedMp4(samples: List<ByteArray>, boxBetweenMovieAndMedia: Boolean = false): Fixture {
        val entry = box("enca", ByteArray(28).apply {
            this[17] = 2
            this[19] = 16
            this[24] = (44_100 shr 8).toByte()
            this[25] = (44_100 and 0xff).toByte()
        } + box("sinf", box("frma", "sowt".toByteArray(Charsets.US_ASCII)) +
            box("schi", box("tenc", ByteArray(24).apply { this[7] = 8 }))))
        val stsd = box("stsd", u32(0) + u32(1) + entry)
        val sizes = ByteArrayOutputStream().apply {
            write(u32(0))
            write(u32(0))
            write(u32(samples.size))
            samples.forEach { write(u32(it.size)) }
        }.toByteArray()
        val sencPayload = ByteArrayOutputStream().apply {
            write(u32(0))
            write(u32(samples.size))
            samples.forEachIndexed { index, _ -> write(ivFor(index).copyOf(8)) }
        }.toByteArray()
        val stbl = box("stbl", stsd + box("stsz", sizes) + box("senc", sencPayload))
        val mvhd = box("mvhd", ByteArray(24).apply {
            u32Into(this, 12, 1_000)
            u32Into(this, 16, 200_000)
        })
        val moov = box("moov", mvhd + box("trak", box("mdia", box("minf", stbl))))
        val payload = ByteArrayOutputStream().apply {
            samples.forEachIndexed { index, sample -> write(encryptSample(sample, index)) }
        }.toByteArray()
        val media = box("mdat", payload)
        val ftyp = box("ftyp", "M4A \u0000\u0000\u0000\u0000M4A mp42".toByteArray(Charsets.US_ASCII))
        val spacer = if (boxBetweenMovieAndMedia) box("free", ByteArray(8)) else ByteArray(0)
        val file = ftyp + moov + spacer + media + box("free", ByteArray(16))
        val moovEnd = ftyp.size + moov.size
        return Fixture(file, file.copyOfRange(0, minOf(file.size, moovEnd + 16)))
    }

    private fun encryptSample(sample: ByteArray, index: Int): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ivFor(index)))
        return cipher.doFinal(sample)
    }

    private fun ivFor(index: Int) = ByteArray(16) { offset -> ((index * 31 + offset * 7 + 1) and 0xff).toByte() }

    private fun box(type: String, payload: ByteArray): ByteArray =
        u32(8 + payload.size) + type.toByteArray(Charsets.US_ASCII) + payload

    private fun u32(value: Int) = byteArrayOf(
        ((value ushr 24) and 0xff).toByte(),
        ((value ushr 16) and 0xff).toByte(),
        ((value ushr 8) and 0xff).toByte(),
        (value and 0xff).toByte(),
    )

    private fun u32Into(target: ByteArray, offset: Int, value: Int) = u32(value).copyInto(target, offset)

    /** A play authorization whose key decodes back to [key], built the way the platform issues one. */
    private fun playAuthFor(key: ByteArray): String {
        val plain = "0" + key.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        require(plain.length == 33)
        val encoded = ByteArray(plain.length)
        for (index in plain.indices) {
            val shifted = plain[index].code + Integer.bitCount(index) + 21
            val value = if (shifted > 255) shifted - 255 else shifted
            val previous = when (index) {
                0 -> 0xfa
                1 -> 0x55
                else -> encoded[index - 2].toInt() and 0xff
            }
            encoded[index] = (value xor previous).toByte()
        }
        val head = (48 xor (encoded[0].toInt() and 0xff) xor (encoded[1].toInt() and 0xff)).toByte()
        return Base64.getEncoder().encodeToString(byteArrayOf(head) + encoded)
    }
}
