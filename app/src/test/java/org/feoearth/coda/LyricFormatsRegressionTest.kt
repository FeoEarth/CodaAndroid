// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class LyricFormatsRegressionTest {
    @Test fun qrcPrefersTheWordTrackAndDecodesExactlyOneLayerOfEntities() {
        val xml = """<QrcInfos><Lyric_1 LyricType="0" LyricContent="[00:01]fallback"/>
            <Lyric_1 LyricContent="[1000,900]A&amp;lt; (1000,200)&#x1F680;！(1200,700)尾&#13;&#10;[3000,900]光(3000,900)" LyricType="1"/></QrcInfos>"""
        val rows = LocalLyrics.decodeFile(xml.toByteArray(), "words.qrc", 6000).lines
        assertEquals(listOf("A&lt; 🚀！尾", "光"), rows.map { it.text })
        assertEquals(listOf(1000L, 1200L), rows.first().syllables.take(2).map { it.time })
        assertFalse(rows.first().syllables.last().authoredOnset)
    }

    @Test fun yrcKeepsCrossMarkerClustersAndMissingFieldsDistinct() {
        val raw = "[2000,](2000,150,0)e(2150,20,0)\u0301  (,,0)👩‍🚀，(2400,300,0)مرحبا"
        val row = Lyrics.parseTimedRows(raw).single()
        assertEquals("e\u0301  👩‍🚀，مرحبا", row.text)
        assertEquals(row.text, row.syllables.joinToString("") { it.text })
        assertFalse(row.syllables[2].authoredOnset)
        assertEquals(2400L, row.syllables.last().time)
    }

    @Test fun lrcxKeepsLiteralAngleBracketsAndUnicodeAcrossInvalidMarkers() {
        val decoded = TimedLyricFormats.decodeLyrics(
            "\uFEFF[kuwo:13]\r[00:02]「<100,-100>A < B<,>，<800,400>月」\r[00:02]注释")
        assertEquals("[00:02]注释", decoded.translation)
        val row = Lyrics.parseTimedRows(decoded.timed).single()
        assertEquals("「A < B，月」", row.text)
        // 13 (octal) = 11, so onset = 2000 + (800 + 400) / 2.
        assertEquals(2600L, row.syllables.last().time)
        assertEquals(200L, row.syllables.last().duration)
        assertEquals(row.text, row.syllables.joinToString("") { it.text })
    }

    @Test fun krcDoesNotMoveASecondSingersTranslationIntoAnEmptySlot() {
        val language = Base64.getEncoder().encodeToString(
            """{"content":[{"type":1,"lyricContent":[["//"],["夜晚"]]}]}""".toByteArray())
        val rows = Lyrics.document(KugouLyrics.parse(
            "[language:$language]\n[3000,500]<0,500,0>day\n[3000,500]<20,480,0>night")).lines
        assertEquals(listOf("day", "night"), rows.map { it.text })
        assertNull(rows.first().translation)
        assertEquals("夜晚", rows.last().translation)
        assertEquals(3020L, rows.last().syllables.single().time)
    }

    @Test fun enhancedLrcKeepsPrefixAndUsesTheCorrectedEndBoundary() {
        val row = Lyrics.parseLrcRows("[offset:-200]\n[00:00.10]“<00:00.10>One  <00:00.50>two!”<00:01>").single()
        assertEquals("“One  two!”", row.text)
        assertFalse(row.syllables.first().authoredOnset)
        assertEquals(300L, row.syllables[1].duration)
        assertEquals(500L, row.syllables.last().duration)
    }

    @Test fun ttmlKeepsEachVoiceAndItsOwnAnnotationAndClock() {
        val text = """
            <tt xmlns:ttm="http://www.w3.org/ns/ttml#metadata" xmlns:itunes="urn:example">
              <head><metadata>
                <ttm:agent xml:id="v1"><ttm:name>甲</ttm:name></ttm:agent>
                <ttm:agent xml:id="v2"><ttm:name>乙</ttm:name></ttm:agent>
                <translation xml:lang="en"><text for="L1">Evening</text></translation>
                <translation xml:lang="zh-Hans"><text for="L1">傍晚</text></translation>
                <transliteration><text for="L1"><span begin="1.05s" end="1.4s">yu</span> <span begin="1400ms" end="2s">u</span></text></transliteration>
              </metadata></head>
              <body><div>
                <p begin="00:00:01.000" end="2s" itunes:key="L1" ttm:agent="v1"><span begin="1s" dur="400ms">ゆ</span>  <span begin="1.4s" end="2s">う</span>！<br/>🌌<span ttm:role="x-bg" ttm:agent="v2" begin="1.2s" end="1.8s">(echo)<span ttm:role="x-translation">回声</span></span></p>
                <p ttm:agent="v2"><span begin="3.125" end="00:04">朝</span><span ttm:role="x-roman">asa</span></p>
              </div></body>
            </tt>
        """.trimIndent()
        val payload = JSONObject().put("main", JSONObject().put("format", "TTML").put("text", text)).pluginLyrics()
        val rows = Lyrics.document(payload).lines
        assertEquals(rows, LocalLyrics.decodeFile(text.toByteArray(), "song.ttml", 6000).lines)
        assertEquals(listOf("ゆ  う！\n🌌", "(echo)", "朝"), rows.map { it.text })
        assertEquals(listOf("傍晚", "回声", null), rows.map { it.translation })
        assertEquals(listOf("甲", "乙", "乙"), rows.map { it.agent?.name })
        assertEquals(listOf(1000L, 1200L, 3125L), rows.map { it.time })
        assertTrue(rows[1].background && rows[1].agent?.flipped == true)
        assertEquals("yu u", rows.first().romanization)
        assertEquals(listOf(1050L, 1400L), rows.first().romanizationSyllables.filter { it.spokenUnits > 0 }.map { it.time })
        assertEquals("asa", rows.last().romanization)
    }

    @Test fun unanchoredTtmlParagraphStaysInTheTranscriptWithoutAFabricatedOnset() {
        val xml = """<tt><body><p>前文</p><p begin="2s" dur="1s">正文</p></body></tt>"""
        val document = LocalLyrics.decodeFile(xml.toByteArray(), "mixed.ttml", 5000)
        assertEquals("前文\n正文", document.plain)
        assertEquals(2000L, document.lines.single().time)
    }

    @Test fun malformedTtmlCannotEscapeAsPlainXml() {
        val xml = """<!DOCTYPE tt [<!ENTITY x "forbidden">]><tt><body><p begin="0s">&x;</p></body></tt>"""
        assertFalse(LocalLyrics.decodeFile(xml.toByteArray(), "test.ttml", 1000).hasContent)
        assertFalse(LocalLyrics.decodeFile("<tt><body>".toByteArray(), "test.ttml", 1000).hasContent)
    }
}
