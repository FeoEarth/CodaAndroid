// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import kotlinx.coroutines.launch

/** Shared by the fixed hit surface, the retained artwork layer and the video backdrop. */
internal class ArtworkSwipeMotion(val width: Float) {
    var offset by mutableFloatStateOf(0f)
    val fraction get() = offset / width
    var settling = false
    var surface: LayoutCoordinates? = null

    fun contains(viewport: LayoutCoordinates?, point: Offset): Boolean {
        val item = surface ?: return false
        if (viewport?.isAttached != true || !item.isAttached) return false
        return viewport.localBoundingBoxOf(item).contains(point)
    }

    suspend fun settle(plan: ArtworkSwipePlan, skip: ArtworkSkip?, reduced: Boolean, commit: (ArtworkSkip) -> Boolean) {
        suspend fun move(to: Float, spec: AnimationSpec<Float>) {
            animate(offset, to, animationSpec = spec) { value, _ -> offset = value }
        }
        settling = true
        try {
            if (reduced) {
                if (skip != null) commit(skip)
                move(0f, tween(200, easing = LinearOutSlowInEasing))
            } else if (skip == null) {
                move(0f, spring(.78f, 273f))
            } else {
                // stiffness = (2π / response)², matching Coda's .38s and .46s springs.
                val exit = skip.sign * plan.travel
                move(exit, tween(180, easing = FastOutLinearInEasing))
                if (commit(skip)) offset = -exit
                move(0f, spring(.86f, 187f))
            }
        } finally {
            offset = 0f
            settling = false
        }
    }
}

internal fun Modifier.artworkMotion(motion: ArtworkSwipeMotion) = graphicsLayer {
    translationX = motion.offset
    scaleX = artworkSwipeScale(motion.fraction)
    scaleY = scaleX
    alpha = artworkSwipeAlpha(motion.fraction)
}

@Composable
internal fun PlayerArtwork(
    model: CodaModel, track: Track?, size: Dp, pausedScale: Float = .74f,
    continuous: Boolean = false, openCollection: (CatalogEntry) -> Unit, tag: String? = null,
) {
    if (track == null || size <= 0.dp) return
    val playing = model.playing
    val reduced = LocalReducedMotion.current || RuntimeSafety.mode.simpleGraphics
    val scaleState = animateFloatAsState(if (playing) 1f else pausedScale,
        if (!reduced) tween(if (continuous) 350 else 480) else snap(), label = "Paused cover scale")
    val radius = if (continuous) (size * (18f / 340)).coerceIn(6.dp, 18.dp) else 12.dp
    val shadow = if (continuous) 24.dp else if (playing) 26.dp else 14.dp
    val album = track.albumDestination()
    val density = LocalDensity.current
    val width = with(density) { size.toPx() }
    val endpoint = LocalCoverEndpoint.current
    val anchors = LocalPlayerEndpoint.current?.layout?.cover
    val queue by model.queueControls.state.collectAsState()
    val fm = model.personalFmPlaying
    val wrap = model.repeatMode == Player.REPEAT_MODE_ALL
    val plan = remember(queue, track.id, fm, wrap, width, density) {
        ArtworkSwipePlan(width, density.density, queue.artworkNeighbors(track.id, fm, wrap))
    }
    DisposableEffect(endpoint, scaleState) {
        if (endpoint?.slot == CoverSlot.Large) endpoint.anchors.largeScale = scaleState
        onDispose {
            if (endpoint?.slot == CoverSlot.Large && endpoint.anchors.largeScale === scaleState) {
                endpoint.anchors.largeScale = null
            }
        }
    }
    // A song change replaces the gesture detector, never the animation flying the next card in.
    key(anchors, width) {
        val motion = remember { ArtworkSwipeMotion(width) }
        DisposableEffect(motion) {
            anchors?.swipe = motion
            onDispose { if (anchors?.swipe === motion) anchors.swipe = null }
        }
        val scope = rememberCoroutineScope()
        val view = LocalView.current
        fun commit(skip: ArtworkSkip): Boolean {
            val source = plan.neighbors.current ?: return false
            val target = plan.neighbors[skip] ?: return false
            return model.queueControls.skipArtwork(source, target, skip)
        }
        val action = if (album == null) Modifier else Modifier
            .clickable(interactionSource = null, indication = null, role = Role.Button, onClickLabel = "打开专辑：${album.title}") {
                if (!motion.settling) openCollection(album)
            }
        val gesture = Modifier.onGloballyPositioned { motion.surface = it }
            .semantics {
                customActions = ArtworkSkip.entries.filter { plan.neighbors[it] != null }.map {
                    CustomAccessibilityAction(it.label) { !motion.settling && commit(it) }
                }
            }.artworkDrag(plan, motion) { skip ->
                if (skip != null) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                scope.launch { motion.settle(plan, skip, reduced, ::commit) }
            }
        val inline = if (endpoint == null) Modifier.graphicsLayer {
            val s = scaleState.value
            scaleX = s
            scaleY = s
        }.artworkMotion(motion) else Modifier
        PlayerCoverImage(track, Modifier.size(size)
            .then(if (tag != null) Modifier.testTag(tag) else Modifier).then(action).then(gesture).then(inline),
            radius, 768, continuous = true, shadow = shadow)
    }
}

@Composable
internal fun Modifier.artworkDrag(
    plan: ArtworkSwipePlan, motion: ArtworkSwipeMotion, onRelease: (ArtworkSkip?) -> Unit,
): Modifier {
    val release by rememberUpdatedState(onRelease)
    return pointerInput(plan, motion) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (motion.settling) {
                down.consume()
                return@awaitEachGesture
            }
            var eligible = true
            val first = awaitTouchSlopOrCancellation(down.id) { change, _ ->
                val delta = change.position - down.position
                eligible = eligible && artworkHorizontal(delta.x, delta.y)
                if (eligible) change.consume()
            } ?: return@awaitEachGesture
            val tracker = VelocityTracker()
            tracker.addPointerInputChange(down)
            tracker.addPointerInputChange(first)
            var dx = first.position.x - down.position.x
            motion.offset = plan.offset(dx)
            var completed = false
            try {
                val lifted = drag(first.id) { change ->
                    dx += change.position.x - change.previousPosition.x
                    motion.offset = plan.offset(dx)
                    tracker.addPointerInputChange(change)
                    change.consume()
                }
                val up = currentEvent.changes.firstOrNull { it.id == first.id }
                if (up != null) tracker.addPointerInputChange(up)
                completed = true
                release(if (lifted && up != null) plan.release(dx, tracker.calculateVelocity().x) else null)
            } finally {
                if (!completed) motion.offset = 0f
            }
        }
    }
}
