// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PluginLyricFallbackTest {
    private val track = Track("123", "样本", "测试歌手", duration = 45_000)
    private val source = LyricSource.Netease
    private class Gateway(val direct: TrackLyrics, val alternate: TrackLyrics? = null) : LyricGateway {
        val fetched = mutableListOf<String>()
        var searches = 0
        override suspend fun search(source: LyricSource, keyword: String): List<LyricHit> {
            searches++
            return if (alternate == null) emptyList() else listOf(
                LyricHit(source, Track("123", "样本", "测试歌手", duration = 45_000)),
                LyricHit(source, Track("456", "样本", "测试歌手", duration = 45_000)))
        }
        override suspend fun fetch(hit: LyricHit): TrackLyrics {
            fetched += hit.recording.id
            return if (hit.recording.id == "123") direct else requireNotNull(alternate)
        }
        override suspend fun artistAliases(provider: MusicProvider, id: Long, remoteId: String?) = emptyList<String>()
    }
    private fun fetch(gateway: Gateway) = runBlocking {
        LyricProviderSearch(gateway).find(track, source, native = true)
    }

    @Test fun explicitInstrumentalNoticeSurvivesClippingAndStopsUnrelatedSearches() {
        for (text in listOf("[99:00.00]纯音乐，请欣赏", "没有填词的纯音乐，请欣赏", "[00:00]作曲：某人\n[99:00]纯音乐,请欣赏")) {
            val gateway = Gateway(JSONObject().put("lrc", text).pluginLyrics())
            assertTrue(fetch(gateway).single().document.instrumental)
            assertEquals(0, gateway.searches)
        }
        val mixed = emptyLyrics.copy(original = "[99:00.00]纯音乐，请欣赏", timed = "[1000,300](1000,300,0)正文")
        assertEquals("正文", fetch(Gateway(mixed)).single().document.lines.single().text)
    }

    @Test fun placeholdersAndEmptyCreditSheetsAreMissesWhileMalformedDataStillFails() {
        for (text in listOf("暂无歌词", "[00:00]暂无歌词", "[00:00]暂无歌词\n[00:01]暂无歌词", "[ar:某人]\n[00:00.01]", "[00:01]作曲：某人",
                """{"t":0,"c":[{"tx":"作词：某人"}]}""")) {
            assertTrue(fetch(Gateway(emptyLyrics.copy(original = text))).isEmpty())
        }
        for (bad in listOf("[01:88]坏时间", "<html>unexpected</html>", "[99:00.00]正文")) {
            val error = assertThrows(LyricException::class.java) { fetch(Gateway(emptyLyrics.copy(original = bad))) }
            assertEquals(LyricFailure.Parse, error.failure)
        }
    }

    @Test fun mixedWireFormatsAndUnsyncedLyricsRemainUsable() {
        val plain = fetch(Gateway(emptyLyrics.copy(original = "第一行\n第二行"))).single().document
        assertEquals("第一行\n第二行", plain.plain)
        assertTrue(plain.lines.isEmpty())
        val main = JSONObject().put("format", "yrc").put("text", "[00:02.25]备用歌词")
        val payload = JSONObject().put("main", main).pluginLyrics()
        assertEquals(2250L, fetch(Gateway(payload)).single().document.lines.single().time)
        val words = "[1000,400](1000,200,0)测(1200,200,0)试"
        val row = fetch(Gateway(emptyLyrics.copy(original = words))).single().document.lines.single()
        assertEquals(2, row.syllables.size)
    }

    @Test fun responseErrorsKeepTheirCategoryAndDoNotHideAnAvailableLrc() {
        val encrypted = JSONObject().put("format", "krc").put("text", "broken").put("encrypted", true)
        val response = JSONObject().put("main", encrypted)
        assertEquals(LyricFailure.Decrypt, assertThrows(LyricException::class.java) { response.pluginLyrics() }.failure)
        assertEquals("[00:01]备用", response.put("lrc", "[00:01]备用").pluginLyrics().original)
        val routes = LyricResponses(source, track.duration)
        assertNull(routes.accept("test", emptyLyrics.copy(original = "[00:00]暂无歌词")))
        assertEquals(emptyLyrics, routes.result())
        assertNull(routes.accept("test", emptyLyrics.copy(original = "[00:91]不可用")))
        assertEquals(LyricFailure.Parse, assertThrows(LyricException::class.java) { routes.result() }.failure)
    }

    @Test fun aBrokenNativeReplyStillAllowsTheMatchingRecordingAndKeepsItsRealTiming() {
        val gateway = Gateway(emptyLyrics.copy(original = "[01:88]坏时间"), emptyLyrics.copy(original = "[00:03]备用歌词"))
        val selected = fetch(gateway).single()
        assertEquals(listOf("123", "456"), gateway.fetched)
        assertEquals(3000L, selected.document.lines.single().time)
        assertEquals("456", selected.recording?.id)
    }
}
