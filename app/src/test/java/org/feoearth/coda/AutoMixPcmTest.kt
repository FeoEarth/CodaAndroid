// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

@androidx.annotation.OptIn(UnstableApi::class)
class AutoMixPcmTest {
    @Test fun originalPrecisionSurvivesStereoProcessing() {
        val originals = listOf(C.ENCODING_PCM_8BIT, C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN,
            mixEncoding(21), mixEncoding(22), C.ENCODING_PCM_FLOAT)
        for (encoding in originals) {
            val input = ByteBuffer.allocateDirect(pcmBytes(encoding) * 4).order(ByteOrder.LITTLE_ENDIAN)
            repeat(4) { i ->
                val sign = if (i % 2 == 0) 1 else -1
                when (encoding) {
                    C.ENCODING_PCM_8BIT -> input.put((128 + 32 * sign).toByte())
                    C.ENCODING_PCM_16BIT -> input.putShort((8192 * sign).toShort())
                    C.ENCODING_PCM_16BIT_BIG_ENDIAN -> input.putShort(java.lang.Short.reverseBytes((8192 * sign).toShort()))
                    C.ENCODING_PCM_24BIT -> input.put(3).put(2).put((32 * sign).toByte())
                    C.ENCODING_PCM_32BIT -> input.putInt(536870913 * sign)
                    else -> input.putFloat(.25f * sign)
                }
            }
            input.flip()
            val output = MixDsp().process(input, 96000, 2, MixFrame(), encoding)
            assertEquals(input, output)
            assertEquals(.25f, readPcm(output, encoding), .001f)
            assertEquals(-.25f, readPcm(output, encoding), .001f)
            val pump = MixLevels(96000, true)
            pump.consume(input, 2, encoding)
            assertFalse(input.hasRemaining())
        }
    }

    @Test fun boundedPlaybackTapMeasuresOnlyAcceptedFrames() = runBlocking {
        val tap = MixPcmTap()
        val result = async(Dispatchers.Default) { tap.analyze(4) }
        val buffer = ByteBuffer.allocateDirect(32768).order(ByteOrder.nativeOrder())
        val rate = 8000
        val start = System.nanoTime()
        // 4 seconds in four writes, with a consumed prefix and an unconsumed suffix.
        repeat(4) {
            buffer.clear()
            buffer.position(20)
            repeat(rate) { buffer.putFloat((.25 * sin(2 * PI * it * 440 / rate)).toFloat()) }
            val end = buffer.position()
            tap.offer(buffer, 20, end, rate, 1, C.ENCODING_PCM_FLOAT)
            assertEquals(end, buffer.position())
        }
        val read = requireNotNull(result.await())
        assertEquals(4.0, read.duration, .001)
        assertTrue(read.lufs != null && read.peak != null)
        println("4s PCM sink analysis wallMs=${(System.nanoTime()-start)/1000000} peak=${read.peak}")
    }
}
