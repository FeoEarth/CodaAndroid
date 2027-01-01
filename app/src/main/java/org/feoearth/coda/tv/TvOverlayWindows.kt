// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.view.KeyEvent as AndroidKeyEvent
import android.view.View
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import java.lang.ref.WeakReference

/**
 * Tracks active Compose Popup and Dialog window views on TV so remote D-pad / OK / Back keys
 * injected by [TvConnectCoordinator] reach the topmost modal window instead of falling through
 * to the underlying Activity window.
 */
internal object TvActiveWindowRegistry {
    private val lock = Any()
    private val stack = ArrayDeque<WeakReference<View>>()

    fun register(view: View): AutoCloseable {
        val ref = WeakReference(view)
        synchronized(lock) {
            pruneLocked()
            stack.removeAll { it.get() === view }
            stack.addLast(ref)
        }
        TvRemoteCursor.windowChanged()
        return AutoCloseable {
            synchronized(lock) {
                stack.removeAll { it === ref || it.get() == null }
            }
            TvRemoteCursor.windowChanged()
        }
    }

    fun activeView(): View? = synchronized(lock) {
        pruneLocked()
        stack.lastOrNull()?.get()
    }

    /**
     * Dispatches [event] to the topmost attached overlay window (Popup / Dialog) if one exists.
     * Returns true if an overlay window was present and received the event.
     */
    fun dispatchKeyEvent(event: AndroidKeyEvent): Boolean {
        val target = activeView() ?: return false
        val root = target.rootView ?: target
        return runCatching { root.dispatchKeyEvent(event) }.getOrDefault(false) || true
    }

    private fun pruneLocked() {
        val iterator = stack.iterator()
        while (iterator.hasNext()) {
            val view = iterator.next().get()
            if (view == null || !view.isAttachedToWindow || view.windowVisibility != View.VISIBLE) {
                iterator.remove()
            }
        }
    }
}

@Composable
internal fun RegisterTvOverlayWindow(enabled: Boolean = true) {
    if (!enabled) return
    val view = LocalView.current
    DisposableEffect(view) {
        val handle = TvActiveWindowRegistry.register(view)
        onDispose { runCatching { handle.close() } }
    }
}

/**
 * Coordinates two-pane D-pad focus transitions in TV settings so the left category list
 * and right detail pane behave predictably without losing focus or trapping Back.
 */
@Stable
internal class TvSettingsFocusCoordinator {
    val sidebarRoot = FocusRequester()
    val detailRoot = FocusRequester()
    private val categoryRequesters = mutableMapOf<SettingsPage, FocusRequester>()
    private val links = mutableMapOf<SettingsPage, TvSettingsLinks>()

    fun linksFor(page: SettingsPage) = links.getOrPut(page) { TvSettingsLinks() }

    var detailFocused by mutableStateOf(false)
    var sidebarFocused by mutableStateOf(false)

    fun requesterFor(page: SettingsPage): FocusRequester =
        categoryRequesters.getOrPut(page) { FocusRequester() }

    fun focusSidebar(page: SettingsPage?): Boolean {
        return categoryRequesters[page]?.tryTvFocus() == true || sidebarRoot.tryTvFocus()
    }

    fun focusDetail(page: SettingsPage? = null): Boolean =
        links[page]?.restore() == true || detailRoot.tryTvFocus()
}

/** A page link can be disposed while its child is open. Bind the return request
 * to the recreated link, falling back to the page when the link no longer exists. */
@Stable
internal class TvSettingsLinks {
    private var last by mutableStateOf<String?>(null)
    private var target: FocusRequester? = null
    fun opened(title: String) { last = title }

    @Composable
    fun requester(title: String): FocusRequester? {
        if (title != last) return null
        val requester = remember { FocusRequester() }
        DisposableEffect(this, requester) {
            target = requester
            onDispose { if (target === requester) target = null }
        }
        return requester
    }

    fun restore() = target?.tryTvFocus() == true
}

internal val LocalTvSettingsLinks = compositionLocalOf<TvSettingsLinks?> { null }

internal val LocalTvSettingsFocus = compositionLocalOf<TvSettingsFocusCoordinator?> { null }

/**
 * Allows read-only informational sections (e.g. storage meter, about header, network summary,
 * expanded log stack traces) to be reached and scrolled smoothly with a TV D-pad.
 */
internal fun Modifier.tvReadableBlock(
    shape: Shape = RoundedCornerShape(14.dp),
): Modifier = composed {
    if (!LocalTvEnvironment.current.active) return@composed this
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val ring = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f)
    this
        .then(if (focused && !TvRemoteCursor.visible) Modifier.border(1.8.dp, ring, shape) else Modifier)
        .focusable(interactionSource = interaction)
}
