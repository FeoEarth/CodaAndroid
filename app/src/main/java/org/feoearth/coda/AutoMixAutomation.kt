// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.media3.common.C
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

internal data class MixFrame(
    val level: Double = 1.0,
    val speed: Double = 1.0,
    val gain: Double = 0.0,
    val low: Double = 0.0,
    val mid: Double = 0.0,
    val high: Double = 0.0,
)

// RBJ parametric EQ, bandwidth 1.4 octaves as in Coda AudioPlaybackDeck. State is confined to the audio renderer.
private class MixFilter {
    private val u = DoubleArray(2)
    private val v = DoubleArray(2)
    private var b0 = 1.0
    private var b1 = 0.0
    private var b2 = 0.0
    private var a1 = 0.0
    private var a2 = 0.0

    fun configure(rate: Int, hz: Double, db: Double) {
        val w = 2 * PI * min(rate * .45, hz) / rate
        val c = cos(w)
        val s = sin(w)
        val a = 10.0.pow(db / 40)
        val alpha = s * sinh(ln(2.0) * .7 * w / s)
        val scale = 1 + alpha / a
        b0 = (1 + alpha * a) / scale
        b1 = -2 * c / scale
        b2 = (1 - alpha * a) / scale
        a1 = b1
        a2 = (1 - alpha / a) / scale
    }

    fun sample(x: Double, ch: Int): Double {
        val y = b0 * x + u[ch]
        u[ch] = b1 * x - a1 * y + v[ch]
        v[ch] = b2 * x - a2 * y
        return y
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class MixDsp {
    private val eq = Array(3) { MixFilter() }
    private var gain = 1.0
    private var limiter = 1.0
    private var heldPeak = 0.0
    val peakDb get() = 20 * log10(max(heldPeak / 32768, 1e-6))
    private var samples = DoubleArray(0)
    private val ceiling = 32768 * 10.0.pow(-1.0 / 20)
    private var buffer = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder())

    fun process(
        input: ByteBuffer, rate: Int, channels: Int, frame: MixFrame, encoding: Int = C.ENCODING_PCM_16BIT,
    ): ByteBuffer {
        val bytes = pcmBytes(encoding)
        require(bytes > 0 && channels in 1..2 && input.remaining() % (channels * bytes) == 0)
        if (buffer.capacity() < input.remaining())
            buffer = ByteBuffer.allocateDirect(input.remaining()).order(ByteOrder.nativeOrder())
        buffer.clear()
        val pos = input.position()
        val target = 10.0.pow(frame.gain / 20)
        val slope = (target - gain) / max(1, input.remaining() / (bytes * channels))
        if (frame.low != 0.0) eq[0].configure(rate, 120.0, frame.low)
        if (frame.mid != 0.0) eq[1].configure(rate, 1500.0, frame.mid)
        if (frame.high != 0.0) eq[2].configure(rate, 7000.0, frame.high)
        val count = input.remaining() / bytes
        if (samples.size < count) samples = DoubleArray(count)
        // Peak after EQ, before bus trim. Do not feed the headroom adjustment
        // back into its own detector. Release over one second of decoded PCM.
        heldPeak *= exp(-count.toDouble() / (channels * rate))
        var index = 0
        var ch = 0
        while (input.remaining() >= bytes) {
            var x = when (encoding) {
                C.ENCODING_PCM_16BIT -> input.short.toDouble()
                C.ENCODING_PCM_32BIT -> input.int / 65536.0
                else -> readPcm(input, encoding) * 32768.0
            }
            if (frame.low != 0.0) x = eq[0].sample(x, ch)
            if (frame.mid != 0.0) x = eq[1].sample(x, ch)
            if (frame.high != 0.0) x = eq[2].sample(x, ch)
            heldPeak = max(heldPeak, abs(x))
            if (ch == 0) gain += slope
            x *= gain
            samples[index++] = x
            ch = (ch + 1) % channels
        }
        // Linked stereo peak control at the original PCM precision. Look ahead one
        // millisecond inside the decoded buffer, with a 50 ms release.
        val attack = max(1, rate / 1000)
        val release = exp(-1.0 / (rate * .050))
        var offset = 0
        while (offset < count) {
            val end = min(count, offset + attack * channels)
            var peak = ceiling
            for (i in offset until end) peak = max(peak, abs(samples[i]))
            val limit = ceiling / peak
            val step = min(0.0, (limit - limiter) * channels / (end - offset))
            while (offset < end) {
                var local = ceiling
                for (i in 0 until channels) local = max(local, abs(samples[offset + i]))
                limiter = min(ceiling / local, if (step < 0) max(limit, limiter + step)
                    else min(limit, 1 - (1 - limiter) * release))
                for (i in 0 until channels) {
                    val value = samples[offset++] * limiter
                    when (encoding) {
                        C.ENCODING_PCM_8BIT -> buffer.put((value / 256 + 128).roundToInt().toByte())
                        C.ENCODING_PCM_16BIT_BIG_ENDIAN -> buffer.putShort(java.lang.Short.reverseBytes(value.roundToInt().toShort()))
                        C.ENCODING_PCM_24BIT -> {
                            val v = (value * 256).roundToInt()
                            buffer.put(v.toByte()).put((v shr 8).toByte()).put((v shr 16).toByte())
                        }
                        C.ENCODING_PCM_32BIT -> buffer.putInt((value * 65536).roundToInt())
                        C.ENCODING_PCM_FLOAT -> buffer.putFloat((value / 32768).toFloat())
                        else -> buffer.putShort(value.roundToInt().toShort())
                    }
                }
            }
        }
        gain = target
        input.position(pos)
        buffer.flip()
        return buffer
    }
}

internal class MixBus {
    val networkOpens = java.util.concurrent.atomic.AtomicInteger()
    @Volatile var tap: MixPcmTap? = null
    val loads = MixLoadGate()
    var level: Loudness? = null
    @Volatile var pcmPeakDb = Double.NaN
    val peak get() = pcmPeakDb.takeIf { it.isFinite() } ?: level?.peak
    val trim get() = level?.trim(true) ?: 0.0
    private var applied: MixFrame? = null
    @Volatile var frame: MixFrame? = null
        private set

    fun update(next: MixFrame? = applied) {
        applied = next
        val adjustment = trim
        frame = when {
            adjustment == 0.0 -> next
            next != null -> next.copy(gain = next.gain + adjustment)
            else -> MixFrame(gain = adjustment)
        }
    }
    @Volatile var primary = true
}

internal fun mixHeadroom(
    a: MixFrame,
    b: MixFrame,
    peakA: Double?,
    peakB: Double?,
    trimA: Double,
    trimB: Double,
): Double {
    // The per-deck PCM limiter remains active. Don't attenuate the entire
    // equal-power envelope based on a hypothetical full-scale source.
    if (peakA == null || peakB == null) return 0.0
    fun peak(f: MixFrame, db: Double, trim: Double) =
        f.level * 10.0.pow((db + trim + f.gain) / 20)
    val sum = peak(a, peakA, trimA) + peak(b, peakB, trimB)
    return if (sum > 0) min(0.0, -1 - 20 * log10(sum)) else 0.0
}
