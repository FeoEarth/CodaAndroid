// SPDX-License-Identifier: GPL-3.0-only
// MeloX 8dc11423 / Coda v0.1.6 AutoMixAudioAnalyzer.
package org.feoearth.coda

import kotlin.math.*

internal data class BeatNetStatistics(
    val maximum: Float = 0f,
    val mean: Float = 0f,
    val nonzero: Int = 0,
    val finite: Int = 0,
    val total: Int = 0,
) {
    companion object {
        fun merge(windows: List<BeatNetStatistics>): BeatNetStatistics {
            val count = windows.sumOf { it.finite }
            val sum = windows.sumOf { it.mean.toDouble() * it.finite }
            return BeatNetStatistics(windows.maxOfOrNull { it.maximum } ?: 0f,
                if (count == 0) 0f else (sum / count).toFloat(), windows.sumOf { it.nonzero },
                count, windows.sumOf { it.total })
        }
    }
}

internal data class MixAnalysis(
    val duration: Double,
    val bpm: Double,
    val confidence: Double,
    val beats: List<Double>,
    val downbeats: List<Double>,
    val energy: FloatArray,
    val loudness: FloatArray,
    val low: FloatArray,
    val mid: FloatArray,
    val high: FloatArray,
    val novelty: FloatArray,
    val regionStart: Double = 0.0,
    val excerpt: Boolean = false,
    val segments: Int = 1,
    val zeroSegments: Int = 0,
    val beatActivations: FloatArray = floatArrayOf(),
    val downbeatActivations: FloatArray = floatArrayOf(),
    val statistics: BeatNetStatistics = BeatNetStatistics(),
) {
    fun value(values: FloatArray, time: Double, fallback: Float = 0f): Float {
        val index = ((time - regionStart) * 50).roundToInt()
        return values.getOrElse(index) { fallback }
    }
}

internal object BeatNetTemporalDecoder {
    fun decode(beat: FloatArray, down: FloatArray, start: Double): Grid {
        require(beat.size == down.size && beat.isNotEmpty())
        val scores = FloatArray(56)
        for (lag in 12..55) {
            var cross = 0f
            var left = 0f
            var right = 0f
            for (i in lag until beat.size) {
                val a = beat[i]
                val b = beat[i - lag]
                cross += a * b
                left += a * a
                right += b * b
            }
            scores[lag] = cross / max(sqrt(left * right), Float.MIN_VALUE)
        }
        val best = (12..55).maxBy { scores[it] }
        val period = when {
            3000.0 / best > 180 && best * 2 <= 55 && scores[best * 2] >= scores[best] * .86f -> best * 2
            3000.0 / best < 75 && best / 2 >= 12 && scores[best / 2] >= scores[best] * .9f -> best / 2
            else -> best
        }
        val phase = (0 until period).maxBy { offset ->
            (offset until beat.size step period).fold(0f) { sum, i -> sum + beat[i] }
        }
        val frames = (phase until beat.size step period).map { frame ->
            (max(frame - 2, 0)..min(frame + 2, beat.lastIndex)).maxBy { beat[it] }
        }.distinct()
        val first = (0..3).maxBy { index ->
            (index until frames.size step 4).fold(0f) { sum, i -> sum + down[frames[i]] }
        }
        val downbeats = frames.filterIndexed { i, _ -> i % 4 == first }
        val background = beat.sum() / beat.size
        val mean = frames.fold(0f) { sum, i -> sum + beat[i] } / max(frames.size, 1)
        val strong = downbeats.fold(0f) { sum, i -> sum + down[i] } / max(downbeats.size, 1)
        val contrast = max((mean - background) / max(1 - background, .01f), 0f)
        val confidence = contrast * .5f + max(scores[best], 0f) * .35f + strong * .15f
        return Grid(3000.0 / period, confidence.toDouble().mixUnit(), frames.map { start + it / 50.0 },
            downbeats.map { start + it / 50.0 })
    }

    data class Grid(val bpm: Double, val confidence: Double, val beats: List<Double>, val downbeats: List<Double>)
}

internal fun mergeBeatNet(parts: List<MixAnalysis>, duration: Double): MixAnalysis {
    require(parts.isNotEmpty())
    val count = ceil(max(duration, .02) * 50).toInt()
    fun signal(initial: Float = 0f, field: (MixAnalysis) -> FloatArray): FloatArray {
        val values = FloatArray(count) { initial }
        for (part in parts) {
            val start = (part.regionStart * 50).roundToInt()
            if (start < count) field(part).let { it.copyInto(values, start, 0, min(it.size, count - start)) }
        }
        return values
    }
    val beats = mutableListOf<Double>()
    val downbeats = mutableListOf<Double>()
    var bpm = 0.0
    var weight = 0.0
    var confidence = 0.0
    var total = 0.0
    for (part in parts) {
        val start = part.regionStart
        val end = min(start + 32, duration)
        part.beats.filterTo(beats) { it >= start && it < end }
        part.downbeats.filterTo(downbeats) { it >= start && it < end }
        val span = max(end - start, 0.0)
        val w = span * (.25 + part.confidence.mixUnit() * .75)
        bpm += part.bpm * w
        weight += w
        confidence += part.confidence.mixUnit() * span
        total += span
    }
    return MixAnalysis(duration, if (weight > 0) bpm / weight else parts.first().bpm,
        if (total > 0) confidence / total else parts.first().confidence,
        beats.sorted(), downbeats.sorted(), signal { it.energy }, signal(-120f) { it.loudness },
        signal { it.low }, signal { it.mid }, signal { it.high }, signal { it.novelty },
        segments = parts.sumOf { it.segments }, zeroSegments = parts.sumOf { it.zeroSegments },
        beatActivations = signal { it.beatActivations }, downbeatActivations = signal { it.downbeatActivations },
        statistics = BeatNetStatistics.merge(parts.map { it.statistics }))
}
