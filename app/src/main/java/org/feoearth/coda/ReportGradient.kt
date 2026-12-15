// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.Shader
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

internal data class ReportArtwork(val palette: ReportGradient, val cover: Bitmap?)

@Composable
internal fun rememberReportArtwork(url: String?): ReportArtwork = key(url) {
    val context = LocalContext.current
    produceState(ReportArtwork(ReportGradient.fallback, null)) {
        if (url == null) return@produceState
        runRequest {
            withContext(Dispatchers.IO) {
                val source = OfflineMetadataStore.obtain(context).artworkFile(url) ?: coverUrl(url, 480)
                val request = ImageRequest.Builder(context).data(source).size(480, 480).allowHardware(false).build()
                val bitmap = context.imageLoader.execute(request).image?.toBitmap()
                ReportArtwork(ReportGradient.from(bitmap), bitmap)
            }
        }.onSuccess { value = it }
    }.value
}

// ArtworkPalette.swift uses the circular mean so red samples straddling 0° stay red.
internal data class ReportGradient(val primary: Color, val secondary: Color) {
    companion object {
        val fallback = ReportGradient(Color(0xffc92929), Color(0xff380d29))

        fun from(cover: Bitmap?): ReportGradient {
            if (cover == null) return fallback
            val pixels = IntArray(100)
            Bitmap.createScaledBitmap(cover, 10, 10, true).getPixels(pixels, 0, 10, 0, 0, 10, 10)
            val hsv = FloatArray(3)
            var x = 0.0
            var y = 0.0
            var saturation = 0f
            var brightness = 0f
            var total = 0f
            for (pixel in pixels) {
                val alpha = (pixel ushr 24) / 255f
                if (alpha <= .1f) continue
                android.graphics.Color.colorToHSV(pixel, hsv)
                val angle = Math.toRadians(hsv[0].toDouble())
                val value = hsv[2] * alpha
                val weight = (hsv[1] * (1f - abs(value - .55f))).coerceAtLeast(.01f)
                x += cos(angle) * weight
                y += sin(angle) * weight
                saturation += hsv[1] * weight
                brightness += value * weight
                total += weight
            }
            if (total == 0f) return fallback
            val hue = (Math.toDegrees(atan2(y, x)).toFloat() + 360f) % 360f
            val sat = (saturation / total * 1.15f).coerceAtMost(.72f)
            val value = brightness / total
            return ReportGradient(
                Color.hsv(hue, sat, value.coerceIn(.32f, .50f)),
                Color.hsv((hue + 21.6f) % 360f, (sat * 1.1f).coerceAtMost(.8f), (value * .5f).coerceIn(.12f, .26f)),
            )
        }
    }
}

/** Same coordinates for Compose and bitmap export. Mask the bitmap shader without a full-size saveLayer. */
internal fun Canvas.drawReportGradient(width: Float, height: Float, gradient: ReportGradient, cover: Bitmap?) {
    val clamp = Shader.TileMode.CLAMP
    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    paint.shader = LinearGradient(0f, 0f, width, height, gradient.primary.toArgb(), gradient.secondary.toArgb(), clamp)
    drawRect(0f, 0f, width, height, paint)
    if (cover != null) {
        val side = maxOf(width, height) * .75f
        val cx = width - side * .2f
        val cy = side * .2f
        val scale = side / minOf(cover.width, cover.height)
        val artwork = BitmapShader(cover, clamp, clamp).apply {
            setLocalMatrix(Matrix().apply {
                setScale(scale, scale)
                postTranslate(cx - scale * cover.width / 2, cy - scale * cover.height / 2)
            })
        }
        val mask = RadialGradient(cx, cy, side / 2, intArrayOf(0x59000000, 0x59000000, 0),
            floatArrayOf(0f, .2f, 1f), clamp)
        paint.shader = ComposeShader(artwork, mask, PorterDuff.Mode.DST_IN)
        drawRect(0f, 0f, width, height, paint)
    }
    paint.shader = LinearGradient(0f, 0f, 0f, height, 0x0d000000, 0x59000000, clamp)
    drawRect(0f, 0f, width, height, paint)
}
