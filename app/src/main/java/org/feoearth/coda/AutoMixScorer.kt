// SPDX-License-Identifier: GPL-3.0-only
// MeloX 8dc11423 AutoMixTransitionScorer, SignalMetrics and OverlapScorer.
package org.feoearth.coda

import kotlin.math.*

internal data class MixCandidate(val out: Double, val entry: Double, val score: Double)

private fun MixAnalysis.meanEnergy(start: Double, seconds: Double): Double {
    val count = max((seconds / .1).roundToInt(), 1)
    var sum = 0f
    for (i in 0..count) sum += value(energy, start + i * seconds / count)
    return (sum / (count + 1)).toDouble()
}

private fun MixAnalysis.boundary(time: Double, opening: Double): Double {
    var flux = 0f
    for (i in 0..16) flux = max(flux, value(novelty, max(time + (-.8 + .1 * i), 0.0)))
    val before = meanEnergy(max(time - 1.5, 0.0), 1.5)
    return min(flux * .75 + abs(opening - before) * .25, 1.0)
}

private data class Beat(val time: Double, val index: Int)

private fun MixAnalysis.candidates(): List<Beat> {
    val result = ArrayList<Beat>()
    for (t in (beats + downbeats).filter(Double::isFinite).sorted()) {
        if (result.isEmpty() || abs(t - result.last().time) >= .08) result.add(Beat(t, result.size))
    }
    return result
}

/** Cache signals per beat. A beat participates in every pairing on the opposite deck. */
internal class MixScorer(private val length: Double, private val rateA: Double, private val rateB: Double) {
    private val spanA = contentDuration(length, 1.0, rateA)
    private val spanB = contentDuration(length, rateB, 1.0)
    private val progress = DoubleArray(17) { it / 16.0 }
    private val gainA = DoubleArray(17) { MixCurve.Power.gain(progress[it], false) }
    private val gainB = DoubleArray(17) { MixCurve.Power.gain(progress[it], true) }

    private inner class Signal(beat: Beat, track: MixAnalysis, incoming: Boolean) {
        val time = beat.time
        private val remainder = beat.index % 16
        val phrase = min(remainder, 16 - remainder) / 8.0
        val opening = track.meanEnergy(time, 1.5)
        val boundary = track.boundary(time, opening)
        val contour = if (incoming) (opening - track.meanEnergy(time + 2, 1.5)).mixUnit()
            else (track.meanEnergy(time, 2.0) - track.meanEnergy(max(time - 2, 0.0), 2.0)).mixUnit()
        val reference = track.meanEnergy(if (incoming) max(time + spanB - 1, time) else time, 1.0)
        private val times = DoubleArray(17) {
            time + if (incoming) contentDuration(length, rateB, 1.0, progress[it])
                else contentDuration(length, 1.0, rateA, progress[it])
        }
        val energy = DoubleArray(17) { track.value(track.energy, times[it]).toDouble() }
        val low = DoubleArray(17) { track.value(track.low, times[it]).toDouble() }
        val mid = DoubleArray(17) { track.value(track.mid, times[it]).toDouble() }
        val high = DoubleArray(17) { track.value(track.high, times[it]).toDouble() }
        val loudness = DoubleArray(17) { track.value(track.loudness, times[it], -120f).toDouble() }
    }

    fun best(a: MixAnalysis, b: MixAnalysis, outgoing: Double, incoming: Double,
             end: Double, skipQuiet: Boolean): MixCandidate? {
        val target = end - spanA
        val latest = minOf(incoming * .25, 48.0, incoming - spanB - .25)
        if (target <= 0 || latest < 0) return null
        val first = a.candidates()
        val second = b.candidates()
        if (first.isEmpty() || second.isEmpty()) return null
        val earliest = maxOf(outgoing * .52, target - max(length * 2, 24.0), a.regionStart)
        val exits = first.filter { it.time in earliest..(target + .08) }
            .ifEmpty { first.filter { it.time <= target + .08 }.takeLast(48) }
        val entries = second.filter { it.time in 0.0..(latest + .08) }.ifEmpty { listOf(Beat(0.0, 0)) }
            .map { Signal(it, b, true) }
        var winner: MixCandidate? = null
        for (exit in exits) {
            val left = Signal(exit, a, false)
            val timing = min(abs(left.time - target) / max(length * 1.75, 12.0), 1.0)
            val quietA = max(.12 - left.opening, 0.0) / .12
            for (right in entries) {
                val phrase = (left.phrase + right.phrase) / 2
                val boundary = 1 - (left.boundary + right.boundary) / 2
                val contour = (left.contour + right.contour) / 2
                val quietB = if (skipQuiet) max(.2 - right.opening, 0.0) / .2 else 0.0
                val tempo = min(abs(rateB - 1) / .08, 1.0)
                val score = timing * .25 + phrase * .08 + boundary * .19 + contour * .13 +
                    quietB * .09 + quietA * .05 + overlap(left, right) * .17 + tempo * .04
                if (winner == null || score < winner.score) winner = MixCandidate(left.time, right.time, score)
            }
        }
        return winner
    }

    private fun overlap(a: Signal, b: Signal): Double {
        var continuity = 0.0
        var bass = 0.0
        var mids = 0.0
        var spectral = 0.0
        var loudness = 0.0
        for (i in progress.indices) {
            val x = gainA[i]
            val y = gainB[i]
            val gain = min(x, y)
            val expected = a.reference + (b.reference - a.reference) * progress[i]
            continuity += min(abs(a.energy[i] * x + b.energy[i] * y - expected), 1.0)
            bass += min(a.low[i] * x, b.low[i] * y)
            mids += min(max(a.mid[i] - .3, 0.0) * a.energy[i] * x, max(b.mid[i] - .3, 0.0) * b.energy[i] * y)
            spectral += (abs(a.low[i] - b.low[i]) + abs(a.mid[i] - b.mid[i]) + abs(a.high[i] - b.high[i])) * gain
            if (a.loudness[i].isFinite() && b.loudness[i].isFinite())
                loudness += min(abs(a.loudness[i] - b.loudness[i]) / 18, 1.0) * gain
        }
        return min(continuity / 17 * .36 + bass / 17 * .22 + mids / 17 * .17 +
            spectral / 17 * .1 + loudness / 17 * .15, 1.0)
    }
}
