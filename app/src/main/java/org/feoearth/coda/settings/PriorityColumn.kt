// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitVerticalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.launch

private class PriorityViewport(val scroll: ScrollableState) {
    var coordinates: LayoutCoordinates? = null

    suspend fun follow(drag: PriorityDrag<*>, edge: Float, speed: Float) {
        scroll.scroll(MutatePriority.UserInput) {
            var previous = withFrameNanos { it }
            while (true) {
                val now = withFrameNanos { it }
                val seconds = (now - previous).coerceIn(0L, 40_000_000L) / 1_000_000_000f
                previous = now
                val bounds = coordinates?.takeIf { it.isAttached }?.boundsInRoot() ?: break
                val factor = priorityEdgeSpeed(drag.pointerY, bounds.top, bounds.bottom, edge)
                if (factor == 0f) continue
                val consumed = scrollBy(speed * factor * seconds)
                if (consumed != 0f) drag.drag(consumed, scroll = true)
            }
        }
    }
}

private val LocalPriorityViewport = compositionLocalOf<PriorityViewport?> { null }

@Composable
internal fun PriorityViewportHost(scroll: ScrollableState, content: @Composable (Modifier) -> Unit) {
    val viewport = remember(scroll) { PriorityViewport(scroll) }
    CompositionLocalProvider(LocalPriorityViewport provides viewport) {
        content(Modifier.onGloballyPositioned { viewport.coordinates = it })
    }
}

@Composable
internal fun AccountScrollColumn(maximum: Dp, gap: Dp, content: @Composable ColumnScope.() -> Unit) {
    val state = rememberScrollState()
    PriorityViewportHost(state) { viewport ->
        Column(Modifier.heightIn(max = maximum).then(viewport).verticalScroll(state),
            verticalArrangement = Arrangement.spacedBy(gap), content = content)
    }
}

private class PriorityMeasurements<K> {
    val heights = mutableMapOf<K, Int>()
    var coordinates: LayoutCoordinates? = null
}

/** The pointer target stays in the original layout while the painted layers move above it. */
@Composable
internal fun <K : Any> PriorityColumn(
    keys: List<K>, editing: Boolean, move: (K, Int) -> Unit,
    modifier: Modifier = Modifier, gap: Dp = 0.dp, liftedBackground: Color = Color.Transparent,
    row: @Composable ColumnScope.(Int, K) -> Unit,
) {
    if (keys.isEmpty()) return
    val enabled = editing && keys.size > 1
    val viewport = LocalPriorityViewport.current
    val haptic = LocalHapticFeedback.current
    val reduced = LocalReducedMotion.current
    val scope = rememberCoroutineScope()
    val commit by rememberUpdatedState(move)
    val bounds = remember(enabled, if (enabled) keys.toSet() else null) { PriorityMeasurements<K>() }
    var motion by remember(enabled, reduced) { mutableStateOf<PriorityDrag<K>?>(null) }
    val active = motion?.takeIf { it.accepts(keys) }
    val input = if (!enabled) Modifier else Modifier.onGloballyPositioned { bounds.coordinates = it }
        .pointerInput(keys, reduced, viewport, gap) {
            var held: PriorityDrag<K>? = null
            try {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val layout = bounds.coordinates?.takeIf { it.isAttached } ?: return@awaitEachGesture
                    val sizes = keys.map { bounds.heights[it] ?: return@awaitEachGesture }
                    val slots = PrioritySlots(sizes, gap.roundToPx())
                    val index = slots.hit(down.position.y)
                    if (index < 0) return@awaitEachGesture
                    val pointer = layout.localToRoot(down.position).y
                    val start = awaitVerticalTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                        ?: return@awaitEachGesture
                    val drag = PriorityDrag(scope, slots, keys, index, reduced, pointer)
                    held = drag
                    motion = drag
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    drag.drag(layout.localToRoot(start.position).y - pointer)
                    if (viewport != null) {
                        val edge = 64.dp.toPx()
                        val speed = 740.dp.toPx()
                        drag.scrolling = scope.launch { viewport.follow(drag, edge, speed) }
                    }
                    val released = verticalDrag(start.id) { change ->
                        change.consume()
                        drag.drag(layout.localToRoot(change.position).y - drag.pointerY)
                    }
                    held = null
                    drag.finish(released, commit) { if (motion === drag) motion = null }
                }
            } finally {
                // Losing a platform/source, changing posture or leaving edit mode invalidates a drag.
                held?.scrolling?.cancel()
                if (held != null && motion === held) motion = null
            }
        }
    val tv = LocalTvEnvironment.current.active
    Column(modifier.then(input), verticalArrangement = Arrangement.spacedBy(gap)) {
        keys.forEachIndexed { index, id ->
            key(id) {
                val measuring = if (!enabled) Modifier else Modifier
                    .onSizeChanged { bounds.heights[id] = it.height }
                    .semantics {
                        customActions = buildList {
                            if (index > 0) add(CustomAccessibilityAction("上移") { commit(id, -1); true })
                            if (index < keys.lastIndex) add(CustomAccessibilityAction("下移") { commit(id, 1); true })
                        }
                    }
                val motionLayer = if (active == null) Modifier else {
                    val original = if (active.order === keys) index else active.order.indexOf(id)
                    val moving = active.key == id
                    val moved = original != index
                    Modifier.zIndex(if (moving) 1f else 0f).graphicsLayer {
                        translationY = active.translation(original, moved)
                        if (moving) {
                            scaleX = active.scale
                            scaleY = active.scale
                            shadowElevation = 12.dp.toPx() * active.elevation
                            shape = RoundedCornerShape(16.dp)
                            clip = true
                        }
                    }.then(if (moving) Modifier.background(liftedBackground) else Modifier)
                }
                if (tv && enabled) {
                    Row(
                        Modifier.fillMaxWidth().then(measuring).then(motionLayer),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(gap)) { row(index, id) }
                        TvGlassIconButton(
                            icon = Icons.Default.KeyboardArrowUp,
                            label = "上移",
                            enabled = index > 0,
                            size = 38.dp,
                            iconSize = 18.dp,
                            onClick = { commit(id, -1) },
                        )
                        TvGlassIconButton(
                            icon = Icons.Default.KeyboardArrowDown,
                            label = "下移",
                            enabled = index < keys.lastIndex,
                            size = 38.dp,
                            iconSize = 18.dp,
                            onClick = { commit(id, 1) },
                        )
                    }
                } else {
                    Column(Modifier.fillMaxWidth().then(measuring).then(motionLayer),
                        verticalArrangement = Arrangement.spacedBy(gap)) { row(index, id) }
                }
            }
        }
    }
}
