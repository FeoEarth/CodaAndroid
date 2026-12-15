// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.animation.ValueAnimator
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File

@Composable
internal fun BoxWithConstraintsScope.PlayerBackdrop(
    shared: PlayerSharedLayout, renderer: FluidRenderer?, track: Track?, playing: Boolean,
    settled: Boolean, coverPage: Boolean, layout: NowPlayingLayout,
    safeWidth: Dp, safeHeight: Dp, bottomInset: Dp,
) {
    val motion = if (track != null && shared.style == PlayerMotionStyle.PhonePortrait &&
        layout == NowPlayingLayout.Portrait && maxWidth < maxHeight &&
        LocalFluidBackgroundSettings.current?.motionCover == true && !RuntimeSafety.mode.simpleGraphics &&
        !LocalReducedMotion.current && LocalView.current.isHardwareAccelerated
    ) rememberVideoCover(track, settled && coverPage) else null

    val display = motionCoverDisplay(motion?.ready == true, coverPage, settled, playing)
    val opacity = motion?.let {
        key(it) {
            val fade = animateFloatAsState(if (display.visible) 1f else 0f, tween(450), label = "Immersive cover")
            val anchors = shared.cover
            DisposableEffect(anchors) {
                anchors.motionOpacity = fade
                onDispose { anchors.motionOpacity = null }
            }
            fade
        }
    }
    val opaque = opacity != null && remember(opacity) { derivedStateOf { opacity.value == 1f } }.value
    val width = maxWidth
    val viewport = maxHeight
    Box(Modifier.fillMaxSize().then(shared.backgroundLayer).glassSource().background(Color.Black)) {
        if (!RuntimeSafety.mode.simpleGraphics && !opaque) {
            FluidArtwork(track?.id, track?.artwork, animate = settled, playing = playing, shader = renderer)
        }
        if (motion != null && opacity != null) key(motion) {
            val plan = PortraitPlayerPlan(safeWidth, safeHeight, false, playerMetadataText().height)
            val titleTop = viewport - bottomInset - plan.bottom - plan.metrics.overlayHeight - 12.dp - plan.metadataHeight
            val height = minOf(width * 4 / 3, viewport)
            MotionVideo(motion, display.playing, height, titleTop, opacity, shared.cover)
        }
    }
}

@Composable
private fun rememberVideoCover(track: Track, request: Boolean): MotionVideoState? {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val status by lifecycle.currentStateFlow.collectAsState()
    val power = rememberFluidPower()
    if (!motionCoverAllowed(status == Lifecycle.State.RESUMED, power, ValueAnimator.areAnimatorsEnabled())) return null
    val file = rememberMotionCover(track, eligible = request) ?: return null
    val context = LocalContext.current.applicationContext
    return key(file) {
        // Only start the decoder on the artwork page. Keep the same surface on panel changes.
        var started by remember { mutableStateOf(request) }
        if (request && !started) SideEffect { started = true }
        if (!started) null else {
            val state = remember { MotionVideoState(file) }
            LaunchedEffect(state) {
                state.base = motionCoverBase(file)
                if (state.base == null) { state.invalidFile = true; state.failed = true }
            }
            if (state.failed && state.invalidFile) LaunchedEffect(state) { rejectMotionCover(context, file) }
            state.takeIf { it.base != null && !it.failed }
        }
    }
}

internal fun motionCoverAllowed(resumed: Boolean, power: FluidPower, animators: Boolean) =
    resumed && animators && !power.lowPower && !power.overheated && !power.critical

internal enum class MotionDisplay(val visible: Boolean, val playing: Boolean) {
    Hidden(false, false), Frozen(true, false), Running(true, true)
}

internal fun motionCoverDisplay(ready: Boolean, coverPage: Boolean, settled: Boolean, playing: Boolean) = when {
    !ready || !coverPage -> MotionDisplay.Hidden
    !settled || !playing -> MotionDisplay.Frozen
    else -> MotionDisplay.Running
}

internal class MotionVideoState(val file: File) {
    var base by mutableStateOf<Color?>(null)
    var ready by mutableStateOf(false)
    var failed by mutableStateOf(false)
    var invalidFile = false
}

@Composable
private fun MotionVideo(
    state: MotionVideoState, playing: Boolean, height: Dp, titleTop: Dp, opacity: State<Float>, anchors: PlayerCoverAnchors,
) {
    val base = state.base ?: return
    // A fully transparent layer can skip the draw that creates the SurfaceTexture.
    val ready = state.ready
    Box(Modifier.fillMaxSize().zIndex(if (ready) 0f else -1f)
        .graphicsLayer {
            val swipe = anchors.swipe
            val fraction = swipe?.fraction ?: 0f
            translationX = swipe?.offset ?: 0f
            scaleX = artworkSwipeScale(fraction)
            scaleY = scaleX
            alpha = if (ready) opacity.value * artworkSwipeAlpha(fraction) else 1f
        }.background(base)) {
        Box(Modifier.fillMaxWidth().height(height).drawWithCache {
            // On short screens finish the fade early enough to protect the title.
            val end = minOf(size.height, titleTop.toPx()).coerceAtLeast(1f)
            val fade = Brush.verticalGradient(
                .58f to base.copy(alpha = 0f), .70f to base.copy(alpha = .18f),
                .85f to base.copy(alpha = .72f), .97f to base, endY = end,
            )
            val scrim = Brush.verticalGradient(listOf(Color.Black.copy(alpha = .28f), Color.Transparent),
                endY = 110.dp.toPx())
            onDrawWithContent {
                drawContent()
                drawRect(fade)
                drawRect(scrim)
            }
        }) {
            MotionVideoSurface(state, playing)
        }
    }
}
