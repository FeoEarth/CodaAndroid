// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt

/** The gesture surface stays in window coordinates while its child transforms. */
internal fun Modifier.playerVerticalDrag(
    enabled: Boolean,
    acceptDown: (Offset) -> Boolean = { true },
    direction: Int,
    onDrag: (Float) -> Unit = {},
    onEnd: (distance: Float, velocity: Float) -> Unit,
    onCancel: () -> Unit = {},
    coordinateSpace: Any? = null,
): Modifier = if (!enabled) this else composed {
    val accepts by rememberUpdatedState(acceptDown)
    val dragBy by rememberUpdatedState(onDrag)
    val release by rememberUpdatedState(onEnd)
    val cancel by rememberUpdatedState(onCancel)
    pointerInput(direction, coordinateSpace) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (!accepts(down.position)) return@awaitEachGesture
            val tracker = VelocityTracker()
            var eligible = true
            val firstDrag = awaitTouchSlopOrCancellation(down.id) { change, _ ->
                val movement = change.position - down.position
                eligible = eligible && abs(movement.y) > abs(movement.x) && movement.y * direction > 0
                if (eligible) change.consume()
            } ?: return@awaitEachGesture
            tracker.addPointerInputChange(down)
            tracker.addPointerInputChange(firstDrag)
            var pointer = firstDrag.id
            var translation = firstDrag.position.y - down.position.y
            dragBy(translation)
            var completed = false
            try {
                val updateDrag: (PointerInputChange) -> Unit = { change ->
                    if (pointer != change.id) {
                        pointer = change.id
                        tracker.resetTracking()
                    }
                    translation += change.position.y - change.previousPosition.y
                    tracker.addPointerInputChange(change)
                    change.consume()
                    dragBy(translation)
                }
                val released = verticalDrag(pointer, updateDrag)
                if (released) {
                    // A brief pause before lifting cancels the fling prediction.
                    val up = currentEvent.changes.firstOrNull { it.id == pointer }
                    if (up != null) tracker.addPointerInputChange(up)
                    completed = true
                    release(translation, tracker.calculateVelocity().y)
                }
            } finally {
                if (!completed) cancel()
            }
        }
    }
}

/** The dock and the full player remain measured at their natural sizes. Only the
 * optical surface needs exact changing dimensions for Backdrop's SDF and blur. */
internal class PlayerSharedLayout(
    val motion: PlayerSharedMotion, val tablet: Boolean, val hasDock: Boolean,
    val style: PlayerMotionStyle, val window: androidx.compose.ui.unit.IntSize,
    val tabletDevice: Boolean = tablet,
) {
    val cover = PlayerCoverAnchors()
    val elements = PlayerElementPositions()
    val movesCoverFromDock get() = hasDock && style.artworkMoves && !RuntimeSafety.mode.simpleGraphics
    val usesSharedBounds get() = hasDock && style != PlayerMotionStyle.Desktop && !RuntimeSafety.mode.simpleGraphics
    val anchor get() = motion.dock?.takeIf { hasDock && it.fits(window) }?.bounds
    private val target = Rect(0f, 0f, window.width.toFloat(), window.height.toFloat())
    val shell by derivedStateOf {
        val from = anchor
        if (from != null && usesSharedBounds) lerp(from, target, motion.frame.open) else target
    }

    private val corner = object : CornerSize {
        override fun toPx(shapeSize: Size, density: Density): Float = with(density) {
            val closed = if (tablet) 26.dp.toPx() else anchor?.height?.div(2f) ?: 26.dp.toPx()
            motion.frame.cornerRadius(closed, 36.dp.toPx())
        }
    }
    val dockShape = when {
        !usesSharedBounds && tablet -> ContinuousGlassShape(26.dp, fullRadius = true)
        !usesSharedBounds -> CircleShape
        tablet -> ContinuousGlassShape(corner, fullRadius = true)
        else -> RoundedCornerShape(corner)
    }

    // The fluid layer is opaque at .71. Leave a small overlap to avoid seams,
    // then stop resizing the hidden backdrop, including on interrupted closes.
    private val visibleGlass by derivedStateOf { !usesSharedBounds || motion.frame.glassVisible }
    private val glassBounds by derivedStateOf { if (visibleGlass && usesSharedBounds) shell else null }
    val dockMaterial = Modifier.layout { measurable, constraints ->
        val from = anchor
        val bounds = if (from != null) glassBounds else null
        val material = measurable.measure(if (bounds == null) constraints else Constraints.fixed(
            bounds.width.roundToInt().coerceAtLeast(1), bounds.height.roundToInt().coerceAtLeast(1)))
        layout(constraints.maxWidth, constraints.maxHeight) {
            if (visibleGlass) {
                val offset = if (bounds == null || from == null) Offset.Zero else bounds.topLeft - from.topLeft
                material.place(offset.x.roundToInt(), offset.y.roundToInt())
            }
        }
    }

    val shellLayer = Modifier.graphicsLayer {
        val rect = shell
        translationX = rect.left
        translationY = rect.top
        clip = motion.frame.open < 1f && anchor != null
        if (clip) shape = PlayerMask(rect.size, corner.toPx(rect.size, this), tablet)
    }
    val backgroundLayer = Modifier.graphicsLayer {
        val rect = shell
        transformOrigin = TransformOrigin(0f, 0f)
        if (anchor != null && usesSharedBounds && motion.frame.open < 1f) {
            val transform = playerViewportTransform(rect.size, size)
            scaleX = transform.scale
            scaleY = transform.scale
            translationX = transform.translationX
            translationY = transform.translationY
        }
        alpha = motion.frame.backgroundAlpha(hasDock)
    }
    // In the original skipToLookaheadSize layout the parent reported the shell's
    // constrained size, but placed the full-size content at (0, 0) inside its clip.
    // Scaling again here shifts the landscape artwork, timeline and handle.
    val foregroundLayer = Modifier.graphicsLayer {
        alpha = motion.frame.contentAlpha(hasDock, style)
    }
}

private data class PlayerMask(val bounds: Size, val radius: Float, val continuous: Boolean) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val rect = Rect(Offset.Zero, bounds)
        return if (continuous) Outline.Generic(Path().apply {
            addContinuousRoundRect(rect, radius, usesFullRadius = true)
        }) else Outline.Rounded(RoundRect(rect, CornerRadius(radius)))
    }
}

@Composable
internal fun PlayerPresentation(
    model: CodaModel, expanded: Boolean, shared: PlayerSharedLayout, reduced: Boolean,
    openCollection: (CatalogEntry) -> Unit, reopen: () -> Unit, close: () -> Unit,
    hideSystemBars: Boolean = false,
) {
    val motion = shared.motion
    val renderer = rememberPlayerRenderer(model.current?.artwork != null) { motion.showPlayer }
    if (!motion.showPlayer) return
    val density = LocalDensity.current
    val window = shared.window
    val anchor = motion.dock?.takeIf { shared.hasDock && it.fits(window) }
    val direction = LocalLayoutDirection.current
    val safe = playerSafeArea(hideSystemBars)
    val tablet = shared.tabletDevice
    val layout = with(density) {
        NowPlayingLayout.forWindow(
            (window.width - safe.getLeft(density, direction) - safe.getRight(density, direction)).coerceAtLeast(0).toDp(),
            (window.height - safe.getTop(density) - safe.getBottom(density)).coerceAtLeast(0).toDp(), tablet,
        )
    }
    val contentTop = safe.getTop(density).toFloat()
    val handleBottom = contentTop + with(density) { 52.dp.toPx() }
    val handleCenter = (window.width + safe.getLeft(density, direction) - safe.getRight(density, direction)) / 2f
    val handleHalfWidth = with(density) { PhoneLandscapePlayerPlan.HandleTouchWidth.toPx() / 2f }
    val onReopen by rememberUpdatedState(reopen)
    val reopenBounds by rememberUpdatedState(anchor?.bounds)
    val desktop = shared.style == PlayerMotionStyle.Desktop
    val windowSize = Size(window.width.toFloat(), window.height.toFloat())
    val windowCenter = Offset(windowSize.width / 2f, windowSize.height / 2f)
    val fallbackTravel = windowSize.height * if (desktop) 1f else .55f

    val layer = with(PlayerDrawLayer.Presentation) { Modifier.playerLayer() }
    Box(layer.fillMaxSize()) {
        val controlsEnabled = expanded && !motion.moving
        Box(Modifier.fillMaxSize()
            .then(if (controlsEnabled) Modifier.semantics { paneTitle = "正在播放" } else Modifier.clearAndSetSemantics {})
            .playerVerticalDrag(expanded, acceptDown = { position ->
                val open = motion.frame.open
                val bounds = anchor?.bounds
                val point = when {
                    bounds != null && desktop -> {
                        val pose = playerZoomPose(open, windowSize, bounds)
                        (position - pose.offset - windowCenter * (1f - pose.scale)) / pose.scale
                    }
                    bounds != null -> position - bounds.topLeft * (1f - open)
                    !shared.usesSharedBounds && !reduced -> position - Offset(0f, fallbackTravel * (1f - open))
                    else -> position
                }
                // The strip above the content is reserved for the system: a pull from there reveals
                // the status bar instead of collapsing the player.
                val onHandle = point.y in contentTop..handleBottom && point.x in 0f..windowSize.width &&
                    (layout != NowPlayingLayout.Landscape || abs(point.x - handleCenter) <= handleHalfWidth)
                open >= .67f && (onHandle || controlsEnabled &&
                    shared.cover.swipe?.contains(shared.cover.fullViewport, point) == true)
            }, direction = 1,
                onDrag = {
                    val travel = if (desktop) anchor?.bounds?.center?.y?.minus(window.height / 2f) else anchor?.bounds?.top
                    motion.pull(it, travel?.takeIf { it > 0f } ?: fallbackTravel)
                },
                onEnd = { distance, speed ->
                    val dismiss = if (desktop) desktopPlayerDismisses(distance, speed, density.density, window.height.toFloat())
                    else playerDismisses(distance, speed, density.density)
                    motion.release(!dismiss, speed, reduced)
                    if (dismiss) close()
                },
                onCancel = motion::cancelPull,
                coordinateSpace = window to shared.style,
            )) {
            val shell = Modifier.fillMaxSize()
            val surface = when {
                desktop -> shell.desktopPlayerZoom(motion, anchor?.bounds, reduced, shared.tablet)
                shared.usesSharedBounds && anchor != null -> shell.then(shared.shellLayer)
                !reduced -> shell.graphicsLayer { translationY = fallbackTravel * (1f - motion.frame.open) }
                else -> shell
            }
            CompositionLocalProvider(LocalPlayerEndpoint provides PlayerEndpoint(shared, mini = false)) {
                PlayerScreen(model, controlsEnabled, motion.moving, close,  openCollection,
                    modifier = surface, shared = shared, renderer = renderer, hideSystemBars = hideSystemBars)
            }
            if (!controlsEnabled) {
                Box(Modifier.matchParentSize().pointerInput(expanded) {
                    if (expanded) awaitPointerEventScope { while (true) awaitPointerEvent() }
                    else detectTapGestures { point ->
                        if (reopenBounds?.contains(point) == true && motion.dockSummary?.contains(point) == true) onReopen()
                    }
                })
            }
        }
        if (motion.moving && shared.usesSharedBounds && !reduced) {
            PlayerElementOverlay(shared, Modifier.matchParentSize())
        }
    }
}

private fun Modifier.desktopPlayerZoom(motion: PlayerSharedMotion, anchor: Rect?, reduced: Boolean, tablet: Boolean): Modifier {
    if (reduced) return this
    return graphicsLayer {
        val pose = playerZoomPose(motion.frame.open, size, anchor)
        translationX = pose.offset.x
        translationY = pose.offset.y
        scaleX = pose.scale
        scaleY = pose.scale
    }.drawWithCache {
        val mask = Path()
        onDrawWithContent {
            val open = motion.frame.open
            if (anchor == null || open >= 1f) drawContent() else {
                val pose = playerZoomPose(open, size, anchor)
                val inset = (size.height - pose.maskHeight) / 2f
                val radius = (if (tablet) 26.dp.toPx() else anchor.height / 2f) * (1f - open) / pose.scale
                mask.rewind()
                mask.addContinuousRoundRect(Rect(0f, inset, size.width, size.height - inset), radius, usesFullRadius = true)
                clipPath(mask) { this@onDrawWithContent.drawContent() }
            }
        }
    }
}
