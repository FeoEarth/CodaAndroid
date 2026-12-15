// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficialAudioProbeTest {
    @Test fun flacDurationRequiresAValidStreamInfoBlock() {
        val invalid = ByteArray(42)
        invalid[0] = 'f'.code.toByte(); invalid[1] = 'L'.code.toByte(); invalid[2] = 'a'.code.toByte(); invalid[3] = 'C'.code.toByte()
        invalid[4] = 0x81.toByte()
        invalid[7] = 34
        assertNull(AudioHeader.flacDurationMs(invalid))

        val valid = flacHeader(44_100, 180)
        assertEquals(180_000L, AudioHeader.flacDurationMs(valid))
        assertEquals(AudioHeader.DurationEvidence.Actual, AudioHeader.duration(valid, valid.size.toLong()).evidence)
    }

    @Test fun mp3UsesXingFrameCountBeforeFileSize() {
        val data = mp3Frames(2)
        data[36] = 'X'.code.toByte(); data[37] = 'i'.code.toByte(); data[38] = 'n'.code.toByte(); data[39] = 'g'.code.toByte()
        data[43] = 1
        data[47] = 2
        val reading = AudioHeader.duration(data, 999_999L)
        assertEquals(AudioHeader.DurationEvidence.Actual, reading.evidence)
        assertEquals(2 * 1152 * 1000 / 44_100L, reading.milliseconds)
    }

    @Test fun mp3UsesVbriFrameAndByteCountsForActualDurationAndAverageBitrate() {
        val data = mp3Frames(2)
        val vbri = 36
        "VBRI".toByteArray().copyInto(data, vbri)
        data[vbri + 12] = 3 // byte count 800
        data[vbri + 13] = 32
        data[vbri + 17] = 2 // frame count 2
        assertEquals(AudioHeader.DurationEvidence.Actual, AudioHeader.duration(data, 1_000_000L).evidence)
        assertEquals(2 * 1152 * 1000 / 44_100L, AudioHeader.duration(data, 1_000_000L).milliseconds)
        assertEquals(122_500, AudioHeader.specification(data)?.bitrate)
    }

    @Test fun mp3NeedsTwoConsistentFramesForCbrEstimate() {
        val one = byteArrayOf(0xff.toByte(), 0xfb.toByte(), 0x90.toByte(), 0)
        assertEquals(AudioHeader.DurationEvidence.Unknown, AudioHeader.duration(one, 2_880_000L).evidence)

        val data = mp3Frames(2)
        val reading = AudioHeader.duration(data, 2_880_000L)
        assertEquals(AudioHeader.DurationEvidence.Estimated, reading.evidence)
        assertTrue(reading.milliseconds!! > 0)
    }

    @Test fun mpeg25UsesItsOwnSampleRateTableForCbrEstimates() {
        val data = mp3Frames(2, versionByte = 0xe3, bitrateByte = 0x80, frameLength = 417)
        val reading = AudioHeader.duration(data, 160_000L)
        assertEquals(AudioHeader.DurationEvidence.Estimated, reading.evidence)
        assertEquals(20_000L, reading.milliseconds)
    }

    @Test fun aacAndMp4HeadersDoNotBecomeSizeBasedDurations() {
        val adts = byteArrayOf(0xff.toByte(), 0xf1.toByte(), 0x50.toByte(), 0x80.toByte(), 0, 0, 0)
        assertEquals(AudioHeader.DurationEvidence.Unknown, AudioHeader.duration(adts, 2_000_000L).evidence)
        val mp4 = byteArrayOf(0, 0, 0, 16, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())
        assertEquals(AudioHeader.DurationEvidence.Unknown, AudioHeader.duration(mp4, 2_000_000L).evidence)
    }

    @Test fun aacAdtsExposesCodecRateChannelsAndOnlyAnEstimatedDuration() {
        val data = adtsFrames(2, frameLength = 20)
        val spec = requireNotNull(AudioHeader.specification(data))
        assertEquals("audio/mp4a-latm", spec.mime)
        assertEquals("mp4a.40.2", spec.codecs)
        assertEquals(44_100, spec.sampleRate)
        assertEquals(2, spec.channels)
        assertTrue((spec.bitrate ?: 0) > 0)
        val duration = AudioHeader.duration(data, 1_000L)
        assertEquals(AudioHeader.DurationEvidence.Estimated, duration.evidence)
        assertTrue((duration.milliseconds ?: 0) > 0)
    }

    @Test fun extremeMediaLengthsDoNotOverflowEstimatedDurations() {
        assertEquals(AudioHeader.DurationEvidence.Unknown, AudioHeader.duration(mp3Frames(2), Long.MAX_VALUE).evidence)
        assertEquals(AudioHeader.DurationEvidence.Unknown, AudioHeader.duration(adtsFrames(2, 20), Long.MAX_VALUE).evidence)
    }

    @Test fun mp4RandomAccessReadsStayInsideTheFiniteRangeBudget() {
        val prefix = byteArrayOf(0, 1, 2, 3)
        val requested = mutableListOf<Pair<Long, Long>>()
        val reader = BoundedAudioRangeReader(prefix, 1_000_000L, System.nanoTime() + 5_000_000_000L) { start, end ->
            requested += start to end
            ByteArray((end - start + 1).toInt()) { index -> (start + index).toByte() }
        }
        val head = ByteArray(prefix.size)
        assertEquals(4, reader.readAt(0, head, 0, head.size))
        assertArrayEquals(prefix, head)

        for (position in listOf(5_000L, 50_000L, 100_000L, 200_000L)) {
            val byte = ByteArray(1)
            assertEquals(1, reader.readAt(position, byte, 0, 1))
            assertEquals(position.toByte(), byte[0])
        }
        assertEquals(4, reader.rangeRequests)
        assertEquals(128 * 1024L, reader.fetchedBytes)
        assertTrue(requested.all { (start, end) -> end - start + 1 in 1L..32_768L })

        assertEquals(-1, reader.readAt(250_000L, ByteArray(1), 0, 1))
        assertTrue(reader.budgetExhausted)
        assertEquals(4, reader.rangeRequests)
        assertTrue(reader.fetchedBytes <= 128 * 1024L)
    }

    @Test fun mp4RangeReaderHonorsContentLengthAndDeadline() {
        val requested = mutableListOf<Pair<Long, Long>>()
        val reader = BoundedAudioRangeReader(byteArrayOf(1, 2), 10, System.nanoTime() + 5_000_000_000L) { start, end ->
            requested += start to end
            ByteArray((end - start + 1).toInt())
        }
        assertEquals(1, reader.readAt(9, ByteArray(1), 0, 1))
        assertEquals(listOf(9L to 9L), requested)

        val expired = BoundedAudioRangeReader(byteArrayOf(1), 100, Long.MIN_VALUE) { _, _ -> error("expired reader must not fetch") }
        assertEquals(-1, expired.readAt(50, ByteArray(1), 0, 1))
        assertTrue(expired.budgetExhausted)
    }

    @Test fun formatProbesCanReturnToTheHeaderAndEarlierRangesAfterAScan() {
        val file = ByteArray(160 * 1024) { (it xor (it ushr 8) xor (it ushr 16)).toByte() }
        val reader = BoundedAudioRangeReader(file.copyOf(4096), file.size.toLong(), Long.MAX_VALUE) { start, end ->
            file.copyOfRange(start.toInt(), end.toInt() + 1)
        }
        val buffer = ByteArray(2048)
        fun verify(position: Int) {
            assertEquals(buffer.size, reader.readAt(position.toLong(), buffer, 0, buffer.size))
            assertArrayEquals(file.copyOfRange(position, position + buffer.size), buffer)
        }

        // One sniffer scans forward before another needs the container header again.
        for (pos in 0 until 4096 + 128 * 1024 step buffer.size) verify(pos)
        assertEquals(4, reader.rangeRequests)
        assertEquals(128 * 1024L, reader.fetchedBytes)
        verify(0)
        verify(4096)
        verify(70_000)
        verify(36_000) // spans the boundary between two previously fetched ranges
        assertTrue(!reader.budgetExhausted)

        assertEquals(-1, reader.readAt(150_000L, buffer, 0, 1))
        assertTrue(reader.budgetExhausted)
        verify(0)
        verify(50_000)
        assertEquals(4, reader.rangeRequests)
    }

    @Test fun shortFrameLookaheadKeepsAContinuousScanWithinFourRanges() {
        val file = ByteArray(160 * 1024) { (it xor (it ushr 8) xor (it ushr 16)).toByte() }
        val requests = mutableListOf<LongRange>()
        val reader = BoundedAudioRangeReader(file.copyOf(4096), file.size.toLong(), Long.MAX_VALUE) { start, end ->
            requests += start..end
            file.copyOfRange(start.toInt(), end.toInt() + 1)
        }
        val buffer = ByteArray(2048)
        // The MP3 sniffer checks the next frame, then resumes the sequential scan.
        for (pos in listOf(4421, 4096, 37_046, 36_864, 69_632, 102_400, 131_072, 0)) {
            assertEquals(buffer.size, reader.readAt(pos.toLong(), buffer, 0, buffer.size))
            assertArrayEquals(file.copyOfRange(pos, pos + buffer.size), buffer)
        }
        assertEquals(List(4) { 4096L + it * 32_768 until 4096L + (it + 1) * 32_768 }, requests)
        assertTrue(!reader.budgetExhausted)
    }

    @Test fun shortLookaheadResponseCannotSupplyBytesBeyondItsEnd() {
        val reader = BoundedAudioRangeReader(byteArrayOf(0, 1), 100_000, Long.MAX_VALUE) { start, _ ->
            assertEquals(2L, start)
            byteArrayOf(2, 3)
        }
        val buffer = ByteArray(8) { -1 }
        assertEquals(-1, reader.readAt(4, buffer, 0, buffer.size))
        assertArrayEquals(ByteArray(8) { -1 }, buffer)
        assertEquals(4, reader.readAt(0, buffer, 0, buffer.size))
        assertArrayEquals(byteArrayOf(0, 1, 2, 3, -1, -1, -1, -1), buffer)
        assertEquals(1, reader.rangeRequests)
        assertEquals(2L, reader.fetchedBytes)
    }

    @Test fun backwardProbeFillsOnlyTheGapAndCanReadAcrossAdjacentRanges() {
        val file = ByteArray(32) { it.toByte() }
        val requests = mutableListOf<LongRange>()
        val reader = BoundedAudioRangeReader(file.copyOf(4), file.size.toLong(), Long.MAX_VALUE) { start, end ->
            requests += start..end
            file.copyOfRange(start.toInt(), end.toInt() + 1)
        }
        val dst = ByteArray(34) { -1 }
        assertEquals(1, reader.readAt(16, dst, 1, 1))
        assertEquals(28, reader.readAt(4, dst, 1, 28))
        assertArrayEquals(file.copyOfRange(4, 32), dst.copyOfRange(1, 29))
        assertEquals(32, reader.readAt(0, dst, 1, 32))
        assertArrayEquals(byteArrayOf(-1) + file + byteArrayOf(-1), dst)
        assertEquals(listOf(16L..31L, 4L..15L), requests)
        assertEquals(28L, reader.fetchedBytes)
    }

    @Test fun shortOrFailedFetchDoesNotEvictDataOrInventBytesAcrossAHole() {
        val requests = mutableListOf<LongRange>()
        val reader = BoundedAudioRangeReader(byteArrayOf(0, 1), 16, Long.MAX_VALUE) { start, end ->
            requests += start..end
            when (start) {
                2L -> byteArrayOf(2, 3)
                9L -> byteArrayOf(9, 10)
                else -> null
            }
        }
        val dst = ByteArray(8) { -1 }
        assertEquals(2, reader.readAt(9, dst, 0, 8))
        assertEquals(2, reader.readAt(2, dst, 0, 8))
        assertEquals(-1, reader.readAt(4, dst, 0, 8))
        assertEquals(4, reader.readAt(0, dst, 0, 8))
        assertArrayEquals(byteArrayOf(0, 1, 2, 3, -1, -1, -1, -1), dst)
        assertEquals(2, reader.readAt(9, dst, 0, 8))
        assertEquals(listOf(9L..15L, 2L..8L, 4L..8L), requests)
        assertEquals(4L, reader.fetchedBytes)
    }

    private fun mp3Frames(count: Int, versionByte: Int = 0xfb, bitrateByte: Int = 0x90, frameLength: Int = 417): ByteArray {
        return ByteArray(frameLength * count).also { data ->
            repeat(count) { offset ->
                data[offset * frameLength] = 0xff.toByte()
                data[offset * frameLength + 1] = versionByte.toByte()
                data[offset * frameLength + 2] = bitrateByte.toByte()
                data[offset * frameLength + 3] = 0
            }
        }
    }

    private fun adtsFrames(count: Int, frameLength: Int): ByteArray = ByteArray(count * frameLength).also { data ->
        repeat(count) { frame ->
            val offset = frame * frameLength
            data[offset] = 0xff.toByte()
            data[offset + 1] = 0xf1.toByte() // MPEG-4 AAC-LC, no CRC
            data[offset + 2] = 0x50.toByte() // 44.1 kHz
            data[offset + 3] = 0x80.toByte() // stereo
            data[offset + 4] = (frameLength shr 3).toByte()
            data[offset + 5] = (((frameLength and 7) shl 5) or 0x1f).toByte()
            data[offset + 6] = 0xfc.toByte()
        }
    }

    private fun flacHeader(sampleRate: Int, seconds: Int): ByteArray {
        val samples = sampleRate.toLong() * seconds
        val packed = (sampleRate.toLong() shl 44) or (1L shl 41) or (15L shl 36) or (samples and 0xFFFFFFFFFL)
        val bytes = ByteArray(42)
        bytes[0] = 'f'.code.toByte(); bytes[1] = 'L'.code.toByte(); bytes[2] = 'a'.code.toByte(); bytes[3] = 'C'.code.toByte()
        bytes[4] = 0x80.toByte(); bytes[7] = 34
        for (index in 0 until 8) bytes[18 + index] = ((packed ushr (56 - index * 8)) and 0xff).toByte()
        return bytes
    }
}
