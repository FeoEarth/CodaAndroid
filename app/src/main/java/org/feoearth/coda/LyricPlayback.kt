// SPDX-License-Identifier: GPL-3.0-only
// Timeline and clock adapted from Coda's LyricsCursor, LyricPlaybackTimeline and LyricPlaybackClock.
// See ThirdPartyNotices/MeloX.md.
package org.feoearth.coda

import java.util.TreeMap
import java.util.TreeSet
import kotlin.math.abs

internal data class LyricPlaybackClock(
    val revision: Int = 0,
    val rate: Double = 0.0,
    private val anchor: Double = 0.0,
    private val sampledAt: Long = 0L,
    private val duration: Double = 0.0,
    val resource: String? = null,
    private val correction: Double = 0.0,
) {
    fun position(atNanos: Long): Double {
        val elapsed = elapsed(atNanos) * rate
        // Absorb a delayed position report gradually, including through a display rotation.
        // At most 30% correction per media second keeps the projected clock increasing.
        val adjustment = if (correction == 0.0) 0.0 else
            correction * (1.0 - elapsed * .30 / abs(correction)).coerceIn(0.0, 1.0)
        val projected = anchor + elapsed + adjustment
        return if (duration > 0) projected.coerceAtMost(duration) else projected
    }

    fun atEnd(atNanos: Long) = duration > 0 && position(atNanos) >= duration

    fun resample(
        position: Double, rate: Double, duration: Double, atNanos: Long, discontinuity: Boolean,
        resource: String? = this.resource,
    ): LyricPlaybackClock {
        // Position is always relative to this source, including a handoff into an already-running deck.
        if (!position.isFinite() || atNanos < sampledAt) return this
        val jump = discontinuity || resource != this.resource
        val nextRate = rate.takeIf { it.isFinite() && it > 0 } ?: 0.0
        val projected = this.position(atNanos)
        val drift = position - projected
        // Slew the small reporting jitter. A real seek (even a short one) must replace the anchor.
        val continuous = !jump && nextRate > 0 && nextRate == this.rate && !atEnd(atNanos)
        val corrected = if (continuous && abs(drift) < .12) {
            projected + maxOf(drift * .08, -elapsed(atNanos) * this.rate * .5)
        } else position
        val nextAnchor = corrected.coerceAtLeast(0.0)
        val nextDuration = duration.takeIf(Double::isFinite) ?: 0.0
        if (!jump && nextRate == 0.0 && this.rate == 0.0 &&
            nextAnchor == this.anchor && nextDuration == this.duration) {
            return this
        }
        return LyricPlaybackClock(
            if (jump) revision + 1 else revision, nextRate, nextAnchor,
            atNanos, nextDuration, resource,
            if (continuous && abs(drift) in .12.. .35) -drift else 0.0,
        )
    }

    private fun elapsed(atNanos: Long): Double = (atNanos - sampledAt).coerceAtLeast(0) / 1e9
}

internal data class LyricPlaybackPosition(
    val focus: Int = -1,
    val active: Set<Int> = emptySet(),
    val nextTransition: Double? = null,
)

/** Precompute the line-change boundaries. A display frame only searches the resulting timeline. */
internal class LyricPlaybackTimeline(private val lines: List<LyricLine>) {
    private class Boundary {
        val entering = mutableListOf<Int>()
        val leaving = mutableListOf<Int>()
    }

    val advance = if (lines.any { !it.isInterlude && it.hasRenderableTiming }) 0.0 else .2
    private val starts = DoubleArray(lines.size) { lines[it].time / 1000.0 }
    private val ends = lines.mapIndexed { index, line ->
        line.duration?.takeIf { it > 0 }?.let { (line.time.toDouble() + it) / 1000.0 }
    }
    private val times: DoubleArray
    private val positions: List<LyricPlaybackPosition>
    private val beforeStart: LyricPlaybackPosition
    private val nextFocus: IntArray

    init {
        val boundaries = TreeMap<Double, Boundary>()
        for (index in lines.indices) {
            boundaries.getOrPut(starts[index], ::Boundary).entering.add(index)
            ends[index]?.let { boundaries.getOrPut(it, ::Boundary).leaving.add(index) }
        }
        times = boundaries.keys.toDoubleArray()
        beforeStart = LyricPlaybackPosition(nextTransition = times.firstOrNull())
        val active = TreeSet<Int>()
        val owners = IntArray(lines.size) { it }
        val lineSynced = mutableSetOf<Int>()
        var latest = -1
        fun primary(index: Int) = !lines[index].background && lines[index].agent?.flipped != true
        positions = boundaries.values.mapIndexed { step, boundary ->
            for (index in boundary.leaving) active.remove(index)
            if (boundary.entering.any { !lines[it].background }) {
                for (index in lineSynced) active.remove(index)
                lineSynced.clear()
            }
            // Evaluate all simultaneous primary entries before assigning a secondary owner.
            for (index in boundary.entering) {
                latest = index
                active.add(index)
                if (ends[index] == null) lineSynced.add(index)
            }
            // Keep a single chronological order even when one simultaneous voice is line-synced.
            val selection = if (active.isEmpty()) setOf(latest) else active.toSet()
            val lead = selection.lastOrNull(::primary)
            val foreground = selection.lastOrNull { !lines[it].background }
            for (index in boundary.entering) {
                if (primary(index)) continue
                val previous = selection.lastOrNull { it < index && !lines[it].background }
                owners[index] = lead ?: previous?.let { owners[it] } ?: index
            }
            // A backing line may precede its simultaneous flipped soloist in provider order.
            if (foreground != null) for (index in boundary.entering) {
                if (lines[index].background) owners[index] = lead ?: owners[foreground]
            }
            val focus = lead ?: owners[foreground ?: selection.last()]
            LyricPlaybackPosition(focus, selection, times.getOrNull(step + 1))
        }
        // An overlapping phrase can return focus at its end, or join without moving the list.
        nextFocus = IntArray(times.size) { times.size }
        for (step in times.lastIndex - 1 downTo 0) {
            nextFocus[step] = if (positions[step].focus == positions[step + 1].focus) nextFocus[step + 1] else step + 1
        }
    }

    private fun stepAt(time: Double): Int {
        // Adding the line lead or a user offset can round an exact millisecond just below its boundary.
        val boundary = times.binarySearch(time + advance + 1e-9)
        return if (boundary >= 0) boundary else -boundary - 2
    }

    fun position(time: Double): LyricPlaybackPosition = positions.getOrElse(stepAt(time)) { beforeStart }

    fun timeUntilFollowingLine(index: Int, time: Double, rate: Double): Double? {
        if (rate <= 0 || !rate.isFinite() || !time.isFinite()) return null
        val step = stepAt(time)
        if (positions.getOrNull(step)?.focus != index) return 0.0
        return times.getOrNull(nextFocus[step])?.let { ((it - time - advance) / rate).coerceAtLeast(0.0) }
    }

    fun timedWordGap(previous: Int, target: Int): Double? {
        val end = ends.getOrNull(previous) ?: return null
        if (ends.getOrNull(target) == null ||
            !lines[previous].hasPlayableWordTiming || !lines[target].hasPlayableWordTiming || lines[previous].isInterlude || lines[target].isInterlude) return null
        return starts[target] - end
    }
}

/** Display-only, bounded silence. Never add generated rows to a provider document or cache. */
internal fun lyricDisplayRows(lines: List<LyricLine>): List<LyricLine> {
    var lastEnd = 0L
    var rows: MutableList<LyricLine>? = null
    for ((index, line) in lines.withIndex()) {
        val gap = line.time - lastEnd
        if (gap in 5_000..120_000 && index > 0 && !line.isInterlude && !line.background &&
            lines[index - 1].hasPlayableWordTiming && !lines[index - 1].isInterlude &&
            lines[index - 1].syllables.all { it.timing != LyricTimingOrigin.Inferred }) {
            if (rows == null) rows = lines.take(index).toMutableList()
            rows += LyricLine(lastEnd, "… … …", duration = gap,
                syllables = listOf(LyricSyllable(lastEnd, gap, "… … …", LyricTimingOrigin.Interlude)))
        }
        rows?.add(line)
        lastEnd = maxOf(lastEnd, line.time + (line.duration ?: 0))
    }
    return rows ?: lines
}
