// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.core.graphics.withTranslation
import java.lang.ref.WeakReference
import kotlin.math.abs
import kotlin.math.exp

/** Fractional screen coordinates keep sensitivity independent of the TV resolution. */
internal class TvPointerMotion {
    var x = .5f
        private set
    var y = .5f
        private set
    private var targetX = x
    private var targetY = y
    private var smoothing = 0

    fun center() {
        targetX = .5f
        targetY = .5f
        settle()
    }

    fun move(sample: TvPointerEvent) {
        targetX = (targetX + sample.dx / 10000f).coerceIn(0f, 1f)
        targetY = (targetY + sample.dy / 10000f).coerceIn(0f, 1f)
        smoothing = sample.smoothing
    }

    fun advance(ms: Long): Boolean {
        val fraction = if (smoothing == 0) 1f else 1f - exp(-ms.coerceIn(1L, 80L).toFloat() / smoothing)
        x += (targetX - x) * fraction
        y += (targetY - y) * fraction
        if (abs(targetX - x) + abs(targetY - y) > .0001f) return true
        settle()
        return false
    }

    fun settle() {
        x = targetX
        y = targetY
    }
}

/** Main thread only. This overlay is confined to the app window and never participates in hit testing. */
internal object TvRemoteCursor {
    var visible by mutableStateOf(false)
        private set
    private var owner: String? = null
    private var hostRef = WeakReference<View>(null)
    private var targetRef = WeakReference<View>(null)
    private val decor get() = hostRef.get()
    private val target get() = targetRef.get()
    private var arrow: CursorArrow? = null
    private val motion = TvPointerMotion()
    private var lastFrame = 0L
    private var scheduled = false
    private var downTime: Long? = null
    private var pause: (() -> Unit)? = null
    private var resumeAfter = 0L
    // Keep the last position during inactivity. A subsequent tap must not jump to the center.
    private val expire = Runnable {
        mouse(MotionEvent.ACTION_HOVER_EXIT)
        arrow?.let { target?.overlay?.remove(it) }
        arrow = null
        visible = false
    }
    private val release = Runnable { endPress(false) }
    private val frame = Runnable { drawFrame() }
    private val changeWindow = Runnable {
        if (visible) attachTopWindow()
    }

    fun handle(root: View, connection: String, event: TvPointerEvent, onDirectional: () -> Unit) {
        if (event.action == "move" && SystemClock.uptimeMillis() < resumeAfter) return
        if (owner != connection || root !== decor) {
            hide()
            motion.center()
            hostRef = WeakReference(root)
            owner = connection
            pause = onDirectional
        }
        if (!attachTopWindow()) {
            if (target == null) hide()
            return
        }
        root.removeCallbacks(expire)
        root.postDelayed(expire, 12_000)
        if (downTime != null) return
        when (event.action) {
            "center" -> {
                motion.center()
                paint()
            }
            "move" -> {
                motion.move(event)
                schedule()
            }
            "scroll" -> {
                motion.settle()
                paint()
                mouse(MotionEvent.ACTION_SCROLL, event.dx / 100f, -event.dy / 100f)
            }
            "click", "hold" -> {
                motion.settle()
                paint()
                mouse(MotionEvent.ACTION_HOVER_EXIT)
                downTime = SystemClock.uptimeMillis()
                touch(MotionEvent.ACTION_DOWN)
                if (event.action == "hold") root.postDelayed(release, ViewConfiguration.getLongPressTimeout() + 64L)
                else endPress(false)
            }
        }
    }

    fun disconnect(connection: String) {
        if (owner == connection) hide()
    }

    fun directional() {
        val notify = pause ?: return
        resumeAfter = SystemClock.uptimeMillis() + 450
        hide()
        notify()
    }

    fun windowChanged() {
        decor?.run {
            removeCallbacks(changeWindow)
            postOnAnimation(changeWindow)
        }
    }

    private fun attachTopWindow(): Boolean {
        val top = TvActiveWindowRegistry.activeView()?.rootView ?: decor ?: return false
        if (!top.isAttachedToWindow || !top.hasWindowFocus() || top.width < 1 || top.height < 1) return false
        if (top === target && visible) return true
        if (top !== target) {
            detach()
            targetRef = WeakReference(top)
            motion.center()
        }
        arrow = CursorArrow(top.resources.displayMetrics.density).also { top.overlay.add(it) }
        visible = true
        paint(MotionEvent.ACTION_HOVER_ENTER)
        return true
    }

    fun hide() {
        decor?.run {
            removeCallbacks(changeWindow)
            removeCallbacks(expire)
        }
        detach()
        owner = null
        hostRef.clear()
        pause = null
        visible = false
    }

    private fun detach() {
        endPress(true)
        target?.let { old ->
            old.removeCallbacks(frame)
            if (arrow != null) mouse(MotionEvent.ACTION_HOVER_EXIT)
            arrow?.let { old.overlay.remove(it) }
        }
        targetRef.clear()
        arrow = null
        scheduled = false
        lastFrame = 0L
    }

    private fun schedule() {
        if (scheduled) return
        scheduled = true
        target?.postOnAnimation(frame)
    }

    private fun drawFrame() {
        scheduled = false
        if (!attachTopWindow()) return
        val now = SystemClock.uptimeMillis()
        val more = motion.advance(if (lastFrame == 0L) 16L else now - lastFrame)
        lastFrame = if (more) now else 0L
        paint()
        if (more) schedule()
    }

    private val x get() = motion.x * ((target?.width ?: 1) - 1)
    private val y get() = motion.y * ((target?.height ?: 1) - 1)

    private fun paint(action: Int = MotionEvent.ACTION_HOVER_MOVE) {
        target?.let { arrow?.position(x, y, it.width, it.height) }
        if (downTime == null) mouse(action)
    }

    private fun mouse(action: Int, horizontal: Float = 0f, vertical: Float = 0f) {
        val view = target ?: return
        val now = SystemClock.uptimeMillis()
        val properties = MotionEvent.PointerProperties().also { it.toolType = MotionEvent.TOOL_TYPE_MOUSE; it.id = 0 }
        val coords = MotionEvent.PointerCoords().also {
            it.x = x
            it.y = y
            it.setAxisValue(MotionEvent.AXIS_HSCROLL, horizontal)
            it.setAxisValue(MotionEvent.AXIS_VSCROLL, vertical)
        }
        val event = MotionEvent.obtain(now, now, action, 1, arrayOf(properties), arrayOf(coords),
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
        try {
            view.dispatchGenericMotionEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun touch(action: Int) {
        val view = target ?: return
        val event = MotionEvent.obtain(downTime ?: return, SystemClock.uptimeMillis(), action, x, y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        try {
            view.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun endPress(cancel: Boolean) {
        if (downTime == null) return
        decor?.removeCallbacks(release)
        val top = TvActiveWindowRegistry.activeView()?.rootView ?: decor
        val aborted = cancel || target !== top || top?.hasWindowFocus() != true
        touch(if (aborted) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP)
        downTime = null
        if (!aborted) mouse(MotionEvent.ACTION_HOVER_ENTER)
    }
}

internal fun Modifier.tvCursorNavigation(arbiter: TvInputArbiter? = null): Modifier = onPreviewKeyEvent { event ->
    val key = event.nativeKeyEvent
    if (key.action == android.view.KeyEvent.ACTION_DOWN && TvInputArbiter.isDirectionalKeyCode(key.keyCode)) {
        arbiter?.onKeyCode(key.keyCode)
        TvRemoteCursor.directional()
    }
    false
}

private class CursorArrow(private val scale: Float) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeJoin = Paint.Join.ROUND }
    private val path = Path().apply {
        moveTo(2f, 2f)
        lineTo(22f, 15f)
        lineTo(13f, 16f)
        lineTo(8f, 24f)
        close()
    }
    private var flipX = false
    private var flipY = false
    fun position(x: Float, y: Float, width: Int, height: Int) {
        val side = (27 * scale).toInt()
        flipX = x + side > width
        flipY = y + side > height
        val left = (if (flipX) x - side + 2 * scale else x - 2 * scale).toInt()
        val top = (if (flipY) y - side + 2 * scale else y - 2 * scale).toInt()
        setBounds(left, top, left + side, top + side)
        invalidateSelf()
    }
    override fun draw(canvas: Canvas) {
        val originX = if (flipX) bounds.right else bounds.left
        val originY = if (flipY) bounds.bottom else bounds.top
        canvas.withTranslation(originX.toFloat(), originY.toFloat()) {
            canvas.scale(if (flipX) -scale else scale, if (flipY) -scale else scale)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3.5f
            paint.color = 0x88000000.toInt()
            canvas.drawPath(path, paint)
            paint.strokeWidth = 2.5f
            paint.color = Color.WHITE
            canvas.drawPath(path, paint)
            paint.style = Paint.Style.FILL
            paint.color = 0xffec4949.toInt()
            canvas.drawPath(path, paint)
        }
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
    @Deprecated("Deprecated in Android")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
