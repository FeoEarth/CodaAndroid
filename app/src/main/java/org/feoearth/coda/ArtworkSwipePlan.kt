// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlin.math.abs

internal enum class ArtworkSkip(val sign: Int, val label: String) {
    Next(-1, "下一首"), Previous(1, "上一首")
}

// PlaybackQueue is already in effective play order, including shuffle and inserted songs.
internal data class ArtworkNeighbors(val current: String?, val previous: String?, val next: String?) {
    operator fun get(skip: ArtworkSkip) = if (skip == ArtworkSkip.Next) next else previous
}

internal fun PlaybackQueue.artworkNeighbors(trackId: String, fm: Boolean, repeatAll: Boolean): ArtworkNeighbors {
    val index = currentIndex
    if (slots.getOrNull(index)?.track?.id != trackId) return ArtworkNeighbors(null, null, null)
    val wrap = repeatAll && !fm && slots.size > 1
    return ArtworkNeighbors(
        currentId,
        if (fm) null else slots.getOrNull(index - 1)?.id ?: slots.lastOrNull()?.id?.takeIf { wrap },
        slots.getOrNull(index + 1)?.id ?: slots.firstOrNull()?.id?.takeIf { wrap },
    )
}

internal fun artworkHorizontal(dx: Float, dy: Float) = abs(dx) > abs(dy) * 1.2f

internal class ArtworkSwipePlan(val width: Float, density: Float, val neighbors: ArtworkNeighbors) {
    private val threshold = minOf(110f * density, width * .3f)
    val travel = width + 80f * density

    private fun direction(dx: Float) = if (dx < 0f) ArtworkSkip.Next else ArtworkSkip.Previous

    fun offset(dx: Float) = if (neighbors[direction(dx)] == null) dx * .3f else dx

    fun release(dx: Float, velocity: Float): ArtworkSkip? {
        if (width <= 0f || dx == 0f) return null
        val flick = dx * velocity > 0f && abs(dx + velocity * .2f) > width * .55f
        return direction(dx).takeIf { neighbors[it] != null && (abs(dx) > threshold || flick) }
    }
}

internal fun artworkSwipeScale(fraction: Float) = 1f - minOf(.06f, abs(fraction) * .08f)
internal fun artworkSwipeAlpha(fraction: Float) = (1f - abs(fraction) / 1.15f).coerceAtLeast(0f)
