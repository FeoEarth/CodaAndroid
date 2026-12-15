// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

@Composable
internal fun PlayerButton(
    icon: ImageVector, label: String, modifier: Modifier = Modifier, selected: Boolean = false, tint: Color = Color.White, enabled: Boolean = true,
    glyph: Dp = 21.dp, onClick: () -> Unit,
) {
    PlayerAction(modifier, selected, tint, enabled, onClick) {
        Icon(icon, label, Modifier.size(glyph), tint = tint.copy(alpha = if (enabled) tint.alpha else .4f))
    }
}

@Composable
internal fun PlayerAction(
    modifier: Modifier, selected: Boolean, tint: Color, enabled: Boolean, onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val reduced = LocalReducedMotion.current
    val scale by animateFloatAsState(if (pressed && !reduced) .95f else 1f,
        if (reduced) snap() else CodaMotion.press, label = "Player action press")
    val alpha by animateFloatAsState(if (selected) .16f else 0f,
        if (reduced) snap() else tween(200), label = "Player action selection")
    val shape = ContinuousArtworkShape(10.dp)
    Box(modifier.size(PlayerMetadataPlan.ActionSize).semantics { if (selected) this.selected = true }
        .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center) {
        Box(Modifier.size(38.dp).graphicsLayer { scaleX = scale; scaleY = scale }
            .background(tint.copy(alpha = alpha), shape)
            .then(if (focused) Modifier.border(1.dp, tint, shape) else Modifier), contentAlignment = Alignment.Center) {
            content()
        }
    }
}

internal fun sliderTime(fraction: Float, duration: Long) = (fraction.toDouble() * duration).roundToLong()

/** A pointer fraction has priority over a polled clock or a quantized hardware level. */
@Stable
internal class PlayerSliderState(private val holdOnRelease: Boolean = true) {
    private var preview by mutableStateOf<Float?>(null)
    val previewing by derivedStateOf { preview != null }
    var touching by mutableStateOf(false)
        private set

    fun elapsed(external: Long, duration: Long) = preview?.let { sliderTime(it, duration) } ?: external
    fun position(external: Float) = preview ?: external.coerceIn(0f, 1f)
    fun move(value: Float) {
        preview = value.coerceIn(0f, 1f)
        touching = true
    }
    fun release() {
        touching = false
        if (!holdOnRelease) preview = null
    }
    fun clear() {
        touching = false
        preview = null
    }
}

private fun Modifier.playerSliderGesture(
    state: PlayerSliderState, rtl: Boolean, begin: () -> Unit, preview: (Float) -> Unit,
    commit: (Float) -> Unit, cancel: () -> Unit,
): Modifier = pointerInput(state, rtl) {
    awaitEachGesture {
        val down = awaitFirstDown()
        val axis = SliderAxis(size.width, 0, 0, 0, rtl)
        var committed = false
        var horizontal = false
        begin()
        state.move(axis.fraction(down.position.x))
        try {
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.singleOrNull() ?: break
                if (change.id != down.id || change.isConsumed || size.width != axis.width) break
                val delta = change.position - down.position
                if (!horizontal && delta.getDistance() > viewConfiguration.touchSlop) {
                    if (abs(delta.y) >= abs(delta.x)) break
                    horizontal = true
                }
                val fraction = axis.fraction(change.position.x)
                state.move(fraction)
                if (!change.pressed) {
                    change.consume()
                    commit(fraction)
                    state.release()
                    committed = true
                    break
                }
                if (horizontal) {
                    change.consume()
                    preview(fraction)
                }
            }
        } finally {
            if (!committed) {
                state.clear()
                cancel()
            }
        }
    }
}

@Composable
internal fun PlayerSlider(
    state: PlayerSliderState, value: Float, label: String, thickness: Dp, modifier: Modifier = Modifier,
    enabled: Boolean = true, tint: Color = Color.White, height: Dp = 30.dp, steps: Int = 0,
    begin: () -> Unit = {}, preview: (Float) -> Unit = {}, cancel: () -> Unit = {}, commit: (Float) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovering by interaction.collectIsHoveredAsState()
    var focused by remember { mutableStateOf(false) }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val reduced = LocalReducedMotion.current
    DisposableEffect(state, enabled) { onDispose { state.clear() } }
    val showing = enabled && (state.touching || hovering)
    val visibility = updateTransition(showing, label = "Player thumb visibility")
    val reveal by visibility.animateFloat(transitionSpec = {
        if (reduced) snap() else if (targetState) CodaMotion.press else tween(155)
    }, label = "Player thumb size") { if (it) 1f else 0f }
    val present = showing || (!reduced && (visibility.currentState || visibility.isRunning))
    // Keep the just-committed fraction through the shrink, so a discrete hardware
    // step or a late playback sample cannot tug a visible thumb away from the finger.
    if ((!present || hovering) && state.previewing && !state.touching) {
        SideEffect { if (!state.touching) state.clear() }
    }
    val start by rememberUpdatedState(begin)
    val move by rememberUpdatedState(preview)
    val finish by rememberUpdatedState(commit)
    val abort by rememberUpdatedState(cancel)
    fun adjust(request: Float): Boolean {
        if (!enabled || state.touching || !request.isFinite()) return false
        val next = request.coerceIn(0f, 1f)
        if (next == value) return false
        state.clear()
        start()
        finish(next)
        return true
    }
    val gesture = if (enabled) Modifier.playerSliderGesture(state, rtl, { start() }, { move(it) }, { finish(it) }, { abort() })
        else Modifier
    val rail = rememberGlassScene(enabled = present)
    val background = inlineGlassScene
    Layout(
        modifier = modifier.fillMaxWidth().height(height).hoverable(interaction, enabled)
            .semantics(mergeDescendants = true) {
                contentDescription = label
                progressBarRangeInfo = ProgressBarRangeInfo(state.position(value), 0f..1f, steps)
                if (!enabled) disabled() else setProgress { adjust(it) }
            }
            .onKeyEvent { event ->
                if (!enabled || event.type != KeyEventType.KeyDown) return@onKeyEvent false
                val increment = if (steps > 0) 1f / (steps + 1) else .01f
                val next = when (event.key) {
                    Key.DirectionRight -> value + if (rtl) -increment else increment
                    Key.DirectionLeft -> value + if (rtl) increment else -increment
                    Key.DirectionUp -> value + increment
                    Key.DirectionDown -> value - increment
                    Key.MoveHome -> 0f
                    Key.MoveEnd -> 1f
                    else -> return@onKeyEvent false
                }
                adjust(next)
                true
            }.onFocusChanged { focused = it.isFocused }.focusable(enabled).then(gesture),
        content = {
            Spacer(Modifier.glassSource(scene = rail).drawBehind {
                val axis = SliderAxis(size.width.roundToInt(), 0, 0, 0, rtl)
                val h = thickness.toPx()
                val top = (size.height - h) / 2f
                val radius = CornerRadius(h / 2)
                drawRoundRect(tint.copy(alpha = .25f), Offset(0f, top), Size(size.width, h), radius)
                val start = axis.x(0f)
                val end = axis.x(state.position(value))
                drawRoundRect(tint, Offset(minOf(start, end), top), Size(abs(end - start), h), radius)
                if (focused) drawCircle(tint, h, Offset(end, size.height / 2))
            })
            if (present) CompatibleGlassSurface(
                Modifier.graphicsLayer {
                    val amount = if (reduced) 1f else reveal.coerceIn(0f, 1f)
                    alpha = amount
                    scaleX = .65f + .35f * amount
                    scaleY = .36f + .64f * amount
                }, CircleShape, GlassRole.PlayerThumb, scene = rail, underlay = background,
                dragging = { state.touching },
            )
        },
    ) { children, constraints ->
        val width = constraints.maxWidth
        val heightPx = constraints.maxHeight
        val axis = SliderAxis(width, 0, 0, 0, rtl)
        val track = children.first().measure(Constraints.fixed(width, heightPx))
        val thumb = children.getOrNull(1)?.measure(Constraints.fixed(
            minOf(27.dp.roundToPx(), width), minOf(19.dp.roundToPx(), heightPx)))
        layout(width, heightPx) {
            track.place(0, 0)
            if (thumb != null) {
                val center = axis.x(state.position(value))
                thumb.place((center - thumb.width / 2f).roundToInt(), (heightPx - thumb.height) / 2)
            }
        }
    }
}
