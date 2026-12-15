// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.delay
import kotlin.math.ceil

/** Reading and translation updates do not change the sung clock or the main graphemes. */
internal fun lyricBody(lines: List<LyricLine>) = lines.map { line ->
    if (line.translation == null && line.romanization == null && line.romanizationSyllables.isEmpty()) line
    else line.copy(translation = null, romanization = null, romanizationSyllables = emptyList())
}

internal class LyricInkTiming(
    line: LyricLine, showRomanization: Boolean,
    val glyphs: List<KaraokeGlyphTiming> = KaraokeTiming.glyphs(line),
) {
    val readings = if (showRomanization && line.romanization != null && line.romanizationSyllables.isNotEmpty()) {
        KaraokeTiming.glyphs(LyricLine(line.time, line.romanization, syllables = line.romanizationSyllables), reading = true)
    } else emptyList()
    val first = minOf(glyphs.minOfOrNull { it.beginsAt } ?: Double.POSITIVE_INFINITY,
        readings.minOfOrNull { it.beginsAt } ?: Double.POSITIVE_INFINITY)
    val last = maxOf(glyphs.maxOfOrNull { it.settledAt } ?: Double.NEGATIVE_INFINITY,
        readings.maxOfOrNull { it.settledAt } ?: Double.NEGATIVE_INFINITY)
}

internal data class LyricFocus(val focus: Int, val active: Set<Int>, val revision: Int, val offset: Long)

/** Cursor and glyph ink share one sample. A tick cannot read a time clamped to
 * a different row's first/last note, including while that row is leaving. */
internal class LyricFrame(
    val timeline: LyricPlaybackTimeline, clock: LyricPlaybackClock, offset: Long, now: Long = System.nanoTime(),
) {
    private val initialTime = clock.position(now) + offset / 1000.0
    var inkTime by mutableDoubleStateOf(initialTime)
        private set
    var cursor by mutableStateOf(timeline.position(initialTime).let { LyricFocus(it.focus, it.active, clock.revision, offset) })
        private set
    private var rate = clock.rate

    fun sample(clock: LyricPlaybackClock, offset: Long, at: Long): LyricPlaybackPosition {
        val projected = clock.position(at) + offset / 1000.0
        val current = cursor
        val continuous = current.revision == clock.revision && current.offset == offset &&
            clock.rate == rate && rate > 0
        // Guard against a frame timestamp just behind the latest player event.
        // Seeks, source changes, offset edits, pauses and real resyncs take precedence.
        val time = if (continuous && inkTime - projected in 0.0..0.12) inkTime else projected
        rate = clock.rate
        val position = timeline.position(time)
        if (current.focus != position.focus || current.revision != clock.revision ||
            current.offset != offset || current.active != position.active) {
            cursor = LyricFocus(position.focus, position.active, clock.revision, offset)
        }
        inkTime = time
        return position
    }

    suspend fun run(clock: LyricPlaybackClock, offset: Long, timing: List<Lazy<LyricInkTiming>>) {
        var now = System.nanoTime()
        while (true) {
            val position = sample(clock, offset, now)
            if (clock.rate <= 0 || clock.atEnd(now)) return
            val time = inkTime
            var animate = false
            var next = position.nextTransition?.minus(timeline.advance) ?: Double.POSITIVE_INFINITY
            if (timing.isNotEmpty()) for (index in position.active) {
                val ink = timing[index].value
                if (time >= ink.first && time < ink.last) animate = true
                if (time < ink.first) next = minOf(next, ink.first)
            }
            now = if (animate) {
                // Use the same display vsync timestamp as the scroll animation.
                withFrameNanos { maxOf(now, it) }
            } else {
                if (!next.isFinite()) return
                delay(ceil((next - time) * 1000 / clock.rate).toLong().coerceAtLeast(1))
                System.nanoTime()
            }
        }
    }
}
