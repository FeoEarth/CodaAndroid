// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.graphics.*
import android.os.Build
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.createBitmap
import androidx.core.graphics.get
import androidx.core.graphics.scale
import androidx.core.graphics.withClip
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private fun Int.alphaAt(fraction: Float) = ColorUtils.setAlphaComponent(this, (fraction.coerceIn(0f, 1f) * 255).roundToInt())
private fun Int.mix(other: Int, amount: Float) = ColorUtils.blendARGB(this, other, amount)

internal data class WidgetColors(val base: Int, val ink: Int, val accent: Int, val onAccent: Int)

private fun coverHue(art: Bitmap?): Int {
    if (art == null) return 0xff779bd1.toInt()
    // Sample a fixed grid, favouring chromatic midtones over borders and lettering.
    val hsv = FloatArray(3)
    var best = -1f
    var color = 0xff779bd1.toInt()
    for (y in 1..7) for (x in 1..7) {
        val pixel = art[x * art.width / 8, y * art.height / 8]
        if (Color.alpha(pixel) < 128) continue
        Color.colorToHSV(pixel, hsv)
        val score = hsv[1] * (.5f + hsv[2]) - kotlin.math.abs(hsv[2] - .62f) * .3f
        if (score > best) {
            best = score
            color = ColorUtils.setAlphaComponent(pixel, 255)
        }
    }
    return color
}

internal fun widgetColors(context: Context, style: WidgetStyle, cover: Bitmap?, darkInk: Boolean = false): WidgetColors {
    val dark = 0xff1c202a.toInt()
    return when (style) {
        WidgetStyle.Expressive -> if (Build.VERSION.SDK_INT >= 31) {
            WidgetColors(context.getColor(android.R.color.system_accent1_900),
                context.getColor(android.R.color.system_accent1_50), context.getColor(android.R.color.system_accent1_200),
                context.getColor(android.R.color.system_accent1_900))
        } else WidgetColors(0xff292845.toInt(), Color.WHITE, 0xffd4c6ff.toInt(), dark)
        WidgetStyle.Clear -> if (darkInk) WidgetColors(0xffedf6ff.toInt(), dark, 0xff215181.toInt(), dark)
            else WidgetColors(dark, Color.WHITE, 0xffdceaff.toInt(), dark)
        WidgetStyle.Minimal -> if (darkInk) WidgetColors(Color.TRANSPARENT, dark, 0xff155588.toInt(), dark)
            else WidgetColors(Color.TRANSPARENT, Color.WHITE, 0xffb4e3ff.toInt(), Color.WHITE)
        else -> {
            val hue = coverHue(cover)
            WidgetColors(hue.mix(dark, if (style == WidgetStyle.Tinted) .68f else .55f),
                Color.WHITE, hue.mix(Color.WHITE, .64f), dark)
        }
    }
}

/** Small fixed-size assets for RemoteViews. No screen capture, live blur or wallpaper access. */
internal class WidgetMaterial(context: Context, val appearance: WidgetAppearance, cover: Bitmap?) {
    val colors = widgetColors(context, appearance.style, cover, appearance.darkInk)
    private val style = appearance.style
    private val strength = appearance.opacity.coerceIn(0, 100) / 100f
    private val texture = if (style == WidgetStyle.Tinted && appearance.texture && cover != null)
        cover.scale(6, 6) else null
    val artwork = if (WidgetContent.Cover in appearance.content) cover?.let { roundedArtwork(it) } else null
    private val glass = style == WidgetStyle.Clear || style == WidgetStyle.Tinted

    fun background(size: WidgetSize): Bitmap? {
        if (style == WidgetStyle.Minimal || strength == 0f) return null
        val (w, h) = when (size) {
            WidgetSize.Compact -> 152 to 68
            WidgetSize.Standard -> 320 to 68
            WidgetSize.Large -> 320 to 188
        }
        val image = createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        val rect = RectF(1f, 1f, w - 1f, h - 1f)
        val radius = if (size != WidgetSize.Large) h / 2f else if (style == WidgetStyle.Expressive) 38f else 26f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val base = colors.base
        val opacity = strength * when (style) {
            WidgetStyle.Clear -> .42f
            WidgetStyle.Tinted -> .78f
            else -> 1f
        }
        texture?.let {
            canvas.withClip(Path().apply { addRoundRect(rect, radius, radius, Path.Direction.CW) }) {
                paint.alpha = (opacity * 155).roundToInt()
                drawBitmap(it, null, rect, paint)
            }
            paint.alpha = 255
        }
        paint.shader = LinearGradient(0f, 0f, w * .85f, h.toFloat(),
            intArrayOf(base.mix(Color.WHITE, if (glass) .20f else .07f).alphaAt(opacity), base.alphaAt(opacity),
                base.mix(Color.BLACK, .3f).alphaAt(opacity)), null, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(rect, radius, radius, paint)
        if (glass) {
            // A narrow specular rim and an inward dark return keep edges visible on both light and dark hosts.
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.65f
            paint.shader = LinearGradient(0f, 0f, w * .23f, h.toFloat(), intArrayOf(
                Color.WHITE.alphaAt(strength * .93f), Color.WHITE.alphaAt(strength * .11f),
                Color.BLACK.alphaAt(strength * .18f), Color.WHITE.alphaAt(strength * .59f)),
                floatArrayOf(0f, .36f, .67f, 1f), Shader.TileMode.CLAMP)
            canvas.drawRoundRect(rect, radius, radius, paint)
            rect.inset(2f, 2f)
            paint.strokeWidth = 2f
            paint.shader = LinearGradient(0f, 0f, 0f, h.toFloat(), Color.BLACK.alphaAt(.18f * strength),
                Color.WHITE.alphaAt(.17f * strength), Shader.TileMode.CLAMP)
            canvas.drawRoundRect(rect, radius - 2, radius - 2, paint)
        }
        return image
    }

    fun playButton(context: Context, pause: Boolean): Bitmap {
        val bitmap = createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        when {
            style == WidgetStyle.Expressive -> {
                val path = Path()
                for (i in 0..160) {
                    val angle = 2 * PI * i / 160
                    val radius = 44 + 2.4 * cos(10 * angle)
                    val x = (48 + radius * cos(angle)).toFloat()
                    val y = (48 + radius * sin(angle)).toFloat()
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                paint.color = colors.accent
                canvas.drawPath(path, paint)
            }
            glass -> {
                paint.shader = LinearGradient(20f, 2f, 68f, 92f, Color.WHITE.alphaAt(.94f),
                    (if (appearance.darkInk && style == WidgetStyle.Clear) colors.base else colors.accent).alphaAt(.65f), Shader.TileMode.CLAMP)
                canvas.drawCircle(48f, 48f, 44f, paint)
                paint.shader = null
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 2f
                paint.color = Color.WHITE.alphaAt(.84f)
                canvas.drawCircle(48f, 48f, 44f, paint)
            }
            style == WidgetStyle.Artwork -> {
                paint.color = colors.accent
                canvas.drawRoundRect(RectF(4f, 4f, 92f, 92f), 30f, 30f, paint)
            }
        }
        val glyph = if (pause) R.drawable.ic_widget_pause else R.drawable.ic_widget_play
        context.getDrawable(glyph)?.mutate()?.apply {
            setBounds(16, 16, 80, 80)
            setTint(colors.onAccent)
            draw(canvas)
        }
        return bitmap
    }

    private fun roundedArtwork(cover: Bitmap): Bitmap {
        val side = minOf(192, cover.width, cover.height)
        val result = createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val src = minOf(cover.width, cover.height)
        paint.shader = BitmapShader(cover, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            setLocalMatrix(Matrix().apply {
                setTranslate((src - cover.width) / 2f, (src - cover.height) / 2f)
                postScale(side.toFloat() / src, side.toFloat() / src)
            })
        }
        val radius = side * if (style == WidgetStyle.Expressive) .34f else .21f
        Canvas(result).drawRoundRect(0f, 0f, side.toFloat(), side.toFloat(), radius, radius, paint)
        return result
    }
}
