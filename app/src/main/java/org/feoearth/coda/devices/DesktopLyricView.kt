// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Region
import android.graphics.RectF
import android.os.Build
import android.view.MotionEvent
import android.view.View
import kotlin.math.ceil

/** A single surface for the lifetime of the overlay. Only the current glyphs request frames. */
internal class DesktopLyricView(context: Context) : View(context) {
    var configurationChanged: () -> Unit = {}
    var motion: (MotionEvent) -> Unit = {}
    private var block: DesktopLyricLayout.Block? = null
    private var clock = LyricPlaybackClock()
    private var left = 0
    val lineCenter get() = left + (block?.boxWidth ?: 0) / 2
    private val panel = RectF()
    private val from = RectF()
    private val target = RectF()
    private val touchRegion = Region()
    private var changingLine = false
    private val resize = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 185L
        addUpdateListener {
            val p = it.animatedFraction
            panel.set(from.left + (target.left - from.left) * p, from.top + (target.top - from.top) * p,
                from.right + (target.right - from.right) * p, from.bottom + (target.bottom - from.bottom) * p)
            invalidate()
        }
    }
    private val wake = Runnable { invalidate() }
    private val reconfigure = Runnable { if (isAttachedToWindow) configurationChanged() }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        motion(event)
        return super.dispatchTouchEvent(event)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        removeCallbacks(reconfigure)
        post(reconfigure)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateTouchRegion()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(reconfigure)
        removeCallbacks(wake)
        super.onDetachedFromWindow()
    }

    fun show(text: DesktopLyricText, layout: DesktopLyricLayout) {
        changingLine = block != null && isAttachedToWindow
        block = layout.prepare(text)
        contentDescription = listOfNotNull(text.reading, text.original, text.translation).joinToString("\n")
    }

    fun place(anchor: Int, surfaceWidth: Int) {
        val line = block ?: return
        left = (anchor - line.boxWidth / 2).coerceIn(0, surfaceWidth - line.boxWidth)
        // Animate the backing only. Replacing the text in one draw avoids a dim frame or
        // double exposure, and interrupted transitions continue from the displayed bounds.
        resize.cancel()
        target.set(left.toFloat(), line.boxTop.toFloat(), (left + line.boxWidth).toFloat(),
            (line.boxTop + line.boxHeight).toFloat())
        if (changingLine && line.hasBackground && panel != target && animationsEnabled(context.contentResolver)) {
            from.set(panel)
            resize.start()
        } else panel.set(target)
        changingLine = false
        updateTouchRegion()
        invalidate()
    }

    private fun updateTouchRegion() {
        val line = block ?: return
        if (Build.VERSION.SDK_INT < 33 || !isAttachedToWindow) return
        touchRegion.set(left, line.boxTop, left + line.boxWidth, line.boxTop + line.boxHeight)
        rootSurfaceControl?.setTouchableRegion(touchRegion)
    }

    fun sync(sample: LyricPlaybackClock) {
        removeCallbacks(wake)
        clock = sample
        invalidate()
    }

    fun freeze() = sync(LyricPlaybackClock(anchor = clock.position(System.nanoTime())))

    fun stop() {
        resize.cancel()
        removeCallbacks(wake)
        removeCallbacks(reconfigure)
        block = null
        contentDescription = null
    }

    override fun onDraw(canvas: Canvas) {
        val line = block ?: return
        val time = clock.position(System.nanoTime())
        line.draw(canvas, left, time, !animationsEnabled(context.contentResolver), panel)
        if (clock.rate <= 0.0) return
        val next = line.nextChange(time)
        if (next <= time) {
            postInvalidateOnAnimation()
        } else if (next.isFinite()) {
            removeCallbacks(wake)
            postDelayed(wake, ceil((next - time) * 1000 / clock.rate).toLong().coerceAtLeast(1))
        }
    }
}
