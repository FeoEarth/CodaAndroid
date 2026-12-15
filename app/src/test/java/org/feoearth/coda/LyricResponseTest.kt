// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LyricResponseTest {
    private val rows = (0..4).map { i -> "[00:0${i + 1}]样例$i" }
    private val notes = (0..4).map { i ->
        val t = (i + 1) * 1000
        "[$t,900]($t,300,0)样(${t + 300},300,0)例(${t + 600},300,0)$i"
    }

    @Test fun differentPhraseBoundariesCannotHideAnOmittedVerse() {
        val base = "[00:01]清风花开\n[00:04]慢慢走\n[00:07]轻声道别"
        val timed = """
            [1000,800](1000,400,0)清(1400,400,0)风
            [2000,800](2000,400,0)花(2400,400,0)开
            [7000,800](7000,400,0)轻(7400,400,0)声
            [8000,800](8000,400,0)道(8400,400,0)别
        """.trimIndent()
        val doc = Lyrics.document(TrackLyrics(base, "", timed, ""), 9000)
        assertEquals(listOf("清风", "花开", "慢慢走", "轻声", "道别"), doc.lines.map { it.text })
        assertEquals(8.0 / 11, LyricQuality.evaluate(doc, 9000).wordCoverage, .00001)
        assertTrue(doc.lines[2].syllables.isEmpty())
        assertEquals(8400L, doc.lines.last().syllables.last().time)
    }

    @Test fun aPlaceholderAloneIsNotAUsableLyric() {
        assertTrue(Lyrics.parse("[00:00]暂无歌词\n[00:02]也能唱歌").size == 2)
    }

    @Test fun lrclibOnlyPrefersSyncedTextWhenThereIsRealContent() {
        val gateway = ProviderLyricGateway()
        val row = JSONObject().put("id", 123).put("trackName", "一首歌").put("artistName", "某人")
            .put("syncedLyrics", "[00:00][ti:一首歌]\n[00:01]\n[00:02]暂无歌词")
        assertNull(gateway.lrclibRow(row)!!.payload) // fetch the missing body by ID
        row.put("plainLyrics", "正文")
        assertEquals("正文", gateway.lrclibRow(row)!!.payload!!.original)
        row.put("syncedLyrics", "[00:03]下一句")
        assertEquals("[00:03]下一句", gateway.lrclibRow(row)!!.payload!!.original)
    }

}
