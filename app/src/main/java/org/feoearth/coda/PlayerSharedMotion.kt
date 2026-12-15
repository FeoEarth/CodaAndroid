package org.feoearth.coda

import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal data class PlayerDockAnchor(val bounds: Rect, val windowSize: IntSize) {
    fun fits(window: IntSize) = windowSize == window && bounds.width > 0f && bounds.height > 0f &&
        bounds.left >= -1f && bounds.top >= 0f && bounds.right <= window.width + 1f && bounds.bottom <= window.height + 1f
}

internal enum class PlayerMotionStyle {
    PhonePortrait, PhoneLandscape, Pad, Desktop;

    val artworkMoves get() = this == PhonePortrait

    companion object {
        fun forWindow(layout: NowPlayingLayout, width: Dp, height: Dp, desktopWindow: Boolean): PlayerMotionStyle = when {
            desktopWindow || (width >= 1280.dp && width > height) -> Desktop
            layout == NowPlayingLayout.TabletPortrait || layout == NowPlayingLayout.TabletLandscape -> Pad
            layout == NowPlayingLayout.Landscape || width > height -> PhoneLandscape
            else -> PhonePortrait
        }
    }
}

internal data class PlayerZoomPose(val offset: Offset, val scale: Float, val maskHeight: Float)

internal fun playerZoomPose(open: Float, size: Size, dock: Rect?): PlayerZoomPose {
    if (dock == null) return PlayerZoomPose(Offset(0f, size.height * (1f - open)), 1f, size.height)
    val fromScale = (dock.width / size.width.coerceAtLeast(1f)).coerceIn(.05f, 1f)
    val scale = fromScale + (1f - fromScale) * open
    val offset = (dock.center - Offset(size.width / 2, size.height / 2)) * (1f - open)
    val visibleHeight = dock.height + (size.height - dock.height) * open
    return PlayerZoomPose(offset, scale, visibleHeight / scale)
}

internal data class PlayerViewportTransform(
    val scale: Float,
    val translationX: Float,
    val translationY: Float,
)

/** Center the cached fluid artwork and cover the mask without stretching either axis. */
internal fun playerViewportTransform(shellSize: Size, viewportSize: Size): PlayerViewportTransform {
    if (viewportSize.width <= 0f || viewportSize.height <= 0f ||
        shellSize.width <= 0f || shellSize.height <= 0f) {
        return PlayerViewportTransform(scale = 1f, translationX = 0f, translationY = 0f)
    }
    val scale = maxOf(shellSize.width / viewportSize.width, shellSize.height / viewportSize.height)
    val translationX = (shellSize.width - viewportSize.width * scale) / 2f
    val translationY = (shellSize.height - viewportSize.height * scale) / 2f
    return PlayerViewportTransform(scale, translationX, translationY)
}

internal fun playerBlend(value: Float, start: Float, end: Float): Float {
    val progress = ((value - start) / (end - start)).coerceIn(0f, 1f)
    return progress * progress * (3f - 2f * progress)
}

/** All windows use the original absolute open fraction, in either direction.
 * The old linear shared-bounds tween was sought by this spring, not a second clock. */
internal data class PlayerSharedFrame(val open: Float) {
    val miniContentAlpha get() = 1f - playerBlend(open, .04f, .51f)
    val desktopDockAlpha get() = 1f - playerBlend(open, .04f, .55f)
    val glassVisible get() = open < .72f

    fun backgroundAlpha(hasDock: Boolean) = if (hasDock) playerBlend(open, .13f, .71f) else open

    fun contentAlpha(hasDock: Boolean, style: PlayerMotionStyle) =
        if (hasDock) playerBlend(open, if (style.artworkMoves) .48f else .56f, .95f) else open

    fun cornerRadius(closed: Float, expanded: Float): Float {
        val rounded = closed + (expanded - closed) * playerBlend(open, .20f, .65f)
        return rounded * (1f - playerBlend(open, .65f, 1f))
    }
}

/** A single critically-damped physical spring drives the shared geometry smoothly to rest. */
internal class PlayerSettle(
    private val start: PlayerSharedFrame, open: Boolean, velocity: Float,
    style: PlayerMotionStyle = PlayerMotionStyle.PhonePortrait, returningFromPull: Boolean = false,
) {
    private val end = if (open) 1f else 0f
    private val delta = end - start.open
    private val stiffness = when {
        style == PlayerMotionStyle.Desktop -> if (open) 220f else 280f
        returningFromPull -> 273f // CoverZoomMotion: response 0.38 s.
        style == PlayerMotionStyle.PhonePortrait -> if (open) 255f else 208f
        else -> if (open) 158f else 224f // CoverZoomMotion: response 0.50 / 0.42 s.
    }
    private val damping = when {
        style == PlayerMotionStyle.Desktop -> if (open) .9f else .92f
        returningFromPull -> .86f
        else -> 1f
    }
    // A released pull retains its momentum. Tapping to reopen an outgoing player reverses immediately.
    private val maxSpeed = 8f * abs(delta)
    private val speed = if (returningFromPull || velocity * delta > 0f) velocity.coerceIn(-maxSpeed, maxSpeed) else 0f
    private val spring = TargetBasedAnimation(
        spring(dampingRatio = damping, stiffness = stiffness, visibilityThreshold = .001f),
        Float.VectorConverter, start.open, end, AnimationVector1D(speed),
    )
    val durationNanos = maxOf(spring.durationNanos, 1L)

    fun frame(elapsed: Long): PlayerSharedFrame {
        if (elapsed <= 0L) return start
        if (elapsed >= durationNanos) return PlayerSharedFrame(end)
        val progress = spring.getValueFromNanos(elapsed).coerceIn(.0001f, .9999f)
        return PlayerSharedFrame(progress)
    }

    fun velocity(elapsed: Long) = spring.getVelocityVectorFromNanos(elapsed).value
}

internal fun playerPullFraction(start: Float, distance: Float, travel: Float) =
    (start - distance / travel.coerceAtLeast(1f)).coerceIn(.001f, .999f)

internal fun playerDismisses(distance: Float, velocity: Float, density: Float) =
    distance > 0f && (distance > 110f * density || distance + velocity * .25f > 190f * density)

internal fun desktopPlayerDismisses(distance: Float, velocity: Float, density: Float, height: Float) =
    distance > minOf(160f * density, height * .22f) ||
        (distance > 24f * density && distance + velocity * .25f > height * .4f)

internal fun playerRequestIsRedundant(
    open: Boolean, targetOpen: Boolean, reduceMotion: Boolean, reduced: Boolean, dragging: Boolean,
) = open == targetOpen && reduceMotion == reduced && !dragging

@Stable
internal class PlayerSharedMotion(private val scope: CoroutineScope, initiallyOpen: Boolean) {
    var settledOpen by mutableStateOf(initiallyOpen)
        private set
    val showPlayer get() = moving || settledOpen
    val showDock get() = moving || !settledOpen
    var moving by mutableStateOf(false)
        private set
    var frame by mutableStateOf(PlayerSharedFrame(if (initiallyOpen) 1f else 0f))
        private set
    var dock by mutableStateOf<PlayerDockAnchor?>(null)
    var dockSummary: Rect? = null
    var style by mutableStateOf(PlayerMotionStyle.PhonePortrait)

    private var targetOpen = initiallyOpen
    private var reduced = false
    private var job: Job? = null
    private var drag: Drag? = null
    private var velocity = 0f

    private class Drag(val start: PlayerSharedFrame, val travel: Float, val originOpen: Boolean)

    fun request(open: Boolean, reduceMotion: Boolean) {
        if (playerRequestIsRedundant(open, targetOpen, reduceMotion, reduced, dragging = drag != null)) return
        settle(open, reduceMotion, velocity)
    }

    fun pull(distance: Float, travel: Float) {
        if (reduced) return
        val current = drag ?: Drag(frame, travel.coerceAtLeast(1f), targetOpen).also { gesture ->
            job?.cancel()
            drag = gesture
            moving = true
            velocity = 0f
        }
        // Pointer dispatch is synchronous on the UI thread. A second gesture can take
        // ownership immediately, even before the next frame clock callback.
        frame = PlayerSharedFrame(playerPullFraction(current.start.open, distance, current.travel))
    }

    fun release(open: Boolean, speed: Float, reduceMotion: Boolean) {
        val gesture = drag
        settle(open, reduceMotion, if (gesture == null) 0f else -speed / gesture.travel,
            returningFromPull = gesture?.originOpen == open)
    }

    fun cancelPull() {
        val gesture = drag ?: return
        settle(open = gesture.originOpen, reduceMotion = reduced, speed = 0f, returningFromPull = true)
    }

    private fun settle(open: Boolean, reduceMotion: Boolean, speed: Float, returningFromPull: Boolean = false) {
        drag = null
        job?.cancel()
        targetOpen = open
        reduced = reduceMotion
        val destination = if (open) 1f else 0f
        if (reduceMotion || frame.open == destination) {
            finish(open)
            return
        }
        val mountingEndpoint = !moving
        moving = true
        val animation = PlayerSettle(frame, open, speed, style, returningFromPull)
        velocity = animation.velocity(0)
        job = scope.launch {
            // On a fresh tap the other endpoint is mounted on the first frame.
            // Start the spring after that placement pass, as in the original transition.
            // A drag, release or reversal already owns both endpoints.
            if (mountingEndpoint) withFrameNanos { }
            val started = withFrameNanos { it }
            while (true) {
                val elapsed = withFrameNanos { it } - started
                if (elapsed >= animation.durationNanos) break
                frame = animation.frame(elapsed)
                velocity = animation.velocity(elapsed)
            }
            finish(open)
        }
    }

    private fun finish(open: Boolean) {
        frame = PlayerSharedFrame(if (open) 1f else 0f)
        settledOpen = open
        velocity = 0f
        moving = false
        job = null
    }
}
