// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.io.File
import javax.crypto.KeyGenerator
import org.json.JSONArray
import org.json.JSONObject
import org.junit.rules.ExternalResource
import org.robolectric.RuntimeEnvironment

/** A persisted registration snapshot. Tests supply their own gateways, never executable packages. */
internal class RegisteredPlatforms(
    private val radios: Boolean = false,
    private val qrLogin: Set<MusicProvider> = emptySet(),
) : ExternalResource() {
    private val key = PluginCipher::class.java.getDeclaredField("cachedKey").apply { isAccessible = true }
    private val hub = PluginHub::class.java.getDeclaredField("app").apply { isAccessible = true }
    private var originalKey: Any? = null

    override fun before() = synchronized(PluginHub) {
        val app = RuntimeEnvironment.getApplication()
        originalKey = key.get(null)
        key.set(null, KeyGenerator.getInstance("AES").generateKey())
        hub.set(null, null)
        val snapshots = MusicProvider.legacyIds.associate { provider ->
            val methods = JSONObject("""
                {"library@1":{"getUserPlaylists":true,"getUserAlbums":true,"getFollowedArtists":true},
                 "catalog@1":{"getPlaylistDetail":true},"coda.charts@1":{"getToplists":true},
                 "lyrics@1":{"getLyrics":true},"search@1":{"searchSongs":true},"auth@1":{"validate":true},
                 "mutations@1":{"createPlaylist":true,"updatePlaylistTracks":true,"subscribePlaylist":true}}
            """)
            if (provider in qrLogin) methods.getJSONObject("auth@1").put("createQr", true).put("checkLogin", true)
            methods.getJSONObject("library@1").put("getRecentSongs", true)
            if (provider == MusicProvider.Kugou || provider == MusicProvider.Bodian) methods.remove("mutations@1")
            if (provider == MusicProvider.Kugou) {
                methods.getJSONObject("library@1").apply { remove("getUserAlbums"); remove("getFollowedArtists") }
            }
            if (provider == MusicProvider.Netease) methods.put("coda.cloud@1", JSONObject().put("getCloudTracks", true))
            if (radios && provider != MusicProvider.Qishui) {
                val recommendations = JSONObject().put("getDailySongs", true).put("getPersonalFm", true)
                when (provider) {
                    MusicProvider.Netease -> recommendations.put("getIntelligenceList", true)
                    MusicProvider.QQ -> recommendations.put("getRecommendedSongs", true).put("dailyTitle", "每日 30 首")
                    MusicProvider.Bodian -> recommendations.put("dailyTitle", "潮趣日推")
                    else -> Unit
                }
                methods.put("recommendations@1", recommendations)
            }
            provider.sourceId to methods
        }
        val sources = JSONArray()
        snapshots.forEach { (id, methods) ->
            sources.put(JSONObject().put("id", id).put("name", MusicProvider.of(id).label)
                .put("requires", JSONArray(methods.keys().asSequence().toList())))
        }
        val manifest = PluginManifest.parse(JSONObject("""
            {"id":"test-catalog","name":"Test","coda":1,"version":"1.0.0","main":"index.js","permissions":[]}
        """).put("sources", sources))
        val record = PluginRecord(manifest, "e".repeat(64), null, "local", null, true, true,
            snapshots.keys.associateWith { SourceMode.Enabled }, PluginHub.defaults(manifest).copy(deniedFeatures = emptySet()),
            registration = JSONObject(snapshots).toString())
        PluginPersistence(File(app.noBackupFilesDir, "coda-v1"), PluginCipher()).commit(listOf(record))
        PluginHub.configure(app)
        check(PluginHub.owner("qq") == "test-catalog")
    }

    override fun after() = synchronized(PluginHub) {
        try {
            PluginHub.uninstall("test-catalog")
        } finally {
            MusicProvider.publish(emptyMap())
            hub.set(null, null)
            key.set(null, originalKey)
        }
    }
}
