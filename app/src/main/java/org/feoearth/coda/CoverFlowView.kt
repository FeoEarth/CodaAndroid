// SPDX-License-Identifier: AGPL-3.0-or-later
// Ported from Coda 0.1.5 CoverFlowView.swift.
package org.feoearth.coda

import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import coil3.compose.rememberAsyncImagePainter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Classic iPod / Coda 0.1.5 Cover Flow stage.
 *
 * - Draws on a polished black (dark mode) or white (light mode) floor.
 * - Composes only [CoverFlowGeometry.visibleRange] covers around the live position.
 * - Applies 3D Y-rotation, perspective camera distance, scale, translation, and side dimming
 *   in the GPU `graphicsLayer` / draw phase so dragging and coasting never recompose cover faces.
 * - Decodes each cover texture once and shares it between the face and its 42% floor reflection.
 */
@Composable
internal fun CoverFlowView(
    items: List<CoverFlowItem>,
    initialId: String?,
    playback: CoverFlowPlaybackController,
    isPlaying: Boolean,
    focusKey: String? = null,
    modifier: Modifier = Modifier,
    bottomInset: Dp = 0.dp,
    showsControls: Boolean = true,
    darkTheme: Boolean = MaterialTheme.colorScheme.isDarkAppearance(),
    onFocus: (String) -> Unit,
    onPlay: (CoverFlowItem) -> Unit,
    onOpen: (CoverFlowItem) -> Unit,
) {
    val density = LocalDensity.current
    val context = LocalContext.current
    val view = LocalView.current
    val tv = LocalTvEnvironment.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val scope = rememberCoroutineScope()
    val floorColor = CoverFlowReflection.floorColor(darkTheme)

    val latestItems by rememberUpdatedState(items)
    val latestOnFocus by rememberUpdatedState(onFocus)
    val latestOnPlay by rememberUpdatedState(onPlay)
    val latestOnOpen by rememberUpdatedState(onOpen)

    val initialIndex = remember(items, initialId) {
        if (items.isEmpty()) 0
        else items.indexOfFirst { it.id == initialId }.takeIf { it >= 0 } ?: 0
    }
    // Pointer events can outpace display frames. Write the finger position directly
    // and hand it to a single spring only when the gesture ends.
    val springPosition = remember { Animatable(initialIndex.toFloat()) }
    val finger = remember { mutableStateOf<Float?>(null) }
    val position = remember { derivedStateOf { finger.value ?: springPosition.value } }
    val motionJob = remember { CoverFlowAnimatorJob() }
    // A burst of D-pad/trackpad events can arrive before the spring moves one pixel.
    // Accumulate steps on the destination, never on the rounded, still-moving frame.
    var requestedIndex by remember { mutableIntStateOf(initialIndex) }
    val controlsAlpha = remember { Animatable(if (showsControls) 1f else 0f) }
    val controlsVisible by remember { derivedStateOf { controlsAlpha.value > .005f } }
    val ticker = remember { CoverFlowTicker(initialIndex) }
    var lastHapticMs by remember { mutableLongStateOf(0L) }
    var placed by remember { mutableStateOf(false) }
    var placedItems by remember { mutableStateOf(items) }
    var placedFocusKey by remember { mutableStateOf(focusKey) }
    var placedInitialId by remember { mutableStateOf(initialId) }
    var pendingPlacement by remember { mutableStateOf(false) }
    var selectedId by remember { mutableStateOf(items.getOrNull(initialIndex)?.id) }
    var isDragging by remember { mutableStateOf(false) }

    fun publishFocus(pos: Float) {
        val currentItems = latestItems
        if (currentItems.isEmpty()) return
        val idx = pos.roundToInt().coerceIn(0, currentItems.lastIndex)
        val id = currentItems[idx].id
        if (selectedId != id) {
            selectedId = id
            latestOnFocus(id)
        }
    }

    fun triggerHapticIfPassed(pos: Float) {
        if (!ticker.passes(pos, latestItems.size)) return
        val now = SystemClock.uptimeMillis()
        if (now - lastHapticMs <= CoverFlowPhysics.HAPTIC_MIN_INTERVAL_MS) return
        lastHapticMs = now
        val constant = if (Build.VERSION.SDK_INT >= 34) {
            HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        view.performHapticFeedback(constant)
    }

    // Place row initially and whenever the items list changes while not actively dragged.
    // Keep placed = false while items is empty so async loads after rotation/fold restore initialId.
    LaunchedEffect(items, initialId, focusKey, isDragging) {
        if (items.isEmpty()) return@LaunchedEffect
        val focusChanged = placedFocusKey != focusKey || placedInitialId != initialId
        val rowChanged = !placed || placedItems != items
        if (isDragging) {
            if (focusChanged || rowChanged) pendingPlacement = true
            return@LaunchedEffect
        }
        if (!rowChanged && !focusChanged && !pendingPlacement) return@LaunchedEffect

        if (tv.active && placed && !focusChanged && !pendingPlacement &&
            placedItems.size == items.size && items.indices.all { placedItems[it].id == items[it].id }
        ) {
            // Playback metadata can refresh while the row is coasting.
            placedItems = items
            return@LaunchedEffect
        }
        val restoreInitial = !placed || focusChanged
        val targetIdx = coverFlowFocusIndex(
            items = items,
            initialId = initialId,
            selectedId = selectedId,
            previousIndex = position.value.roundToInt(),
            restoreInitial = restoreInitial,
        )
        motionJob.cancel()
        placed = true
        placedItems = items
        placedFocusKey = focusKey
        placedInitialId = initialId
        pendingPlacement = false
        requestedIndex = targetIdx
        springPosition.snapTo(targetIdx.toFloat())
        finger.value = null
        ticker.index = targetIdx
        publishFocus(targetIdx.toFloat())
    }

    // Observe continuous animation frames for haptic ticks and live focus publishing.
    LaunchedEffect(position) {
        snapshotFlow { position.value }.collect { pos ->
            triggerHapticIfPassed(pos)
            publishFocus(pos)
        }
    }

    val reduced by rememberUpdatedState(LocalReducedMotion.current)
    LaunchedEffect(showsControls, reduced) {
        if (reduced) {
            controlsAlpha.snapTo(if (showsControls) 1f else 0f)
        } else if (showsControls) {
            controlsAlpha.animateTo(1f, tween(180, easing = LinearOutSlowInEasing))
        } else {
            // The transition overlay takes over this exact frame; it owns the outgoing controls.
            controlsAlpha.snapTo(0f)
        }
    }

    // Bounded, deduplicated, stale-cancelling prefetch using unified Coil cache keys.
    val artworkPx = if (tv.active) tv.coverFlowDecodePixels else CoverFlowArtworkSpec.ARTWORK_PX
    val prefetcher = rememberCoverFlowPrefetchQueue(context, artworkPx)
    val focusedIndex by remember(items) {
        derivedStateOf {
            if (items.isEmpty()) 0 else position.value.roundToInt().coerceIn(0, items.lastIndex)
        }
    }

    fun moveTo(targetIndex: Float, velocitySlotsPerSec: Float = 0f, fromPosition: Float? = null) {
        val currentItems = latestItems
        if (currentItems.isEmpty()) return
        val clamped = targetIndex.coerceIn(0f, currentItems.lastIndex.toFloat())
        requestedIndex = clamped.roundToInt()
        val velocity = if (tv.active && fromPosition == null) springPosition.velocity else velocitySlotsPerSec
        if (!tv.active) publishFocus(clamped)
        motionJob.replace(scope, retarget = tv.active && fromPosition == null && !reduced) {
            fromPosition?.let { springPosition.snapTo(it) }
            finger.value = null
            if (reduced) {
                springPosition.snapTo(clamped)
            } else {
                val distance = clamped - position.value
                if (abs(distance) < 0.0005f) {
                    springPosition.snapTo(clamped)
                } else {
                    val stiffness = CoverFlowPhysics.springStiffness(distance)
                    val initialVel = CoverFlowPhysics.clampedInitialVelocity(velocity, distance)
                    springPosition.animateTo(
                        targetValue = clamped,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = stiffness,
                            visibilityThreshold = 0.001f,
                        ),
                        initialVelocity = initialVel,
                    )
                }
            }
        }
    }

    fun stepBy(steps: Int) {
        if (isDragging || latestItems.isEmpty()) return
        val target = (requestedIndex + steps).coerceIn(0, latestItems.lastIndex)
        if (target != requestedIndex) moveTo(target.toFloat())
    }

    fun handleTap(index: Int) {
        val currentItems = latestItems
        if (index !in currentItems.indices) return
        if (abs(position.value - index.toFloat()) < 0.5f) {
            latestOnOpen(currentItems[index])
        } else {
            moveTo(index.toFloat())
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .background(floorColor)
            .clipToBounds(),
    ) {
        val geometry = rememberCoverFlowGeometry(maxWidth, maxHeight, bottomInset)
        val sideDp = with(density) { geometry.side.toDp() }
        val contentWidthDp = with(density) { geometry.contentWidthPx.toDp() }
        val centerOffsetDp = with(density) { geometry.centerOffsetX.toDp() }
        val reflectionHeightDp = with(density) { (geometry.side * CoverFlowGeometry.REFLECTION_RATIO).toDp() }
        val pivotY = geometry.pivotY

        val visibleRange by remember(geometry, items.size) {
            derivedStateOf { geometry.visibleRange(position.value, items.size) }
        }
        LaunchedEffect(items, focusedIndex, visibleRange, prefetcher, artworkPx) {
            val prioritized = CoverFlowArtworkSpec.prioritizedWindow(items, focusedIndex, visible = visibleRange)
            if (prioritized.isEmpty()) {
                prefetcher.cancelAll()
            } else {
                val desired = withContext(Dispatchers.IO) {
                    prioritized.map { raw -> CoverFlowArtworkSpec.resolve(context, raw, artworkPx) }
                }
                prefetcher.updateWindow(desired)
            }
        }
        val captionIndicesState = remember(items) {
            derivedStateOf {
                coverFlowCaptionBlend(position.value, items.size)?.let { it.fromIndex to it.toIndex }
            }
        }
        val captionProgressState = remember(items) {
            derivedStateOf { coverFlowCaptionBlend(position.value, items.size)?.progress ?: 0f }
        }
        val latestHandleTap by rememberUpdatedState(::handleTap)

        val stageInteraction = remember { MutableInteractionSource() }
        val stageFocused by stageInteraction.collectIsFocusedAsState()
        val scrollStepper = remember { TvStepAccumulator(stepThreshold = 0.75f) }

        val tvStageModifier = if (!tv.active) Modifier else Modifier
            .onPreviewKeyEvent { keyEvent ->
                if (keyEvent.type != KeyEventType.KeyDown || latestItems.isEmpty()) return@onPreviewKeyEvent false
                val dir = if (rtl) -1 else 1
                when (keyEvent.key.nativeKeyCode) {
                    AndroidKeyEvent.KEYCODE_DPAD_LEFT -> {
                        val step = if (keyEvent.nativeKeyEvent.repeatCount > 5) 2 else 1
                        stepBy(-step * dir)
                        true
                    }
                    AndroidKeyEvent.KEYCODE_DPAD_RIGHT -> {
                        val step = if (keyEvent.nativeKeyEvent.repeatCount > 5) 2 else 1
                        stepBy(step * dir)
                        true
                    }
                    AndroidKeyEvent.KEYCODE_DPAD_CENTER,
                    AndroidKeyEvent.KEYCODE_ENTER,
                    AndroidKeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        if (keyEvent.nativeKeyEvent.repeatCount == 0) latestItems.getOrNull(requestedIndex)?.let { latestOnOpen(it) }
                        true
                    }
                    AndroidKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                        latestItems.getOrNull(requestedIndex)?.let { latestOnPlay(it) }
                        true
                    }
                    else -> false
                }
            }
            .focusable(interactionSource = stageInteraction)
            .pointerInput(items.size, rtl) {
                if (items.isEmpty()) return@pointerInput
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.type == PointerEventType.Scroll) {
                            val delta = event.changes.firstOrNull()?.scrollDelta ?: Offset.Zero
                            val primary = if (abs(delta.x) > abs(delta.y)) delta.x else delta.y
                            val steps = scrollStepper.feed(primary)
                            if (steps != 0) {
                                val dir = if (rtl) -1 else 1
                                stepBy(steps * dir)
                                event.changes.forEach { it.consume() }
                            }
                        }
                    }
                }
            }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(tvStageModifier)
                .pointerInput(geometry, items.size) {
                    if (items.isEmpty()) return@pointerInput
                    val velocityTracker = VelocityTracker()
                    var dragOrigin = 0f
                    var dragPosition = 0f
                    var totalDragPx = 0f
                    try {
                        detectHorizontalDragGestures(
                            onDragStart = {
                                isDragging = true
                                motionJob.cancel()
                                velocityTracker.resetTracking()
                                dragOrigin = position.value
                                dragPosition = dragOrigin
                                totalDragPx = 0f
                            },
                            onHorizontalDrag = { change, dragAmount ->
                                change.consume()
                                totalDragPx += dragAmount
                                velocityTracker.addPosition(change.uptimeMillis, change.position)
                                val rawNext = dragOrigin - totalDragPx / geometry.dragStep
                                val bounded = CoverFlowPhysics.rubberBand(rawNext, latestItems.size)
                                dragPosition = bounded
                                finger.value = bounded
                            },
                            onDragEnd = {
                                isDragging = false
                                val vxPxPerSec = velocityTracker.calculateVelocity().x
                                val velocitySlots = -vxPxPerSec / geometry.dragStep
                                val target = CoverFlowPhysics.settleTarget(dragPosition, velocitySlots, latestItems.size)
                                moveTo(target, velocitySlots, fromPosition = dragPosition)
                            },
                            onDragCancel = {
                                isDragging = false
                                val target = CoverFlowPhysics.settleTarget(dragPosition, 0f, latestItems.size)
                                moveTo(target, 0f, fromPosition = dragPosition)
                            },
                        )
                    } finally {
                        // A hinge or data change can dispose this pointer handler mid-drag.
                        if (isDragging) {
                            isDragging = false
                            finger.value = null
                            pendingPlacement = true
                        }
                    }
                },
        ) {
            // Render visible covers in z-order (farthest first, centered cover on top).
            for (index in visibleRange) {
                val item = items[index]
                key(item.id) {
                    val distanceProvider = { index.toFloat() - position.value }
                    val interaction = remember { MutableInteractionSource() }
                    val isNearCenter by remember(index) {
                        derivedStateOf { abs(index.toFloat() - position.value) < 0.5f }
                    }

                    val title = item.title
                    val subtitle = item.subtitle
                    val showFocusRim = tv.active && stageFocused && isNearCenter && !TvRemoteCursor.visible
                    val faceModifier = remember(title, subtitle, index, interaction, showFocusRim, darkTheme) {
                        Modifier
                            .then(
                                if (showFocusRim) {
                                    Modifier.border(
                                        width = 3.dp,
                                        color = if (darkTheme) Color.White.copy(alpha = 0.92f) else CodaRed,
                                    )
                                } else Modifier,
                            )
                            .semantics {
                                contentDescription = "$title, $subtitle"
                            }
                            .clickable(
                                interactionSource = interaction,
                                indication = null,
                                role = Role.Button,
                                onClick = { latestHandleTap(index) },
                            )
                    }

                    Box(
                        modifier = Modifier
                            .zIndex(coverFlowZIndex(index, focusedIndex))
                            .absoluteOffset {
                                val d = distanceProvider()
                                IntOffset(
                                    x = (geometry.centerX - geometry.side / 2f + geometry.x(d)).roundToInt(),
                                    y = (geometry.centerY - geometry.side / 2f).roundToInt(),
                                )
                            }
                            .graphicsLayer {
                                val d = distanceProvider()
                                val pose = geometry.pose(d)
                                transformOrigin = TransformOrigin(0.5f, pivotY)
                                rotationY = pose.rotationY
                                scaleX = pose.scale
                                scaleY = pose.scale
                                cameraDistance = pose.cameraDistance
                                compositingStrategy = CompositingStrategy.Auto
                            }
                            .width(sideDp),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .drawWithContent {
                                    drawContent()
                                    val dim = geometry.dimming(distanceProvider())
                                    if (dim > 0.001f) {
                                        drawRect(floorColor.copy(alpha = dim))
                                    }
                                },
                        ) {
                            CoverFlowCardFace(
                                item = item,
                                sideDp = sideDp,
                                reflectionHeightDp = reflectionHeightDp,
                                darkTheme = darkTheme,
                                faceModifier = faceModifier,
                                simplifiedReflection = tv.lowEndTv || tv.lowMemory,
                                artworkPx = artworkPx,
                            )
                        }

                        if (isNearCenter && controlsVisible) {
                            CoverFlowPlayButton(
                                target = item.target,
                                sideDp = sideDp,
                                playback = playback,
                                isPlaying = isPlaying,
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .graphicsLayer {
                                        alpha = (1f - abs(distanceProvider()) * 2f).coerceIn(0f, 1f) * controlsAlpha.value
                                    },
                                onPlay = { latestOnPlay(item) },
                            )
                        }
                    }
                }
            }

            // Adjacent captions crossfade continuously instead of replacing text at an index boundary.
            if (items.isNotEmpty()) {
                val captionTopDp = with(density) { (geometry.centerY + geometry.side / 2f).toDp() } + 14.dp
                val maxCaptionWidth = (contentWidthDp - 160.dp)
                    .coerceAtLeast(160.dp)
                    .coerceAtMost(contentWidthDp)
                CoverFlowCaptionOverlay(
                    items = items,
                    captionIndicesState = captionIndicesState,
                    captionProgressState = captionProgressState,
                    controlsAlpha = controlsAlpha,
                    centerOffsetDp = centerOffsetDp,
                    captionTopDp = captionTopDp,
                    maxCaptionWidth = maxCaptionWidth,
                    darkTheme = darkTheme,
                )
            }
        }
    }
}

@Composable
private fun CoverFlowCaptionOverlay(
    items: List<CoverFlowItem>,
    captionIndicesState: androidx.compose.runtime.State<Pair<Int, Int>?>,
    captionProgressState: androidx.compose.runtime.State<Float>,
    controlsAlpha: Animatable<Float, *>,
    centerOffsetDp: Dp,
    captionTopDp: Dp,
    maxCaptionWidth: Dp,
    darkTheme: Boolean,
) {
    val (fromIndex, toIndex) = captionIndicesState.value ?: (0 to 0)
    val fromItem = items[fromIndex]
    val toItem = items[toIndex]
    Box(
        modifier = Modifier.fillMaxSize().absoluteOffset(x = centerOffsetDp).padding(top = captionTopDp),
        contentAlignment = Alignment.TopCenter,
    ) {
        CoverFlowCaption(
            title = fromItem.title,
            subtitle = fromItem.subtitle,
            darkTheme = darkTheme,
            modifier = Modifier
                .widthIn(max = maxCaptionWidth)
                .graphicsLayer { alpha = (1f - captionProgressState.value) * controlsAlpha.value },
        )
        if (toIndex != fromIndex) {
            CoverFlowCaption(
                title = toItem.title,
                subtitle = toItem.subtitle,
                darkTheme = darkTheme,
                modifier = Modifier
                    .widthIn(max = maxCaptionWidth)
                    .graphicsLayer { alpha = captionProgressState.value * controlsAlpha.value },
            )
        }
    }
}

private class CoverFlowAnimatorJob {
    private var active: Job? = null

    fun cancel() {
        active?.cancel()
        active = null
    }

    fun replace(scope: CoroutineScope, retarget: Boolean = false, block: suspend () -> Unit) {
        // Animatable interrupts its previous mutation itself. Cancelling it first clears
        // the frame timestamp and can stall a row receiving a new target every frame.
        if (retarget) {
            active = scope.launch(start = CoroutineStart.UNDISPATCHED) { block() }
        } else {
            cancel()
            active = scope.launch { block() }
        }
    }
}

/**
 * Deterministic z-index matching `-abs(index - position)` for all overlapping covers
 * while changing only when [centerRounded] crosses a `0.5` cover midpoint.
 */
internal fun coverFlowZIndex(index: Int, centerRounded: Int): Float =
    -abs(index - centerRounded).toFloat() - if (index < centerRounded) 0.001f else 0f

/**
 * Single cover square + platform marks + 1dp floor seam + vertically flipped 42% reflection.
 * Decodes the cover image once via [CoverFlowArtworkSpec] (shared Coil cache key with prefetcher)
 * and paints it into both face and reflection for GPU efficiency.
 *
 * The reflection uses `wrapContentHeight(Alignment.Top, unbounded = true).size(sideDp)` inside a
 * clipped `sideDp × reflectionHeightDp` box so the flipped cover aligns to `y = 0` at 1:1 aspect
 * ratio, showing the true bottom 42% of the cover right below the 1dp floor seam.
 */
@Composable
internal fun CoverFlowCardFace(
    item: CoverFlowItem,
    sideDp: Dp,
    reflectionHeightDp: Dp,
    darkTheme: Boolean,
    modifier: Modifier = Modifier,
    faceModifier: Modifier = Modifier,
    simplifiedReflection: Boolean = false,
    artworkPx: Int = CoverFlowArtworkSpec.ARTWORK_PX,
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val floorColor = CoverFlowReflection.floorColor(darkTheme)
    val placeholderColor = CoverFlowReflection.placeholderColor(darkTheme)
    val iconTint = CoverFlowReflection.placeholderIconColor(darkTheme)

    val data = item.artwork?.let { rememberArtworkData(it, artworkPx) }
    val imageRequest = remember(appContext, data, artworkPx) {
        data?.let { CoverFlowArtworkSpec.buildRequest(appContext, CoverFlowArtworkSpec.fromData(it, artworkPx), artworkPx) }
    }
    val painter = if (imageRequest != null) {
        rememberAsyncImagePainter(model = imageRequest)
    } else null

    val tv = LocalTvEnvironment.current.active
    val fadeEnd = if (tv) with(LocalDensity.current) { 13.dp.toPx() } else Float.POSITIVE_INFINITY
    val reflectionBrush = remember(floorColor, fadeEnd) {
        Brush.verticalGradient(
            endY = fadeEnd,
            colorStops = CoverFlowReflection.stops.map { (location, opacity) ->
                location to floorColor.copy(alpha = opacity)
            }.toTypedArray(),
        )
    }

    Column(
        modifier = modifier
            .width(sideDp)
            .background(floorColor),
    ) {
        // Cover face
        Box(
            modifier = faceModifier
                .size(sideDp)
                .clipToBounds()
                .background(placeholderColor),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = PlayerIcons.Note,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(sideDp * 0.24f),
            )
            if (painter != null) {
                Image(
                    painter = painter,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            val badgeLimit = if (tv) ((sideDp.value - 64f) / (sideDp.value * .151f).coerceAtLeast(1f))
                .toInt().coerceIn(0, 5) else 6
            if (item.providers.isNotEmpty() && badgeLimit > 0) {
                // Same proportional badge on the live card and both faces of a flip.
                Row(Modifier.align(Alignment.TopStart).padding(sideDp * .03565f)
                    .background(Color.Black.copy(alpha = .14f), CircleShape).padding(sideDp * .01265f),
                    horizontalArrangement = Arrangement.spacedBy(sideDp * .035f)) {
                    remember(item.providers, badgeLimit) { item.providers.distinct().take(badgeLimit) }.forEach { provider ->
                        Icon(PlatformMarks[provider], provider.label, Modifier.size(sideDp * .116f), tint = Color.White)
                    }
                }
            }
        }

        Spacer(Modifier.height(1.dp))

        // Top-aligned, un-squashed vertically flipped reflection on the polished floor (bottom 42% of cover)
        Box(
            modifier = Modifier
                .width(sideDp)
                .height(reflectionHeightDp)
                .clipToBounds()
                .background(floorColor),
            contentAlignment = Alignment.TopCenter,
        ) {
            if (!simplifiedReflection) {
                Box(
                    modifier = Modifier
                        .wrapContentHeight(align = Alignment.Top, unbounded = true)
                        .size(sideDp)
                        .graphicsLayer { scaleY = -1f }
                        .background(placeholderColor),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = PlayerIcons.Note,
                        contentDescription = null,
                        tint = iconTint,
                        modifier = Modifier.size(sideDp * 0.24f),
                    )
                    if (painter != null) {
                        Image(
                            painter = painter,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(placeholderColor.copy(alpha = 0.25f)),
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(reflectionBrush),
            )
        }
    }
}

@Composable
internal fun CoverPlatformMarks(
    providers: List<MusicProvider>,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.padding(8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        providers.distinct().take(3).forEach { provider ->
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.36f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = PlatformMarks[provider],
                    contentDescription = provider.label,
                    tint = Color.White,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
}

@Composable
internal fun CoverFlowCaption(
    title: String,
    subtitle: String,
    darkTheme: Boolean,
    modifier: Modifier = Modifier,
) {
    val floorColor = CoverFlowReflection.floorColor(darkTheme)
    val shadow = remember(floorColor) {
        Shadow(color = floorColor.copy(alpha = 0.8f), offset = Offset.Zero, blurRadius = 10f)
    }
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            text = title,
            color = CoverFlowReflection.titleColor(darkTheme),
            style = TextStyle(
                fontSize = 17.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight.SemiBold,
                shadow = shadow,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
        if (subtitle.isNotBlank()) {
            Text(
                text = subtitle,
                color = CoverFlowReflection.subtitleColor(darkTheme),
                style = TextStyle(
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    shadow = shadow,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}
