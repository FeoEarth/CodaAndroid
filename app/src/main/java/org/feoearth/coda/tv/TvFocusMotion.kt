// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Shared real-time touch-tilt channel fed by WebSocket `touch_tilt` frames from the
 * Apple TV-style touchpad so the currently focused card on TV subtly tilts along the thumb vector.
 */
internal object TvRemoteTouchTilt {
    private val mutableTilt = MutableStateFlow(Offset.Zero)
    val state: StateFlow<Offset> = mutableTilt.asStateFlow()

    fun update(nx: Float, ny: Float, active: Boolean) {
        if (!active) {
            mutableTilt.value = Offset.Zero
            return
        }
        val safeX = if (nx.isFinite()) nx.coerceIn(-1f, 1f) else 0f
        val safeY = if (ny.isFinite()) ny.coerceIn(-1f, 1f) else 0f
        mutableTilt.value = Offset(safeX, safeY)
    }

    fun clear() {
        mutableTilt.value = Offset.Zero
    }
}

internal data class TvFocusTarget(
    val id: Any,
    val bounds: Rect,
    val cornerRadiusPx: Float,
    val scale: Float,
)

/**
 * Tracks the currently focused TV surface in root coordinates so a single lightweight
 * Liquid Glass focus ring can glide between items and track scrolling without an extra outline.
 */
@Stable
internal class TvFocusMotionState(
    val hostView: Any? = null,
) {
    var target by mutableStateOf<TvFocusTarget?>(null)
        private set

    var tilt by mutableStateOf(Offset.Zero)
        private set

    internal val smoothedTiltX = Animatable(0f)
    internal val smoothedTiltY = Animatable(0f)

    fun reportFocused(id: Any, bounds: Rect, cornerRadiusPx: Float, scale: Float) {
        if (bounds.width <= 0f || bounds.height <= 0f) return
        val next = TvFocusTarget(id, bounds, cornerRadiusPx, scale)
        if (target != next) target = next
    }

    fun reportBlurred(id: Any) {
        if (target?.id === id) target = null
    }

    fun updateTilt(next: Offset) {
        if (tilt != next) tilt = next
    }

    fun clear() {
        target = null
        tilt = Offset.Zero
    }
}

internal val LocalTvFocusMotion = compositionLocalOf<TvFocusMotionState?> { null }

/** Menus and sheets have separate Compose roots. Each window owns just one moving ring. */
@Composable
internal fun BoxScope.TvWindowFocus(content: @Composable () -> Unit) {
    if (!LocalTvEnvironment.current.active) {
        content()
        return
    }
    val view = LocalView.current
    val motion = remember(view) { TvFocusMotionState(view) }
    CompositionLocalProvider(LocalTvFocusMotion provides motion, content = content)
    TvGlidingFocusOverlay(motion, Modifier.matchParentSize())
}

internal fun TvFocusTarget.frame(): Rect {
    val half = bounds.size * (scale * .5f)
    return Rect(bounds.center - Offset(half.width, half.height), bounds.center + Offset(half.width, half.height))
}

private class DrawnFocus {
    var frame: Rect? = null
    var radius = 0f
}

/** Animate a focus transfer once. Layout changes (including list scroll) follow the live
 * destination in the draw pass, without restarting a spring on every frame. */
@Composable
internal fun TvGlidingFocusOverlay(
    state: TvFocusMotionState,
    modifier: Modifier = Modifier,
) {
    val tv = LocalTvEnvironment.current
    val reduced = LocalReducedMotion.current || tv.lowEndTv
    if (reduced || TvRemoteCursor.visible || !LocalWindowInfo.current.isWindowFocused) return

    val colors = MaterialTheme.colorScheme
    val dark = colors.isDarkAppearance()
    val strokeColor = if (dark) Color.White else colors.primary
    val density = LocalDensity.current
    val strokePx = with(density) { 2.4.dp.toPx() }
    val maxTiltPx = with(density) { 4.5.dp.toPx() }
    val maxDistance = with(density) { 520.dp.toPx() }
    val id by remember(state) { derivedStateOf { state.target?.id } }
    if (id == null) return
    val last = remember(state) { DrawnFocus() }
    val origin = remember(id) { last.frame }
    val startRadius = remember(id) { last.radius }
    val glide = remember(id) { Animatable(if (origin == null) 1f else 0f) }
    LaunchedEffect(glide) {
        if (origin != null) glide.animateTo(1f, tween(165, easing = LinearOutSlowInEasing))
    }

    val rawTilt = state.tilt
    LaunchedEffect(rawTilt) {
        val tiltSpec = spring<Float>(dampingRatio = 0.82f, stiffness = 320f)
        coroutineScope {
            launch { state.smoothedTiltX.animateTo(rawTilt.x, tiltSpec) }
            launch { state.smoothedTiltY.animateTo(rawTilt.y, tiltSpec) }
        }
    }

    var hostOrigin by remember { mutableStateOf(Offset.Zero) }
    Canvas(modifier = modifier.fillMaxSize().zIndex(8f).onGloballyPositioned {
        hostOrigin = it.positionInRoot()
    }) {
        val target = state.target ?: return@Canvas
        if (target.id !== id) return@Canvas
        val destination = target.frame().translate(-hostOrigin)
        val progress = if (origin == null || (origin.center - destination.center).getDistance() > maxDistance)
            1f else glide.value
        val frame = if (origin == null) destination else lerp(origin, destination, progress)
        val w = frame.width
        val h = frame.height
        if (w <= 1f || h <= 1f) return@Canvas
        last.frame = frame
        last.radius = startRadius + (target.cornerRadiusPx * target.scale - startRadius) * progress
        val nx = state.smoothedTiltX.value
        val ny = state.smoothedTiltY.value
        val x = frame.left + nx * maxTiltPx
        val y = frame.top + ny * maxTiltPx
        val r = last.radius.coerceIn(0f, minOf(w, h) * 0.5f)
        val corner = CornerRadius(r, r)
        drawRoundRect(strokeColor.copy(alpha = .08f), Offset(x, y), Size(w, h), corner)

        // Specular Liquid Glass rim gradient tilted with thumb parallax
        val rimBrush = Brush.linearGradient(
            colors = listOf(
                strokeColor.copy(alpha = 0.96f),
                strokeColor.copy(alpha = 0.62f),
                strokeColor.copy(alpha = 0.92f),
            ),
            start = Offset(x + w * (0.25f + nx * 0.25f), y),
            end = Offset(x + w * (0.75f - nx * 0.25f), y + h),
        )
        drawRoundRect(
            brush = rimBrush,
            topLeft = Offset(x, y),
            size = Size(w, h),
            cornerRadius = corner,
            style = Stroke(width = strokePx),
        )
    }
}
