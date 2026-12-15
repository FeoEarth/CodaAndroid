// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Picture
import android.graphics.Rect
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A display list still evaluates AGSL on every replay. Record the fixed uniforms on
 * the UI thread, then rasterize once at the original resolution without reading
 * pixels back to the CPU. Only the stationary part of a gesture owns this scope.
 */
internal class FluidFrameCache(private val scope: CoroutineScope) {
    private var task: Job? = null

    @RequiresApi(33)
    fun record(width: Int, height: Int, draw: (Canvas) -> Unit): Frame? {
        task?.cancel()
        val picture = Picture()
        try {
            val canvas = picture.beginRecording(width, height)
            try { draw(canvas) } finally { picture.endRecording() }
        } catch (error: RuntimeException) {
            CodaLogger.event(LogModule.GPU, "shader.record", LogLevel.WARN, error = error)
            return null
        }
        val frame = Frame(width, height)
        task = scope.launch {
            frame.bitmap = withContext(Dispatchers.Default) {
                try {
                    Bitmap.createBitmap(picture, width, height, Bitmap.Config.HARDWARE)
                } catch (error: RuntimeException) {
                    CodaLogger.event(LogModule.GPU, "shader.snapshot", LogLevel.WARN, error = error)
                    null
                } catch (_: OutOfMemoryError) {
                    // Optional allocation. The original display list remains valid.
                    null
                }
            }
        }
        return frame
    }

    class Frame(width: Int, height: Int) {
        private val bounds = Rect(0, 0, width, height)
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        var bitmap by mutableStateOf<Bitmap?>(null)

        fun draw(canvas: Canvas): Boolean {
            val image = bitmap ?: return false
            if (!canvas.isHardwareAccelerated) return false
            canvas.drawBitmap(image, null, bounds, paint)
            return true
        }
    }
}
