// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo

/**
 * Keep shared clickables eligible for D-pad focus even while the pointer is active.
 * With no focused child, Compose never delivers the preview key that would switch
 * a touch-mode window back to keyboard mode. Pointer feedback is handled separately.
 */
@Composable
internal fun rememberTvInputMode(): InputModeManager {
    val system = LocalInputModeManager.current
    return remember(system) {
        object : InputModeManager by system {
            override val inputMode = InputMode.Keyboard
        }
    }
}

internal fun FocusRequester.tryTvFocus(): Boolean =
    try { requestFocus() } catch (_: IllegalStateException) { false }

/** One guard per active screen or overlay. Let normal navigation, lazy placement and
 * popup selection run first. Never take focus from another Android window. */
internal fun Modifier.tvRecoverFocus(
    active: Boolean = true,
    restore: (() -> Boolean)? = null,
): Modifier = composed {
    val group = remember { FocusRequester() }
    val view = LocalView.current
    val window = LocalWindowInfo.current
    var focused by remember { mutableStateOf(false) }
    val currentRestore by rememberUpdatedState(restore)
    LaunchedEffect(active, focused, window.isWindowFocused) {
        if (!active || focused || !window.isWindowFocused) return@LaunchedEffect
        repeat(2) { withFrameNanos { } }
        repeat(3) {
            val overlay = TvActiveWindowRegistry.activeView()
            if (focused || !window.isWindowFocused || !view.isAttachedToWindow ||
                (overlay != null && overlay.rootView !== view.rootView)) return@LaunchedEffect
            if (currentRestore?.invoke() == true || group.tryTvFocus()) return@LaunchedEffect
            withFrameNanos { }
        }
    }
    focusRequester(group).onFocusChanged { focused = it.hasFocus }.focusGroup()
}

/** Dialog and Popup own separate AndroidComposeViews and install their own input mode. */
@Composable
internal fun TvOverlayBox(
    modifier: Modifier = Modifier, active: Boolean = true, propagateMinConstraints: Boolean = false,
    content: @Composable BoxScope.() -> Unit,
) {
    if (!LocalTvEnvironment.current.active) {
        Box(modifier, propagateMinConstraints = propagateMinConstraints, content = content)
        return
    }
    CompositionLocalProvider(LocalInputModeManager provides rememberTvInputMode()) {
        Box(modifier.tvCursorNavigation(LocalTvInputArbiter.current).tvRecoverFocus(active),
            propagateMinConstraints = propagateMinConstraints, content = content)
    }
}
