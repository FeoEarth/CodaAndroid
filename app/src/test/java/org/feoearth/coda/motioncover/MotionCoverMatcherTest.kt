// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.io.File
import java.io.IOException

class MotionCoverMatcherTest {
    private val target = Track("1", "Song", "A", "X", duration = 200_000)
    private val tall = """"tallVideoArtwork":{"dictionary":{"motionDetailTall":{"video":"https://mvod.test/tall"}}}"""
    private val square = """"videoArtwork":{"dictionary":{"motionDetailSquare":{"video":"https://mvod.test/square"}}}"""

    private fun page(sections: String, wrapped: Boolean = true): String {
        val pages = """[{"data":{"sections":[$sections]}}]"""
        val root = if (wrapped) """{"data":$pages}""" else pages
        return """<script type="application/json" id="serialized-server-data">$root</script>"""
    }

    private fun hit(id: String = "1", title: String = "X", artist: String = "A", song: Boolean = false): String {
        val kind = if (song) "song" else "album"
        return """{"titleLinks":[{"title":"$title"}],"subtitleLinks":[{"title":"$artist"}],
            "contentDescriptor":{"kind":"$kind","identifiers":{"storeAdamID":"$id"},
            "url":"https://music.apple.com/us/album/slug/7?i=$id"}}"""
    }

    private fun search(vararg hits: String) = page("""{"items":[${hits.joinToString()}]}""")

    private fun album(title: String = "X", artist: String = "A", song: String = "Song",
                      duration: Long = 200_000, video: String = tall) = page("""
        {"id":"album-detail-header-section - 7","items":[{
            "title":"$title","subtitleLinks":[{"title":"A"}],
            "contentDescriptor":{"kind":"album","identifiers":{"storeAdamID":"7"}}
            ${if (video.isBlank()) "" else ",$video"}
        }]},
        {"id":"track-list - 7","items":[{"title":"$song","artistName":"$artist","duration":$duration}]}
        """, wrapped = false)

    private fun find(html: String, track: Track = target, results: String = search(hit())) =
        runBlocking { MotionCoverMatcher({ results }, { html }).find(track) }

    @Test fun picksExactEditionAndTallVideo() = runBlocking {
        val matcher = MotionCoverMatcher({
            search(hit("2", "X (The Til Dawn Edition)"), hit("3", "X (Deluxe)"), hit())
        }, { id ->
            assertEquals("1", id)
            album(video = "$tall,$square")
        })
        val video = matcher.find(target) as MotionMatch.Video
        assertEquals("7", video.albumId)
        assertEquals("/tall", video.playlist.encodedPath)
    }

    @Test fun rejectsOtherEditionsAndRecordings() {
        for (edition in listOf("Live", "D Remix", "2020 Remastered", "Deluxe", "Part 2", "3am Edition")) {
            assertEquals(edition, MotionMatch.Unmatched, find(album(title = "X ($edition)")))
            assertEquals(edition, MotionMatch.Unmatched, find(album(song = "Song ($edition)")))
        }
        assertEquals(MotionMatch.Unmatched, find(album(song = "Song (B Remix)"), target.copy(title = "Song (C Remix)")))
        assertEquals(MotionMatch.Unmatched, find(album(artist = "B")))
        assertEquals(MotionMatch.Unmatched, find(album(duration = 190_000)))
        assertEquals(MotionMatch.Unmatched, find(album(duration = 0)))
        assertEquals(MotionMatch.Unmatched, find(album(), target.copy(duration = 0)))
        assertEquals(MotionMatch.Unmatched, find(album(), results = search(hit(artist = "B"))))
    }

    @Test fun matchesSpecificEditionsOnlyWithCorroboratingEvidence() {
        val live = target.copy(title = "Song (Live 2020)", album = "X (Deluxe)")
        val hits = search(hit(title = "X - Deluxe"))
        assertTrue(find(album(live.album, song = live.title), live, hits) is MotionMatch.Video)
        assertEquals(MotionMatch.Unmatched, find(album(live.album, song = "Song (Live 2019)"), live, hits))
        assertEquals(MotionMatch.Unmatched, find(album(live.album, song = live.title, duration = 201_500), live, hits))
        assertEquals(MotionMatch.Unmatched, find(album(live.album, song = live.title), live, search(hit(title = "XDeluxe"))))
        val alias = target.copy(aliases = listOf("歌"))
        assertTrue(find(album(song = "歌"), alias) is MotionMatch.Video)
    }

    @Test fun normalizesChineseAndSingleOrEpAndAcceptsMultipleArtists() {
        val track = Track("1", "晴天", "Jay", "葉惠美", duration = 269_500,
            artists = listOf(TrackArtist("Jay", aliases = listOf("周杰倫")), TrackArtist("乙")))
        for (format in listOf("Single", "EP")) {
            val title = "叶惠美 - $format"
            val html = album(title, "乙 & 周杰伦", "晴天", 269_000, tall.replace("https:", "http:") + ",$square")
            val result = find(html, track, search(hit(title = title, artist = "周杰伦")))
            assertEquals("/square", (result as MotionMatch.Video).playlist.encodedPath)
        }
    }

    @Test fun songLookupConfirmsCompilationAndRejectsDifferentRelease() = runBlocking {
        val searchPage = { term: String -> if (term == "Song A") search(hit("9", "Song", song = true)) else page("") }
        val matcher = MotionCoverMatcher(searchPage) {
            assertEquals("7", it)
            album(video = "")
        }
        assertEquals(MotionMatch.NoVideo, matcher.find(target))
        assertEquals(MotionMatch.Unmatched, MotionCoverMatcher(searchPage) { album("Other") }.find(target))
    }

    @Test fun limitsDistinctPagesAcrossBothQueries() = runBlocking {
        val ids = mutableListOf<String>()
        val matcher = MotionCoverMatcher({
            if (it == "X A") search(hit(), hit(), hit("2"), hit("3"))
            else search(hit("9", "Song", song = true), hit("4"))
        }, { ids += it; "" })
        assertEquals(MotionMatch.Unmatched, matcher.find(target))
        assertEquals(listOf("1", "2", "3", "7"), ids)
        ids.clear()
        val many = search(*(1..8).map { hit(it.toString()) }.toTypedArray())
        assertEquals(MotionMatch.Unmatched, MotionCoverMatcher({ many }, { ids += it; "" }).find(target))
        assertEquals(listOf("1", "2", "3", "4"), ids)
    }

    @Test fun errorsAreNotDefinitiveMisses() {
        assertEquals(MotionMatch.Unmatched, find(""))
        assertThrows(MotionPageChanged::class.java) { find("<html>") }
        assertThrows(MotionPageChanged::class.java) { find(page("")) }
        assertThrows(MotionPageChanged::class.java) { find("", results = page("invalid")) }
        assertThrows(IOException::class.java) {
            runBlocking { MotionCoverMatcher({ throw IOException() }, { "" }).find(target) }
        }
    }

    @Test fun albumIdentityIncludesEditionAndCatalog() {
        val track = target.copy(albumId = 9, sourceId = "netease")
        val key = MotionCoverMatcher.albumKey(track)
        assertNotNull(key)
        assertEquals(key, MotionCoverMatcher.albumKey(track.copy(id = "2", title = "Other")))
        assertNull(MotionCoverMatcher.albumKey(track.copy(album = "")))
        for (other in listOf(track.copy(album = "X (Deluxe)"), track.copy(artist = "B"),
            track.copy(albumId = 10), track.copy(sourceId = "qq"))) {
            assertNotEquals(key, MotionCoverMatcher.albumKey(other))
        }
    }

    @Test fun capturedStorefrontPages() {
        val directory = System.getenv("CODA_APPLE_FIXTURES")
        assumeNotNull(directory)
        val matcher = MotionCoverMatcher({ File(directory, "search.html").readText() },
            { if (it == "1649434004") File(directory, "album.html").readText() else "" })
        val track = Track("1", "Anti-Hero", "Taylor Swift", "Midnights", duration = 200_690)
        val result = runBlocking { matcher.find(track) } as MotionMatch.Video
        assertEquals("1649434004", result.albumId)
        assertTrue(result.playlist.isHttps)
    }
}
