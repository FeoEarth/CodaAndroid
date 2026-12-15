// SPDX-License-Identifier: AGPL-3.0-or-later
// Periods and thresholds follow Coda 0.1.6 ListeningReport and ListeningLog (575e364).
package org.feoearth.coda

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.time.temporal.WeekFields
import java.util.Locale

internal data class ListeningEvent(
    val id: String, val track: Track, val startedAt: Long, val heardMs: Long, val durationMs: Long,
) {
    val countsAsPlay: Boolean get() = heardMs >= if (durationMs > 0)
        ((durationMs.coerceAtMost(60_000L) + 1) / 2).coerceAtLeast(MINIMUM_MS) else 30_000L

    companion object { const val MINIMUM_MS = 5_000L }
}

private val Locale.english get() = language == "en"

internal enum class ReportPeriod(private val zh: String, private val en: String) {
    Week("周", "Week"), Month("月", "Month"), Year("年", "Year"), All("全部", "All");

    val title get() = if (Locale.getDefault().english) en else zh

    fun range(offset: Int, today: LocalDate = LocalDate.now(), locale: Locale = Locale.getDefault()): ReportRange {
        val shift = offset.coerceAtLeast(0).toLong()
        val start = when (this) {
            Week -> today.with(TemporalAdjusters.previousOrSame(WeekFields.of(locale).firstDayOfWeek)).minusWeeks(shift)
            Month -> today.withDayOfMonth(1).minusMonths(shift)
            Year -> today.withDayOfYear(1).minusYears(shift)
            All -> return ReportRange(this, null, null, if (locale.english) "All time" else "全部时间", locale)
        }
        val end = when (this) {
            Week -> start.plusWeeks(1)
            Month -> start.plusMonths(1)
            else -> start.plusYears(1)
        }
        val label = when (this) {
            Week -> when (shift) {
                0L -> if (locale.english) "This week" else "本周"
                1L -> if (locale.english) "Last week" else "上周"
                else -> "${start.shortDate(locale)} – ${end.minusDays(1).shortDate(locale)}"
            }
            Month -> when {
                shift == 0L -> if (locale.english) "This month" else "本月"
                locale.english -> start.format(DateTimeFormatter.ofPattern("MMMM yyyy", locale))
                else -> "${start.year}年${start.monthValue}月"
            }
            else -> when {
                shift == 0L -> if (locale.english) "This year" else "今年"
                locale.english -> start.year.toString()
                else -> "${start.year}年"
            }
        }
        return ReportRange(this, start, end, label, locale)
    }
}

internal fun LocalDate.shortDate(locale: Locale = Locale.getDefault()) =
    if (locale.english) format(DateTimeFormatter.ofPattern("MMM d", locale)) else "${monthValue}月${dayOfMonth}日"

internal val Long.reportMinutes: Long get() = (this + 30_000) / 60_000

internal fun Long.reportDuration(locale: Locale = Locale.getDefault()): String {
    val minutes = reportMinutes
    val hours = minutes / 60
    val rest = minutes % 60
    return when {
        hours == 0L -> if (locale.english) "$minutes min" else "$minutes 分钟"
        rest == 0L -> if (locale.english) "$hours hr" else "$hours 小时"
        else -> if (locale.english) "$hours hr $rest min" else "$hours 小时 $rest 分"
    }
}

internal data class ReportRange(
    val period: ReportPeriod, val start: LocalDate?, val end: LocalDate?, val label: String,
    val locale: Locale = Locale.getDefault(),
)
internal enum class BucketUnit { Day, Month, Year }
internal data class ReportRank<T>(val item: T, val plays: Int, val ms: Long)
internal data class ReportBucket(val label: String, val ms: Long, val start: LocalDate)
internal data class ReportDevice(val id: String, val name: String, val kind: String) {
    companion object { const val LOCAL = "" }
}

internal data class ListeningReport(
    val range: ReportRange, val earlier: Boolean, val totalMs: Long, val plays: Int,
    val activeDays: Int, val longestStreak: Int, val peak: Map.Entry<LocalDate, Long>?,
    val songs: List<ReportRank<Track>>, val artists: List<ReportRank<String>>,
    val providers: List<Map.Entry<MusicProvider?, Long>>, val hours: List<Long>, val buckets: List<ReportBucket>,
    val artistTracks: Map<String, List<Track>>, val bucketUnit: BucketUnit, val writeFailed: Boolean = false,
    val peers: List<ReportDevice> = emptyList(),
    val device: String? = null,
    val hasHistory: Boolean = false,
) {
    val includesOtherDevices get() = peers.isNotEmpty() && device != ReportDevice.LOCAL
    val isEmpty get() = totalMs <= 0L
    val dailyMinutes = if (activeDays > 0) (totalMs / activeDays).reportMinutes else null
    val busiestHour = hours.indices.maxByOrNull { hours[it] }?.takeIf { hours[it] > 0 }
    private val english = range.locale.english
    val listenerType = when (busiestHour) {
        null -> ""
        in 0..4 -> if (english) "Midnight wanderer" else "深夜漫游者"
        in 5..8 -> if (english) "Early riser" else "清晨唤醒者"
        in 9..11 -> if (english) "Morning focus" else "上午专注者"
        in 12..13 -> if (english) "Lunchtime listener" else "午间放松派"
        in 14..17 -> if (english) "Afternoon companion" else "午后陪伴派"
        in 18..21 -> if (english) "Evening enthusiast" else "夜晚沉浸者"
        else -> if (english) "Night owl" else "夜猫子"
    }
    val listenerDetail = busiestHour?.let {
        if (english) "You listen most at ${it.toString().padStart(2, '0')}:00" else "最常在 ${it} 点听歌"
    }.orEmpty()

    fun artistCover(name: String) = artistTracks[name]?.firstNotNullOfOrNull { it.artwork?.takeIf(String::isNotBlank) }
}

internal fun Track.reportArtists() = artists.map { it.name.trim() }.filter(String::isNotBlank)
    .ifEmpty { artist.split(" / ").map(String::trim).filter(String::isNotBlank) }.distinct()

private class RankTotals<T>(val item: T) {
    var plays = 0
    var ms = 0L
    fun add(play: Boolean, heardMs: Long) {
        if (play) plays++
        ms += heardMs
    }
}

private fun <T> Collection<RankTotals<T>>.ranked() = sortedWith(
    compareByDescending<RankTotals<T>> { it.plays }.thenByDescending { it.ms }
).map { ReportRank(it.item, it.plays, it.ms) }

// As in Coda, an event belongs to the local period and hour when it began.
internal fun listeningReport(
    events: Sequence<ListeningEvent>, range: ReportRange, firstMs: Long?,
    zone: ZoneId = ZoneId.systemDefault(), today: LocalDate = LocalDate.now(zone),
    now: LocalTime = LocalTime.now(zone),
): ListeningReport {
    val songs = linkedMapOf<String, RankTotals<Track>>()
    val artists = linkedMapOf<String, RankTotals<String>>()
    val credits = mutableMapOf<String, List<String>>()
    val providers = mutableMapOf<MusicProvider?, Long>()
    val days = sortedMapOf<LocalDate, Long>()
    val hours = MutableList(24) { 0L }
    var plays = 0
    var total = 0L
    var earliest = Long.MAX_VALUE
    for (event in events) {
        if (event.heardMs < ListeningEvent.MINIMUM_MS) continue
        val time = Instant.ofEpochMilli(event.startedAt).atZone(zone)
        val day = time.toLocalDate()
        if (range.start != null && day < range.start || range.end != null && day >= range.end) continue
        val track = event.track
        earliest = minOf(earliest, event.startedAt)
        total += event.heardMs
        val play = event.countsAsPlay
        if (play) plays++
        songs.getOrPut(track.id) { RankTotals(track) }.add(play, event.heardMs)
        for (artist in credits.getOrPut(track.id) { track.reportArtists() }) {
            artists.getOrPut(artist) { RankTotals(artist) }.add(play, event.heardMs)
        }
        val platform = track.playbackProvider
        providers[platform] = (providers[platform] ?: 0L) + event.heardMs
        hours[time.hour] += event.heardMs
        days[day] = (days[day] ?: 0L) + event.heardMs
    }
    val active = days.filterValues { it >= 60_000L }.keys
    var previous: LocalDate? = null
    var run = 0
    var streak = 0
    for (date in active) {
        run = if (previous?.plusDays(1) == date) run + 1 else 1
        streak = maxOf(streak, run)
        previous = date
    }
    val first = firstMs?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
    val earlier = range.start != null && first != null && first < range.start
    val start = range.start ?: days.keys.firstOrNull()
    val unit = when (range.period) {
        ReportPeriod.Week, ReportPeriod.Month -> BucketUnit.Day
        ReportPeriod.Year -> BucketUnit.Month
        ReportPeriod.All -> {
            val anniversary = start?.let { Instant.ofEpochMilli(earliest).atZone(zone).plusYears(2) }
            if (anniversary != null && anniversary <= today.atTime(now).atZone(zone)) BucketUnit.Year else BucketUnit.Month
        }
    }
    val buckets = reportBuckets(range, days, start, today, unit)
    val songRanks = songs.values.ranked()
    val artistRanks = artists.values.ranked()
    val artistTracks = artistRanks.associate { it.item to mutableListOf<Track>() }
    for ((track) in songRanks) {
        for (artist in credits.getValue(track.id)) artistTracks[artist]?.add(track)
    }
    return ListeningReport(range, earlier, total, plays, active.size, streak, days.maxByOrNull { it.value },
        songRanks, artistRanks, providers.entries.sortedByDescending { it.value }, hours, buckets, artistTracks, unit)
}

private fun reportBuckets(
    range: ReportRange, days: Map<LocalDate, Long>, start: LocalDate?, today: LocalDate, unit: BucketUnit,
): List<ReportBucket> {
    if (start == null) return emptyList()
    fun bucket(date: LocalDate) = when (unit) {
        BucketUnit.Day -> date
        BucketUnit.Month -> date.withDayOfMonth(1)
        BucketUnit.Year -> date.withDayOfYear(1)
    }
    val totals = mutableMapOf<LocalDate, Long>()
    for ((day, ms) in days) {
        val key = bucket(day)
        totals[key] = (totals[key] ?: 0L) + ms
    }
    val formatter = when {
        range.period == ReportPeriod.Week -> "EEE"
        unit == BucketUnit.Day -> "d"
        unit == BucketUnit.Year -> "yyyy"
        range.locale.english -> "MMM"
        else -> "M月"
    }.let { DateTimeFormatter.ofPattern(it, if (range.locale.english) range.locale else Locale.CHINA) }
    val end = range.end ?: maxOf(today, start).plusDays(1)
    return buildList {
        var cursor = bucket(start)
        while (cursor < end && size < 400) {
            add(ReportBucket(cursor.format(formatter), totals[cursor] ?: 0L, cursor))
            cursor = when (unit) {
                BucketUnit.Day -> cursor.plusDays(1)
                BucketUnit.Month -> cursor.plusMonths(1)
                BucketUnit.Year -> cursor.plusYears(1)
            }
        }
    }
}
