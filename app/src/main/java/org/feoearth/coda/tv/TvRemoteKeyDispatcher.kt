// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.ViewConfiguration

/** One main-thread timeline for swipe batches, individual presses, and long-press release. */
internal class TvRemoteKeyDispatcher(
    private val allowed: (String) -> Boolean,
    private val dispatch: (KeyEvent) -> Unit,
    private val home: () -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val pending = ArrayDeque<Step>()
    private class Step(val device: String, val gap: Long, val send: () -> Unit)

    @Synchronized
    fun clear() {
        handler.removeCallbacksAndMessages(null)
        pending.clear()
    }

    @Synchronized
    fun enqueue(device: String, name: String, count: Int): Boolean {
        if (!allowed(device) || pending.size >= 32) return false
        val code = when (name) {
            "up" -> KeyEvent.KEYCODE_DPAD_UP
            "down" -> KeyEvent.KEYCODE_DPAD_DOWN
            "left" -> KeyEvent.KEYCODE_DPAD_LEFT
            "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
            "center", "select", "enter", "long_center", "long_select", "context" -> KeyEvent.KEYCODE_DPAD_CENTER
            "back" -> KeyEvent.KEYCODE_BACK
            "menu" -> KeyEvent.KEYCODE_MENU
            "home" -> KeyEvent.KEYCODE_HOME
            else -> return false
        }
        val idle = pending.isEmpty()
        when (name) {
            "home" -> pending.addLast(Step(device, 24L, home))
            "long_center", "long_select", "context" -> {
                var down = 0L
                val hold = ViewConfiguration.getLongPressTimeout().toLong().coerceIn(350L, 650L) + 40L
                pending.addLast(Step(device, hold) {
                    down = SystemClock.uptimeMillis()
                    dispatch(KeyEvent(down, down, KeyEvent.ACTION_DOWN, code, 0))
                })
                pending.addLast(Step(device, 24L) {
                    val now = SystemClock.uptimeMillis()
                    dispatch(KeyEvent(down, now, KeyEvent.ACTION_DOWN, code, 1, 0,
                        KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_LONG_PRESS))
                    dispatch(KeyEvent(down, now, KeyEvent.ACTION_UP, code, 0, 0,
                        KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_CANCELED_LONG_PRESS))
                })
            }
            else -> {
                val repeats = if (code in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT) count.coerceIn(1, 4) else 1
                repeat(repeats) {
                    pending.addLast(Step(device, 24L) {
                        val now = SystemClock.uptimeMillis()
                        dispatch(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
                        dispatch(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
                    })
                }
            }
        }
        if (idle) handler.post(::drain)
        return true
    }

    private fun drain() {
        val step = synchronized(this) { pending.firstOrNull() } ?: return
        if (allowed(step.device)) runCatching { step.send() }
        synchronized(this) {
            if (pending.firstOrNull() !== step) return
            // Keep the head until the gap elapses so a newly arriving OK cannot overtake it.
            handler.postDelayed({
                synchronized(this) {
                    if (pending.firstOrNull() !== step) return@postDelayed
                    pending.removeFirst()
                    if (pending.isEmpty()) return@postDelayed
                }
                drain()
            }, step.gap)
        }
    }
}
