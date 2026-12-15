package org.feoearth.coda

import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class ListeningReportTest {
    private val song = Track("qq:1", "A", "A / B", artists = listOf(TrackArtist("A"), TrackArtist("A"), TrackArtist("B")))
    private val zone = ZoneId.of("America/New_York")
    private val today = LocalDate.of(2026, 3, 11)

    @Test fun seeksPausesBufferingSourceChangesAndPromotionUseOneClock() {
        val events = linkedMapOf<String, ListeningEvent>()
        val meter = ListeningMeter { event, _ -> events[event.id] = event }
        val a = QueueSlot("a", song)
        val b = QueueSlot("b", song)
        fun sample(slot: QueueSlot, sec: Long, pos: Long, active: Boolean = true) =
            meter.update(slot, pos * 1000, 240_000, active, sec * 1000, sec * 1000, 0)
        sample(a, 0, 0, false)
        sample(a, 10, 10, false) // preview
        sample(a, 11, 0)
        sample(a, 18, 7, false)
        sample(a, 80, 7)
        meter.discontinuity("a", 10_000, 205_000, 83_000, false)
        sample(a, 88, 210, false)
        sample(a, 92, 201) // replacement, same occurrence
        sample(a, 97, 201) // stalled decoder
        sample(a, 107, 211)
        meter.finish()
        sample(b, 107, 12) // incoming deck has already run for 12s
        meter.discontinuity("b", 42_000, 0, 137_000, true)
        sample(b, 137, 0) // repeat-one
        sample(b, 147, 10)
        meter.finish()
        assertEquals(listOf(25_000L, 30_000L, 10_000L), events.values.map { it.heardMs })
        assertEquals(1, events.values.count { it.countsAsPlay })
    }

    @Test fun clearDuringPlaybackNeverRevivesPriorTime() {
        val events = mutableListOf<Pair<Long, Long>>()
        val meter = ListeningMeter { event, revision -> events.add(revision to event.heardMs) }
        val slot = QueueSlot("a", song)
        listOf(0L, 4L, 6L, 21L, 26L).forEach { t ->
            meter.update(slot, t * 1000, 10_000, true, t * 1000, t * 1000, if (t < 20L) 0L else 1L)
        }
        meter.finish()
        assertEquals(listOf(0L to 6000L, 1L to 5000L), events)
    }

    @Test fun calendarBoundariesStreaksShortSongsAndCreditsAcrossDst() {
        fun event(day: Int, seconds: Long, track: Track = song) = ListeningEvent(day.toString(), track,
            LocalDate.of(2026, 3, day).atTime(18, 30).atZone(zone).toInstant().toEpochMilli(), seconds * 1000, 20_000)
        val input = listOf(event(1, 62), event(2, 5), event(3, 4), event(7, 60), event(8, 72),
            event(8, 10, Track("local:x", "Local", "A", localUri = "file:///a")), event(9, 80))
        val week = ReportPeriod.Week.range(1, today, Locale.FRANCE)
        val report = listeningReport(input.asSequence(), week, input.first().startedAt, zone, today)
        assertEquals(7, report.buckets.size)
        assertTrue(report.earlier)
        assertEquals(147_000L, report.totalMs)
        assertEquals(147_000L, report.hours[18])
        assertEquals(3, report.plays)
        assertEquals(2, report.songs.size)
        assertEquals(2, report.artists.size)
        assertEquals(147_000L, report.artists.first().ms)
        assertEquals(2, report.providers.size)
        assertEquals(2, report.longestStreak)
        assertEquals(2, report.activeDays)
        assertEquals(82_000L, report.peak!!.value)
        val year = listeningReport(input.asSequence(), ReportPeriod.Year.range(0, today), null, zone, today)
        assertEquals(12, year.buckets.size)
        assertEquals(year.totalMs, year.buckets[2].ms)
        assertFalse(event(2, 9).countsAsPlay)
        assertTrue(event(2, 10).countsAsPlay)
        assertTrue(event(2, 5).copy(durationMs = 4_000).countsAsPlay)
    }

    private fun event(date: LocalDate, hour: Int, ms: Long, track: Track = song) = ListeningEvent(
        "$date/$hour/${track.id}", track, date.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli(), ms, 180_000,
    )

    private fun report(vararg events: ListeningEvent, period: ReportPeriod = ReportPeriod.Month) =
        listeningReport(events.asSequence(), period.range(0, today, Locale.CHINA), events.minOfOrNull { it.startedAt }, zone, today, LocalTime.NOON)

    @Test fun activeDaysIncludeAggregatedSkipsAndDifferFromLongestStreak() {
        val report = report(
            event(today.minusDays(5), 17, 60_000),
            event(today.minusDays(4), 17, 59_999),
            event(today.minusDays(3), 17, 20_000),
            event(today.minusDays(3), 18, 20_000),
            event(today.minusDays(3), 19, 20_000),
            event(today.minusDays(2), 17, 90_001),
            event(today, 17, 90_000),
        )
        assertEquals(4, report.activeDays)
        assertEquals(2, report.longestStreak)
        assertEquals(4, report.plays)
        assertEquals(360_000L, report.totalMs)
        assertEquals(2L, report.dailyMinutes)
        assertEquals(today.minusDays(2), report.peak?.key)
    }

    @Test fun skipsRemainRankedEvenWithoutAnyQualifiedPlay() {
        val skip = event(today, 23, 5_000)
        val report = report(skip, event(today, 8, 4_999))
        assertFalse(report.isEmpty)
        assertEquals(0, report.plays)
        assertEquals(0, report.songs.single().plays)
        assertEquals(5_000L, report.songs.single().ms)
        assertEquals(0, report.artists.first().plays)
        assertEquals(0, report.activeDays)
        assertEquals(0, report.longestStreak)
        assertNull(report.dailyMinutes)
        assertEquals("夜猫子", report.listenerType)
        assertFalse(skip.copy(durationMs = 10_001).countsAsPlay)
        assertTrue(skip.copy(durationMs = 10_001, heardMs = 5_001).countsAsPlay)
        assertFalse(skip.copy(durationMs = 0, heardMs = 29_999).countsAsPlay)
        assertTrue(skip.copy(durationMs = 0, heardMs = 30_000).countsAsPlay)
        assertEquals("0 分钟", 29_999L.reportDuration(Locale.CHINA))
        assertEquals("1 分钟", 30_000L.reportDuration(Locale.CHINA))
        assertEquals("1 小时", 3_570_000L.reportDuration(Locale.CHINA))
        assertEquals("1 小时 1 分", 3_630_000L.reportDuration(Locale.CHINA))
    }

    @Test fun listenerTypesUseTheFirstPeakHourByDuration() {
        val types = listOf("深夜漫游者" to 0..4, "清晨唤醒者" to 5..8, "上午专注者" to 9..11,
            "午间放松派" to 12..13, "午后陪伴派" to 14..17, "夜晚沉浸者" to 18..21, "夜猫子" to 22..23)
        for ((title, hours) in types) for (hour in hours) {
            val report = report(event(today, hour, 31_000), event(today, (hour + 1) % 24, 30_000))
            assertEquals(title, report.listenerType)
            assertEquals("最常在 ${hour} 点听歌", report.listenerDetail)
        }
        assertEquals(0, report(event(today, 23, 5_000), event(today, 0, 5_000)).busiestHour)
        val empty = report(period = ReportPeriod.All)
        assertTrue(empty.isEmpty)
        assertNull(empty.busiestHour)
        assertTrue(empty.listenerType.isEmpty())
        assertTrue(empty.buckets.isEmpty())
    }

    @Test fun bucketsIncludeEmptyDatesAndUseFullCalendarYearsForAllTime() {
        val month = report(event(today.withDayOfMonth(1), 0, 60_000), event(today.withDayOfMonth(1).plusMonths(1), 0, 80_000))
        assertEquals(BucketUnit.Day, month.bucketUnit)
        assertEquals(31, month.buckets.size)
        assertEquals(60_000L, month.totalMs)
        assertEquals("1", month.buckets.first().label)
        assertEquals(0L, month.buckets.last().ms)
        val recent = report(event(today.minusYears(2), 13, 30_000), period = ReportPeriod.All)
        assertEquals(BucketUnit.Month, recent.bucketUnit)
        assertEquals(25, recent.buckets.size)
        assertEquals(today.withDayOfMonth(1), recent.buckets.last().start)
        val long = report(event(today.minusYears(2), 12, 30_000), event(today, 6, 15_000), period = ReportPeriod.All)
        assertEquals(BucketUnit.Year, long.bucketUnit)
        assertEquals(listOf("2024", "2025", "2026"), long.buckets.map { it.label })
        assertEquals(listOf(30_000L, 0L, 15_000L), long.buckets.map { it.ms })
        assertEquals("2026年2月", ReportPeriod.Month.range(1, today, Locale.CHINA).label)
        assertEquals("Last week", ReportPeriod.Week.range(1, today, Locale.US).label)
        assertEquals("1 hr 1 min", 3_630_000L.reportDuration(Locale.US))
    }

    @Test fun ranksByPlaysThenTimeAcrossSourcesAndUsesHighestRankedAvailableCover() {
        val other = song.copy(id = "independent:1", sourceId = "independent", remoteId = "1", artwork = "cover")
        val local = song.copy(id = "local:1", localUri = "file:///a", artwork = "local")
        val report = report(event(today, 0, 30_000), event(today, 1, 30_000),
            event(today, 2, 100_000, other), event(today, 3, 45_000, local))
        assertEquals(listOf(song, other, local), report.songs.map { it.item })
        assertEquals(listOf(MusicProvider.of("independent"), MusicProvider.QQ, null), report.providers.map { it.key })
        assertEquals(report.totalMs, report.providers.sumOf { it.value })
        assertEquals(4, report.artists.first().plays)
        assertEquals("cover", report.artistCover("A"))
        assertNull(report.artistCover("unknown"))
    }

    @Test fun autoMixUsesOnlyThePrimaryDeckAndKeepsFractionalTimeBetweenSpeedSamples() {
        val events = linkedMapOf<String, ListeningEvent>()
        val meter = ListeningMeter { event, _ -> events[event.id] = event }
        val slot = QueueSlot("a", song.copy(duration = 20_000))
        fun sample(slot: QueueSlot, position: Long, elapsed: Long, speed: Float) =
            meter.update(slot, position, 20_200, true, elapsed, elapsed, 0, speed)
        sample(slot, 0, 0, 2f)
        sample(slot, 9_999, 5_000, 2f)
        sample(slot.copy(source = 2), 20_000, 10_001, 2f)
        meter.finish()
        // The incoming deck already advanced during the overlap and may have sought to an entry point.
        val promoted = QueueSlot("b", song.copy(id = "kugou:1"))
        sample(promoted, 12_000, 10_001, 1f)
        sample(promoted, 18_000, 16_001, 1f)
        meter.finish()
        assertEquals(listOf(10_000L, 6_000L), events.values.map { it.heardMs })
        assertEquals(listOf(true, false), events.values.map { it.countsAsPlay })
        assertEquals(listOf(MusicProvider.QQ, MusicProvider.Kugou), events.values.map { it.track.playbackProvider })
    }
}
