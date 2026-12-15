// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class AutoMixTest {
    @Test fun cueBoundariesUseTheFirstPcmFrameAtOrAfterEachCut() {
        assertEquals(0, mixFrameBoundary(12000000, 12000001, 44100, 1024))
        assertEquals(45, mixFrameBoundary(12001000, 12000000, 44100, 1024))
        assertEquals(480, mixFrameBoundary(12010000, 12000000, 48000, 1024))
        assertEquals(1024, mixFrameBoundary(13000000, 12000000, 48000, 1024))
    }

    @Test
    fun loudnessAndPeakGuard() {
        fun sine(hz: Double, db: Double): Loudness {
            val pump = MixLevels(MIX_RATE, false)
            val gain = 10.0.pow(db / 20)
            repeat(MIX_RATE * 3) { pump.feed(gain * sin(2 * PI * it * hz / MIX_RATE), 0.0) }
            return pump.finish()
        }
        val tone = sine(1000.0, -14.0)
        assertEquals(-14.0, tone.lufs!!, .25)
        assertEquals(10.0, tone.lufs - sine(1000.0, -24.0).lufs!!, .05)
        assertTrue(tone.lufs - sine(50.0, -14.0).lufs!! > 4)
        assertEquals(0.0, tone.copy(peak = -3.0).trim(true), .001)
        assertEquals(0.0, tone.trim(false), .001)
        val silent = MixLevels(MIX_RATE, false)
        repeat(MIX_RATE) { silent.feed(0.0, 0.0) }
        assertNull(silent.finish().lufs)
    }

    @Test fun peakAndLoudnessUseBothChannelsBeforeResampling() {
        val a = MixLevels(44100, true)
        val b = MixLevels(44100, true)
        // One cycle per four frames, with opposite polarity in the second channel of b.
        repeat(44100 * 4) {
            val sample = if (it % 4 == 0 || it % 4 == 3) .25 else -.25
            a.feed(sample, 0.0)
            b.feed(0.0, sample)
        }
        val mid = a.finish()
        val side = b.finish()
        assertEquals(-12.0412, requireNotNull(side.peak), .001)
        assertEquals(requireNotNull(mid.lufs), requireNotNull(side.lufs), .001)
        assertEquals(-5.72, requireNotNull(mid.lufs), .15)
    }

    @Test
    fun linkedLimiterProtectsBothChannelsAndPreservesBalance() {
        val pcm = ByteBuffer.allocateDirect(8192).order(ByteOrder.nativeOrder())
        repeat(2048) {
            pcm.putShort(31000)
            pcm.putShort(15500)
        }
        pcm.flip()
        val output = MixDsp().process(pcm, 44100, 2, MixFrame(gain = 3.0))
        while (output.hasRemaining()) {
            val l = output.short.toInt()
            val r = output.short.toInt()
            assertTrue(l in 1..29205)
            assertTrue(abs(l - 2*r) <= 1)
        }
    }


    @Test fun monoConversionPreservesTimeAndRejectsUltrasonicAliases() {
        fun convert(rate: Int, hz: Int): FloatArray {
            val audio = FloatArray(MIX_RATE)
            var i = 0
            val converter = BeatNetResampler(rate) { audio[i++] = it }
            repeat(rate) { converter.append(sin(2 * PI * it * hz / rate).toFloat()) }
            converter.finish()
            assertEquals(rate.toString(), MIX_RATE, i)
            return audio
        }
        for (rate in listOf(8000, 22050, 44100, 48000, 96000, 192000, 384000)) {
            val tone = convert(rate, 1000)
            for (i in 64 until tone.size - 64 step 17)
                assertEquals("rate=$rate frame=$i", sin(2 * PI * 1000 * i / MIX_RATE), tone[i].toDouble(), .003)
            if (rate >= 44100) {
                val high = convert(rate, 16000)
                assertTrue("rate=$rate", (64 until high.size - 64).maxOf { abs(high[it]) } < .002f)
            }
        }
    }

    @Test fun renderedBassExchangeFollowsTheParametricGain() {
        fun gain(db: Double): Double {
            val rate = 48000
            val pcm = ByteBuffer.allocateDirect(rate * 4).order(ByteOrder.nativeOrder())
            repeat(rate) { pcm.putFloat((.25 * sin(2 * PI * 120 * it / rate)).toFloat()) }
            pcm.flip()
            val rendered = MixDsp().process(pcm, rate, 1, MixFrame(low = db), androidx.media3.common.C.ENCODING_PCM_FLOAT)
            var power = 0.0
            for (i in rate / 2 until rate) power += rendered.getFloat(i * 4).toDouble().pow(2)
            return 10 * log10(power / (rate / 2) / (.25 * .25 / 2))
        }
        for (db in listOf(0.0, -6.0, -12.0)) assertEquals(db, gain(db), .01)
        val unity = MixFrame()
        assertEquals(0.0, mixHeadroom(unity, unity, null, null, 0.0, 0.0), 0.0)
        assertEquals(-7.0206, mixHeadroom(unity, unity, 0.0, 0.0, 0.0, 0.0), .001)
    }
}
