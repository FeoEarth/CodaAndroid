// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.SharedPreferences
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.os.Build
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import androidx.core.content.edit
import kotlin.math.abs
import kotlin.math.roundToInt

/** Store the intended center, not the clamped left edge of a particular line. */
internal data class DesktopLyricPosition(val x: Float = .5f, val y: Float = .9f) {
    fun drag(dx: Float, dy: Float, width: Int, height: Int, snap: Float, centered: Boolean): DesktopLyricPosition {
        val moved = x + dx / width
        val center = centered || abs((moved - .5f) * width) <= snap
        return DesktopLyricPosition(if (center) .5f else moved.coerceIn(0f, 1f), (y + dy / height).coerceIn(0f, 1f))
    }

    fun left(screen: Int, size: Int, margin: Int) = offset(x, screen, size, margin)
    fun top(screen: Int, size: Int, margin: Int) = offset(y, screen, size, margin)

    private fun offset(fraction: Float, screen: Int, size: Int, margin: Int): Int {
        val room = (screen - size).coerceAtLeast(0)
        val edge = minOf(margin, room / 2)
        return (fraction * screen - size / 2f).roundToInt().coerceIn(edge, room - edge)
    }
}

/** Keep the same bounded surface across line changes, including wraps and bilingual lines. */
internal class DesktopLyricWindow(app: Context, private val prefs: SharedPreferences) {
    private val context = if (Build.VERSION.SDK_INT >= 30) {
        val display = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        app.createDisplayContext(display).createWindowContext(LayoutParams.TYPE_APPLICATION_OVERLAY, null)
    } else app
    private val wm = context.getSystemService(WindowManager::class.java)
    private val density get() = context.resources.displayMetrics.density
    private val margin get() = (8 * density).roundToInt()
    private val screen = Point()
    @Suppress("DEPRECATION")
    private val params = LayoutParams(
        if (Build.VERSION.SDK_INT >= 26) LayoutParams.TYPE_APPLICATION_OVERLAY else LayoutParams.TYPE_PHONE,
        LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCH_MODAL or LayoutParams.FLAG_SECURE or
            LayoutParams.FLAG_HARDWARE_ACCELERATED,
        PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        if (Build.VERSION.SDK_INT >= 30) {
            fitInsetsTypes = WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            isFitInsetsIgnoringVisibility = true
        }
    }
    private var position = DesktopLyricPosition(prefs.getFloat(DesktopLyrics.X, .5f), prefs.getFloat(DesktopLyrics.Y, .9f))
    private var centered = false
    private var attached = false
    private var text: DesktopLyricText? = null
    private lateinit var layout: DesktopLyricLayout
    private var origin = position
    private var previous = position
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val view = DesktopLyricView(context).apply {
        configurationChanged = ::reconfigure
        motion = ::drag
        setOnLongClickListener {
            prefs.edit { putBoolean(DesktopLyrics.ENABLED, false) }
            true
        }
    }

    @Suppress("DEPRECATION")
    fun reconfigure() {
        if (Build.VERSION.SDK_INT >= 30) {
            val metrics = wm.currentWindowMetrics
            val safe = metrics.windowInsets.getInsetsIgnoringVisibility(params.fitInsetsTypes)
            screen.set(metrics.bounds.width() - safe.left - safe.right, metrics.bounds.height() - safe.top - safe.bottom)
        } else wm.defaultDisplay.getSize(screen)
        screen.x = screen.x.coerceAtLeast(1)
        screen.y = screen.y.coerceAtLeast(1)
        centered = prefs.getBoolean(DesktopLyrics.CENTER, false)
        if (centered) position = position.copy(x = .5f)
        val locked = prefs.getBoolean(DesktopLyrics.LOCK, false)
        params.flags = if (locked) (params.flags or LayoutParams.FLAG_NOT_TOUCHABLE)
            else (params.flags and LayoutParams.FLAG_NOT_TOUCHABLE.inv())
        // Android 12+ permits pass-through only below the platform obscuring threshold.
        params.alpha = if (locked && Build.VERSION.SDK_INT >= 31)
            context.getSystemService(InputManager::class.java).maximumObscuringOpacityForTouch else 1f
        val width = minOf(screen.x - 2 * margin, (680 * density).roundToInt()).coerceAtLeast(1)
        layout = DesktopLyricLayout(context, DesktopLyrics.style(prefs), width,
            (screen.y - 2 * margin).coerceAtLeast(1), prefs.showLyricRomanization, prefs.getBoolean("lyrics-translation", true))
        params.width = layout.width
        params.height = layout.height
        text?.let {
            view.show(it, layout)
            update()
        }
    }

    fun show(line: DesktopLyricText, clock: LyricPlaybackClock = LyricPlaybackClock()) {
        if (!attached) reconfigure()
        if (line != text) {
            text = line
            view.show(line, layout)
            if (!attached) update() else placeText()
        }
        // A seek, a speed change or a repeated phrase may keep exactly the same visible text.
        if (attached) view.sync(clock)
    }

    fun freeze() = view.freeze()

    fun hide() = close()

    private fun placeText() {
        val origin = position.left(screen.x, params.width, margin)
        view.place((position.x * screen.x).roundToInt() - origin, params.width)
    }

    private fun update(dragOnly: Boolean = false) {
        placeText()
        val x = position.left(screen.x, params.width, margin) - (screen.x - params.width) / 2
        val y = position.top(screen.y, params.height, margin)
        if (dragOnly && params.x == x && params.y == y) return
        params.x = x
        params.y = y
        try {
            if (attached) wm.updateViewLayout(view, params)
            else {
                wm.addView(view, params)
                attached = true
            }
        } catch (error: RuntimeException) {
            // Revocation or display removal can race the AppOps notification.
            if (error !is WindowManager.BadTokenException && error !is WindowManager.InvalidDisplayException &&
                error !is SecurityException && error !is IllegalArgumentException) throw error
            close()
            prefs.edit { putBoolean(DesktopLyrics.ENABLED, false) }
            CodaLogger.event(LogModule.LYRICS, "desktop.window.unavailable", LogLevel.WARN)
        }
    }

    private fun drag(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // A wider line may be clamped at the edge. Start at the visible center
                // so even the first inward movement follows the finger.
                previous = position
                origin = DesktopLyricPosition(
                    (position.left(screen.x, params.width, margin) + view.lineCenter) / screen.x.toFloat(),
                    (position.top(screen.y, params.height, margin) + params.height / 2f) / screen.y,
                )
                downX = event.rawX
                downY = event.rawY
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downX
                val dy = event.rawY - downY
                if (!dragging && maxOf(abs(dx), abs(dy)) > slop) {
                    dragging = true
                    view.cancelLongPress()
                }
                if (dragging) {
                    val moved = origin.drag(dx, dy, screen.x, screen.y, 8 * density, centered)
                    if (moved != position) {
                        position = moved
                        update(dragOnly = true)
                    }
                }
            }
            MotionEvent.ACTION_UP -> if (dragging) {
                prefs.edit { putFloat(DesktopLyrics.X, position.x); putFloat(DesktopLyrics.Y, position.y) }
            }
            MotionEvent.ACTION_CANCEL -> if (dragging) {
                position = previous
                if (attached) update(dragOnly = true)
            }
        }
    }

    fun close() {
        text = null
        view.stop()
        if (attached) {
            attached = false
            try {
                wm.removeViewImmediate(view)
            } catch (_: IllegalArgumentException) {
                // WindowManager already removed the token.
            }
        }
    }
}
