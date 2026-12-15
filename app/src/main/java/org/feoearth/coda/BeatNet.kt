// SPDX-License-Identifier: GPL-3.0-only
// MeloX 8dc11423 / Coda v0.1.6. See ThirdPartyNotices/BeatNet.md.
package org.feoearth.coda

import android.content.res.AssetManager
import androidx.annotation.Keep
import java.nio.ByteBuffer
import kotlin.math.*

/** The JNI entry is lazy: fixed fades and loudness never load the network. */
@Keep
internal object BeatNetNative {
    init {
        System.loadLibrary("coda-beatnet")
    }

    external fun window(weights: ByteArray, samples: FloatArray, output: FloatArray)
}

internal class BeatNet(private val assets: AssetManager) {
    private val weights by lazy { assets.open("beatnet.fp16").use { it.readBytes() } }

    fun analyze(samples: FloatArray, start: Double): MixAnalysis {
        if (Thread.interrupted()) throw InterruptedException()
        val offset = 1600 * 8
        val output = FloatArray(offset + 5)
        try {
            BeatNetNative.window(weights, samples, output)
        } catch (e: LinkageError) {
            throw java.io.IOException("BeatNet unavailable", e)
        }
        if (Thread.interrupted()) throw InterruptedException()
        require(output.all { it.isFinite() })
        fun plane(index: Int) = output.copyOfRange(index * 1600, (index + 1) * 1600)
        val beat = plane(6)
        val down = plane(7)
        val grid = BeatNetTemporalDecoder.decode(beat, down, start)
        val empty = beat.none { it > 0 } && down.none { it > 0 }
        return MixAnalysis(32.0, grid.bpm, grid.confidence, grid.beats, grid.downbeats,
            plane(0), plane(1), plane(2), plane(3), plane(4), plane(5), start,
            zeroSegments = if (empty) 1 else 0, beatActivations = beat, downbeatActivations = down,
            statistics = BeatNetStatistics(output[offset], output[offset + 1], output[offset + 2].toInt(),
                output[offset + 3].toInt(), output[offset + 4].toInt()))
    }
}

/** Convert the analysis copy to mono 22.05 kHz, retaining a single 32-second
 * PCM window and the compact per-frame signals. Never resample playback. */
internal class BeatNetInput(val rate: Int, private val model: BeatNet) {
    private val samples = FloatArray(32 * MIX_RATE)
    private val parts = ArrayList<MixAnalysis>()
    private var used = 0
    private var frames = 0L
    private val resampler = BeatNetResampler(rate) { value ->
        samples[used++] = value
        if (used == samples.size) flush()
    }

    fun consume(data: ByteBuffer, channels: Int, encoding: Int) {
        val stride = pcmBytes(encoding) * channels
        require(stride > 0)
        while (data.remaining() >= stride) {
            val left = readPcm(data, encoding)
            val value = if (channels == 2) (left + readPcm(data, encoding)) * .5f else left
            frames++
            resampler.append(value)
        }
    }

    private fun flush() {
        samples.fill(0f, used)
        parts += model.analyze(samples, parts.size * 32.0)
        used = 0
    }

    fun finish(partial: Boolean): MixAnalysis? {
        resampler.finish()
        if (used > 0 && !partial) flush()
        if (parts.isEmpty()) return null
        val duration = if (partial) parts.size * 32.0 else frames.toDouble() / rate
        return mergeBeatNet(parts, duration).copy(excerpt = partial)
    }
}
