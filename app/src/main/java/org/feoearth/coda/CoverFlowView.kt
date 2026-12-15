// SPDX-License-Identifier: AGPL-3.0-or-later
// Ported from Coda 0.1.5 CoverFlowView.swift.
package org.feoearth.coda

import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import coil3.compose.rememberAsyncImagePainter
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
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
    val position = remember { Animatable(initialIndex.toFloat()) }
    val motionJob = remember { CoverFlowAnimatorJob() }
    val controlsAlpha = remember { Animatable(if (showsControls) 1f else 0f) }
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
        position.snapTo(targetIdx.toFloat())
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
    val prefetcher = rememberCoverFlowPrefetchQueue(context)
    val focusedIndex by remember(items) {
        derivedStateOf {
            if (items.isEmpty()) 0 else position.value.roundToInt().coerceIn(0, items.lastIndex)
        }
    }
    LaunchedEffect(items, focusedIndex) {
        if (items.isEmpty()) {
            prefetcher.cancelAll()
            return@LaunchedEffect
        }
        val prioritized = CoverFlowArtworkSpec.prioritizedWindow(items, focusedIndex)
        val desired = prioritized.map { raw -> CoverFlowArtworkSpec.resolve(context, raw) }
        prefetcher.updateWindow(desired)
    }

    fun moveTo(targetIndex: Float, velocitySlotsPerSec: Float = 0f, fromPosition: Float? = null) {
        val currentItems = latestItems
        if (currentItems.isEmpty()) return
        val clamped = targetIndex.coerceIn(0f, currentItems.lastIndex.toFloat())
        publishFocus(clamped)
        motionJob.replace(scope) {
            fromPosition?.let { position.snapTo(it) }
            if (reduced) {
                position.snapTo(clamped)
            } else {
                val distance = clamped - position.value
                if (abs(distance) < 0.0005f) {
                    position.snapTo(clamped)
                } else {
                    val stiffness = CoverFlowPhysics.springStiffness(distance)
                    val initialVel = CoverFlowPhysics.clampedInitialVelocity(velocitySlotsPerSec, distance)
                    position.animateTo(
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
        val contentWidthDp = with(density) { geometry.contentWidthPx.toDp() }
        val centerOffsetDp = with(density) { geometry.centerOffsetX.toDp() }
        val reflectionHeightDp = with(density) { (geometry.side * CoverFlowGeometry.REFLECTION_RATIO).toDp() }
        val pivotY = geometry.pivotY

        val centerRounded by remember(items.size) {
            derivedStateOf {
                if (items.isEmpty()) 0 else position.value.roundToInt().coerceIn(0, items.lastIndex)
            }
        }
        val visibleRange by remember(geometry, items.size) {
            derivedStateOf { geometry.visibleRange(position.value, items.size) }
        }
        val captionIndices by remember(items) {
            derivedStateOf {
                coverFlowCaptionBlend(position.value, items.size)?.let { it.fromIndex to it.toIndex }
            }
        }
        val captionProgressState = remember(items) {
            derivedStateOf { coverFlowCaptionBlend(position.value, items.size)?.progress ?: 0f }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(geometry, items.size) {
                    if (items.isEmpty()) return@pointerInput
                    val velocityTracker = VelocityTracker()
                    var dragOrigin = 0f
                    var dragPosition = 0f
                    var totalDragPx = 0f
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
                            motionJob.replace(scope) { position.snapTo(bounded) }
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

                    Box(
                        modifier = Modifier
                            .zIndex(coverFlowZIndex(index, centerRounded))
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
                                faceModifier = Modifier
                                    .semantics {
                                        contentDescription = "${item.title}, ${item.subtitle}"
                                    }
                                    .clickable(
                                        interactionSource = interaction,
                                        indication = null,
                                        role = Role.Button,
                                        onClick = { handleTap(index) },
                                    ),
                            )
                        }

                        if (isNearCenter && controlsAlpha.value > 0.005f) {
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
                val (fromIndex, toIndex) = captionIndices ?: (0 to 0)
                val fromItem = items[fromIndex]
                val toItem = items[toIndex]
                val captionTopDp = with(density) { (geometry.centerY + geometry.side / 2f).toDp() } + 14.dp
                val maxCaptionWidth = (contentWidthDp - 160.dp)
                    .coerceAtLeast(160.dp)
                    .coerceAtMost(contentWidthDp)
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
        }
    }
}

private class CoverFlowAnimatorJob {
    private var active: Job? = null

    fun cancel() {
        active?.cancel()
        active = null
    }

    fun replace(scope: CoroutineScope, block: suspend () -> Unit) {
        cancel()
        active = scope.launch { block() }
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
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val floorColor = CoverFlowReflection.floorColor(darkTheme)
    val placeholderColor = CoverFlowReflection.placeholderColor(darkTheme)
    val iconTint = CoverFlowReflection.placeholderIconColor(darkTheme)

    val imageRequest = remember(appContext, item.artwork) {
        item.artwork?.takeIf { it.isNotBlank() }?.let { art ->
            CoverFlowArtworkSpec.buildRequest(appContext, art)
        }
    }
    val painter = if (imageRequest != null) {
        rememberAsyncImagePainter(model = imageRequest)
    } else null

    val reflectionBrush = remember(floorColor) {
        Brush.verticalGradient(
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
            if (item.providers.isNotEmpty()) {
                CoverPlatformMarks(
                    providers = item.providers,
                    modifier = Modifier.align(Alignment.TopStart),
                )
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
