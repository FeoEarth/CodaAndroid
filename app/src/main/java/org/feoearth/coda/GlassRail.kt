// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt

/** A drag owns placement directly. On release the spring starts at the last visible point. */
@Stable
internal class RailPosition(initial: Float) {
    val spring = Animatable(initial, visibilityThreshold = .001f)
    var finger by mutableStateOf<Float?>(null)
    var released by mutableStateOf<Float?>(null)
    var gestureEnd by mutableIntStateOf(0)
        private set
    val value get() = finger ?: released ?: spring.value
    val dragging by derivedStateOf { finger != null }
    fun release() {
        released = finger
        finger = null
        gestureEnd++
    }
}

@Composable
internal fun rememberRailPosition(target: Float, steps: Int = 1): RailPosition {
    val position = remember(steps) { RailPosition(target) }
    val reduced = LocalReducedMotion.current
    LaunchedEffect(position, target, position.dragging, position.gestureEnd, reduced) {
        if (!position.dragging) {
            position.released?.let { position.spring.snapTo(it) }
            position.released = null
            if (position.spring.value != target) {
                if (reduced) position.spring.snapTo(target)
                else position.spring.animateTo(target, if (steps == 1) CodaMotion.thumb else CodaMotion.settle)
            }
        }
    }
    return position
}

internal fun railPosition(x: Float, width: Int, count: Int, rtl: Boolean): Float {
    val fraction = (x / width.coerceAtLeast(1)).coerceIn(0f, 1f)
    return ((if (rtl) 1f - fraction else fraction) * count - .5f).coerceIn(0f, count - 1f)
}

/**
 * A tap belongs to the accessible button. Take over only on horizontal intent.
 * Settle from the last drawn position, but choose using the actual up sample.
 * A single cell is a switch with its thumb inset by half the track height.
 */
@Composable
internal fun Modifier.railDrag(
    position: RailPosition, rtl: Boolean, cells: Int, liveFrom: Int? = null,
    hold: ((Float?) -> Unit)? = null, select: (Int) -> Unit,
): Modifier {
    val choose by rememberUpdatedState(select)
    val preview by rememberUpdatedState(hold)
    val active by rememberUpdatedState(liveFrom)
    return pointerInput(position, rtl, cells) {
        awaitEachGesture {
            val down = awaitFirstDown(pass = PointerEventPass.Initial)
            val bounds = size
            fun slot(x: Float): Float {
                if (cells > 1) return railPosition(x, bounds.width, cells, rtl)
                val fraction = ((x - bounds.height * .5f) / (bounds.width - bounds.height).coerceAtLeast(1)).coerceIn(0f, 1f)
                return if (rtl) 1f - fraction else fraction
            }
            var horizontal = false
            val live = active != null
            var last = active ?: -1
            preview?.invoke(slot(down.position.x))
            try {
                while (true) {
                    val changes = awaitPointerEvent(PointerEventPass.Initial).changes
                    val change = changes.singleOrNull() ?: break
                    if (change.id != down.id || change.isConsumed) break
                    if (size != bounds) {
                        preview?.invoke(null)
                        cancelRailTap(change)
                        break
                    }
                    if (!horizontal) {
                        val travel = change.position - down.position
                        if (travel.getDistance() <= viewConfiguration.touchSlop) {
                            if (!change.pressed) {
                                // Let selectable handle the tap before dropping its touch preview.
                                awaitPointerEvent(PointerEventPass.Final)
                                break
                            }
                            continue
                        }
                        if (abs(travel.y) >= abs(travel.x)) {
                            preview?.invoke(null)
                            cancelRailTap(change)
                            break
                        }
                        horizontal = true
                    }
                    change.consume()
                    val at = slot(change.position.x)
                    if (change.pressed) position.finger = at
                    val next = at.roundToInt()
                    if ((live || !change.pressed) && last != next) {
                        last = next
                        choose(next)
                    }
                    if (!change.pressed) break
                }
            } finally {
                if (position.dragging) position.release()
                preview?.invoke(null)
            }
        }
    }
}

// Leave all motion to the scrolling parent. If nobody claimed the gesture, stop
// selectable/toggleable from interpreting a vertical swipe within its bounds as a tap.
private suspend fun AwaitPointerEventScope.cancelRailTap(change: PointerInputChange) {
    var pointer = change
    while (pointer.pressed) {
        if (awaitPointerEvent(PointerEventPass.Final).changes.any { it.isConsumed }) return
        pointer = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: return
    }
    pointer.consume()
}

@Composable
internal fun SettingsSwitch(checked: Boolean, enabled: Boolean, interaction: MutableInteractionSource, change: (Boolean) -> Unit) {
    val position = rememberRailPosition(if (checked) 1f else 0f)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val off = MaterialTheme.colorScheme.onSurface.copy(alpha = .16f)
    val gesture = if (!enabled) Modifier else Modifier.railDrag(position, rtl, cells = 1) { index ->
        if ((index == 1) != checked) change(index == 1)
    }
    val ring = if (focused && !LocalTvEnvironment.current.active) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, CircleShape) else Modifier
    Box(Modifier.size(50.dp, 30.dp).then(ring).then(gesture).graphicsLayer { alpha = if (enabled) 1f else .47f },
        contentAlignment = Alignment.CenterStart) {
        // Keep the control and its source siblings, even inside a cached LazyColumn item.
        GlassScene {
            Spacer(Modifier.matchParentSize().glassSource().drawBehind {
                drawRoundRect(lerp(off, CodaRed, position.value.coerceIn(0f, 1f)), cornerRadius = CornerRadius(size.height / 2f))
            })
            CompatibleGlassSurface(Modifier.offset {
                IntOffset((2.dp.toPx() + 20.dp.toPx() * position.value).roundToInt(), 0)
            }.size(26.dp), CircleShape, GlassRole.Handle, underlay = LocalInlineGlass.current, dragging = { pressed || position.dragging })
        }
    }
}
