package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Cross-platform matching over an already fetched result list: the strict comparison first, then
 * the recording identity already used to decide that a download match is safe. The second pass
 * must recover recordings the strict comparison misses without ever accepting a different
 * recording, and it must never cost an extra request.
 */
class TrackMatchCrossPlatformTest {
    private val netease = Track(
        id = "186016",
        title = "晴天",
        artist = "周杰伦",
        album = "叶惠美",
        duration = 269_000L,
        artists = listOf(TrackArtist("周杰伦", id = 6452)),
    )

    private fun qq(
        title: String = "晴天",
        artist: String = "周杰伦",
        album: String = "叶惠美",
        duration: Long = 269_000L,
        isrc: String? = null,
        id: String = "qq:0039MnYb0qxYhV",
    ) = Track(
        id = id,
        title = title,
        artist = artist,
        album = album,
        duration = duration,
        isrc = isrc,
        artists = listOf(TrackArtist(artist, mid = "0025NhlN2yWrP4")),
    )

    @Test
    fun theStrictComparisonStillWinsWhenItMatches() {
        val plain = qq()
        val decorated = qq(title = "晴天 (电影《不能说的秘密》插曲)", id = "qq:decorated")
        // Both are the same recording; the strict comparison decides which one is served.
        assertSame(plain, TrackMatch.findCrossPlatform(netease, listOf(plain, decorated)))
    }

    @Test
    fun aDecoratedTitleOnAnotherPlatformIsRecovered() {
        val decorated = qq(title = "晴天 (电影《不能说的秘密》插曲)")
        assertNull(TrackMatch.find(netease, listOf(decorated)))
        assertSame(decorated, TrackMatch.findCrossPlatform(netease, listOf(decorated)))
    }

    @Test
    fun anIsrcReissueOnAnotherAlbumIsRecovered() {
        // Same recording identified by its code, on another album and with a decorated title.
        val reissue = qq(title = "晴天 (电影《不能说的秘密》插曲)", album = "杰伦金曲", isrc = "TWA530300003")
        val original = netease.copy(isrc = "TW-A53-03-00003")
        assertNull(TrackMatch.find(original, listOf(reissue)))
        assertSame(reissue, TrackMatch.findCrossPlatform(original, listOf(reissue)))
    }

    @Test
    fun aDifferentRecordingIsNeverMatched() {
        val live = qq(title = "晴天 (Live)", duration = 271_000L)
        val cover = qq(artist = "翻唱者", id = "qq:cover")
        val otherSong = qq(title = "七里香", id = "qq:other")
        val farAway = qq(duration = 190_000L, id = "qq:short")
        assertNull(TrackMatch.findCrossPlatform(netease, listOf(live, cover, otherSong, farAway)))
    }

    @Test
    fun theSecondPassNeverAcceptsACandidateFromTheSamePlatform() {
        val sameProvider = netease.copy(id = "186017", title = "晴天 (电影《不能说的秘密》插曲)")
        assertNull(TrackMatch.find(netease, listOf(sameProvider)))
        assertNull(TrackMatch.findCrossPlatform(netease, listOf(sameProvider)))
    }

    @Test
    fun anEmptyResultListIsNeverSearchedAgain() {
        assertNull(TrackMatch.findCrossPlatform(netease, emptyList()))
    }
}
