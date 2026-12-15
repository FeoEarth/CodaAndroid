// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

internal object ReportIcons {
    private fun filled(name: String, path: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        addPath(PathParser().parsePathString(path).toNodes(), fill = SolidColor(Color.Black))
    }.build()

    val Sparkles = filled("Sparkles", "M10 4 Q11.5 12 19 13 Q11.5 14 10 22 Q8.5 14 1 13 Q8.5 12 10 4Z " +
        "M18 0 Q18.8 4.2 23 5 Q18.8 5.8 18 10 Q17.2 5.8 13 5 Q17.2 4.2 18 0Z M19 16L20 18L22 19L20 20L19 22L18 20L16 19L18 18Z")
    val Flame = filled("Flame", "M10 1 Q17 5 16 12 Q19 10 18 7 C26 18 16 23 12 23 C4 23 0 16 6 8 Q6 12 9 12 Q13 7 10 1Z")
    private val moon = filled("Moon", "M12 2 A10 10 0 1 0 22 13 A9 9 0 0 1 12 2Z M18 1L19 5L23 6L19 7L18 11L17 7L13 6L17 5Z")
    private val sun = filled("Sun", "M12 6 A6 6 0 1 0 12 18 A6 6 0 1 0 12 6Z M11 0H13V4H11Z M11 20H13V24H11Z " +
        "M0 11H4V13H0Z M20 11H24V13H20Z M3 4L4 3L7 6L6 7Z M17 6L20 3L21 4L18 7Z M3 20L6 17L7 18L4 21Z M17 18L18 17L21 20L20 21Z")
    private const val horizon = "M1 17H23V19H1Z M5 21H19V23H5Z M6 16 A6 6 0 0 1 18 16Z M1 14H4V16H1Z " +
        "M20 14H23V16H20Z M3 9L4 8L7 11L6 12Z M17 11L20 8L21 9L18 12Z "
    private val sunrise = filled("Sunrise", horizon + "M11 8V4L9 6L8 5L12 1L16 5L15 6L13 4V8Z")
    private val sunset = filled("Sunset", horizon + "M11 1H13V5L15 3L16 4L12 8L8 4L9 3L11 5Z")
    fun hour(hour: Int) = when (hour) {
        in 5..8 -> sunrise
        in 9..17 -> sun
        in 18..21 -> sunset
        else -> moon
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun ListeningTrendCard(report: ListeningReport) {
    ReportCard(stringResource(R.string.lr_trend)) {
        report.peak?.let {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.lr_peak), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 15.sp)
                Text(it.key.shortDate(), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Text(it.value.reportDuration(), fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary)
            }
        }
        val buckets = report.buckets
        val stride = when (report.bucketUnit) {
            BucketUnit.Day -> if (report.range.period == ReportPeriod.Week) 1 else 7
            BucketUnit.Month -> if (buckets.size > 12) 3 else 2
            BucketUnit.Year -> 1
        }
        ListeningBars(buckets.map { it.ms }, buckets.map { it.label }, stride)
        Text(stringResource(R.string.lr_units), fontSize = 11.sp, lineHeight = 14.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun ListeningHoursCard(report: ListeningReport) {
    ReportCard(stringResource(R.string.lr_hours)) {
        report.busiestHour?.let {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val accent = MaterialTheme.colorScheme.primary
                Icon(ReportIcons.hour(it), null, Modifier.size(44.dp).background(accent.copy(.12f), CircleShape)
                    .padding(10.dp), tint = accent)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(report.listenerType, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                    Text(report.listenerDetail, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 15.sp)
                }
            }
        }
        ListeningBars(report.hours, (0..24).map { stringResource(R.string.lr_hour, it) }, 6, hourly = true)
    }
}

// Use whole-minute steps on the leading axis, even when the largest bucket is below one minute.
private fun minuteTicks(peakMs: Long): List<Long> {
    val minutes = peakMs / 60_000.0
    val target = (minutes / 4).coerceAtLeast(1.0)
    val scale = 10.0.pow(floor(log10(target))).toLong()
    val step = listOf(1, 2, 5, 10).first { it * scale >= target } * scale
    return (0..ceil(minutes / step).toInt().coerceAtLeast(1)).map { it * step }
}

@Composable
private fun ListeningBars(values: List<Long>, labels: List<String>, stride: Int, hourly: Boolean = false) {
    if (values.isEmpty()) return
    val peak = values.indices.maxBy { values[it] }
    val ticks = remember(values[peak]) { minuteTicks(values[peak]) }
    val scale = if (hourly) values[peak].coerceAtLeast(1_000) else ticks.last() * 60_000
    val colors = MaterialTheme.colorScheme
    val ink = colors.onSurfaceVariant
    var selected by remember(values, labels) { mutableStateOf<Int?>(null) }
    val paint = remember { Paint(Paint.ANTI_ALIAS_FLAG) }
    Box(Modifier.fillMaxWidth().height(if (hourly) 110.dp else 180.dp)) {
        val density = androidx.compose.ui.platform.LocalDensity.current
        val leading = with(density) {
            paint.textSize = 11.sp.toPx()
            paint.color = ink.toArgb()
            if (hourly) 0.dp else paint.measureText(ticks.last().toString()).toDp() + 8.dp
        }
        val top = if (hourly) 6.dp else 9.dp
        val bottom = 20.dp
        Canvas(Modifier.fillMaxSize()) {
            val left = leading.toPx()
            val plotWidth = (size.width - left).coerceAtLeast(1f)
            val barSlot = plotWidth / values.size
            val baseline = size.height - bottom.toPx()
            val plotHeight = baseline - top.toPx()
            val canvas = drawContext.canvas.nativeCanvas
            if (!hourly) {
                paint.textAlign = Paint.Align.RIGHT
                ticks.forEachIndexed { i, tick ->
                    val y = baseline - plotHeight * i / ticks.lastIndex
                    drawLine(colors.onSurface.copy(.10f), Offset(left, y), Offset(size.width, y), 1.dp.toPx())
                    canvas.drawText(tick.toString(), left - 6.dp.toPx(), y - (paint.ascent() + paint.descent()) / 2, paint)
                }
            }
            val gap = if (hourly) 3.dp.toPx() else barSlot * .22f
            val width = (barSlot - gap).coerceAtLeast(.5f)
            values.forEachIndexed { index, value ->
                if (!hourly && value == 0L) return@forEachIndexed
                val h = (plotHeight * value / scale).coerceAtLeast(if (hourly) 4.dp.toPx() else 1f)
                val origin = Offset(left + index * barSlot + gap / 2, baseline - h)
                val bar = Size(width, h)
                val corner = CornerRadius(if (hourly) 3.dp.toPx() else 4.dp.toPx())
                if (index == peak) {
                    drawRoundRect(Brush.linearGradient(listOf(Color(0xfff85b5b), Color(0xffc92929)),
                        origin, origin + Offset(width, h)), origin, bar, corner)
                } else {
                    val opacity = if (index == selected) .8f else if (value > 0) .4f else .12f
                    drawRoundRect(colors.primary.copy(opacity), origin, bar, corner)
                }
            }
            paint.textAlign = Paint.Align.LEFT
            var previous = left - 5.dp.toPx()
            for (index in labels.indices step stride) {
                val label = labels[index]
                val widthPx = paint.measureText(label)
                val center = left + (index + if (hourly) 0f else .5f) * barSlot
                val x = (center - widthPx / 2).coerceIn(left, (size.width - widthPx).coerceAtLeast(left))
                if (x >= previous + 4.dp.toPx()) {
                    canvas.drawText(label, x, size.height - paint.descent(), paint)
                    previous = x + widthPx
                }
            }
        }
        Row(Modifier.fillMaxSize().padding(start = leading, bottom = bottom)) {
            values.forEachIndexed { index, value ->
                val description = labels[index] + " · " + value.reportDuration()
                Spacer(Modifier.weight(1f).fillMaxHeight().semantics { contentDescription = description }
                    .clickable { selected = if (selected == index) null else index })
            }
        }
        selected?.let {
            Text(labels[it] + " · " + values[it].reportDuration(), Modifier.align(Alignment.TopCenter)
                .background(colors.surface, CircleShape).padding(horizontal = 10.dp, vertical = 3.dp),
                fontSize = 12.sp, lineHeight = 16.sp, color = colors.primary)
        }
    }
}
