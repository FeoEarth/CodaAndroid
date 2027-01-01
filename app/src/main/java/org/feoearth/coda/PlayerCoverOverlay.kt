// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

internal enum class CoverSlot { Mini, Large, Panel }

internal enum class PlayerDrawLayer(val depth: Float) {
    Presentation(1f), Artwork(2f), Toast(3f);

    fun Modifier.playerLayer() = zIndex(depth)
}


internal data class CoverPose(val bounds: Rect, val radius: Float, val shadow: Float = 0f) {
    fun blend(other: CoverPose, fraction: Float): CoverPose = CoverPose(
        lerp(bounds, other.bounds, fraction),
        radius + (other.radius - radius) * fraction,
        shadow + (other.shadow - shadow) * fraction,
    )
}

/** The panel transition lives inside the full-player endpoint of the gesture transition. */
internal fun playerCoverPose(
    mini: CoverPose?, large: CoverPose?, panel: CoverPose?,
    open: Float, panelProgress: Float,
): CoverPose? {
    val full = when {
        large == null -> panel
        panel == null || panelProgress <= 0f -> large
        panelProgress >= 1f -> panel
        else -> large.blend(panel, panelProgress)
    }
    return when {
        open <= 0f -> mini
        open >= 1f -> full
        mini != null && full != null -> mini.blend(full, open)
        else -> mini ?: full
    }
}

internal class PlayerCoverAnchors {
    var swipe by mutableStateOf<ArtworkSwipeMotion?>(null)
    var panel by mutableStateOf(false)
    var motionOpacity by mutableStateOf<androidx.compose.runtime.State<Float>?>(null)
    var largeScale by mutableStateOf<androidx.compose.runtime.State<Float>?>(null)
    var dockViewport: LayoutCoordinates? = null
    var fullViewport: LayoutCoordinates? = null
    // Each slot retains its last fixed layout even when its AnimatedContent leaves.
    // The whole registry belongs to one window layout, so a resize cannot reuse it.
    private val anchors = mutableStateMapOf<CoverSlot, CoverPose>()

    fun place(slot: CoverSlot, item: LayoutCoordinates, radius: Float, shadow: Float) {
        val viewport = if (slot == CoverSlot.Mini) dockViewport else fullViewport
        if (viewport?.isAttached != true || !item.isAttached || item.size.width <= 0 || item.size.height <= 0) return
        if (viewport.size.width <= 0 || viewport.size.height <= 0) return
        val point = viewport.localPositionOf(item, Offset.Zero)
        if (!point.x.isFinite() || !point.y.isFinite()) return
        anchors[slot] = CoverPose(Rect(point.x, point.y, point.x + item.size.width, point.y + item.size.height), radius, shadow)
    }

    fun pose(dockOrigin: Offset?, open: Float, panelProgress: Float): CoverPose? {
        val mini = dockOrigin?.let { origin -> anchors[CoverSlot.Mini]?.let { it.copy(bounds = it.bounds.translate(origin)) } }
        val large = anchors[CoverSlot.Large]?.let { base ->
            val scale = (largeScale?.value ?: 1f).coerceIn(0.1f, 2f)
            if (scale == 1f) base
            else {
                val halfW = base.bounds.width * scale / 2f
                val halfH = base.bounds.height * scale / 2f
                val cx = base.bounds.center.x
                val cy = base.bounds.center.y
                base.copy(bounds = Rect(cx - halfW, cy - halfH, cx + halfW, cy + halfH))
            }
        }
        return playerCoverPose(mini, large, anchors[CoverSlot.Panel], open, panelProgress)
    }
}

internal data class CoverEndpoint(val anchors: PlayerCoverAnchors, val slot: CoverSlot)
internal val LocalCoverEndpoint = compositionLocalOf<CoverEndpoint?> { null }

@Composable
internal fun PlayerCoverImage(
    track: Track, modifier: Modifier, radius: Dp, pixels: Int, continuous: Boolean, shadow: Dp = 0.dp,
) {
    val endpoint = LocalCoverEndpoint.current
    if (endpoint == null) {
        val shape = if (continuous) ContinuousArtworkShape(radius) else androidx.compose.foundation.shape.RoundedCornerShape(radius)
        Artwork(track, modifier.then(if (shadow > 0.dp) Modifier.shadow(shadow, shape, clip = false) else Modifier),
            radius, pixels, continuous = continuous)
    } else {
        val density = LocalDensity.current
        Box(modifier.onGloballyPositioned {
            with(density) { endpoint.anchors.place(endpoint.slot, it, radius.toPx(), shadow.toPx()) }
        })
    }
}

@Composable
internal fun BoxScope.PlayerCoverOverlay(
    track: Track, anchors: PlayerCoverAnchors, modifier: Modifier = Modifier,
    open: () -> Float = { 1f }, dockOrigin: (() -> Offset?)? = null,
) {
    val reduced = LocalReducedMotion.current
    val layer = if (dockOrigin == null) Modifier else with(PlayerDrawLayer.Artwork) { Modifier.playerLayer() }
    val panel by animateFloatAsState(if (anchors.panel) 1f else 0f,
        if (reduced) snap() else tween(300), label = "Artwork panel position")
    val shapeCache = remember {
        object {
            var cornerPx = Float.NaN
            var shape: ContinuousArtworkShape? = null
        }
    }
    // One retained image layer spans the fixed dock and full viewports.
    Box(Modifier.matchParentSize().then(layer), contentAlignment = AbsoluteAlignment.TopLeft) {
        Artwork(track, Modifier.size(256.dp).then(modifier).graphicsLayer {
            val progress = open()
            val pose = anchors.pose(dockOrigin?.invoke(), progress, panel)
            alpha = if (pose == null || size.width <= 0f || size.height <= 0f) 0f
                else stillCoverAlpha(progress, anchors.motionOpacity?.value ?: 0f)
            if (pose != null && size.width > 0f && size.height > 0f) {
                val swipe = anchors.swipe
                val fraction = swipe?.fraction ?: 0f
                val scale = artworkSwipeScale(fraction)
                alpha *= artworkSwipeAlpha(fraction)
                translationX = pose.bounds.left + (swipe?.offset ?: 0f) + pose.bounds.width * (1f - scale) / 2
                translationY = pose.bounds.top + pose.bounds.height * (1f - scale) / 2
                transformOrigin = TransformOrigin(0f, 0f)
                scaleX = pose.bounds.width * scale / size.width
                scaleY = pose.bounds.height * scale / size.height
                val cornerPx = pose.radius / scaleX
                val cached = shapeCache.shape
                shape = if (cached != null && kotlin.math.abs(shapeCache.cornerPx - cornerPx) < 0.25f) cached
                else ContinuousArtworkShape(cornerPx.toDp()).also {
                    shapeCache.cornerPx = cornerPx
                    shapeCache.shape = it
                }
                shadowElevation = pose.shadow / scaleX
                clip = true
            }
        }, radius = 0.dp, pixels = 768, fixedSize = true)
    }
}


// Bring the shared artwork back as the page starts shrinking into the dock.
internal fun stillCoverAlpha(open: Float, motionOpacity: Float) =
    1f - motionOpacity * ((open - .7f) / .3f).coerceIn(0f, 1f)
