// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.graphics.*
import android.os.Build
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withClip
import androidx.core.graphics.withScale
import androidx.core.graphics.withTranslation
import kotlin.math.roundToInt

/** Coda's 360 × 640 point artboard, at 3× on every display. Only the sheet rounds its corners. */
internal fun renderReportCard(
    context: Context, report: ListeningReport, label: String, palette: ReportGradient, images: Map<String, Bitmap>,
): Bitmap {
    val bitmap = createBitmap(1080, 1920)
    val canvas = Canvas(bitmap)
    canvas.scale(3f, 3f)
    canvas.drawReportGradient(360f, 640f, palette, images[report.songs.firstOrNull()?.item?.artwork])
    ReportCardRenderer(context, canvas, images).draw(report, label)
    return bitmap
}

private class ReportCardRenderer(
    private val context: Context, private val canvas: Canvas, private val images: Map<String, Bitmap>,
) {
    private val digits = androidx.core.content.res.ResourcesCompat.getFont(context, R.font.report_digits) ?: android.graphics.Typeface.DEFAULT
    private val regular = Typeface.DEFAULT
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val bold = Typeface.DEFAULT_BOLD
    private val heavy = if (Build.VERSION.SDK_INT >= 28) Typeface.create(regular, 900, false) else
        Typeface.create("sans-serif-black", Typeface.NORMAL)
    private val note = context.getDrawable(R.drawable.ic_coda_music)?.mutate()?.apply { alpha = 153 }
    private val coverPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private fun font(size: Int, face: Typeface = regular, opacity: Float = 1f, tracking: Int = 0) =
        TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            typeface = face
            textSize = size.toFloat()
            letterSpacing = tracking.toFloat() / size
            color = Color.WHITE
            alpha = (opacity * 255).roundToInt()
        }

    private fun line(text: String, x: Float, baseline: Float, paint: TextPaint, width: Float = 334f - x) {
        val short = TextUtils.ellipsize(text, paint, width, TextUtils.TruncateAt.END)
        canvas.drawText(short, 0, short.length, x, baseline, paint)
    }

    private fun cover(url: String?, x: Float, y: Float, size: Int, radius: Float) {
        val area = RectF(x, y, x + size, y + size)
        val mask = Path().apply { addRoundRect(area, radius, radius, Path.Direction.CW) }
        val image = images[url]
        canvas.withClip(mask) {
            drawColor(0x26ffffff)
            if (image == null) {
                withTranslation(area.centerX(), area.centerY()) {
                    val half = (size * .2f).roundToInt()
                    note?.setBounds(-half, -half, half, half)
                    note?.draw(this)
                }
            } else {
                val side = minOf(image.width, image.height)
                val left = (image.width - side) / 2
                val top = (image.height - side) / 2
                drawBitmap(image, Rect(left, top, left + side, top + side), area, coverPaint)
            }
        }
    }

    fun draw(report: ListeningReport, label: String) {
        line("CODA", 26f, 39f, font(13, heavy, tracking = 3))
        val period = font(13, medium, .75f)
        line(label, maxOf(100f, 334f - period.measureText(label)), 39f, period)
        summary(report)
        var y = 184f
        report.songs.firstOrNull()?.let { y += favorite(it, y) + 18f }
        val heading = font(11, bold, .6f, tracking = 1)
        line(context.getString(R.string.report_card_top_tracks), 26f, y + 11, heading)
        y += 21f
        report.songs.take(5).drop(1).forEachIndexed { index, song ->
            songRow(index + 2, song, y)
            y += 42f
        }
        if (report.artists.isNotEmpty()) {
            line(context.getString(R.string.report_card_top_artists), 26f, y + 21f, heading)
            artists(report, y + 31f)
        }
        val credit = context.getString(R.string.report_card_credit)
        val watermark = font(10, medium, .55f)
        val right = 334f - watermark.measureText(credit)
        if (report.listenerType.isNotEmpty()) {
            line(report.listenerType, 26f, 595f, font(15, bold), right - 34f)
            line(report.listenerDetail, 26f, 611f, font(11, opacity = .7f), right - 34f)
        }
        line(credit, right, 611f, watermark)
    }

    private fun summary(report: ListeningReport) {
        line(context.getString(R.string.report_card_title), 26f, 74f, font(15, medium, .8f))
        val minutes = report.totalMs.reportMinutes.toString()
        val unit = context.getString(R.string.report_card_minutes)
        val unitFont = font(18, bold, .85f)
        val number = font(60, digits)
        val available = 302f - unitFont.measureText(unit)
        number.textSize *= (available / number.measureText(minutes)).coerceIn(.5f, 1f)
        line(minutes, 26f, 137f, number, available)
        line(unit, 32f + minOf(available, number.measureText(minutes)), 137f, unitFont)

        val stats = listOf(
            report.plays to R.string.report_card_plays, report.songs.size to R.string.report_card_tracks,
            report.artists.size to R.string.report_card_artists, report.activeDays to R.string.report_card_days,
        ).map { (value, label) -> value.toString() to context.getString(label) }
        val count = font(15, digits)
        val name = font(11, opacity = .7f)
        val width = stats.fold(-14f) { sum, (value, title) ->
            sum + count.measureText(value) + 3f + name.measureText(title) + 14f
        }
        // Fit very large all-time counts and longer localized units on one baseline.
        canvas.withTranslation(26f, 162f) {
            val scale = minOf(1f, 308f / width)
            withScale(scale, scale) {
                var x = 0f
                stats.forEach { (value, title) ->
                    drawText(value, x, 0f, count)
                    x += count.measureText(value) + 3f
                    drawText(title, x, 0f, name)
                    x += name.measureText(title) + 14f
                }
            }
        }
    }

    private fun favorite(song: ReportRank<Track>, y: Float): Float {
        val name = song.item.title
        val title = StaticLayout.Builder.obtain(name, 0, name.length, font(19, bold), 210)
            .setMaxLines(2).setEllipsize(TextUtils.TruncateAt.END).setIncludePad(false).build()
        val height = maxOf(84f, title.height + 55f)
        cover(song.item.artwork, 26f, y + (height - 84f) / 2, 84, 14f)
        val top = y + (height - title.height - 55f) / 2
        line(context.getString(R.string.report_card_favorite), 124f, top + 11f, font(11, bold, .7f))
        canvas.withTranslation(124f, top + 17f) { title.draw(this) }
        val bottom = top + 17f + title.height
        line(song.item.artist, 124f, bottom + 16f, font(13, opacity = .75f))
        line(context.getString(R.string.report_card_listened, song.plays), 124f, bottom + 35f, font(12, medium, .9f))
        return height
    }

    private fun songRow(rank: Int, song: ReportRank<Track>, y: Float) {
        val rankFont = font(14, digits, .7f)
        val index = rank.toString()
        line(index, 35f - rankFont.measureText(index) / 2, y + 22f, rankFont)
        cover(song.item.artwork, 54f, y, 34, 7f)
        val plays = context.getString(R.string.report_card_times, song.plays)
        val count = font(11, medium, .7f)
        val right = 334f - count.measureText(plays)
        line(song.item.title, 98f, y + 14f, font(13, medium), right - 112f)
        line(song.item.artist, 98f, y + 29f, font(11, opacity = .65f), right - 112f)
        line(plays, right, y + 21f, count)
    }

    private fun artists(report: ListeningReport, y: Float) {
        val names = report.artists.take(3).map { it.item }
        val style = font(12, medium)
        val widths = names.map { style.measureText(it) }
        // Give unused space from short names to longer ones, preserving the 12 pt gaps.
        var remaining = 308f - 32 * names.size - 12 * (names.size - 1)
        var cap = remaining / names.size
        for ((i, width) in widths.sorted().withIndex()) {
            cap = remaining / (names.size - i)
            if (width >= cap) break
            remaining -= width
        }
        var x = 26f
        names.forEachIndexed { index, name ->
            val width = minOf(widths[index], cap)
            cover(report.artistCover(name), x, y, 26, 13f)
            line(name, x + 32f, y + 17f, style, width)
            x += 44f + width
        }
    }
}
