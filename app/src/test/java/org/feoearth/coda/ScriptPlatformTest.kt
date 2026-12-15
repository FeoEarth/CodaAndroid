// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScriptPlatformTest {
    @Test fun sdkPreviewFlowsFromQuickJsThroughQueueSerializationAndBackToAudio() {
        val sample = System.getenv("CODA_PLUGIN_SAMPLE")
        org.junit.Assume.assumeTrue(sample != null)
        CodaRuntimeTest().Fixture(java.io.File(requireNotNull(sample))).use { plugin ->
            plugin.activate()
            plugin.response = """{"results":[{"trackId":43,"trackName":"曲","artistName":"人",
                "collectionId":52,"collectionName":"专辑","previewUrl":"https://example.invalid/a"}],"resultCount":1}"""
            val page = plugin.invoke("searchSongs", "曲", 3, 0)
            val found = page.scriptTracks(MusicProvider.of(plugin.id)).single()
            val restored = Track.fromJson(JSONObject(found.toJson().toString()))
            assertEquals("sample-previews:43", restored.id)
            assertEquals("52", restored.albumMid)
            val audio = plugin.invoke("getAudioSource", restored.scriptSong(), "standard", capability = "playback.audio@1") as JSONObject
            assertEquals("https://example.invalid/a", audio.getString("url"))
            assertEquals(1, plugin.requests.get())
        }
    }

    @Test fun previewSongSurvivesPersistenceWithoutItsPlugin() {
        val provider = MusicProvider.of("sample-previews")
        val song = JSONObject("""{
            "id":"0001:side/a","title":"Example","artists":[{"id":"p:1","name":"Artist"}],
            "album":{"name":"Album","id":"a:001"},"durationMs":30000,
            "coverUrl":"content://local/1","fee":1,
            "data":{"preview":"https://cdn.example/1","flags":[true,null,3],"nested":{"v":"ok"}}
        }""")
        val track = Track.fromJson(JSONObject(song.scriptTrack(provider).toJson().toString()))
        assertEquals(provider, track.playbackProvider)
        assertEquals("0001:side/a", track.remoteKey)
        assertNull(track.localUri)
        assertNull(track.artwork)
        val dto = track.scriptSong()
        assertEquals("p:1", dto.getJSONArray("artists").getJSONObject(0).getString("id"))
        assertEquals("a:001", dto.getJSONObject("album").getString("id"))
        assertEquals(30000, dto.getInt("durationMs"))
        assertEquals(1, dto.getInt("fee"))
        assertEquals("ok", dto.getJSONObject("data").getJSONObject("nested").getString("v"))
        assertTrue(dto.getJSONObject("data").getJSONArray("flags").isNull(1))
        assertEquals("https://cdn.example/1", dto.getJSONObject("data").getString("preview"))
        assertEquals("sample-previews", track.foreignSong().getString("source"))
        assertEquals("Artist", track.foreignSong().getJSONArray("artists").getString(0))
        assertNotEquals(track.id, song.scriptTrack(MusicProvider.of("other")).id)
    }

    @Test fun catalogKeysAndPlaylistDataAreSourceScoped() {
        val raw = JSONObject("""{"id":"a/b:3","title":"Radio","type":"radio","creatorName":"Author",
            "data":{"type":0,"radio":{"flowType":2,"triggerInfo":"play"}}}""")
        val entry = raw.scriptEntry(MusicProvider.Qishui, CatalogKind.Playlists)
        assertTrue(entry.isRadio)
        assertEquals("a/b:3", entry.remoteKey)
        assertEquals("play", entry.qishuiRadio?.trigger)
        assertEquals("Author", entry.subtitle)
        assertEquals(2, entry.scriptItem().getJSONObject("data").getJSONObject("radio").getInt("flowType"))
        assertNotEquals(entry.searchKey(), raw.scriptEntry(MusicProvider.QQ, CatalogKind.Playlists).searchKey())
    }

    @Test fun nativeTrackReferencesUseTheExistingPluginFieldNames() {
        val qq = Track("qq:mid", "Title", "Artist", providerSongID = "98", mediaMid = "media", albumMid = "album")
        val data = qq.scriptSong().getJSONObject("data")
        assertEquals("mid", data.getString("qqMid"))
        assertEquals(98L, data.getLong("qqSongId"))
        assertEquals("album", data.getString("qqAlbumMID"))
        assertEquals("media", data.getString("qqMediaMid"))
        val kugou = Track("kugou:abc", "Title", "Artist", providerSongID = "23", mediaMid = "44", providerToken = "5",
            qualityHashes = mapOf("lossless" to "def"))
        val k = kugou.scriptSong().getJSONObject("data")
        assertEquals("abc", k.getString("kugouHash"))
        assertEquals("44", k.getString("kugouAlbumAudioId"))
        assertEquals("23", k.getString("kugouMixSongID"))
        assertEquals("5", k.getString("kugouAlbumId"))
        assertEquals("def", k.getJSONObject("kugouQualityHashes").getString("lossless"))
        assertEquals("98", JSONObject("""{"id":"98","artists":"Artist"}""").scriptTrack(MusicProvider.Netease).id)
    }

    @Test fun cloudAndLocalReferencesDoNotEscapeInForeignQueries() {
        val local = Track("file:/private", "Title", "Artist", localUri = "content://local/path")
        val cloud = Track("cloud/outside:11", "Title", "Artist", privateCloud = true, sourceId = "outside",
            remoteId = "11", cloudAccount = "private", opaqueData = """{"hidden":"test"}""")
        for (song in listOf(local, cloud)) {
            val foreign = song.foreignSong()
            assertFalse(foreign.has("id"))
            assertFalse(foreign.has("data"))
            assertFalse(foreign.toString().contains("private"))
        }
        assertEquals("cloud", cloud.scriptSong().getString("kind"))
        assertNotEquals(sourceTrackId("outside", "11"), sourceTrackId("outside", "11", true))
    }

    @Test fun remoteArtworkAndOpaqueKeysCannotBypassHostGuards() {
        assertNull(scriptArtwork("https://127.0.0.1/local"))
        assertNull(scriptArtwork("https://server.internal/private"))
        assertNull(scriptArtwork("https://cdn.example/img#fragment"))
        assertNull(scriptArtwork("file:///sdcard/music"))
        assertEquals("https://cdn.example/img", scriptArtwork("//cdn.example/img"))
        val keys = stableLazyKeys(listOf("p:1", "p:1", "p:1#1", "p:1", "p:1#1"))
        assertEquals(5, keys.toSet().size)
    }

    @Test fun dynamicRadioCheckpointsKeepSourceModeAndOpaqueCursorWhileThePackageIsMissing() {
        val state = RadioState(RadioMode.valueOf("scenes-demo-radio"), "owner", 13, 1800000000, "next/token")
        val restored = RadioState.decode(state.encode())
        assertEquals(state, restored)
        assertEquals("demo-radio", restored?.mode?.provider?.sourceId)
        assertTrue(state.mode.scenes)
        assertTrue(RadioMode.valueOf("guess-extra").guess)
        assertEquals(RadioMode.Radar, RadioMode.valueOf("Radar"))
        assertNull(RadioMode.decode("fm"))
    }

    @Test fun explicitPaginationControlsAndEmptyResponsesStopAtTheCorrectBoundary() {
        val page = JSONObject().put("items", JSONArray().put(JSONObject()).put(JSONObject()))
        assertEquals(5, page.pageOffset(3, 2))
        assertNull(page.pageOffset(3, 3))
        assertEquals(5, page.put("total", 7).pageOffset(3, 3))
        assertNull(page.put("hasMore", false).pageOffset(3, 2))
        assertNull(page.put("hasMore", true).put("items", JSONArray()).pageOffset(3, 2))
    }

    @Test fun commentsKeepOpaqueReplyIdsAndUseMillisecondCursors() {
        val page = JSONObject("""{
            "hotComments":[{"id":"c:1","time":1700000000000,"content":"first","user":{"nickname":"User","id":7},
                "liked":true,"likedCount":6,"replyTo":{"nickname":"Author","content":"hello"}}],
            "comments":[{"id":"c:2","time":1700000005000,"content":"next","user":{"nickname":"Other"}}],
            "total":80,"hasMore":true
        }""")
        val hot = scriptComments(page, SongCommentSort.Hot, CommentCursor(0))
        assertEquals("c:1", hot.rows.single().id)
        assertEquals("7", hot.rows.single().user.userId)
        assertEquals("hello", hot.rows.single().beReplied.single().content)
        assertEquals("1/1700000000000", hot.next)
        val latest = scriptComments(page, SongCommentSort.Latest, CommentCursor(4))
        assertEquals("c:2", latest.rows.single().id)
        assertEquals("5/1700000005000", latest.next)
        assertEquals(80, latest.total)
    }
}
