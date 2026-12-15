package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Test

class SearchKeywordsTest {

    @Test
    fun wordsAreTrimmedDeduplicatedAndBounded() {
        val input = listOf(SearchKeyword("  same "), SearchKeyword(""), SearchKeyword(" A "), SearchKeyword("A")) +
            (1..10).map { SearchKeyword("Word $it") }
        val result = SearchKeywords.select(input, "same")
        assertEquals(8, result.size)
        assertEquals("A", result.first().text)
        assertEquals("Word 7", result.last().text)
    }

    @Test
    fun scopeNeverFallsThroughToOtherOrDisabledPlatforms() {
        val order = listOf(MusicProvider.QQ, MusicProvider.Kugou, MusicProvider.Netease)
        fun sources(scope: MusicProvider?) = SearchKeywords.sources(order, scope) { it != MusicProvider.Kugou }
        assertEquals(listOf(MusicProvider.QQ, MusicProvider.Netease), sources(null))
        assertEquals(listOf(MusicProvider.Netease), sources(MusicProvider.Netease))
        assertEquals(emptyList<MusicProvider>(), sources(MusicProvider.Kugou))
        assertEquals(emptyList<MusicProvider>(), sources(MusicProvider.Bodian))
    }

    @Test
    fun exactQueryOnlySuppressesPlainTextNotActionableSuggestions() {
        val track = SearchKeyword("单曲", track = Track("1", "单曲", "歌手"))
        val collection = SearchKeyword("专辑", collection = CatalogEntry(2L, "专辑", "", null, CatalogKind.Albums))
        for (word in listOf(track, collection)) {
            val result = SearchKeywords.select(listOf(SearchKeyword(word.text), word), word.text)
            assertEquals(listOf(word), result)
        }
    }

    @Test
    fun mergedListInterleavesDistinctWordsAndStopsAtEight() {
        val merged = SearchKeywords.merge(listOf(
            (1..8).map { SearchKeyword("甲$it") },
            listOf(SearchKeyword("甲1")) + (1..8).map { SearchKeyword("乙$it") },
        ))
        assertEquals(listOf("甲1", "甲2", "乙1", "甲3", "乙2", "甲4", "乙3", "甲5"), merged.map { it.text })
    }
}
