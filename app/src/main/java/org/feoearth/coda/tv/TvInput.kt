// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlin.math.abs
import kotlin.math.hypot

internal enum class TvInputMode { Directional, Pointer }

/**
 * Arbitrates between D-Pad/remote directional navigation and pointer devices
 * (mouse, air mouse, touchpad, Apple TV-style touch remote).
 *
 * Filters air-mouse micro-tremors while in [TvInputMode.Directional] so stray
 * hover jitter never steals focus away from remote navigation.
 */
@Stable
internal class TvInputArbiter(
    initial: TvInputMode = TvInputMode.Directional,
    private val directionalCooldownMs: Long = 320L,
) {
    var mode by mutableStateOf(initial)
        private set

    var lastPointerPosition: Offset? = null
        private set

    private var pointerAnchor: Offset? = null
    private var lastDirectionalMs: Long = 0L

    fun onKeyCode(keyCode: Int, nowMs: Long = SystemClock.uptimeMillis()): Boolean {
        if (!isDirectionalKeyCode(keyCode)) return false
        mode = TvInputMode.Directional
        lastDirectionalMs = nowMs
        pointerAnchor = null
        return true
    }

    /**
     * Returns true if this hover movement represents intentional pointer activity.
     * Small air-mouse jitter below [deadzonePx] or within [directionalCooldownMs]
     * after a D-Pad key is suppressed.
     */
    fun onHoverMove(
        position: Offset,
        deadzonePx: Float,
        nowMs: Long = SystemClock.uptimeMillis(),
    ): Boolean {
        if (mode == TvInputMode.Pointer) {
            lastPointerPosition = position
            return true
        }
        if (nowMs - lastDirectionalMs < directionalCooldownMs) {
            pointerAnchor = position
            return false
        }
        val anchor = pointerAnchor
        if (anchor == null) {
            pointerAnchor = position
            return false
        }
        val distance = hypot(position.x - anchor.x, position.y - anchor.y)
        if (distance < deadzonePx) return false
        mode = TvInputMode.Pointer
        lastPointerPosition = position
        pointerAnchor = null
        return true
    }

    fun onPointerPress(position: Offset, nowMs: Long = SystemClock.uptimeMillis()) {
        mode = TvInputMode.Pointer
        lastPointerPosition = position
        pointerAnchor = null
        if (nowMs < lastDirectionalMs) lastDirectionalMs = nowMs
    }

    fun onScroll(deltaX: Float, deltaY: Float, nowMs: Long = SystemClock.uptimeMillis()): Boolean {
        if (abs(deltaX) < 0.01f && abs(deltaY) < 0.01f) return false
        mode = TvInputMode.Pointer
        pointerAnchor = null
        if (nowMs < lastDirectionalMs) lastDirectionalMs = nowMs
        return true
    }

    companion object {
        fun isDirectionalKeyCode(keyCode: Int): Boolean = when (keyCode) {
            AndroidKeyEvent.KEYCODE_DPAD_UP,
            AndroidKeyEvent.KEYCODE_DPAD_DOWN,
            AndroidKeyEvent.KEYCODE_DPAD_LEFT,
            AndroidKeyEvent.KEYCODE_DPAD_RIGHT,
            AndroidKeyEvent.KEYCODE_DPAD_CENTER,
            AndroidKeyEvent.KEYCODE_ENTER,
            AndroidKeyEvent.KEYCODE_NUMPAD_ENTER,
            AndroidKeyEvent.KEYCODE_SPACE,
            AndroidKeyEvent.KEYCODE_TAB,
            AndroidKeyEvent.KEYCODE_MENU,
            AndroidKeyEvent.KEYCODE_BACK,
            AndroidKeyEvent.KEYCODE_BUTTON_A,
            AndroidKeyEvent.KEYCODE_BUTTON_B,
            AndroidKeyEvent.KEYCODE_BUTTON_SELECT,
            AndroidKeyEvent.KEYCODE_BUTTON_START -> true
            else -> false
        }

        fun isSelectKeyCode(keyCode: Int): Boolean = when (keyCode) {
            AndroidKeyEvent.KEYCODE_DPAD_CENTER,
            AndroidKeyEvent.KEYCODE_ENTER,
            AndroidKeyEvent.KEYCODE_NUMPAD_ENTER,
            AndroidKeyEvent.KEYCODE_SPACE,
            AndroidKeyEvent.KEYCODE_BUTTON_A -> true
            else -> false
        }

        fun isTouchNavigationSource(source: Int): Boolean =
            (source and InputDevice.SOURCE_TOUCH_NAVIGATION) == InputDevice.SOURCE_TOUCH_NAVIGATION ||
                (source and InputDevice.SOURCE_TRACKBALL) == InputDevice.SOURCE_TRACKBALL
    }
}

/**
 * Converts continuous mouse-wheel or touch-remote/touchpad scroll deltas into discrete steps
 * without double-triggering or jitter.
 */
internal class TvStepAccumulator(private val stepThreshold: Float = 0.85f) {
    private var accumulated = 0f
    private var lastEventMs = 0L

    fun feed(delta: Float, nowMs: Long = SystemClock.uptimeMillis(), resetAfterMs: Long = 350L): Int {
        if (lastEventMs != 0L && nowMs - lastEventMs > resetAfterMs) accumulated = 0f
        lastEventMs = nowMs
        if (delta == 0f || !delta.isFinite()) return 0
        // Reversing direction immediately discards stale momentum.
        if (accumulated != 0f && (accumulated > 0f) != (delta > 0f)) accumulated = 0f
        accumulated += delta
        var steps = 0
        while (abs(accumulated) >= stepThreshold) {
            if (accumulated > 0f) {
                steps += 1
                accumulated -= stepThreshold
            } else {
                steps -= 1
                accumulated += stepThreshold
            }
        }
        return steps
    }

    fun reset() {
        accumulated = 0f
        lastEventMs = 0L
    }
}

internal val LocalTvInputArbiter = compositionLocalOf<TvInputArbiter?> { null }

/**
 * Tracks both directional key events and pointer/hover/scroll events at the TV root,
 * switching modes seamlessly without consuming child interactions.
 */
internal fun Modifier.observeTvInput(arbiter: TvInputArbiter): Modifier = composed {
    val deadzonePx = with(LocalDensity.current) { 12.dp.toPx() }
    this.tvCursorNavigation(arbiter)
        .pointerInput(arbiter, deadzonePx) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val first = event.changes.firstOrNull() ?: continue
                    when (event.type) {
                        PointerEventType.Move, PointerEventType.Enter -> {
                            if (first.pressed) arbiter.onPointerPress(first.position)
                            else arbiter.onHoverMove(first.position, deadzonePx)
                        }
                        PointerEventType.Press -> {
                            arbiter.onPointerPress(first.position)
                        }
                        PointerEventType.Scroll -> {
                            val scroll = first.scrollDelta
                            arbiter.onScroll(scroll.x, scroll.y)
                        }
                        else -> Unit
                    }
                }
            }
        }
}

/**
 * Handles standard Android TV remote media transport keys cleanly without double-firing.
 * Consumes both KeyDown (including repeats) and KeyUp for handled keys when a track is loaded
 * so system/WebView fallbacks cannot double-toggle playback.
 */
internal fun handleTvMediaKey(
    event: KeyEvent,
    model: CodaModel,
    allowPlayPause: Boolean = true,
): Boolean = handleTvMediaKey(event.nativeKeyEvent, model, allowPlayPause)

internal fun handleTvMediaKey(
    event: AndroidKeyEvent,
    model: CodaModel,
    allowPlayPause: Boolean = true,
): Boolean {
    val action = event.action
    if (action != AndroidKeyEvent.ACTION_DOWN && action != AndroidKeyEvent.ACTION_UP) return false
    val keyCode = event.keyCode
    val hasTrack = model.current != null
    val isPlayPauseKey = keyCode == AndroidKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
        keyCode == AndroidKeyEvent.KEYCODE_HEADSETHOOK ||
        keyCode == AndroidKeyEvent.KEYCODE_MEDIA_PLAY ||
        keyCode == AndroidKeyEvent.KEYCODE_MEDIA_PAUSE ||
        keyCode == AndroidKeyEvent.KEYCODE_MEDIA_STOP
    if (isPlayPauseKey && !allowPlayPause) return false
    val supported = isPlayPauseKey || when (keyCode) {
        AndroidKeyEvent.KEYCODE_MEDIA_NEXT,
        AndroidKeyEvent.KEYCODE_MEDIA_SKIP_FORWARD,
        AndroidKeyEvent.KEYCODE_MEDIA_STEP_FORWARD,
        AndroidKeyEvent.KEYCODE_MEDIA_PREVIOUS,
        AndroidKeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD,
        AndroidKeyEvent.KEYCODE_MEDIA_STEP_BACKWARD,
        AndroidKeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
        AndroidKeyEvent.KEYCODE_MEDIA_REWIND -> true
        else -> false
    }
    if (!supported || !hasTrack) return false
    if (action == AndroidKeyEvent.ACTION_UP) return true
    val repeat = event.repeatCount
    return when (keyCode) {
        AndroidKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, AndroidKeyEvent.KEYCODE_HEADSETHOOK -> {
            if (repeat == 0) model.togglePlay()
            true
        }
        AndroidKeyEvent.KEYCODE_MEDIA_PLAY -> {
            if (repeat == 0 && !model.playing) model.togglePlay()
            true
        }
        AndroidKeyEvent.KEYCODE_MEDIA_PAUSE, AndroidKeyEvent.KEYCODE_MEDIA_STOP -> {
            if (repeat == 0 && model.playing) model.togglePlay()
            true
        }
        AndroidKeyEvent.KEYCODE_MEDIA_NEXT,
        AndroidKeyEvent.KEYCODE_MEDIA_SKIP_FORWARD,
        AndroidKeyEvent.KEYCODE_MEDIA_STEP_FORWARD -> {
            if (repeat == 0) model.next()
            true
        }
        AndroidKeyEvent.KEYCODE_MEDIA_PREVIOUS,
        AndroidKeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD,
        AndroidKeyEvent.KEYCODE_MEDIA_STEP_BACKWARD -> {
            if (repeat == 0 && !model.personalFmPlaying) model.previous()
            true
        }
        AndroidKeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
            val dur = model.clock.duration
            if (dur > 0L) {
                model.seek((model.clock.position + 10_000L).coerceAtMost(dur), expectedEpoch = model.clock.epoch)
            }
            true
        }
        AndroidKeyEvent.KEYCODE_MEDIA_REWIND -> {
            val dur = model.clock.duration
            if (dur > 0L) {
                model.seek((model.clock.position - 10_000L).coerceAtLeast(0L), expectedEpoch = model.clock.epoch)
            }
            true
        }
        else -> false
    }
}

/**
 * Completely blocks both pointer and focus traversal into this subtree when [blocked] is true.
 * Essential for keeping D-Pad focus trapped inside an active modal or hidden controls.
 */
internal fun Modifier.tvFocusBlocked(blocked: Boolean): Modifier =
    if (!blocked) this
    else focusProperties {
        canFocus = false
        onEnter = { cancelFocusChange() }
    }
        .focusGroup()
        .pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
            }
        }

/**
 * Unified tvOS + Coda Liquid Glass focus/hover/press card modifier.
 * Supports remote D-Pad focus elevation, hover highlight in pointer mode,
 * optional MENU-key context action, and automatic focus target tracking for restoration.
 */
internal fun Modifier.tvFocusableSurface(
    shape: Shape = ContinuousGlassShape(18.dp),
    scaleFocused: Float = 1.045f,
    enabled: Boolean = true,
    selected: Boolean = false,
    interactionSource: MutableInteractionSource? = null,
    artworkOnly: Boolean = false,
    toggleState: Boolean? = null,
    focusRequester: FocusRequester? = null,
    onFocused: (() -> Unit)? = null,
    onMenuAction: (() -> Unit)? = null,
    onClick: () -> Unit,
): Modifier = composed {
    val tv = LocalTvEnvironment.current
    val arbiter = LocalTvInputArbiter.current
    val focusMotion = LocalTvFocusMotion.current
    val currentView = LocalView.current
    val density = LocalDensity.current
    val reduced = LocalReducedMotion.current || tv.lowEndTv
    val colors = MaterialTheme.colorScheme
    val dark = colors.isDarkAppearance()
    val interaction = interactionSource ?: remember { MutableInteractionSource() }
    var focused by remember { mutableStateOf(false) }
    val rawHovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val showFocus = focused && !TvRemoteCursor.visible
    val hovered = rawHovered && (TvRemoteCursor.visible || arbiter == null || arbiter.mode == TvInputMode.Pointer)
    val useGlidingOverlay = !reduced && focusMotion != null &&
        (focusMotion.hostView == null || focusMotion.hostView === currentView)
    val focusToken = remember { Any() }
    var unscaledBounds by remember { mutableStateOf<Rect?>(null) }
    val targetScale = when {
        !enabled || reduced -> 1f
        pressed -> 0.97f
        showFocus -> scaleFocused
        hovered -> 1f + (scaleFocused - 1f) * 0.45f
        else -> 1f
    }
    val scale by animateFloatAsState(
        targetValue = targetScale,
        animationSpec = if (reduced) snap() else spring(dampingRatio = 0.94f, stiffness = 560f),
        label = "TV focus scale",
    )
    fun publishFocusBounds(bounds: Rect?) {
        if (!useGlidingOverlay || !focused || bounds == null) return
        val cornerPx = if (shape is CornerBasedShape) {
            shape.topStart.toPx(Size(bounds.width, bounds.height), density)
                .coerceIn(0f, minOf(bounds.width, bounds.height) * 0.5f)
        } else if (shape is ContinuousArtworkShape) with(density) { shape.radius.toPx() } else 0f
        // Shelf titles sit below the artwork. Scale about the whole column, but frame only the cover.
        val frameBounds = if (artworkOnly) {
            val y = bounds.top - (bounds.height - bounds.width) * (targetScale - 1f) * .5f
            Rect(bounds.left, y, bounds.right, y + bounds.width)
        } else bounds
        focusMotion.reportFocused(focusToken, frameBounds, cornerPx, targetScale)
    }
    SideEffect {
        if (useGlidingOverlay && focused) {
            publishFocusBounds(unscaledBounds)
        } else {
            focusMotion?.reportBlurred(focusToken)
        }
    }
    DisposableEffect(focusMotion, focusToken) {
        onDispose { focusMotion?.reportBlurred(focusToken) }
    }
    val outline = if (dark) Color.White else colors.primary
    val elevation = if (showFocus && !reduced && !artworkOnly && scaleFocused > 1f) 5.dp else 0.dp
    val maxTiltPx = with(density) { 4.5.dp.toPx() }
    val requesterMod = if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier
    val keyMod = if (enabled) Modifier.tvSelectKeys(onClick, onMenuAction) else Modifier

    this
        .zIndex(if (showFocus) 4f else if (hovered) 2f else 0f)
        .then(
            if (useGlidingOverlay) {
                Modifier.onGloballyPositioned { coordinates ->
                    if (!coordinates.isAttached) return@onGloballyPositioned
                    val bounds = coordinates.boundsInRoot()
                    unscaledBounds = bounds
                    if (focused) publishFocusBounds(bounds)
                }
            } else Modifier,
        )
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
            if (showFocus && useGlidingOverlay) {
                val nx = focusMotion.smoothedTiltX.value
                val ny = focusMotion.smoothedTiltY.value
                if (nx != 0f || ny != 0f) {
                    translationX = nx * maxTiltPx
                    translationY = ny * maxTiltPx
                    rotationY = nx * 2.8f
                    rotationX = -ny * 2.8f
                    cameraDistance = 12f
                }
            }
            shadowElevation = elevation.toPx()
            this.shape = shape
            clip = !artworkOnly
        }
        .then(if (!artworkOnly && showFocus && !useGlidingOverlay) Modifier.border(2.dp, outline, shape) else Modifier)
        .then(if (selected) Modifier.semantics { this.selected = true } else Modifier)
        // The phone remote can send D-pad events to a TV layout on a touch-capable device.
        .focusProperties { canFocus = enabled }
        .then(requesterMod)
        .then(keyMod)
        .onFocusChanged { state ->
            focused = state.isFocused
            if (state.isFocused) {
                publishFocusBounds(unscaledBounds)
                onFocused?.invoke()
            } else {
                focusMotion?.reportBlurred(focusToken)
            }
        }
        .then(
            if (toggleState != null) Modifier.toggleable(
                toggleState, interaction, indication = null, enabled = enabled, role = Role.Switch,
                onValueChange = { onClick() },
            ) else Modifier.combinedClickable(
                interactionSource = interaction, indication = null, enabled = enabled,
                role = Role.Button, onClick = onClick, onLongClick = onMenuAction,
            ),
        )
        .then(
            if (!artworkOnly && enabled && (if (showFocus) !useGlidingOverlay else hovered)) {
                Modifier.background(
                    if (showFocus) colors.onSurface.copy(alpha = if (dark) 0.14f else 0.09f)
                    else colors.onSurface.copy(alpha = if (dark) 0.07f else 0.05f),
                )
            } else Modifier,
        )
}

@Composable
internal fun TvGlassPillButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    selected: Boolean = false,
    prominent: Boolean = false,
    contentDescription: String? = null,
    focusRequester: FocusRequester? = null,
    onFocused: (() -> Unit)? = null,
    shape: Shape = CircleShape,
    content: @Composable RowScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.isDarkAppearance()
    val container = when {
        prominent -> colors.primary
        selected -> colors.primary.copy(alpha = if (dark) 0.28f else 0.16f)
        dark -> Color.White.copy(alpha = 0.11f)
        else -> Color.Black.copy(alpha = 0.06f)
    }
    val fg = when {
        prominent -> colors.onPrimary
        selected -> colors.primary
        else -> colors.onSurface
    }
    val semanticsMod = if (contentDescription != null) {
        Modifier.semantics { this.contentDescription = contentDescription }
    } else Modifier
    Row(
        modifier = modifier
            .heightIn(min = 42.dp)
            .then(semanticsMod)
            .tvFocusableSurface(
                shape = shape,
                scaleFocused = 1.05f,
                enabled = enabled,
                selected = selected,
                focusRequester = focusRequester,
                onFocused = onFocused,
                onClick = onClick,
            )
            .background(container)
            .padding(horizontal = 15.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompositionLocalProvider(LocalContentColor provides if (enabled) fg else fg.copy(alpha = 0.38f)) {
            content()
        }
    }
}

/** Selection stays on the current tab while the shared focus ring moves independently. */
@Composable
internal fun TvControl(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    enabled: Boolean = true,
    selected: Boolean = false,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    shape: Shape = CircleShape,
    focusRequester: FocusRequester? = null,
    onFocused: (() -> Unit)? = null,
    onMenuAction: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val fill = if (selected) colors.onSurface.copy(alpha = .16f) else Color.Transparent
    val ink = when {
        !enabled -> tint.copy(alpha = .34f)
        selected -> colors.onSurface
        else -> tint
    }
    Box(
        modifier
            .then(if (label == null) Modifier else Modifier.semantics { contentDescription = label })
            .tvFocusableSurface(
                shape = shape,
                scaleFocused = 1.045f,
                enabled = enabled,
                selected = selected,
                onMenuAction = onMenuAction,
                focusRequester = focusRequester,
                onFocused = onFocused,
                onClick = onClick,
            )
            .background(fill, shape),
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(LocalContentColor provides ink, content = content)
    }
}

@Composable
internal fun TvGlassIconButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
    iconSize: Dp = 20.dp,
    enabled: Boolean = true,
    selected: Boolean = false,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    focusRequester: FocusRequester? = null,
    onFocused: (() -> Unit)? = null,
) {
    TvControl(
        onClick = onClick, modifier = modifier.size(size), label = label,
        enabled = enabled, selected = selected, tint = tint,
        focusRequester = focusRequester, onFocused = onFocused,
    ) {
        Icon(icon, null, Modifier.size(iconSize))
    }
}

/**
 * Active TV text-input session exposed to [TvConnectCoordinator] so connected phones
 * and browsers can offer a synced keyboard for the focused field.
 */
internal data class TvInputTarget(
    val id: String,
    val label: String,
    val value: String,
    val submitLabel: String = "发送",
    val isSecret: Boolean = false,
    val onValue: (String) -> Unit,
    val onSubmit: ((String) -> Unit)? = null,
)

@Stable
internal class TvRemoteInputBridge {
    var activeTarget by mutableStateOf<TvInputTarget?>(null)
        private set

    fun focus(target: TvInputTarget) {
        activeTarget = target
    }

    fun updateValue(id: String, value: String) {
        val current = activeTarget ?: return
        if (current.id == id && current.value != value) {
            activeTarget = current.copy(value = value)
        }
    }

    fun blur(id: String) {
        if (activeTarget?.id == id) activeTarget = null
    }

    fun deliverRemoteText(text: String, submit: Boolean): Boolean {
        val target = activeTarget ?: return false
        if (target.isSecret) return false
        target.onValue(text)
        activeTarget = target.copy(value = text)
        if (submit) target.onSubmit?.invoke(text)
        return true
    }
}

internal val LocalTvRemoteInputBridge = androidx.compose.runtime.compositionLocalOf<TvRemoteInputBridge?> { null }

/** Crisp 24dp vector icons for TV Connect, Remote, and Fullscreen controls (no material-icons-extended needed). */
internal object TvIcons {
    val Remote = outlined(
        "Remote",
        "M10 2h4a3 3 0 0 1 3 3v14a3 3 0 0 1-3 3h-4a3 3 0 0 1-3-3V5a3 3 0 0 1 3-3Z " +
            "M14.3 8a2.3 2.3 0 1 1-4.6 0a2.3 2.3 0 1 1 4.6 0 M11 14h2 M12 17.5h.01",
    )
    val Keyboard = outlined(
        "Keyboard",
        "M4 5h16q2 0 2 2v10q0 2-2 2H4q-2 0-2-2V7q0-2 2-2Z M6 9h.2 M10 9h.2 M14 9h.2 M18 9h.2 M6 12h.2 M10 12h.2 M14 12h.2 M18 12h.2 M8 15h8",
    )
    val Tv = outlined(
        "TV",
        "M4 6h16a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2Z M8 22h8 M12 19v3",
    )
    val Wifi = outlined(
        "WiFi",
        "M2 9.5a15 15 0 0 1 20 0 M5.5 13a10 10 0 0 1 13 0 M9 16.5a5 5 0 0 1 6 0 M12 20h.01",
    )
    val Phone = outlined(
        "Phone",
        "M7 3h10a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2Z M11 18h2",
    )
    val Security = outlined(
        "Security",
        "M12 3l8 3.5v5.5c0 4.6-3.1 8.4-8 10-4.9-1.6-8-5.4-8-10V6.5L12 3Z M9 12l2 2 4-4",
    )
    val Sync = outlined(
        "Sync",
        "M20 7v5h-5 M4 17v-5h5 M6.2 7.5a7.5 7.5 0 0 1 12.6 1L20 12 M4 12l1.2 3.5a7.5 7.5 0 0 0 12.6 1",
    )
    val VolumeDown = outlined(
        "Volume Down",
        "M4 9h4l5-4v14l-5-4H4V9Z M16.5 9.5a3.5 3.5 0 0 1 0 5",
    )
    val VolumeUp = outlined(
        "Volume Up",
        "M3 9h4l5-4v14l-5-4H3V9Z M15.5 9.5a3.5 3.5 0 0 1 0 5 M18.5 7a7 7 0 0 1 0 10",
    )
    val Fullscreen = outlined(
        "Fullscreen",
        "M4 9V4h5 M20 9V4h-5 M4 15v5h5 M20 15v5h-5",
    )
    val FullscreenExit = outlined(
        "Exit Fullscreen",
        "M9 4v5H4 M15 4v5h5 M9 20v-5H4 M15 20v-5h5",
    )

    private fun outlined(name: String, path: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        addPath(
            PathParser().parsePathString(path).toNodes(),
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 2f,
            strokeLineJoin = StrokeJoin.Round,
            strokeLineCap = StrokeCap.Round,
        )
    }.build()
}
