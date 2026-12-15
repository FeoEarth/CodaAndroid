// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.media.MediaMetadataRetriever
import android.os.Build
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Serial extraction also bounds native work when skipping faster than a device can seek.
private val frameDispatcher = Dispatchers.IO.limitedParallelism(1)

internal suspend fun motionCoverBase(file: File): Color? = withContext(frameDispatcher) {
    try {
        val retriever = MediaMetadataRetriever()
        val frame = try {
            retriever.setDataSource(file.path)
            if (Build.VERSION.SDK_INT >= 27) {
                retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 240, 320)
            } else retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } finally {
            retriever.release()
        } ?: return@withContext null
        try {
            val height = maxOf(1, frame.height / 10)
            val pixels = IntArray(frame.width * height)
            frame.getPixels(pixels, 0, frame.width, 0, frame.height - height, frame.width, height)
            readableMotionColor(pixels)
        } finally {
            frame.recycle()
        }
    } catch (_: Exception) {
        null
    }
}

internal fun readableMotionColor(strip: IntArray): Color {
    var red = 0L
    var green = 0L
    var blue = 0L
    for (pixel in strip) {
        red += pixel shr 16 and 255
        green += pixel shr 8 and 255
        blue += pixel and 255
    }
    val total = strip.size * 255.0
    val r = red / total
    val g = green / total
    val b = blue / total
    // Check the actual quantized sRGB color. Gamma approximations can miss 5:1 on saturated red.
    fun scaled(scale: Double) = Color((r * scale).toFloat(), (g * scale).toFloat(), (b * scale).toFloat())
    val original = scaled(1.0)
    if (original.luminance() <= .16f) return original
    var low = 0.0
    var high = 1.0
    repeat(10) {
        val mid = (low + high) / 2
        if (scaled(mid).luminance() > .16f) high = mid else low = mid
    }
    return scaled(low)
}
