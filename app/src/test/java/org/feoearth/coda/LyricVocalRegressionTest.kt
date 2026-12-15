// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class LyricVocalRegressionTest {
    @Test fun rolesSurviveLrcToYrcTransferAndSecondaryVoiceInheritsScrollFocus() {
        val rows = Lyrics.parse("""
            [00:00.00]作词：小明
            [00:00.25]合声：录音室
            [00:00.80]【甲】
            [00:01.00]聽，我說
            [00:02.00]乙：我也唱
            [00:05.00]合：结尾
        """.trimIndent(), timed = """
            [1010,2000](1010,500,0)听(1510,1500,0)我说
            [2010,2400](2010,800,0)我(2810,1600,0)也唱
            [5000,700](5000,700,0)结尾
        """.trimIndent())
        assertEquals(listOf("甲", "乙", "合"), rows.map { it.agent?.name })
        assertEquals(listOf(false, true, false), rows.map { it.agent?.flipped })
        assertTrue(rows.last().agent!!.group)
        val timeline = LyricPlaybackTimeline(rows)
        assertEquals(setOf(0, 1), timeline.position(2.4).active)
        assertEquals(0, timeline.position(2.4).focus)
        assertEquals(setOf(1), timeline.position(3.7).active)
        assertEquals(0, timeline.position(3.7).focus)
        assertEquals(2, timeline.position(5.01).focus)
        assertEquals(0, timeline.position(1.4).focus)
    }

    @Test fun simultaneousIdenticalPeopleAndAThirdSoloStayDistinct() {
        val rows = Lyrics.parse("[00:01]A: hi\n[00:01]B: hi\n[00:03]C: Hey\n[00:04]B: You")
        assertEquals(listOf("A", "B", "C", "B"), rows.map { it.agent?.name })
        assertEquals(listOf(false, true, false, true), rows.map { it.agent?.flipped })
        val timeline = LyricPlaybackTimeline(rows)
        assertEquals(setOf(0, 1), timeline.position(1.0).active)
        assertEquals(3, timeline.position(4.0).focus)
        assertEquals("男：独唱", Lyrics.parse("[00:01]男：独唱").single().text)
    }

    @Test fun inlineLabelsDoNotMoveNotesAndSoloParenthesesAreLiteral() {
        val rows = Lyrics.parse("", timed = """
            [1000,600](1000,300,0)甲：哈(1300,300,0)喽
            [2000,600](2000,600,0)乙：你好
            [3000,900](3000,900,0)故事（未完）
        """.trimIndent())
        assertEquals(listOf("哈喽", "你好", "故事（未完）"), rows.map { it.text })
        assertEquals(1000L, rows[0].syllables.first().time)
        assertEquals(300L, rows[0].syllables.first().duration)
        assertTrue(rows.none { it.background })
    }

    @Test fun backgroundBeforeAndAfterAndIndependentOverlapsKeepTheirOwnClock() {
        val rows = Lyrics.parse("", timed = """
            [1000,2400](1000,2200,0)来(1300,300,0)（来）
            [3500,1200](3500,400,0)(hey)(3900,800,0)你
            [5000,2000](5000,2000,0)唱
            [5200,900](5200,900,0)【和声】啦
        """.trimIndent())
        assertEquals(listOf(false, true, true, false, false, true), rows.map { it.background })
        assertEquals(listOf(1000L, 1300L, 3500L, 3900L, 5000L, 5200L), rows.map { it.time })
        val timeline = LyricPlaybackTimeline(rows)
        assertEquals(setOf(0, 1), timeline.position(1.4).active)
        assertEquals(4, timeline.position(5.3).focus)
        assertEquals(2, timeline.position(5.3).active.size)
    }

    @Test fun overlappingLrcOnlyHarmonyKeepsItsOwnOnsetAndNoInventedNotes() {
        val rows = Lyrics.parse("""
            [00:01.00]甲：再见
            [00:01.40]Backing vocals: 再见
            [00:03.50]乙：回头
        """.trimIndent(), timed = """
            [1000,1800](1000,400,0)再(1400,1400,0)见
            [3500,1200](3500,800,0)回(4300,400,0)头
        """.trimIndent())
        assertEquals(listOf("再见", "再见", "回头"), rows.map { it.text })
        assertTrue(rows[1].background)
        assertEquals(1400L, rows[1].time)
        assertTrue(rows[1].syllables.isEmpty())
        assertTrue(rows.first().hasPlayableWordTiming)
        val timeline = LyricPlaybackTimeline(rows)
        assertEquals(setOf(0, 1), timeline.position(1.7).active)
        assertEquals(setOf(2), timeline.position(3.6).active)
    }

    @Test fun romanizedYrcAndKrcKeepIndependentNotesAcrossBothCacheFormats() {
        val payload = TrackLyrics("[00:01]君は", "", "[1000,900](1000,500,0)君(1500,400,0)は",
            "[00:01]kimi wa", timedRomanization = "[1030,870](1030,450,0)kimi (1480,420,0)wa")
        val row = Lyrics.document(payload).lines.single()
        assertEquals(listOf(1030L, 1480L), row.romanizationSyllables.map { it.time })
        val timing = LyricInkTiming(row, true)
        assertEquals(1.03, timing.readings.first().startsAt, 1e-6)
        assertTrue(LyricInkTiming(row, false).readings.isEmpty())
        val language = Base64.getEncoder().encodeToString(
            """{"content":[{"type":0,"lyricContent":[["ki","mi"]]}]}""".toByteArray())
        val krc = Lyrics.document(KugouLyrics.parse("[language:$language]\n[3000,850]<0,280,0>き<280,570,0>み"))
        assertEquals("ki mi", krc.lines.single().romanization)
        assertEquals(listOf(3000L, 3280L), krc.lines.single().romanizationSyllables.map { it.time })
        val doc = LyricDocument(listOf(row.copy(agent = LyricAgent("a", "A", false, true), background = true)) + krc.lines)
        val json = JSONObject(LyricCodec.encodeDocument(doc).toString())
        assertEquals(doc, LyricCodec.decodeDocument(json))
    }

    @Test fun japaneseWordOverridesDoNotReadUnknownCompoundsOrOverrideProvider() {
        val rows = Lyrics.parse("[00:01]私の夢\n[00:02]君に\n[00:03]明日香へ\n[00:04]明日へ",
            romanization = "[00:02]anata ni")
        assertEquals(listOf("watashinoyume", "anata ni", null, "ashitahe"), rows.map { it.romanization })
        assertNull(Lyrics.parse("[00:01]明日").single().romanization)
        val aligned = Lyrics.parse("", timed = "[1000,600](1000,300,0)君(1300,300,0)に").single()
        assertEquals("kimini", aligned.romanization)
        assertEquals(listOf("kimi", "ni"), aligned.romanizationSyllables.map { it.text })
        assertTrue(aligned.romanizationSyllables.all { it.timing == LyricTimingOrigin.AlignedSource })
    }

    @Test fun alignmentPreservesOriginalSpellingAndDoesNotSplitDonorNotes() {
        val owner = LyricLine(1000, "聽，見 é！")
        val donor = Lyrics.parse("", timed = "[1080,1200](1080,200,0)听(1280,300,0)见(1580,700,0)é").single()
        val parts = LyricAlignment.borrowTiming(owner, donor, -80)
        assertEquals(owner.text, parts.joinToString("") { it.text })
        assertEquals(listOf(1000L, 1200L, 1500L), parts.map { it.time })
        assertTrue(parts.all { !it.authoredOnset && it.timing == LyricTimingOrigin.AlignedSource })
        val glyphs = KaraokeTiming.glyphs(owner.copy(syllables = parts))
        assertTrue(glyphs.any { owner.text.substring(it.start, it.end) == "é" })
        val broken = Lyrics.parse("", timed = "[1000,9800](1000,200,0)听(,0,0)见(10500,300,0)你").single()
        val whole = Lyrics.parse("", timed = "[1000,9800](1000,9500,0)听见(10500,300,0)你").single()
        assertEquals(broken.syllables, LyricAlignment.borrowTiming(broken, whole, 0))
    }

    @Test fun differentPhrasingUsesWholeNotesAndDoesNotShiftARepeatedChorus() {
        val base = listOf(LyricLine(1000, "首句"), LyricLine(2000, "聽見，"), LyricLine(2600, "你嗎"),
            LyricLine(5000, "副歌"), LyricLine(8000, "副歌"), LyricLine(10000, "末句"))
        val donor = Lyrics.parse("", timed = """
            [1100,500](1100,500,0)首句
            [2100,1200](2100,300,0)听(2400,300,0)见(2700,300,0)你(3000,300,0)吗
            [5100,500](5100,500,0)副歌
            [8100,700](8100,700,0)副歌
            [10100,800](10100,800,0)末句
        """.trimIndent())
        val merged = LyricFusion.supplement(selection(base), selection(donor), 12000).document.lines
        assertEquals(base.map { it.text }, merged.map { it.text })
        assertEquals(base.map { it.time }, merged.map { it.time })
        assertEquals(listOf(2600L, 2900L), merged[2].syllables.map { it.time })
        assertEquals(700L, merged[4].syllables.single().duration)
        assertFalse(LyricFusion.agrees(LyricDocument(base), LyricDocument(donor.mapIndexed { i, row -> row.copy(time = row.time + i * 405) })))
    }

    @Test fun entireChorusCanUseDifferentPhrasingWithoutInventingNoteBoundaries() {
        val owner = listOf("天邊的雲", "海上的風", "天邊的雲").mapIndexed { i, word ->
            LyricLine(1000L + i * 3000, word)
        }
        val pairs = listOf("天边", "的云", "海上", "的风", "天边", "的云")
        val donor = Lyrics.parse("", timed = pairs.mapIndexed { i, word ->
            val start = 1140L + i / 2 * 3000 + i % 2 * 600
            "[$start,600]($start,600,0)$word"
        }.joinToString("\n"))
        val merged = LyricFusion.supplement(selection(owner), selection(donor), 10000).document.lines
        assertEquals(owner.map { it.text }, merged.map { it.text })
        assertEquals(listOf(7000L, 7600L), merged.last().syllables.map { it.time })
        val holes = Lyrics.parse("", timed = "[1000,1000](1000,250,0)前(,0,0)缺(,0,0)失(1750,250,0)后").single()
        assertFalse(holes.hasPlayableWordTiming)
        assertTrue(holes.syllables.subList(1, 3).all { it.timing == LyricTimingOrigin.Unresolved })
    }

    @Test fun crossMarkerGraphemesDoNotLightEarlyAndSeekRestoresPhase() {
        val row = Lyrics.parse("", timed = "[1000,2200](1000,300,0)e(1300,100,0)́(1400,1800,0)love").single()
        val glyphs = KaraokeTiming.glyphs(row)
        assertEquals("é", row.text.substring(0, glyphs.first().end))
        assertEquals(5, glyphs.size)
        val vowel = glyphs[2]
        assertTrue(vowel.endsAt - vowel.startsAt > glyphs[1].endsAt - glyphs[1].startsAt)
        assertEquals(KaraokeGlyphPhase.Unstarted, vowel.phase(vowel.startsAt - .01, false))
        val mid = vowel.phase(vowel.startsAt + .1, false)
        assertEquals(0f, vowel.phase(8.0, false).glow, 0f)
        assertEquals(mid, vowel.phase(vowel.startsAt + .1, false))
    }

    @Test fun displayGapIsBoundedByAllActiveVoicesAndNeverStoredAsSinging() {
        val rows = Lyrics.parse("", timed = "[1000,3000](1000,3000,0)前\n[2000,1000](2000,1000,0)中\n[10000,800](10000,800,0)后")
        val display = lyricDisplayRows(rows)
        assertEquals(3, rows.size)
        assertEquals(4, display.size)
        assertEquals(4000, display[2].time)
        assertEquals(6000L, display[2].duration)
        assertEquals(LyricTimingOrigin.Interlude, display[2].syllables.single().timing)
        assertEquals(2, LyricPlaybackTimeline(display).position(7.0).focus)
        assertEquals(2, lyricDisplayRows(Lyrics.parse("[00:01]前\n[00:30]后")).size)
    }

    @Test fun sourceHandoffIsExactEvenWithinDriftToleranceAndRejectsOlderSamples() {
        val clock = LyricPlaybackClock().resample(15.0, 1.0, 60.0, 0, false, "A")
        val next = clock.resample(15.05, 1.25, 20.0, 100_000_000, false, "B")
        assertEquals(clock.revision + 1, next.revision)
        assertEquals(15.05, next.position(100_000_000), .000001)
        assertSame(next, next.resample(35.0, 1.0, 60.0, 80_000_000, false, "A"))
        assertTrue(next.atEnd(5_000_000_000))
        assertEquals(20.0, next.position(6_000_000_000), .000001)
    }

    private fun selection(lines: List<LyricLine>) = LyricSelection(LyricSource.Netease, null, LyricDocument(lines),
        LyricMatch(104.0, LyricConfidence.Direct), LyricQuality.evaluate(LyricDocument(lines), 12000))
}
