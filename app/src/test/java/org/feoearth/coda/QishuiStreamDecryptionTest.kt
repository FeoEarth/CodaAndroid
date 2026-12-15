// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Piecewise decryption of an authorized Qishui MP4 against the whole-file decrypt it replaces.
 *
 * Every byte a stream hands the player has to be the byte the whole-file decrypt would have
 * written, whatever window, offset or read size playback uses. The fixtures are built locally, so
 * nothing here depends on the real platform, an account or a paid quota.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(UnstableApi::class)
class QishuiStreamDecryptionTest {
    private val key = ByteArray(16) { (it * 17 + 3).toByte() }
    private val stream = QishuiStream(
        url = URI("https://v1.douyinvod.com/hires.m4a"),
        bitrate = 0,
        playAuth = "synthetic-auth",
        durationMs = 200_000L,
    )
    private val streamUri = Uri.parse("$QISHUI_STREAM_SCHEME://stream/fixture")

    @Test
    fun streamedBytesAreIdenticalToTheWholeFileDecrypt() {
        val fixture = encryptedMp4(samples = plainSamples(300))
        val expected = wholeFileDecrypt(fixture)
        assertArrayEquals(expected, readWholeStream(fixture, bufferSize = 8_192))
        assertArrayEquals(expected, readWholeStream(fixture, bufferSize = 64 * 1024))
    }

    @Test
    fun subsampledSamplesAreIdenticalToTheWholeFileDecrypt() {
        val fixture = encryptedMp4(samples = plainSamples(120), subsamples = true)
        assertArrayEquals(wholeFileDecrypt(fixture), readWholeStream(fixture, bufferSize = 4_096))
    }

    @Test
    fun sixteenByteInitialisationVectorsAreIdenticalToTheWholeFileDecrypt() {
        val fixture = encryptedMp4(samples = plainSamples(60), ivLength = 16)
        assertArrayEquals(wholeFileDecrypt(fixture), readWholeStream(fixture, bufferSize = 1_024))
    }

    @Test
    fun fixedSizeSamplesAreIdenticalToTheWholeFileDecrypt() {
        val samples = List(64) { ByteArray(1_500) { index -> (index and 0xff).toByte() } }
        val fixture = encryptedMp4(samples = samples, fixedSize = true)
        assertArrayEquals(wholeFileDecrypt(fixture), readWholeStream(fixture, bufferSize = 16 * 1024))
    }

    @Test
    fun fileBackedDecryptStreamsLargeSubsampleRunsThroughReusableBuffers() {
        val sample = ByteArray(160 * 1024) { index -> ((index * 19 + 5) and 0xff).toByte() }
        val fixture = encryptedMp4(samples = listOf(sample), subsamples = true)
        val encrypted = java.io.File.createTempFile("qishui-large-sample-", ".m4a")
        try {
            encrypted.writeBytes(fixture.file)
            val actual = ByteArrayOutputStream().also { QishuiAudio.decryptFile(encrypted, it, key) }.toByteArray()
            assertArrayEquals(wholeFileDecrypt(fixture), actual)
        } finally {
            encrypted.delete()
        }
    }

    @Test
    fun randomAccessAndSegmentedReadsAreIdenticalToTheWholeFileDecrypt() {
        val fixture = encryptedMp4(samples = plainSamples(200))
        val expected = wholeFileDecrypt(fixture)
        val layout = requireNotNull(QishuiAudio.layout(fixture.header, fixture.file.size.toLong()))
        // The very start, inside the first sample, on a later sample boundary, inside the last
        // sample, at the end of the payload and inside the box that trails it.
        val positions = listOf(
            0L,
            layout.mediaStart + 3,
            layout.sampleStart(layout.sampleCount / 2),
            layout.sampleStart(layout.sampleCount - 1) + 1,
            layout.mediaEnd - 5,
            layout.mediaEnd,
            expected.size - 9L,
        )
        for (position in positions) {
            for (length in listOf(1L, 977L, 70_000L, C.LENGTH_UNSET.toLong())) {
                val read = readRange(fixture, position, length, bufferSize = 3_333)
                val expectedLength = if (length == C.LENGTH_UNSET.toLong()) expected.size - position.toInt()
                else minOf(length, (expected.size - position).toLong()).toInt()
                assertArrayEquals(
                    "position=$position length=$length",
                    expected.copyOfRange(position.toInt(), position.toInt() + expectedLength),
                    read,
                )
            }
        }
    }

    @Test
    fun aReadInsideTheProbedHeaderCostsNoNetwork() {
        val fixture = encryptedMp4(samples = plainSamples(300))
        val layout = requireNotNull(QishuiAudio.layout(fixture.header, fixture.file.size.toLong()))
        val wanted = minOf(1_024L, layout.mediaStart).toInt()
        val upstream = RecordingUpstream(fixture.file)
        val source = source(fixture, upstream)
        assertEquals(wanted.toLong(), source.open(spec(0L, wanted.toLong())))
        val buffer = ByteArray(wanted)
        assertEquals(wanted, source.read(buffer, 0, buffer.size))
        assertArrayEquals(wholeFileDecrypt(fixture).copyOfRange(0, wanted), buffer)
        assertTrue("the probed header must be served from memory", upstream.opens.isEmpty())
        assertEquals(0L, upstream.bytesRead)
        source.close()
    }

    @Test
    fun firstAudioDoesNotWaitForTheWholeFile() {
        val fixture = encryptedMp4(samples = plainSamples(400))
        val upstream = RecordingUpstream(fixture.file)
        val source = source(fixture, upstream)
        source.open(spec(0L, C.LENGTH_UNSET.toLong()))
        val wanted = fixture.file.size / 4
        val buffer = ByteArray(wanted)
        var read = 0
        while (read < wanted) {
            val count = source.read(buffer, read, wanted - read)
            if (count == C.RESULT_END_OF_INPUT) break
            read += count
        }
        assertEquals(wanted, read)
        assertTrue(
            "reading $wanted of ${fixture.file.size} bytes must not download the rest",
            upstream.bytesRead < fixture.file.size.toLong(),
        )
        assertTrue("a sequential read must reuse one connection", upstream.opens.size <= 2)
        source.close()
    }

    @Test
    fun sequentialSampleWindowsReuseOneBoundedWorkBuffer() {
        val samples = List(200) { sample -> ByteArray(2_048) { index -> ((sample + index) and 0xff).toByte() } }
        val fixture = encryptedMp4(samples = samples, fixedSize = true)
        val layout = requireNotNull(QishuiAudio.layout(fixture.header, fixture.file.size.toLong()))
        val source = source(fixture, RecordingUpstream(fixture.file))
        val bufferField = QishuiStreamDataSource::class.java.getDeclaredField("workBuffer").apply { isAccessible = true }
        val expected = wholeFileDecrypt(fixture).copyOfRange(layout.mediaStart.toInt(), fixture.file.size)
        val output = ByteArrayOutputStream()
        try {
            source.open(spec(layout.mediaStart, C.LENGTH_UNSET.toLong()))
            val firstWindowBuffer = bufferField.get(source) as ByteArray
            val readBuffer = ByteArray(8 * 1024)
            while (true) {
                val count = source.read(readBuffer, 0, readBuffer.size)
                if (count == C.RESULT_END_OF_INPUT) break
                output.write(readBuffer, 0, count)
            }

            assertSame("Sequential windows should reuse the bounded scratch array", firstWindowBuffer, bufferField.get(source))
            assertArrayEquals(expected, output.toByteArray())
        } finally {
            source.close()
        }
    }

    @Test
    fun anUnknownAddressPassesStraightThrough() {
        val fixture = encryptedMp4(samples = plainSamples(8))
        val upstream = RecordingUpstream(fixture.file)
        val source = QishuiStreamDataSource(upstream) { null }
        val opened = source.open(
            DataSpec.Builder().setUri(Uri.parse("https://v1.douyinvod.com/plain.m4a")).setPosition(16L).build()
        )
        assertEquals((fixture.file.size - 16).toLong(), opened)
        val buffer = ByteArray(32)
        assertEquals(32, source.read(buffer, 0, buffer.size))
        assertArrayEquals(fixture.file.copyOfRange(16, 48), buffer)
        assertEquals(1, upstream.opens.size)
        source.close()
    }

    @Test
    fun aReopenedInstanceNeverServesThePreviousRequest() {
        val fixture = encryptedMp4(samples = plainSamples(60))
        val layout = requireNotNull(QishuiAudio.layout(fixture.header, fixture.file.size.toLong()))
        val upstream = RecordingUpstream(fixture.file)
        val source = source(fixture, upstream)
        assertEquals(
            fixture.file.size.toLong(),
            source.open(DataSpec.Builder().setUri(Uri.parse("https://v1.douyinvod.com/plain.m4a")).build()),
        )
        val plain = ByteArray(16)
        assertEquals(16, source.read(plain, 0, plain.size))
        assertArrayEquals(fixture.file.copyOfRange(0, 16), plain)

        // The same instance now serves a streamable resource, so the pass-through source it still
        // held must not answer this read with the encrypted bytes of the previous request.
        source.open(spec(layout.mediaStart, 64L))
        val streamed = ByteArray(64)
        assertEquals(64, source.read(streamed, 0, streamed.size))
        val expected = wholeFileDecrypt(fixture)
        assertArrayEquals(
            expected.copyOfRange(layout.mediaStart.toInt(), layout.mediaStart.toInt() + 64),
            streamed,
        )
        source.close()
    }

    @Test
    fun aFailedReadRetiresTheStreamingPathAndFailsTheRead() {
        val fixture = encryptedMp4(samples = plainSamples(300))
        val upstream = RecordingUpstream(fixture.file).apply { interruptAfterBytes = 0L }
        var retired = false
        val source = source(fixture, upstream) { retired = true }
        val failure = runCatching { source.open(spec(fixture.header.size.toLong(), C.LENGTH_UNSET.toLong())) }
            .exceptionOrNull()
        assertTrue("a broken upstream must fail the read", failure is IOException)
        assertTrue("a broken read must retire the streaming path", retired)
    }

    @Test
    fun aResourceWhoseSampleTableDoesNotFillThePayloadIsNotStreamable() {
        val fixture = encryptedMp4(samples = plainSamples(40), extraPayload = 64)
        assertNull(QishuiAudio.layout(fixture.header, fixture.file.size.toLong()))
    }

    @Test
    fun aResourceWhoseMediaBoxIsNotAdjacentIsNotStreamable() {
        val fixture = encryptedMp4(samples = plainSamples(40), boxBetweenMovieAndMedia = true)
        assertNull(QishuiAudio.layout(fixture.header, fixture.file.size.toLong()))
    }

    @Test
    fun aResourceWithoutAKnownLengthIsNotStreamable() {
        val fixture = encryptedMp4(samples = plainSamples(40))
        assertNull(QishuiAudio.layout(fixture.header, null))
    }

    @Test
    fun aResourceWhoseMovieBoxFollowsTheMediaIsNotStreamable() {
        val fixture = encryptedMp4(samples = plainSamples(40), mediaBeforeMovie = true)
        assertNull(QishuiAudio.layout(fixture.header, fixture.file.size.toLong()))
    }

    @Test
    fun theMappedLayoutAgreesWithTheDecryptedFile() {
        val fixture = encryptedMp4(samples = plainSamples(90), subsamples = true)
        val layout = requireNotNull(QishuiAudio.layout(fixture.header, fixture.file.size.toLong()))
        val decrypted = wholeFileDecrypt(fixture)
        assertEquals(fixture.file.size.toLong(), layout.totalBytes)
        assertEquals(decrypted.size.toLong(), layout.totalBytes)
        assertEquals(fixture.sampleCount, layout.sampleCount)
        var cursor = layout.mediaStart
        for (index in 0 until layout.sampleCount) {
            assertEquals(cursor, layout.sampleStart(index))
            assertEquals(index, layout.sampleIndexAt(cursor))
            assertEquals(index, layout.sampleIndexAt(cursor + layout.sampleSize(index) - 1))
            cursor += layout.sampleSize(index)
        }
        assertEquals(layout.mediaEnd, cursor)
        // The sample entry type is the only byte decryption rewrites.
        assertEquals("enca", String(fixture.file, fixture.entryTypeAt, 4, Charsets.US_ASCII))
        assertEquals("mp4a", String(decrypted, fixture.entryTypeAt, 4, Charsets.US_ASCII))
    }

    private class Fixture(
        val file: ByteArray,
        val header: ByteArray,
        val sampleCount: Int,
        val entryTypeAt: Int,
    )

    private fun source(
        fixture: Fixture, upstream: DataSource.Factory, reportFailure: () -> Unit = {},
    ): QishuiStreamDataSource {
        val layout = requireNotNull(QishuiAudio.layout(fixture.header, fixture.file.size.toLong()))
        val session = QishuiStreamSession(
            id = "fixture",
            stream = stream,
            key = key,
            layout = layout,
            authorize = {},
            reportFailure = reportFailure,
        )
        return QishuiStreamDataSource(upstream) { uri -> if (uri.scheme == QISHUI_STREAM_SCHEME) session else null }
    }

    private fun spec(position: Long, length: Long): DataSpec = DataSpec.Builder()
        .setUri(streamUri)
        .setPosition(position)
        .setLength(length)
        .build()

    private fun readWholeStream(fixture: Fixture, bufferSize: Int): ByteArray {
        val source = source(fixture, RecordingUpstream(fixture.file))
        val out = ByteArrayOutputStream()
        try {
            assertEquals(fixture.file.size.toLong(), source.open(spec(0L, C.LENGTH_UNSET.toLong())))
            val buffer = ByteArray(bufferSize)
            while (true) {
                val count = source.read(buffer, 0, buffer.size)
                if (count == C.RESULT_END_OF_INPUT) break
                out.write(buffer, 0, count)
            }
        } finally {
            source.close()
        }
        return out.toByteArray()
    }

    private fun readRange(fixture: Fixture, position: Long, length: Long, bufferSize: Int): ByteArray {
        val source = source(fixture, RecordingUpstream(fixture.file))
        val out = ByteArrayOutputStream()
        try {
            source.open(spec(position, length))
            val buffer = ByteArray(bufferSize)
            while (true) {
                val count = source.read(buffer, 0, buffer.size)
                if (count == C.RESULT_END_OF_INPUT) break
                out.write(buffer, 0, count)
            }
        } finally {
            source.close()
        }
        return out.toByteArray()
    }

    private fun wholeFileDecrypt(fixture: Fixture): ByteArray {
        val out = ByteArrayOutputStream()
        QishuiAudio.decrypt(fixture.file, out, key)
        return out.toByteArray()
    }

    private fun plainSamples(count: Int): List<ByteArray> = List(count) { sample ->
        ByteArray(900 + (sample * 37) % 1_300) { index -> ((sample * 131 + index * 17) and 0xff).toByte() }
    }

    private fun encryptedMp4(
        samples: List<ByteArray>,
        ivLength: Int = 8,
        subsamples: Boolean = false,
        fixedSize: Boolean = false,
        extraPayload: Int = 0,
        boxBetweenMovieAndMedia: Boolean = false,
        mediaBeforeMovie: Boolean = false,
    ): Fixture {
        val entry = box("enca", ByteArray(28).apply {
            this[17] = 2
            this[19] = 16
        } + esdsBox() + box("sinf", box("frma", "mp4a".toByteArray()) + box("schi", box("tenc", ByteArray(24).apply {
            this[7] = ivLength.toByte()
        }))))
        val stsd = box("stsd", u32(0) + u32(1) + entry)
        val sizes = ByteArrayOutputStream().apply {
            write(u32(0))
            write(u32(if (fixedSize) samples.first().size else 0))
            write(u32(samples.size))
            if (!fixedSize) samples.forEach { write(u32(it.size)) }
        }.toByteArray()
        val sencPayload = ByteArrayOutputStream().apply {
            write(u32(if (subsamples) 2 else 0))
            write(u32(samples.size))
            samples.forEachIndexed { index, sample ->
                // `senc` stores only the declared IV bytes; the cipher counter block pads the rest.
                write(ivFor(index, ivLength).copyOf(ivLength))
                if (!subsamples) return@forEachIndexed
                write(u16(1))
                write(u16(4))
                write(u32(sample.size - 8))
            }
        }.toByteArray()
        val stbl = box("stbl", stsd + box("stsz", sizes) + box("senc", sencPayload))
        val mvhd = box("mvhd", ByteArray(24).apply {
            u32Into(this, 12, 1_000)
            u32Into(this, 16, 200_000)
        })
        val moov = box("moov", mvhd + box("trak", box("mdia", box("minf", stbl))))
        val payload = ByteArrayOutputStream().apply {
            samples.forEachIndexed { index, sample -> write(encryptSample(sample, index, ivLength, subsamples)) }
            write(ByteArray(extraPayload))
        }.toByteArray()
        val media = box("mdat", payload)
        val ftyp = box("ftyp", "M4A \u0000\u0000\u0000\u0000M4A mp42".toByteArray(Charsets.US_ASCII))
        val spacer = if (boxBetweenMovieAndMedia) box("free", ByteArray(8)) else ByteArray(0)
        val file = if (mediaBeforeMovie) ftyp + media + moov + box("free", ByteArray(16))
        else ftyp + moov + spacer + media + box("free", ByteArray(16))
        val moovEnd = if (mediaBeforeMovie) file.size - 16 else ftyp.size + moov.size
        return Fixture(
            file = file,
            header = file.copyOfRange(0, minOf(file.size, moovEnd + 16)),
            sampleCount = samples.size,
            entryTypeAt = indexOfAscii(file, "enca"),
        )
    }

    private fun encryptSample(sample: ByteArray, index: Int, ivLength: Int, subsamples: Boolean): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ivFor(index, ivLength)))
        if (!subsamples) return cipher.doFinal(sample)
        // One declared run: four clear bytes, the rest protected, then four undeclared clear bytes.
        val cipherText = cipher.doFinal(sample.copyOfRange(4, sample.size - 4))
        return sample.copyOf().also { cipherText.copyInto(it, 4) }
    }

    private fun ivFor(index: Int, ivLength: Int) = ByteArray(16).apply {
        for (offset in 0 until ivLength) this[offset] = ((index * 31 + offset * 7 + 1) and 0xff).toByte()
    }

    private fun indexOfAscii(bytes: ByteArray, text: String): Int {
        val needle = text.toByteArray(Charsets.US_ASCII)
        for (start in 0..bytes.size - needle.size) {
            if ((0 until needle.size).all { bytes[start + it] == needle[it] }) return start
        }
        return -1
    }

    private fun box(type: String, payload: ByteArray): ByteArray =
        u32(8 + payload.size) + type.toByteArray(Charsets.US_ASCII) + payload

    private fun u32(value: Int) = byteArrayOf(
        ((value ushr 24) and 0xff).toByte(),
        ((value ushr 16) and 0xff).toByte(),
        ((value ushr 8) and 0xff).toByte(),
        (value and 0xff).toByte(),
    )

    private fun u16(value: Int) = byteArrayOf(((value ushr 8) and 0xff).toByte(), (value and 0xff).toByte())

    private fun u32Into(target: ByteArray, offset: Int, value: Int) = u32(value).copyInto(target, offset)

    private fun esdsBox(): ByteArray {
        val asc = byteArrayOf(((2 shl 3) or 2).toByte(), (2 shl 3).toByte())
        val dsi = byteArrayOf(0x05, asc.size.toByte()) + asc
        val dcd = byteArrayOf(0x04, (13 + dsi.size).toByte()) + ByteArray(13).apply {
            this[0] = 0x40
            this[1] = 0x15
        } + dsi
        val esd = byteArrayOf(0x03, (3 + dcd.size).toByte()) + byteArrayOf(0x00, 0x01, 0x00) + dcd
        return box("esds", ByteArray(4) + esd)
    }
}
