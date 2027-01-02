// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import kotlin.math.roundToInt

/** IME is never a window-size class, player endpoint or navigation inset. */
internal val WindowInsets.Companion.codaSystemArea: WindowInsets
    @Composable get() = WindowInsets.systemBars.union(WindowInsets.displayCutout)

/** Player insets. While the player hides the system bars, the status-bar strip stays reserved at
 *  the top so pulling down from the top edge still reaches the system and reveals the status bar
 *  (and the strip never overlaps the drag handle). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun playerSafeArea(hideSystemBars: Boolean): WindowInsets {
    val area = WindowInsets.codaSystemArea
    return if (hideSystemBars) area.union(WindowInsets.statusBarsIgnoringVisibility.only(WindowInsetsSides.Top))
    else area
}

internal fun imeOverlap(window: Int, bottom: Int, ime: Int, bars: Int, gap: Int, height: Int): Int {
    if (window <= 0 || ime <= bars || bottom <= window - ime) return 0
    return (bottom - (window - ime) + gap).coerceIn(0, height)
}

/** A nested editor can end well above the window bottom. Measure only the
 * obscured part of its fixed viewport, directly in the system layout pass. */
@Composable
internal fun Modifier.avoidImeOverlap(active: Boolean = true, gap: Dp = 8.dp): Modifier {
    if (!active) return this
    val window = LocalWindowInfo.current.containerSize.height
    val ime = WindowInsets.ime
    val bars = WindowInsets.navigationBars
    var bottom by remember(window) { mutableIntStateOf(0) }
    return onGloballyPositioned {
        bottom = it.localToWindow(Offset(0f, it.size.height.toFloat())).y.roundToInt()
    }.layout { measurable, constraints ->
        val padding = imeOverlap(window, bottom, ime.getBottom(this), bars.getBottom(this),
            gap.roundToPx(), constraints.maxHeight)
        val child = measurable.measure(constraints.offset(vertical = -padding))
        layout(child.width, child.height + padding) { child.placeRelative(0, 0) }
    }
}
