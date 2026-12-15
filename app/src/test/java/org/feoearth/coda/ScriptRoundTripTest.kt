// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

class ScriptRoundTripTest {
    @Test fun fiveRealSearchImplementationsKeepTheirServiceDataAcrossTheQueue() {
        val root = System.getenv("CODA_PLUGINS_DIR")
        assumeTrue(root != null)
        // Synthetic service payloads. The original JS performs the service-specific mapping.
        val row = """{"id":43,"name":"曲","title":"曲","songname":"曲","songName":"曲","mid":"track-mid",
            "artist":"人","singername":"人","artists":[{"id":9,"name":"人"}],
            "singer":[{"id":9,"name":"人","mid":"artist-mid"}],"freeSign":"opaque","duration":30,
            "hash":"112233445566778899AABBCCDDEEFF00","mixsongid":123,"album_audio_id":124}"""
        val responses = mapOf(
            "netease" to """{"code":200,"result":{"songs":[$row],"songCount":1}}""",
            "bodian" to """{"code":200,"data":{"resultList":[$row],"total":1}}""",
            "qq" to """{"code":0,"req_0":{"code":0,"data":{"body":{"item_song":[$row]},"meta":{"sum":1}}}}""",
            "kugou" to """{"status":1,"data":{"info":[$row],"lists":[{"type":"song","lists":[$row]}]}}""",
            "qishui" to """{"ok":true,"x-helios":"fixture","x-medusa":"fixture",
                "result_groups":[{"data":[{"entity":{"track":$row}}]}],"has_more":false}""",
        )
        for ((id, response) in responses) {
            CodaRuntimeTest().Fixture(File(requireNotNull(root), id)).use { plugin ->
                plugin.activate()
                plugin.response = response
                val page = plugin.invoke("searchSongs", "曲", 5, 0) as JSONObject
                val original = page.getJSONArray("items").getJSONObject(0)
                val track = page.scriptTracks(MusicProvider.of(id)).single()
                val saved = Track.fromJson(JSONObject(track.toJson().toString()))
                assertEquals(id, saved.playbackProvider?.sourceId)
                assertEquals("曲", saved.title)
                val song = saved.scriptSong()
                assertEquals(original.getString("id"), song.getString("id"))
                original.optJSONObject("data")?.let { assertEquals(it.toString(), song.getJSONObject("data").toString()) }
            }
        }
    }
}
