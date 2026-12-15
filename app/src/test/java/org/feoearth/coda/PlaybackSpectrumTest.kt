package org.feoearth.coda

import androidx.media3.common.C
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackSpectrumTest {
    @Test
    fun silentWindowsAndSixTonesAtDifferentSampleRates() {
        val size = 1024
        val analyzer = SpectrumAnalyzer(size)
        for (rate in intArrayOf(44100, 48000, 96000)) {
            analyzer.reset(rate)
            assertTrue(analyzer.analyze(FloatArray(size), size / 2).all { it == 0f })
            listOf(105, 210, 545, 1260, 3300, 7500).forEachIndexed { band, frequency ->
                analyzer.reset(rate)
                val hop = size / 2
                val samples = FloatArray(size)
                var bands = FloatArray(PLAYBACK_BANDS)
                repeat(24) { frame ->
                    for (i in samples.indices) samples[i] = (sin(2 * PI * frequency * (frame * hop + i) / rate) * .55).toFloat()
                    bands = analyzer.analyze(samples, hop)
                    if (frame == 0) {
                        assertEquals(0f, analyzer.bass, 0f)
                        assertEquals(0f, analyzer.melody, 0f)
                    }
                }
                assertEquals("Frequency $frequency at $rate", band, bands.indices.maxBy { bands[it] })
                assertTrue("Frequency $frequency at $rate reached ${bands[band]}", bands[band] > .09f)
            }
        }
    }

    @Test
    fun fluxOnsetRequiresAnAudibleIncreaseAndHasACooldown() {
        val detector = SpectrumOnsetDetector()
        repeat(24) { assertEquals(0f, detector.advance(.003f, true, .012f), 0f) }
        assertEquals(0f, detector.advance(.04f, false, .012f), 0f)
        assertTrue(detector.advance(.12f, true, .012f) > .7f)
        repeat(6) { assertEquals(0f, detector.advance(.9f, true, .012f), 0f) }
        detector.reset()
        assertEquals(0f, detector.advance(.9f, true, .012f), 0f)
    }

    @Test
    fun pcmDecodingKeepsSignAndReadsOnlyTheSampleBytes() {
        val values = listOf(
            C.ENCODING_PCM_8BIT to byteArrayOf(64),
            C.ENCODING_PCM_16BIT to byteArrayOf(0, -64),
            C.ENCODING_PCM_16BIT_BIG_ENDIAN to byteArrayOf(-64, 0),
            C.ENCODING_PCM_24BIT to byteArrayOf(0, 0, -64),
            C.ENCODING_PCM_32BIT to byteArrayOf(0, 0, 0, -64),
            C.ENCODING_PCM_FLOAT to byteArrayOf(0, 0, 0, -65),
        )
        for ((encoding, bytes) in values) {
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(-.5f, readPcm(buffer, encoding), 0f)
            assertEquals(bytes.size, buffer.position())
        }
    }

    @Test
    fun switchingTracksAndExpiredPcmDiscardOldLevelsAndOnsets() {
        val source = PlaybackSpectrumSource
        source.selectTrack("old")
        val now = 1_000_000_000L
        val old = SpectrumFrame(FloatArray(6) { 1f }, now, source.generation.get())
        source.publish(old, 1f, .5f)
        assertNotNull(source.levels(now, "old"))
        assertNull(source.levels(now + 151_000_000L, "old"))
        source.selectTrack("next")
        source.publish(old, 1f, .5f)
        assertNull(source.levels(now, "next"))
        assertNull(source.takePeaks(now, "next"))
    }
}
