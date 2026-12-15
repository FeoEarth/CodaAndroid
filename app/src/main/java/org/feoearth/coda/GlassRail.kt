// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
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
            if (reduced) position.spring.snapTo(target)
            else position.spring.animateTo(target, if (steps == 1) CodaMotion.thumb else CodaMotion.settle)
        }
    }
    return position
}

internal fun railPosition(x: Float, width: Int, count: Int, rtl: Boolean): Float {
    val fraction = (x / width.coerceAtLeast(1)).coerceIn(0f, 1f)
    return ((if (rtl) 1f - fraction else fraction) * count - .5f).coerceIn(0f, count - 1f)
}

@Composable
internal fun SettingsSwitch(checked: Boolean, enabled: Boolean, interaction: MutableInteractionSource, change: (Boolean) -> Unit) {
    val position = rememberRailPosition(if (checked) 1f else 0f)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val commit by rememberUpdatedState(change)
    val current by rememberUpdatedState(checked)
    val off = MaterialTheme.colorScheme.onSurface.copy(alpha = .16f)
    val gesture = if (!enabled) Modifier else Modifier.pointerInput(position, rtl) {
        try {
            detectHorizontalDragGestures(
                onDragCancel = position::release,
                onDragEnd = {
                    val next = position.value >= .5f
                    position.release()
                    if (next != current) commit(next)
                },
            ) { change, _ ->
                val fraction = ((change.position.x - size.height * .5f) / (size.width - size.height).coerceAtLeast(1)).coerceIn(0f, 1f)
                position.finger = if (rtl) 1f - fraction else fraction
                change.consume()
            }
        } finally { if (position.dragging) position.release() }
    }
    val ring = if (focused) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, CircleShape) else Modifier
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
