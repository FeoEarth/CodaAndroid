// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.focusGroup
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged

/** Down from the navigation bar enters the current page or its dedicated song pane. */
internal class TvSongListFocus {
    private var target: FocusRequester? = null
    var lastShelf: FocusRequester? = null
    fun restore(): Boolean = (lastShelf?.tryTvFocus() == true) || enter()
    fun enter(): Boolean = target?.tryTvFocus() == true

    @Composable
    fun rememberPaneRequester(): FocusRequester {
        val requester = remember { FocusRequester() }
        DisposableEffect(this, requester) {
            target = requester
            onDispose { if (target === requester) target = null }
        }
        return requester
    }
}

internal val LocalTvSongListFocus = compositionLocalOf<TvSongListFocus?> { null }

@Composable
internal fun Modifier.tvSongListPane(enabled: Boolean): Modifier {
    if (!enabled) return this
    val pane = LocalTvSongListFocus.current ?: return this
    return focusRequester(pane.rememberPaneRequester()).focusGroup()
}

/** Keep the row as a recovery target when an asynchronous refresh replaces its focused card. */
@Composable
internal fun Modifier.tvBrowseShelf(): Modifier {
    val pane = LocalTvSongListFocus.current ?: return focusGroup()
    val shelf = remember { FocusRequester() }
    DisposableEffect(pane, shelf) {
        onDispose { if (pane.lastShelf === shelf) pane.lastShelf = null }
    }
    return focusRequester(shelf).onFocusChanged { if (it.hasFocus) pane.lastShelf = shelf }.focusGroup()
}

/** A disappearing lazy item can clear focus entirely. Wait for replacement items to be
 * placed and never compete with an intentional move to navigation, a modal or another route. */
@Composable
internal fun Modifier.tvBrowsePane(active: Boolean, bar: FocusRequester, barFocused: Boolean): Modifier {
    val pane = LocalTvSongListFocus.current ?: return this
    var focused by remember(pane) { mutableStateOf(false) }
    var wasFocused by remember(pane) { mutableStateOf(false) }
    val overlay = codaOverlayIsOpen()
    val directional = LocalTvInputArbiter.current?.mode != TvInputMode.Pointer && !TvRemoteCursor.visible
    LaunchedEffect(pane, focused, active, barFocused, overlay, directional) {
        val recover = wasFocused && !focused && active && !barFocused && !overlay && directional
        wasFocused = focused
        if (recover) {
            withFrameNanos { }
            if (!focused && !pane.restore()) bar.requestFocus()
        }
    }
    return onFocusChanged { focused = it.hasFocus }.tvSongListPane(true)
}
