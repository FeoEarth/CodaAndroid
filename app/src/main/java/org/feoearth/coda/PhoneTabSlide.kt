// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.animation.core.Animatable
import kotlin.math.roundToInt

/** Coordinates are in page widths. Retargeting preserves the exact strip
 * position instead of resetting the old pair to the start of its animation. */
internal class PhoneTabSlide private constructor(
    val target: PhoneTab, val pages: List<PhoneTab>, start: Float,
) {
    constructor(tab: PhoneTab) : this(tab, listOf(tab), 0f)

    val position = Animatable(start)
    val destination = pages.indexOf(target).toFloat()

    fun toward(next: PhoneTab): PhoneTabSlide = when {
        next in pages -> PhoneTabSlide(next, pages, position.value)
        next.ordinal > target.ordinal -> PhoneTabSlide(next, pages + next, position.value)
        else -> PhoneTabSlide(next, listOf(next) + pages, position.value + 1f)
    }

    // Round the shared edge once. Rounding each page separately introduces a seam.
    fun startPixel(width: Int) = -(width * position.value).roundToInt()
}
