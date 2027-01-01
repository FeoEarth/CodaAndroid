// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.view.KeyEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalViewConfiguration
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A popup may receive the release of the key that opened it. Only the owner of DOWN may click. */
internal class TvSelectPress {
    private var down: Pair<Int, Long>? = null

    fun begin(code: Int, time: Long): Boolean {
        if (down == (code to time)) return false
        down = code to time
        return true
    }

    fun finish(code: Int, time: Long): Boolean {
        if (down != (code to time)) return false
        down = null
        return true
    }

    var timer: Job? = null
    fun cancel() {
        timer?.cancel()
        timer = null
        down = null
    }
}

internal fun Modifier.tvSelectKeys(
    click: () -> Unit,
    menu: (() -> Unit)? = null,
): Modifier = composed {
    val scope = rememberCoroutineScope()
    val timeout = LocalViewConfiguration.current.longPressTimeoutMillis
    val press = remember { TvSelectPress() }
    val currentMenu by rememberUpdatedState(menu)
    this.onFocusChanged { if (!it.isFocused) press.cancel() }
        .onPreviewKeyEvent { event ->
            val key = event.nativeKeyEvent
            val code = key.keyCode
            val time = key.downTime
            if (code == KeyEvent.KEYCODE_MENU && menu != null) {
                if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) {
                    press.cancel()
                    menu()
                }
                return@onPreviewKeyEvent true
            }
            if (!TvInputArbiter.isSelectKeyCode(code)) return@onPreviewKeyEvent false
            when (key.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (key.repeatCount == 0 && press.begin(code, time)) {
                        press.timer?.cancel()
                        if (menu != null) press.timer = scope.launch {
                            delay(timeout)
                            if (press.finish(code, time)) currentMenu?.invoke()
                        }
                    } else if (key.isLongPress && menu != null && press.finish(code, time)) {
                        press.cancel()
                        menu()
                    }
                }
                KeyEvent.ACTION_UP -> if (press.finish(code, time)) {
                    press.cancel()
                    if (!key.isCanceled) click()
                }
            }
            true
        }
}
