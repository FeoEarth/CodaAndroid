// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlin.math.*

/**
 * Analysis-only replacement for AVAssetReader's mono Float32 sample rate conversion.
 * Keep the original stream and the playback sink untouched. A centered polyphase
 * low pass suppresses aliases before decimation. Integer source time carries across
 * codec buffers and 32-second model windows. No group delay enters the beat grid.
 */
internal class BeatNetResampler(private val rate: Int, private val sink: Sink) {
    fun interface Sink { fun sample(value: Float) }

    private val scale = max(1.0, rate.toDouble() / MIX_RATE)
    private val radius = ceil(12 * scale).toInt()
    private val phases = min(256, MIX_RATE / gcd(rate, MIX_RATE))
    private val bank = Array(if (rate == MIX_RATE) 0 else phases + 1) { phase ->
        val cutoff = .94 / scale
        val taps = FloatArray(2 * radius + 1) { i ->
            val t = i - radius - phase.toDouble() / phases
            val x = PI * t / radius
            val window = if (abs(t) >= radius) 0.0 else .42 + .5 * cos(x) + .08 * cos(2 * x)
            val sinc = if (t == 0.0) cutoff else sin(PI * t * cutoff) / (PI * t)
            (window * sinc).toFloat()
        }
        val total = taps.sum()
        for (i in taps.indices) taps[i] /= total
        taps
    }
    private val history = FloatArray(4096 + 2 * radius)
    private var filled = radius
    private var first = 0
    private var phase = 0

    fun append(value: Float) {
        if (rate == MIX_RATE) return sink.sample(value)
        if (filled == history.size) {
            history.copyInto(history, 0, first, filled)
            filled -= first
            first = 0
        }
        history[filled++] = value
        while (first + 2 * radius < filled) {
            val taps = bank[(phase * phases + MIX_RATE / 2) / MIX_RATE]
            var sample = 0f
            for (i in taps.indices) sample += history[first + i] * taps[i]
            sink.sample(sample)
            phase += rate
            first += phase / MIX_RATE
            phase %= MIX_RATE
        }
    }

    fun finish() {
        if (rate != MIX_RATE) repeat(radius) { append(0f) }
    }

    private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
}
