// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.*
import org.junit.Test

class BluetoothLyricEnhancementTest {
    private val line = BluetoothLyricProfile()
    private val smart = line.copy(timing = BluetoothLyricTiming.Smart)
    private val cumulative = line.copy(timing = BluetoothLyricTiming.Cumulative)
    private val independent = line.copy(timing = BluetoothLyricTiming.Independent)

    private fun timed(vararg words: String): LyricLine {
        val notes = words.mapIndexed { i, word -> LyricSyllable(1000 + i * 500L, 500, word) }
        return LyricLine(1000, words.joinToString(""), syllables = notes, duration = words.size * 500L)
    }

    private fun timeline(row: LyricLine) = BluetoothLyricTimeline(LyricDocument(listOf(row)))

    private fun BluetoothLyricTimeline.at(time: Long, profile: BluetoothLyricProfile, speed: Float = 1f) =
        frame("resource", time, speed, 0, profile)

    @Test fun profilesRoundTripAndPreviousVersionsInheritCompatibleDefaults() {
        val key = "a".repeat(64)
        val device = BluetoothLyricDevice(key, "private", true)
        val profile = smart.copy(titleLimit = 18, artistLimit = 14, lyricLimit = 21,
            lengthUnit = BluetoothLyricLengthUnit.Width, overflow = BluetoothLyricOverflow.Window,
            refreshMs = 800, display = BluetoothLyricDisplay.TitleArtist, offsetMs = 100,
            interlude = BluetoothLyricInterlude.PreviousLine)
        val legacy = BluetoothLyricCodec.decode("""{"enabled":true,"defaults":{"content":"Translation","offset":-100}}""")
        assertEquals(line.copy(content = BluetoothLyricContent.Translation, offsetMs = -100), legacy.active(device))
        val settings = legacy.copy(defaults = independent, devices = mapOf(key to profile))
        val decoded = BluetoothLyricCodec.decode(BluetoothLyricCodec.encode(settings))
        assertEquals(settings, decoded)
        assertEquals(profile, decoded.active(device))
        assertEquals(independent, decoded.active(device.copy(key = "other")))
        val invalid = BluetoothLyricCodec.decode("""{"defaults":{"timing":"other","overflow":"none","interlude":"other","lyricLimit":-2,
            "titleLimit":100000,"refreshMs":20,"lengthUnit":"bytes"}}""")
        assertEquals(line.copy(titleLimit = BLUETOOTH_LYRIC_MAX_LIMIT), invalid.defaults)
    }

    @Test fun realOnsetsRespectOffsetSpeedSeekAndTheFourModes() {
        val row = timed("你", "好", "世界", "へ")
        val timeline = timeline(row)
        assertEquals("你好世界へ", timeline.at(1250, line).overlay?.first)
        assertEquals(1750L, timeline.at(1250, line).nextMs)
        assertEquals("你", timeline.at(1250, smart).overlay?.first)
        assertEquals(125L, timeline.at(1250, smart, 2f).nextMs)
        assertEquals("你好世界", timeline.at(2250, cumulative).overlay?.first)
        assertEquals("你好世界へ", timeline.at(2550, smart).overlay?.first)
        assertEquals("世界", timeline.at(2250, independent).overlay?.first)
        assertEquals("你", timeline.at(1120, independent).overlay?.first)
        assertEquals("好", timeline.frame("r", 1200, 1f, -100, independent.copy(offsetMs = 400)).overlay?.first)
        assertNull(timeline.at(2250, smart, 0f).overlay)
        assertNull(timeline.at(3000, independent).overlay)
        assertNull(timeline.at(3000, independent).nextMs)
    }

    @Test fun smartUsesEntireLatinWordsIncludingContractionsAndHyphens() {
        val timeline = timeline(timed("“be", "lieve” ", "I", "’m ", "soul-", "ful ", "今", "天"))
        assertEquals("“believe”", timeline.at(1000, smart).overlay?.first)
        assertEquals(1000L, timeline.at(1000, smart).nextMs)
        assertEquals("“believe”", timeline.at(1650, independent).overlay?.first)
        assertEquals("I’m", timeline.at(2150, smart).overlay?.first)
        assertEquals("soul-ful", timeline.at(3200, smart).overlay?.first)
        assertEquals("“believe” I’m", timeline.at(2600, cumulative).overlay?.first)
        assertEquals("“believe” I’m soul-ful 今", timeline.at(4020, smart).overlay?.first)
        assertEquals("“believe” I’m soul-ful 今天", timeline.at(4600, smart).overlay?.first)
    }

    @Test fun incompleteInferredOrDecreasingTimestampsReturnTheEntireLine() {
        val row = timed("真", "实", "时", "间")
        val bad = listOf(
            row.copy(syllables = emptyList()),
            row.copy(syllables = row.syllables.dropLast(1)),
            row.copy(syllables = row.syllables.map { it.copy(timing = LyricTimingOrigin.Inferred) }),
            row.copy(syllables = row.syllables.map { it.copy(duration = 0) }),
            row.copy(syllables = row.syllables.map { it.copy(authoredOnset = false) }),
            row.copy(syllables = row.syllables.map { it.copy(time = it.time + 5000) }),
            row.copy(syllables = row.syllables.map { it.copy(time = it.time - 800) }),
            row.copy(syllables = row.syllables.mapIndexed { i, it -> if (i == 2) it.copy(time = 1100) else it }),
        )
        for (candidate in bad) {
            val cursor = timeline(candidate)
            val frame = cursor.at(1250, independent)
            assertEquals(row.text, frame.overlay?.first)
            assertEquals(cursor.at(1250, line), frame)
        }
        val aligned = row.copy(syllables = row.syllables.map {
            it.copy(timing = LyricTimingOrigin.AlignedSource, authoredOnset = false)
        })
        assertEquals("真", timeline(aligned).at(1250, independent).overlay?.first)
    }

    @Test fun graphemesAndEstimatedColumnsPreserveJoinedEmojiFlagsAndAccents() {
        val family = "👨‍👩‍👧‍👦"
        val value = "A中e\u0301🌙" + family + "🇨🇳Ａ"
        val text = BluetoothText(value)
        assertEquals(7, text.measure(BluetoothLyricLengthUnit.Characters))
        assertEquals(12, text.measure(BluetoothLyricLengthUnit.Width))
        assertEquals("A中e\u0301🌙$family", text.truncate(5, BluetoothLyricLengthUnit.Characters))
        assertEquals("A中e\u0301🌙", text.truncate(7, BluetoothLyricLengthUnit.Width))
        assertEquals("A中e\u0301🌙$family", text.truncate(8, BluetoothLyricLengthUnit.Width))
        assertEquals("", BluetoothText("中").truncate(1, BluetoothLyricLengthUnit.Width))
        assertEquals("", BluetoothText(family).truncate(1, BluetoothLyricLengthUnit.Width))
        assertEquals("⭐", BluetoothText("⭐A").truncate(2, BluetoothLyricLengthUnit.Width))
        val labels = BluetoothSongLabels("中A$family", "歌手Singer")
        val limited = labels.apply("r", BluetoothLyricFrame(null, null),
            line.copy(titleLimit = 3, artistLimit = 4, lengthUnit = BluetoothLyricLengthUnit.Width))
        assertEquals("中A", limited.overlay?.title)
        assertEquals("歌手", limited.overlay?.artist)
        assertNull(labels.apply("r", BluetoothLyricFrame(null, null), line).overlay)
    }

    @Test fun oversizedPagesAndWindowsKeepCurrentWordsAndNeverRunAheadInCumulativeMode() {
        val timeline = timeline(timed("one ", "two ", "three ", "four"))
        val pages = line.copy(lyricLimit = 9, overflow = BluetoothLyricOverflow.Segments)
        val window = cumulative.copy(lyricLimit = 9, overflow = BluetoothLyricOverflow.Window)
        assertEquals("one two", timeline.at(1000, pages).overlay?.first)
        assertEquals(1000L, timeline.at(1000, pages).nextMs)
        assertEquals("three", timeline.at(2010, pages).overlay?.first)
        assertEquals("four", timeline.at(2980, pages).overlay?.first)
        assertEquals("one", timeline.at(1010, window).overlay?.first)
        assertEquals("two three", timeline.at(2250, window).overlay?.first)
        assertEquals("four", timeline.at(2750, window).overlay?.first)
        assertEquals("one two", timeline.at(1510, window).overlay?.first)
        val chinese = timeline(timed("甲", "乙", "丙", "丁", "戊"))
        assertEquals("丙丁戊", chinese.at(3100, window.copy(lyricLimit = 3)).overlay?.first)
        assertEquals("甲乙丙", chinese.at(3100, line.copy(lyricLimit = 3)).overlay?.first)
        assertEquals("丁戊", chinese.at(3100, pages.copy(lyricLimit = 3)).overlay?.first)
        val mixed = timeline(timed("你", "好 ", "be", "lieve ", "世", "界"))
        val narrow = window.copy(lyricLimit = 10, lengthUnit = BluetoothLyricLengthUnit.Width)
        assertEquals("好 believe", mixed.at(2050, narrow).overlay?.first)
        assertEquals("believe 世", mixed.at(3050, narrow).overlay?.first)
        assertEquals("世界", mixed.at(3600, narrow).overlay?.first)
    }

    @Test fun untimedWordsUsePagesOnlyInsideAnActualLineInterval() {
        val pages = independent.copy(lyricLimit = 5, overflow = BluetoothLyricOverflow.Segments)
        val row = LyricLine(1000, "first last", duration = 4000)
        val timeline = timeline(row)
        assertEquals("first", timeline.at(1000, pages).overlay?.first)
        assertEquals(1800L, timeline.at(1000, pages).nextMs)
        assertEquals("last", timeline.at(3100, pages).overlay?.first)
        val unknownEnd = timeline(row.copy(duration = null)).at(3100, pages)
        assertEquals("first", unknownEnd.overlay?.first)
        assertNull(unknownEnd.nextMs)
    }

    @Test fun translationAndTimedReadingKeepTheirOwnClocksAndRespectCombinedFieldLimit() {
        val row = timed("花", "火").copy(translation = "fireworks", romanization = "hana bi",
            romanizationSyllables = listOf(LyricSyllable(1000, 550, "hana "), LyricSyllable(1550, 450, "bi")))
        val timeline = timeline(row)
        val dual = independent.copy(content = BluetoothLyricContent.OriginalRomanization,
            display = BluetoothLyricDisplay.TitleArtist)
        val first = timeline.at(1520, dual)
        assertEquals("火", first.overlay?.first)
        assertEquals("hana", first.overlay?.second)
        assertEquals(30L, first.nextMs)
        assertEquals("bi", timeline.at(1550, dual).overlay?.second)
        assertEquals("fireworks", timeline.at(1200, smart.copy(content = BluetoothLyricContent.Translation)).overlay?.first)
        val limited = timeline.at(1200, line.copy(content = BluetoothLyricContent.OriginalTranslation, lyricLimit = 9))
        assertEquals("花火", limited.overlay?.first)
        assertEquals("fire", limited.overlay?.second)
    }

    @Test fun slowReceiverCoalescesToLatestPositionAndIntervalChangesAreLive() {
        val changes = mutableListOf<String?>()
        val publisher = BluetoothLyricPublisher { changes += it?.first }
        val timeline = timeline(timed("甲", "乙", "丙", "丁"))
        val slow = independent.copy(refreshMs = 1000)
        assertEquals(1000L, publisher.update(timeline.at(1000, slow), 1000))
        assertEquals(500L, publisher.update(timeline.at(1500, slow), 1500))
        assertEquals(listOf("甲"), changes)
        publisher.update(timeline.at(2000, slow), 2000)
        assertEquals(listOf("甲", "丙"), changes)
        publisher.update(timeline.at(2500, independent), 2500)
        publisher.update(timeline.at(2550, independent), 2550)
        publisher.reset()
        assertEquals(listOf("甲", "丙", "丁", null), changes)
    }

    @Test fun pausesBetweenNotesAndLinesNeverRepublishTheSongTitle() {
        val first = LyricLine(1000, "one two", translation = "一二", duration = 1500, syllables = listOf(
            LyricSyllable(1000, 150, "one "), LyricSyllable(1750, 200, "two")))
        val rows = listOf(first, LyricLine(3700, "three", duration = 900), LyricLine(7000, "four", duration = 800))
        val clock = BluetoothLyricTimeline(LyricDocument(rows))
        val events = mutableListOf<String?>()
        val publisher = BluetoothLyricPublisher { events += it?.first }
        for (ms in listOf(1000L, 1350L, 1750L, 2150L, 2500L, 3550L, 3700L, 4600L, 6900L, 7000L, 7800L)) {
            publisher.update(clock.at(ms, independent), ms)
        }
        assertEquals(listOf("one", "two", "three", "four", null), events)
        assertEquals(325L, clock.at(1100, independent, 2f).nextMs)
        for (mode in listOf(line, smart, cumulative, independent)) {
            assertEquals(clock.at(1900, mode).overlay, clock.at(3300, mode).overlay)
            assertEquals(200L, clock.at(3300, mode, 2f).nextMs)
            assertNull(clock.at(3300, mode, 0f).overlay)
        }
        assertEquals("一二", clock.at(2700, line.copy(content = BluetoothLyricContent.Translation)).overlay?.first)
        val interlude = BluetoothLyricTimeline(LyricDocument(listOf(first, rows.last().copy(time = 10_000))))
        val marker = interlude.at(5000, independent.copy(display = BluetoothLyricDisplay.TitleArtist))
        assertEquals("…", marker.overlay?.first)
        assertEquals(BluetoothLyricDisplay.Title, marker.overlay?.display)
        assertNull(marker.overlay?.second)
        assertEquals(5000L, marker.nextMs)
        assertEquals("one", interlude.at(1250, independent).overlay?.first)
    }

    @Test fun interludeChoiceUsesPreviousLeadEvenAfterSeekAndRespectsDisplayMode() {
        val hold = independent.copy(interlude = BluetoothLyricInterlude.PreviousLine,
            content = BluetoothLyricContent.OriginalTranslation, display = BluetoothLyricDisplay.TitleArtist)
        val lead = timed("山", "河", "入", "梦").copy(translation = "in dreams", romanization = "reading")
        val second = LyricLine(10000, "新一句", duration = 2000)
        val clock = BluetoothLyricTimeline(LyricDocument(listOf(
            lead, LyricLine(2100, "啊", duration = 300, background = true),
            LyricLine(3000, "…", duration = 2000), LyricLine(5000, "…", duration = 5000), second,
        )))
        // No previous call to frame() is required to reconstruct the preceding lead.
        val frame = clock.at(7400, hold, 2f)
        assertEquals("山河入梦", frame.overlay?.first)
        assertEquals("in dreams", frame.overlay?.second)
        assertEquals(1300L, frame.nextMs)
        assertEquals("…", clock.at(7400, independent).overlay?.first)
        assertEquals("reading", clock.at(7400, hold.copy(content = BluetoothLyricContent.Romanization)).overlay?.first)
        assertEquals("入梦", clock.at(7400, hold.copy(lyricLimit = 2, overflow = BluetoothLyricOverflow.Window)).overlay?.first)
        assertEquals("新一句", clock.at(10000, hold).overlay?.first)
        assertEquals("山河入梦", clock.at(3100, hold).overlay?.first)
        assertEquals("山", clock.at(1200, hold).overlay?.first)
        assertNull(clock.at(7400, hold, 0f).overlay)
        val generated = BluetoothLyricTimeline(LyricDocument(listOf(lead, second)))
        assertEquals("山河入梦", generated.at(5100, hold).overlay?.first)
        assertEquals("…", generated.at(5100, line).overlay?.first)
    }

    @Test fun introKeepsSongMetadataUntilFirstLyricEvenAfterSeekingBack() {
        val delayed = timed("开", "始").copy(time = 800, duration = 1200)
        val opening = BluetoothLyricTimeline(LyricDocument(listOf(
            LyricLine(0, "…"), LyricLine(400, "……"), delayed, LyricLine(3000, "…"))))
        for (choice in BluetoothLyricInterlude.entries) {
            val dual = independent.copy(interlude = choice, display = BluetoothLyricDisplay.TitleArtist)
            assertNull(opening.at(100, dual).overlay)
            assertNull(opening.at(650, dual).overlay)
            assertNull(opening.at(900, dual).overlay)
            assertEquals(50L, opening.at(900, dual, 2f).nextMs)
            assertEquals("开", opening.at(1000, dual).overlay?.first)
            assertEquals(if (choice == BluetoothLyricInterlude.Indicator) "…" else "开始",
                opening.at(3100, dual).overlay?.first)
            assertNull(opening.at(150, dual).overlay)
            val clipped = BluetoothSongLabels("真正歌名", "真实歌手").apply("resource",
                opening.at(500, dual), dual.copy(titleLimit = 2, artistLimit = 3))
            assertEquals("真正", clipped.overlay?.title)
            assertEquals("真实歌", clipped.overlay?.artist)
            assertNull(clipped.overlay?.first)
        }
    }
}
