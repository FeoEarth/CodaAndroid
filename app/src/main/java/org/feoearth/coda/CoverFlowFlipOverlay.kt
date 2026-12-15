// SPDX-License-Identifier: AGPL-3.0-or-later
// Ported from Coda 0.1.5 CoverFlowFlip.swift.
package org.feoearth.coda

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

internal object CoverFlowFlipTiming {
    const val FLIP_MS = 620
    const val LEAVE_MS = 340
    const val ARRIVE_MS = 460
    const val BLEND_MS = 280
    const val SLIDE_MS = 320

    val arriveEasing = CubicBezierEasing(0.16f, 0.84f, 0.30f, 1.0f)
    val slideEasing = CubicBezierEasing(0.32f, 0.72f, 0.0f, 1.0f)
}

internal enum class CoverFlowTransitionMode {
    None,
    Flip,
    Slide,
}

internal data class CoverFlowTransitionProgress(
    val flip: Float = 0f,
    val leave: Float = 0f,
    val arrive: Float = 0f,
    val blend: Float = 0f,
    val captionAlpha: Float = 1f,
    val slide: Float = 0f,
    val overlayAlpha: Float = 1f,
) {
    fun atOrigin(mode: CoverFlowTransitionMode): CoverFlowTransitionProgress = when (mode) {
        CoverFlowTransitionMode.Flip -> copy(
            flip = 0f,
            leave = 0f,
            arrive = 0f,
            blend = 0f,
            captionAlpha = 1f,
            overlayAlpha = 1f,
        )
        CoverFlowTransitionMode.Slide -> copy(slide = 0f, overlayAlpha = 1f)
        CoverFlowTransitionMode.None -> this
    }
}

/**
 * GPU-layer driven state machine reproducing `CoverFlowFlip.swift`:
 * - 3D flip into/out of a playlist or album (neighbours spread & fade, center card lifts and flips 180°,
 *   destination neighbours slide inward, resting cover blends if song artwork differs from playlist artwork).
 * - Synchronized horizontal slide between landscape Cover Flow shortcuts.
 */
@Stable
internal class CoverFlowFlipState(
    private val scope: CoroutineScope,
) {
    var mode by mutableStateOf(CoverFlowTransitionMode.None)
        private set
    val isActive: Boolean get() = mode != CoverFlowTransitionMode.None

    var outgoingRow by mutableStateOf<List<CoverFlowItem>>(emptyList())
        private set
    var outgoingIndex by mutableIntStateOf(0)
        private set
    var incomingRow by mutableStateOf<List<CoverFlowItem>>(emptyList())
        private set
    var incomingIndex by mutableIntStateOf(0)
        private set
    var backItem by mutableStateOf<CoverFlowItem?>(null)
        private set
    var blendedBackItem by mutableStateOf<CoverFlowItem?>(null)
        private set
    var direction by mutableFloatStateOf(1f)
        private set

    val flipProgress = Animatable(0f)
    val leaveProgress = Animatable(0f)
    val arriveProgress = Animatable(0f)
    val blendProgress = Animatable(0f)
    val captionAlpha = Animatable(0f)
    val slideProgress = Animatable(0f)
    val overlayAlpha = Animatable(1f)

    private var jobs = mutableListOf<Job>()

    fun beginFlip(row: List<CoverFlowItem>, index: Int, back: CoverFlowItem, forward: Boolean) {
        if (index !in row.indices) return
        cancelJobs()
        outgoingRow = row
        outgoingIndex = index
        incomingRow = emptyList()
        incomingIndex = 0
        backItem = back
        blendedBackItem = null
        direction = if (forward) 1f else -1f

        jobs += scope.launch {
            overlayAlpha.snapTo(1f)
            flipProgress.snapTo(0f)
            leaveProgress.snapTo(0f)
            arriveProgress.snapTo(0f)
            blendProgress.snapTo(0f)
            captionAlpha.snapTo(1f)
            mode = CoverFlowTransitionMode.Flip
            launch { flipProgress.animateTo(1f, tween(CoverFlowFlipTiming.FLIP_MS, easing = LinearEasing)) }
            launch { leaveProgress.animateTo(1f, tween(CoverFlowFlipTiming.LEAVE_MS, easing = FastOutLinearInEasing)) }
        }
    }

    fun arriveFlip(row: List<CoverFlowItem>, index: Int) {
        if (mode != CoverFlowTransitionMode.Flip || index !in row.indices) return
        incomingRow = row
        incomingIndex = index
        val arrivedItem = row[index]
        val shouldBlend = backItem != null &&
            (backItem?.artwork != arrivedItem.artwork || backItem?.providers != arrivedItem.providers)
        if (shouldBlend) {
            blendedBackItem = arrivedItem
        }
        jobs += scope.launch {
            arriveProgress.snapTo(0f)
            launch {
                arriveProgress.animateTo(1f, tween(CoverFlowFlipTiming.ARRIVE_MS, easing = CoverFlowFlipTiming.arriveEasing))
            }
            launch {
                captionAlpha.animateTo(0f, tween(CoverFlowFlipTiming.ARRIVE_MS, easing = CoverFlowFlipTiming.arriveEasing))
            }
            if (shouldBlend) {
                blendProgress.snapTo(0f)
                launch {
                    blendProgress.animateTo(1f, tween(CoverFlowFlipTiming.BLEND_MS, easing = LinearOutSlowInEasing))
                }
            }
        }
    }

    fun beginSlide(row: List<CoverFlowItem>, index: Int, forward: Boolean) {
        cancelJobs()
        outgoingRow = row
        outgoingIndex = index.coerceIn(0, max(0, row.lastIndex))
        incomingRow = emptyList()
        incomingIndex = 0
        backItem = null
        blendedBackItem = null
        direction = if (forward) 1f else -1f

        jobs += scope.launch {
            overlayAlpha.snapTo(1f)
            slideProgress.snapTo(0f)
            mode = CoverFlowTransitionMode.Slide
        }
    }

    fun runSlide(nextRow: List<CoverFlowItem>, nextIndex: Int) {
        if (mode != CoverFlowTransitionMode.Slide) return
        incomingRow = nextRow
        incomingIndex = nextIndex.coerceIn(0, max(0, nextRow.lastIndex))
        jobs += scope.launch {
            slideProgress.animateTo(1f, tween(CoverFlowFlipTiming.SLIDE_MS, easing = CoverFlowFlipTiming.slideEasing))
        }
    }

    suspend fun fadeOutAndEnd(durationMs: Int = 100) {
        if (!isActive) return
        overlayAlpha.animateTo(0f, tween(durationMs, easing = LinearOutSlowInEasing))
        end()
    }

    /** Rewinds the visible overlay from its live values instead of replacing them with a new transition. */
    suspend fun reverseToStart() {
        val activeMode = mode
        if (activeMode == CoverFlowTransitionMode.None) {
            // A reversal can arrive before the queued initializer has made the overlay visible.
            end()
            return
        }

        val current = CoverFlowTransitionProgress(
            flip = flipProgress.value,
            leave = leaveProgress.value,
            arrive = arriveProgress.value,
            blend = blendProgress.value,
            captionAlpha = captionAlpha.value,
            slide = slideProgress.value,
            overlayAlpha = overlayAlpha.value,
        )
        val flipVelocity = flipProgress.velocity
        val leaveVelocity = leaveProgress.velocity
        val arriveVelocity = arriveProgress.velocity
        val blendVelocity = blendProgress.velocity
        val captionVelocity = captionAlpha.velocity
        val slideVelocity = slideProgress.velocity
        val overlayVelocity = overlayAlpha.velocity
        cancelJobs()

        val target = current.atOrigin(activeMode)
        val reverseSpec = spring<Float>(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMedium,
            visibilityThreshold = 0.001f,
        )
        coroutineScope {
            launch { flipProgress.animateTo(target.flip, reverseSpec, initialVelocity = flipVelocity) }
            launch { leaveProgress.animateTo(target.leave, reverseSpec, initialVelocity = leaveVelocity) }
            launch { arriveProgress.animateTo(target.arrive, reverseSpec, initialVelocity = arriveVelocity) }
            launch { blendProgress.animateTo(target.blend, reverseSpec, initialVelocity = blendVelocity) }
            launch { captionAlpha.animateTo(target.captionAlpha, reverseSpec, initialVelocity = captionVelocity) }
            launch { slideProgress.animateTo(target.slide, reverseSpec, initialVelocity = slideVelocity) }
            launch { overlayAlpha.animateTo(target.overlayAlpha, reverseSpec, initialVelocity = overlayVelocity) }
        }
    }

    fun end() {
        cancelJobs()
        mode = CoverFlowTransitionMode.None
        outgoingRow = emptyList()
        incomingRow = emptyList()
        backItem = null
        blendedBackItem = null
    }

    private fun cancelJobs() {
        jobs.forEach { it.cancel() }
        jobs.clear()
    }
}

@Composable
internal fun rememberCoverFlowFlipState(): CoverFlowFlipState {
    val scope = rememberCoroutineScope()
    return remember(scope) { CoverFlowFlipState(scope) }
}

/**
 * Full-stage non-interactive overlay rendering the 3D flip or horizontal slide above the live Cover Flow.
 */
@Composable
internal fun CoverFlowFlipOverlay(
    state: CoverFlowFlipState,
    playback: CoverFlowPlaybackController,
    isPlaying: Boolean,
    bottomInset: Dp,
    darkTheme: Boolean,
    modifier: Modifier = Modifier,
) {
    if (!state.isActive) return
    val density = LocalDensity.current
    val floorColor = CoverFlowReflection.floorColor(darkTheme)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .graphicsLayer { alpha = state.overlayAlpha.value }
            .background(floorColor)
            .clipToBounds(),
    ) {
        val fullWidthPx = with(density) { maxWidth.toPx() }
        val fullHeightPx = with(density) { maxHeight.toPx() }
        val bottomInsetPx = with(density) { bottomInset.toPx() }
        val horizontalInsets = currentCoverFlowHorizontalInsets()
        val geometry = remember(
            fullWidthPx,
            fullHeightPx,
            bottomInsetPx,
            horizontalInsets.leftPx,
            horizontalInsets.rightPx,
            density.density,
        ) {
            CoverFlowGeometry.forViewport(
                widthPx = fullWidthPx,
                heightPx = fullHeightPx,
                bottomInsetPx = bottomInsetPx,
                density = density.density,
                leftInsetPx = horizontalInsets.leftPx,
                rightInsetPx = horizontalInsets.rightPx,
            )
        }
        val sideDp = with(density) { geometry.side.toDp() }
        val reflectionHeightDp = with(density) { (geometry.side * CoverFlowGeometry.REFLECTION_RATIO).toDp() }
        val pivotY = geometry.pivotY

        when (state.mode) {
            CoverFlowTransitionMode.Flip -> {
                FlipScene(
                    state = state,
                    geometry = geometry,
                    sideDp = sideDp,
                    reflectionHeightDp = reflectionHeightDp,
                    pivotY = pivotY,
                    darkTheme = darkTheme,
                    playback = playback,
                    isPlaying = isPlaying,
                )
            }
            CoverFlowTransitionMode.Slide -> {
                SlideScene(
                    state = state,
                    geometry = geometry,
                    fullWidthPx = fullWidthPx,
                    sideDp = sideDp,
                    reflectionHeightDp = reflectionHeightDp,
                    pivotY = pivotY,
                    darkTheme = darkTheme,
                    playback = playback,
                    isPlaying = isPlaying,
                )
            }
            CoverFlowTransitionMode.None -> Unit
        }
    }
}

@Composable
private fun FlipScene(
    state: CoverFlowFlipState,
    geometry: CoverFlowGeometry,
    sideDp: Dp,
    reflectionHeightDp: Dp,
    pivotY: Float,
    darkTheme: Boolean,
    playback: CoverFlowPlaybackController,
    isPlaying: Boolean,
) {
    val floorColor = CoverFlowReflection.floorColor(darkTheme)
    val outgoing = state.outgoingRow
    val outIdx = state.outgoingIndex

    // 1. Outgoing side covers spreading away and fading out.
    if (outIdx in outgoing.indices) {
        val visible = geometry.visibleRange(outIdx.toFloat(), outgoing.size)
            .filter { it != outIdx }
            .sortedByDescending { abs(it - outIdx) }
        for (i in visible) {
            val distance = (i - outIdx).toFloat()
            val away = geometry.spread(distance, flip = 1f)
            Box(
                modifier = Modifier
                    .zIndex(-abs(distance) - 10f)
                    .absoluteOffset {
                        val p = state.leaveProgress.value
                        IntOffset(
                            x = (geometry.centerX - geometry.side / 2f + geometry.x(distance) + away * p).roundToInt(),
                            y = (geometry.centerY - geometry.side / 2f).roundToInt(),
                        )
                    }
                    .graphicsLayer {
                        val p = state.leaveProgress.value
                        val pose = geometry.pose(distance)
                        transformOrigin = TransformOrigin(0.5f, pivotY)
                        rotationY = pose.rotationY
                        scaleX = pose.scale
                        scaleY = pose.scale
                        cameraDistance = pose.cameraDistance
                        // Keyframe fade: 1 until 0.6, then 1 -> 0 by 1.0
                        alpha = if (p <= 0.6f) 1f else ((1f - p) / 0.4f).coerceIn(0f, 1f)
                    }
                    .width(sideDp)
                    .drawWithContent {
                        drawContent()
                        val baseDim = geometry.dimming(distance)
                        val dim = baseDim + (1f - baseDim) * state.leaveProgress.value
                        drawRect(floorColor.copy(alpha = dim.coerceIn(0f, 1f)))
                    },
            ) {
                CoverFlowCardFace(outgoing[i], sideDp, reflectionHeightDp, darkTheme)
            }
        }
    }

    // 2. Arriving side covers sliding inward around the turning center cover.
    val incoming = state.incomingRow
    val inIdx = state.incomingIndex
    if (inIdx in incoming.indices) {
        val visible = geometry.visibleRange(inIdx.toFloat(), incoming.size)
            .filter { it != inIdx }
            .sortedByDescending { abs(it - inIdx) }
        for (i in visible) {
            val distance = (i - inIdx).toFloat()
            val away = geometry.spread(distance, flip = 1f)
            Box(
                modifier = Modifier
                    .zIndex(-abs(distance) - 5f)
                    .absoluteOffset {
                        val p = state.arriveProgress.value
                        IntOffset(
                            x = (geometry.centerX - geometry.side / 2f + geometry.x(distance) + away * (1f - p)).roundToInt(),
                            y = (geometry.centerY - geometry.side / 2f).roundToInt(),
                        )
                    }
                    .graphicsLayer {
                        val pose = geometry.pose(distance)
                        transformOrigin = TransformOrigin(0.5f, pivotY)
                        rotationY = pose.rotationY
                        scaleX = pose.scale
                        scaleY = pose.scale
                        cameraDistance = pose.cameraDistance
                    }
                    .width(sideDp)
                    .drawWithContent {
                        drawContent()
                        val targetDim = geometry.dimming(distance)
                        val dim = 1f - (1f - targetDim) * state.arriveProgress.value
                        drawRect(floorColor.copy(alpha = dim.coerceIn(0f, 1f)))
                    },
            ) {
                CoverFlowCardFace(incoming[i], sideDp, reflectionHeightDp, darkTheme)
            }
        }
    }

    // 3. Turning centered cover (two one-sided faces back-to-back).
    val frontItem = outgoing.getOrNull(outIdx)
    val backItem = state.backItem
    val dir = state.direction

    if (frontItem != null) {
        Box(
            modifier = Modifier
                .zIndex(10f)
                .absoluteOffset {
                    IntOffset(
                        x = (geometry.centerX - geometry.side / 2f).roundToInt(),
                        y = (geometry.centerY - geometry.side / 2f).roundToInt(),
                    )
                }
                .graphicsLayer {
                    val eased = CoverFlowPhysics.flipEased(state.flipProgress.value)
                    val flipValue = 2f * dir * eased
                    val pose = geometry.pose(0f, flip = flipValue)
                    transformOrigin = TransformOrigin(0.5f, pivotY)
                    rotationY = pose.rotationY
                    scaleX = pose.scale
                    scaleY = pose.scale
                    cameraDistance = pose.cameraDistance
                    alpha = if (abs(pose.rotationY) <= 90f) 1f else 0f
                }
                .width(sideDp),
        ) {
            CoverFlowCardFace(frontItem, sideDp, reflectionHeightDp, darkTheme)
            CoverFlowPlayButtonSnapshot(
                target = frontItem.target,
                sideDp = sideDp,
                playback = playback,
                isPlaying = isPlaying,
                modifier = Modifier.align(Alignment.TopEnd),
            )
        }
    }

    if (backItem != null) {
        Box(
            modifier = Modifier
                .zIndex(11f)
                .absoluteOffset {
                    IntOffset(
                        x = (geometry.centerX - geometry.side / 2f).roundToInt(),
                        y = (geometry.centerY - geometry.side / 2f).roundToInt(),
                    )
                }
                .graphicsLayer {
                    val eased = CoverFlowPhysics.flipEased(state.flipProgress.value)
                    val flipValue = -2f * dir + 2f * dir * eased
                    val pose = geometry.pose(0f, flip = flipValue)
                    transformOrigin = TransformOrigin(0.5f, pivotY)
                    rotationY = pose.rotationY
                    scaleX = pose.scale
                    scaleY = pose.scale
                    cameraDistance = pose.cameraDistance
                    alpha = if (abs(pose.rotationY) <= 90f) 1f else 0f
                }
                .width(sideDp),
        ) {
            CoverFlowCardFace(backItem, sideDp, reflectionHeightDp, darkTheme)
            val arrivedItem = state.incomingRow.getOrNull(state.incomingIndex)
            if (arrivedItem == null) {
                CoverFlowPlayButtonSnapshot(
                    target = backItem.target,
                    sideDp = sideDp,
                    playback = playback,
                    isPlaying = isPlaying,
                    modifier = Modifier.align(Alignment.TopEnd),
                )
            } else {
                CoverFlowPlayButtonSnapshot(
                    target = backItem.target,
                    sideDp = sideDp,
                    playback = playback,
                    isPlaying = isPlaying,
                    modifier = Modifier.align(Alignment.TopEnd),
                    alpha = {
                        val blend = if (state.blendedBackItem == null) state.arriveProgress.value else state.blendProgress.value
                        1f - blend
                    },
                )
                CoverFlowPlayButtonSnapshot(
                    target = arrivedItem.target,
                    sideDp = sideDp,
                    playback = playback,
                    isPlaying = isPlaying,
                    modifier = Modifier.align(Alignment.TopEnd),
                    alpha = {
                        if (state.blendedBackItem == null) state.arriveProgress.value else state.blendProgress.value
                    },
                )
            }
            state.blendedBackItem?.let { arrived ->
                Box(Modifier.graphicsLayer { alpha = state.blendProgress.value }) {
                    CoverFlowCardFace(arrived, sideDp, reflectionHeightDp, darkTheme)
                }
            }
        }
    }

    // Crossfade song information only when the destination row is actually ready.
    val incomingCaption = state.incomingRow.getOrNull(state.incomingIndex)
    if (frontItem != null || incomingCaption != null) {
        val density = LocalDensity.current
        val captionTopDp = with(density) { (geometry.centerY + geometry.side / 2f).toDp() } + 14.dp
        val centerOffsetDp = with(density) { geometry.centerOffsetX.toDp() }
        val contentWidthDp = with(density) { geometry.contentWidthPx.toDp() }
        val maxCaptionWidth = (contentWidthDp - 160.dp).coerceAtLeast(160.dp).coerceAtMost(contentWidthDp)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .absoluteOffset(x = centerOffsetDp)
                .zIndex(20f),
            contentAlignment = androidx.compose.ui.Alignment.TopCenter,
        ) {
            if (frontItem != null) {
                CoverFlowCaption(
                    title = frontItem.title,
                    subtitle = frontItem.subtitle,
                    darkTheme = darkTheme,
                    modifier = Modifier
                        .padding(top = captionTopDp)
                        .widthIn(max = maxCaptionWidth)
                        .graphicsLayer { alpha = state.captionAlpha.value },
                )
            }
            if (incomingCaption != null) {
                CoverFlowCaption(
                    title = incomingCaption.title,
                    subtitle = incomingCaption.subtitle,
                    darkTheme = darkTheme,
                    modifier = Modifier
                        .padding(top = captionTopDp)
                        .widthIn(max = maxCaptionWidth)
                        .graphicsLayer { alpha = 1f - state.captionAlpha.value },
                )
            }
        }
    }
}

@Composable
private fun SlideScene(
    state: CoverFlowFlipState,
    geometry: CoverFlowGeometry,
    fullWidthPx: Float,
    sideDp: Dp,
    reflectionHeightDp: Dp,
    pivotY: Float,
    darkTheme: Boolean,
    playback: CoverFlowPlaybackController,
    isPlaying: Boolean,
) {
    val dir = state.direction
    if (state.outgoingRow.isNotEmpty()) {
        Box(
            Modifier
                .fillMaxSize()
                .clipToBounds()
                .graphicsLayer {
                    val p = state.slideProgress.value
                    translationX = -dir * fullWidthPx * p
                    if (state.incomingRow.isEmpty()) {
                        alpha = if (p <= 0.4f) 1f else ((1f - p) / 0.6f).coerceIn(0f, 1f)
                    }
                },
        ) {
            StaticCoverRow(
                row = state.outgoingRow,
                centerIndex = state.outgoingIndex,
                geometry = geometry,
                sideDp = sideDp,
                reflectionHeightDp = reflectionHeightDp,
                pivotY = pivotY,
                darkTheme = darkTheme,
                playback = playback,
                isPlaying = isPlaying,
            )
        }
    }
    if (state.incomingRow.isNotEmpty()) {
        Box(
            Modifier
                .fillMaxSize()
                .clipToBounds()
                .graphicsLayer {
                    translationX = dir * fullWidthPx * (1f - state.slideProgress.value)
                },
        ) {
            StaticCoverRow(
                row = state.incomingRow,
                centerIndex = state.incomingIndex,
                geometry = geometry,
                sideDp = sideDp,
                reflectionHeightDp = reflectionHeightDp,
                pivotY = pivotY,
                darkTheme = darkTheme,
                playback = playback,
                isPlaying = isPlaying,
            )
        }
    }
}

@Composable
internal fun StaticCoverRow(
    row: List<CoverFlowItem>,
    centerIndex: Int,
    geometry: CoverFlowGeometry,
    sideDp: Dp,
    reflectionHeightDp: Dp,
    pivotY: Float,
    darkTheme: Boolean,
    playback: CoverFlowPlaybackController? = null,
    isPlaying: Boolean = false,
) {
    if (centerIndex !in row.indices) return
    val floorColor = CoverFlowReflection.floorColor(darkTheme)
    val visible = geometry.visibleRange(centerIndex.toFloat(), row.size)
        .sortedByDescending { abs(it - centerIndex) }
    for (i in visible) {
        val distance = (i - centerIndex).toFloat()
        val pose = geometry.pose(distance)
        val dim = geometry.dimming(distance)
        Box(
            modifier = Modifier
                .zIndex(coverFlowZIndex(i, centerIndex))
                .absoluteOffset {
                    IntOffset(
                        x = (geometry.centerX - geometry.side / 2f + geometry.x(distance)).roundToInt(),
                        y = (geometry.centerY - geometry.side / 2f).roundToInt(),
                    )
                }
                .graphicsLayer {
                    transformOrigin = TransformOrigin(0.5f, pivotY)
                    rotationY = pose.rotationY
                    scaleX = pose.scale
                    scaleY = pose.scale
                    cameraDistance = pose.cameraDistance
                }
                .width(sideDp)
                .drawWithContent {
                    drawContent()
                    if (dim > 0.001f) drawRect(floorColor.copy(alpha = dim))
                },
        ) {
            CoverFlowCardFace(row[i], sideDp, reflectionHeightDp, darkTheme)
        }
    }

    val centered = row[centerIndex]
    val density = LocalDensity.current
    val buttonSizePx = with(density) { (sideDp * 0.17f).coerceIn(36.dp, 48.dp).toPx() + 16.dp.toPx() }
    if (playback != null || centered.playbackVisual != null) {
        CoverFlowPlayButtonSnapshot(
            target = centered.target,
            sideDp = sideDp,
            playback = playback,
            playbackVisual = centered.playbackVisual,
            isPlaying = isPlaying,
            modifier = Modifier
                .absoluteOffset {
                    IntOffset(
                        x = (geometry.centerX + geometry.side / 2f - buttonSizePx).roundToInt(),
                        y = (geometry.centerY - geometry.side / 2f).roundToInt(),
                    )
                },
        )
    }
    val captionTopDp = with(density) { (geometry.centerY + geometry.side / 2f).toDp() } + 14.dp
    val centerOffsetDp = with(density) { geometry.centerOffsetX.toDp() }
    val contentWidthDp = with(density) { geometry.contentWidthPx.toDp() }
    val maxCaptionWidth = (contentWidthDp - 160.dp).coerceAtLeast(160.dp).coerceAtMost(contentWidthDp)
    Box(
        modifier = Modifier.fillMaxSize().absoluteOffset(x = centerOffsetDp).zIndex(20f),
        contentAlignment = Alignment.TopCenter,
    ) {
        CoverFlowCaption(
            title = centered.title,
            subtitle = centered.subtitle,
            darkTheme = darkTheme,
            modifier = Modifier
                .padding(top = captionTopDp)
                .widthIn(max = maxCaptionWidth),
        )
    }
}

@Composable
private fun CoverFlowPlayButtonSnapshot(
    target: CoverFlowTarget,
    sideDp: Dp,
    playback: CoverFlowPlaybackController? = null,
    playbackVisual: CoverFlowPlaybackVisual? = null,
    isPlaying: Boolean = false,
    modifier: Modifier = Modifier,
    alpha: () -> Float = { 1f },
) {
    val isCurrent = playback?.isCurrent(target) ?: playbackVisual?.isCurrent ?: false
    val pauses = isCurrent && (playback?.let { isPlaying } ?: playbackVisual?.isPlaying ?: isPlaying)
    val isLoading = playback?.loading(target) ?: playbackVisual?.isLoading ?: false
    val buttonSize = (sideDp * 0.17f).coerceIn(36.dp, 48.dp)
    val iconSize = buttonSize * 0.44f

    Box(
        modifier = modifier
            .graphicsLayer { this.alpha = alpha().coerceIn(0f, 1f) }
            .padding(8.dp)
            .size(buttonSize)
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.45f))
            .border(0.5.dp, Color.White.copy(alpha = 0.25f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        CoverFlowPlaybackGlyph(isLoading, pauses, iconSize)
    }
}

/**
 * Full-bleed opaque Cover Flow exit layer (matching `CoverFlowFlip.slideAway` in Coda 0.1.5).
 * Holds the outgoing Cover Flow floor + covers while the ordinary page settles underneath,
 * then slides cleanly off-screen horizontally without exposing intermediate transitions.
 */
@Composable
internal fun CoverFlowExitOverlay(
    row: List<CoverFlowItem>,
    centerIndex: Int,
    progress: () -> Float,
    forward: Boolean,
    bottomInset: Dp,
    darkTheme: Boolean,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val floorColor = CoverFlowReflection.floorColor(darkTheme)
    val dir = if (forward) -1f else 1f
    val horizontalInsets = currentCoverFlowHorizontalInsets()

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .graphicsLayer {
                translationX = dir * size.width * progress()
            }
            .background(floorColor)
            .clipToBounds(),
    ) {
        val fullWidthPx = with(density) { maxWidth.toPx() }
        val fullHeightPx = with(density) { maxHeight.toPx() }
        val bottomInsetPx = with(density) { bottomInset.toPx() }
        val geometry = remember(
            fullWidthPx,
            fullHeightPx,
            bottomInsetPx,
            horizontalInsets.leftPx,
            horizontalInsets.rightPx,
            density.density,
        ) {
            CoverFlowGeometry.forViewport(
                widthPx = fullWidthPx,
                heightPx = fullHeightPx,
                bottomInsetPx = bottomInsetPx,
                density = density.density,
                leftInsetPx = horizontalInsets.leftPx,
                rightInsetPx = horizontalInsets.rightPx,
            )
        }
        val sideDp = with(density) { geometry.side.toDp() }
        val reflectionHeightDp = with(density) { (geometry.side * CoverFlowGeometry.REFLECTION_RATIO).toDp() }
        val pivotY = geometry.pivotY

        if (centerIndex in row.indices) {
            StaticCoverRow(
                row = row,
                centerIndex = centerIndex,
                geometry = geometry,
                sideDp = sideDp,
                reflectionHeightDp = reflectionHeightDp,
                pivotY = pivotY,
                darkTheme = darkTheme,
            )
        }
    }
}
