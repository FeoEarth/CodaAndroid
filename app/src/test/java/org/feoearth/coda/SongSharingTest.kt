// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SongSharingTest {
    private val song = Track("spotify:0123456789abcdefghijkl", "Title", "Artist", "Album", duration = 180000)
    private val public = "https://music.example.com/song?id=213"

    @Test fun explicitLinkWinsAndSurvivesTheQueueWithoutChangingPluginData() {
        val data = JSONObject().put("key", "unchanged")
        val track = JSONObject().put("id", song.remoteKey).put("title", song.title)
            .put("data", data).put("shareUrl", public).scriptTrack(MusicProvider.of("spotify"))
        assertEquals(data.toString(), track.opaqueData)
        val restored = Track.fromJson(track.toJson())
        assertEquals(SongShare(public, public), SongShare.from(restored))
        assertEquals(public, SongLinks.forTrack(Track("plugin:7", "A", "B",
            opaqueData = JSONObject().put("shareURL", public).toString())))
    }

    @Test fun linksUseCatalogIdentityAndNeverInventAPlatformForAnUnknownOrLocalSong() {
        assertEquals("https://open.spotify.com/track/0123456789abcdefghijkl", SongLinks.forTrack(song))
        val qq = Track("qq:321", "Title", "Artist", opaqueData = """{"qqMid":"0039MnYb0qxYhV"}""")
        assertEquals("https://y.qq.com/n/ryqq/songDetail/0039MnYb0qxYhV", SongLinks.forTrack(qq))
        for (track in listOf(song.copy(id = "12345"), song.copy(id = "unknown:0123456789abcdefghijkl"),
            song.copy(localUri = "content://music/0", shareUrl = public),
            song.copy(privateCloud = true, shareUrl = public), song.copy(id = "spotify:bad"))) {
            assertEquals(SongShare(null, "Title — Artist"), SongShare.from(track))
        }
    }

    @Test fun rejectsNonPublicLinksAndCredentialsWithoutReadingStreams() {
        for (url in listOf("file:///a", "https://127.0.0.1/a", "https://device.local/music",
            "https://user:pass@music.example.com/song", "$public&token=private",
            "https://music.example.com/session/foo", "https://music.example.com/track.m3u8",
            "https://music.example.com/#access_token=value", "https://music.example.com/song?a=b")) {
            assertNull(SongLinks.publicUrl(url))
        }
        assertNull(SongLinks.forTrack(Track("new:42", "A", "B",
            opaqueData = JSONObject().put("url", public).put("playUrl", public).toString())))
    }

    @Test fun versionSearchUsesOnlyTheRequestedProviderAndRejectsOtherRecordings() = runBlocking {
        val target = MusicProvider.of("other")
        val calls = mutableListOf<MusicProvider>()
        val correct = song.copy(id = "other:2")
        val search = AggregateSearch(this, { listOf(target, MusicProvider.of("unused")) }, fetch = { provider, _, _, _ ->
            calls += provider
            CatalogResults(tracks = listOf(correct.copy(id = "other:1", artist = "Someone else"), correct))
        })
        assertEquals(listOf(correct), search.versions(song, listOf(target)))
        assertEquals(listOf(target), calls)
    }
}
