// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from the iOS spring and focus movement in Coda's AppleMusicLyricsColumn.
// See ThirdPartyNotices/MeloX.md.
package org.feoearth.coda

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

internal const val LyricFocusAnchor = .36f

internal data class LyricRowAppearance(val alpha: Float, val blur: Float, val scale: Float) {
    companion object {
        fun resolve(
            distance: Int,
            active: Boolean,
            browsing: Boolean,
            seek: Boolean,
            sharp: Boolean,
            tvPureLyrics: Boolean = false,
        ): LyricRowAppearance {
            val selected = active || seek
            if (tvPureLyrics) {
                val alpha = when {
                    selected -> 1f
                    browsing || sharp -> .78f
                    distance < 0 -> maxOf(.16f, .28f - abs(distance) * .04f)
                    else -> maxOf(.18f, .50f - abs(distance) * .08f)
                }
                val blur = when {
                    selected || browsing || sharp -> 0f
                    distance < 0 -> minOf(6.5f, abs(distance) * 1.35f)
                    else -> minOf(6.0f, abs(distance) * 1.25f)
                }
                val scale = when {
                    selected -> 1f
                    browsing -> .94f
                    else -> .86f
                }
                return LyricRowAppearance(alpha, blur, scale)
            }
            val alpha = when {
                selected -> 1f
                browsing || sharp -> .72f
                distance < 0 -> .30f
                else -> maxOf(.30f, .58f - abs(distance) * .055f)
            }
            val blur = if (selected || browsing || sharp) 0f else minOf(3.5f, abs(distance) * .65f)
            return LyricRowAppearance(alpha, blur, if (selected || browsing) 1f else .98f)
        }
    }
}

internal class LyricFollowSpring private constructor(frequency: Double, dampingRatio: Double) {
    private val attenuation = frequency * dampingRatio
    private val oscillation = frequency * sqrt(1 - dampingRatio * dampingRatio)
    val duration = ln(hypot(1.0, attenuation / oscillation) / .005) / attenuation

    fun progress(fraction: Double): Float {
        if (fraction >= 1) return 1f
        val time = fraction.coerceAtLeast(0.0) * duration
        val remaining = exp(-attenuation * time) * (cos(oscillation * time) + attenuation / oscillation * sin(oscillation * time))
        return (1 - remaining).toFloat()
    }

    companion object {
        val LineChange = LyricFollowSpring(frequency = 10.0, dampingRatio = .9)

        fun timedWord(gap: Double): LyricFollowSpring {
            val progress = if (gap.isNaN()) 0.0 else ((gap - .20) / .55).coerceIn(0.0, 1.0)
            val period = .48 + progress * .27
            return LyricFollowSpring(frequency = 2 * PI / period, dampingRatio = .90 - progress * .12)
        }
    }
}

internal class LyricCascade(
    val distance: Float,
    orderedRows: List<Int>,
    val spring: LyricFollowSpring,
    remaining: Double?,
    origin: Int? = null,
    carriedOffset: (Int) -> Float,
) {
    private data class Row(val initialOffset: Float, val lag: Float)

    private val delayStep = if (distance < 0) .025 else .05
    // MeloX begins forward staggering at the old focus. Faded rows above it move together.
    private val first = if (distance > 0 && origin != null) orderedRows.indexOf(origin).coerceAtLeast(0) else 0
    private val rows = orderedRows.mapIndexed { slot, index ->
        val order = slot - first
        val delay = (order - 1).coerceAtLeast(0) * delayStep
        index to Row(carriedOffset(index), (delay / spring.duration).coerceAtMost(.8).toFloat())
    }.toMap()
    private val fullDuration = spring.duration + (orderedRows.size - first - 2).coerceAtLeast(0) * delayStep
    val duration = minOf(fullDuration, remaining?.times(.8) ?: fullDuration)

    fun offset(index: Int, progress: Float): Float {
        val row = rows[index] ?: return 0f
        val p = progress.coerceIn(0f, 1f)
        if (p <= 0) return row.initialOffset
        if (p >= 1) return 0f
        val rowProgress = p * p / (p + row.lag * (1 - p))
        return distance * (p - rowProgress) + row.initialOffset * (1 - rowProgress)
    }
}

internal class LyricScrollVisibility {
    private var distance = 0f
    private var visible = true

    fun begin(interfaceVisible: Boolean) {
        distance = 0f
        visible = interfaceVisible
    }

    fun update(offsetDelta: Float, hideThreshold: Float): Boolean? {
        if (!offsetDelta.isFinite() || !hideThreshold.isFinite()) return null
        if (offsetDelta < 0) {
            distance = 0f
            if (visible) return null
            visible = true
            return true
        }
        if (offsetDelta <= 0 || !visible) return null
        distance += offsetDelta
        if (distance < hideThreshold.coerceAtLeast(1f)) return null
        distance = 0f
        visible = false
        return false
    }
}

internal class LyricSeekFeedback(val index: Int, val revision: Int, val rowKey: String? = null)

internal data class LyricFollowRequest(
    val index: Int, val revision: Int, val offset: Long, val tap: LyricSeekFeedback?, val browsing: Boolean,
    val anchor: Int? = null, val layout: Any? = null,
)

internal data class LyricFollowStep(
    val target: Int? = null, val origin: Int? = null, val animated: Boolean = false, val manual: Boolean = false,
)

/** Ignore acknowledgements before collectLatest can cancel an in-flight spring. A step
 * without a target cancels motion, while no step leaves the current animation alone. */
internal class LyricFollowHistory {
    private var previous: LyricFollowRequest? = null

    fun update(request: LyricFollowRequest?): LyricFollowStep? {
        val old = previous
        previous = request
        if (request == null) return LyricFollowStep()
        val sameLine = old != null && old.index == request.index && old.offset == request.offset
        val jumped = request.tap == null && (old == null || old.revision != request.revision || old.offset != request.offset)
        if (request.browsing) {
            if (old == null || !old.browsing) return LyricFollowStep()
            if (!jumped || sameLine) return null
            // An explicit seek to a different line ends the hold immediately.
            previous = request.copy(browsing = false)
        } else if (sameLine && old?.browsing == false && request.tap == null) {
            if (request.layout === old.layout && (request.anchor == null || request.anchor == old.anchor)) return null
            // A mounted visual line or a changed paragraph height is a new
            // destination, even when the underlying lyric index is unchanged.
            return LyricFollowStep(request.index.coerceAtLeast(0), animated = !jumped)
        }
        return LyricFollowStep(
            target = request.index.coerceAtLeast(0),
            origin = old?.takeIf { !it.browsing && request.tap == null && !jumped }?.index,
            animated = !jumped && request.index >= 0,
            manual = request.tap != null,
        )
    }
}
