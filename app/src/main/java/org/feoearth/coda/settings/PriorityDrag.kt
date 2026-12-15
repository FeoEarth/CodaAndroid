// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** One gesture, in the original layout's pixels. A platform and all its accounts occupy one slot. */
internal class PrioritySlots(val heights: List<Int>, gap: Int) {
    private val tops = heights.runningFold(0) { top, height -> top + height + gap }
    private fun span(index: Int) = tops[index + 1] - tops[index]

    fun hit(y: Float): Int = heights.indices.firstOrNull { y >= tops[it] && y < tops[it] + heights[it] } ?: -1

    /** Cross the centre of the next card with the moving group's leading edge. */
    fun destination(from: Int, delta: Float): Int {
        var target = from
        if (delta > 0f) {
            val bottom = tops[from] + heights[from] + delta
            while (target < heights.lastIndex && bottom >= tops[target + 1] + heights[target + 1] / 2f) target++
        } else {
            val top = tops[from] + delta
            while (target > 0 && top <= tops[target - 1] + heights[target - 1] / 2f) target--
        }
        return target
    }

    fun shift(index: Int, from: Int, to: Int): Float = when {
        index == from && to > from -> tops[to + 1] - tops[from + 1]
        index == from -> tops[to] - tops[from]
        index > from && index <= to -> -span(from)
        index < from && index >= to -> span(from)
        else -> 0
    }.toFloat()

    fun constrain(from: Int, delta: Float) = delta.coerceIn(shift(from, from, 0), shift(from, from, heights.lastIndex))
}

internal fun priorityEdgeSpeed(pointer: Float, top: Float, bottom: Float, band: Float): Float {
    val edge = minOf(band, (bottom - top) / 3f)
    if (edge <= 0f) return 0f
    val strength = when {
        pointer < top + edge -> (pointer - top - edge) / edge
        pointer > bottom - edge -> (pointer - bottom + edge) / edge
        else -> return 0f
    }.coerceIn(-1f, 1f)
    return strength * kotlin.math.abs(strength)
}

private val settleSpring = spring<Float>(dampingRatio = .84f, stiffness = 520f, visibilityThreshold = .25f)

/** Transient layer offsets only. The owner performs a single relative move on release. */
internal class PriorityDrag<K : Any>(
    private val scope: CoroutineScope,
    private val slots: PrioritySlots,
    val order: List<K>,
    private val from: Int,
    private val reduced: Boolean,
    var pointerY: Float,
) {
    val key = order[from]
    private var destination = from
    private var travel = 0f
    private var offset by mutableFloatStateOf(0f)
    private val slides = Array(order.size) { Animatable(0f) }
    private val lift = Animatable(if (reduced) 1f else 0f)
    private var liftJob: Job? = null
    var scrolling: Job? = null
    private var released: List<K>? = null
    val elevation get() = lift.value
    val scale get() = if (reduced) 1f else 1f + .023f * elevation

    init {
        if (!reduced) liftJob = scope.launch { lift.animateTo(1f, spring(.82f, 650f)) }
    }

    fun accepts(keys: List<K>) = keys == order || keys == released

    fun drag(delta: Float, scroll: Boolean = false) {
        if (released != null) return
        if (!scroll) pointerY += delta
        travel += delta
        offset = slots.constrain(from, travel)
        val target = slots.destination(from, offset)
        if (target != destination) displace(target)
    }

    private fun shift(index: Int) = slots.shift(index, from, destination)

    private fun displace(next: Int) {
        val old = destination
        destination = next
        for (i in minOf(old, next)..maxOf(old, next)) {
            if (i == from) continue
            val to = shift(i)
            if (to != slots.shift(i, from, old)) scope.launch {
                if (reduced) slides[i].snapTo(to) else slides[i].animateTo(to, settleSpring)
            }
        }
    }

    /** Once the store publishes the new order, compensate for the new measured base position. */
    fun translation(originalIndex: Int, moved: Boolean): Float {
        val displacement = if (originalIndex == from) offset else slides[originalIndex].value
        return displacement - if (moved) shift(originalIndex) else 0f
    }

    fun finish(commit: Boolean, move: (K, Int) -> Unit, settled: () -> Unit) {
        if (released != null) return
        scrolling?.cancel()
        liftJob?.cancel()
        if (!commit) displace(from)
        released = order.toMutableList().apply { add(destination, removeAt(from)) }
        if (destination != from) move(key, destination - from)
        if (reduced) {
            settled()
            return
        }
        scope.launch {
            coroutineScope {
                launch { lift.animateTo(0f, spring(.86f, 470f)) }
                animate(offset, shift(from), animationSpec = settleSpring) { value, _ -> offset = value }
            }
            settled()
        }
    }
}
