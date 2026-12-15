// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.round
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Window coordinates, including zero-width folds. The tablet sidebar may already cover the hinge. */
internal data class SettingsHinge(val bounds: IntRect, val vertical: Boolean) {
    fun pane(frame: IntRect): IntRect {
        if (bounds.right <= frame.left || bounds.left >= frame.right ||
            bounds.bottom <= frame.top || bounds.top >= frame.bottom) return frame
        if (vertical) {
            val left = bounds.left - frame.left
            val right = frame.right - bounds.right
            return when {
                right >= left && right > 0 -> frame.copy(left = bounds.right)
                left > 0 -> frame.copy(right = bounds.left)
                else -> frame
            }
        }
        val above = bounds.top - frame.top
        val below = frame.bottom - bounds.bottom
        return when {
            above >= below && above > 0 -> frame.copy(bottom = bounds.top)
            below > 0 -> frame.copy(top = bounds.bottom)
            else -> frame
        }
    }
}

/** Track posture only while a single-pane surface is on screen. No position reads on flat displays. */
@Composable
internal fun Modifier.avoidSeparatingHinge(): Modifier {
    val activity = LocalActivity.current ?: return this
    val hinges = remember(activity) {
        WindowInfoTracker.getOrCreate(activity).windowLayoutInfo(activity).map { info ->
            val fold = info.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull { it.isSeparating }
            fold?.bounds?.let {
                SettingsHinge(IntRect(it.left, it.top, it.right, it.bottom),
                    fold.orientation == FoldingFeature.Orientation.VERTICAL)
            }
        }.distinctUntilChanged()
    }
    val hinge = hinges.collectAsStateWithLifecycle(null).value ?: return this
    var origin by remember { mutableStateOf(IntOffset.Zero) }
    return onGloballyPositioned { origin = it.positionInWindow().round() }
        .layout { measurable, constraints ->
            val width = constraints.maxWidth
            val height = constraints.maxHeight
            val pane = hinge.pane(IntRect(origin.x, origin.y, origin.x + width, origin.y + height))
            val child = measurable.measure(Constraints.fixed(pane.width, pane.height))
            layout(width, height) { child.place(pane.left - origin.x, pane.top - origin.y) }
        }
}
