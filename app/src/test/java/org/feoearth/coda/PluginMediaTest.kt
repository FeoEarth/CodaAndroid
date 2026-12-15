// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class PluginMediaTest {
    @Test fun sdkSampleCanOnlySupplyAnExplicitForegroundPreview() {
        assertEquals(30_000L, previewDuration(PlaybackAttempt.Preview, LxRequestPriority.Playback, 30_000L))
        for (priority in listOf(LxRequestPriority.Download, LxRequestPriority.Probe)) {
            assertThrows(TrackUnavailable::class.java) { previewDuration(PlaybackAttempt.Preview, priority, 30_000L) }
        }
        assertThrows(TrackUnavailable::class.java) {
            previewDuration(PlaybackAttempt.Official, LxRequestPriority.Playback, 30_000L)
        }
        assertThrows(TrackUnavailable::class.java) {
            previewDuration(PlaybackAttempt.Preview, LxRequestPriority.Playback, 120_000L)
        }
    }

    @Test fun publicMediaPolicyIsIndependentOfApiHostPermissions() {
        assertEquals("cdn.example.com", pluginMediaUrl("https://cdn.example.com/a.mp3?v=1").host)
        assertEquals(444, pluginMediaUrl("https://cdn.example.com:444/a").port)
        for (value in listOf("content://music/1", "file:///private/a", "http://cdn.example.com/a",
            "https://a:b@cdn.example.com/a", "https://cdn.example.com:65536/a",
            "https://cdn.example.com/p#secret", "https://music.local/a", "https://127.0.0.1/a",
            "https://[::1]/a", "https://103.236.75.83/a")) {
            assertThrows(IOException::class.java) { pluginMediaUrl(value, exact = setOf("127.0.0.1", "103.236.75.83")) }
        }
    }

    @Test fun audioFlightUsesOriginalContentIdentityAndFullAuthorityRevision() {
        val provider = MusicProvider.of("outside")
        val track = Track("qq:mid", "Display", "Singer", remoteId = "mid", sourceId = "qq")
        fun key(song: Track = track, owner: MusicProvider = provider, revision: String = "digest/account/service",
            tier: AudioQuality = AudioQuality.Extra, foreign: Boolean = true) =
            pluginAudioKey(owner, revision, song, tier, foreign)
        assertEquals(key(), key(track.copy(title = "Localized")))
        assertNotEquals(key(), key(track.copy(remoteId = "another")))
        assertNotEquals(key(), key(track.copy(sourceId = "other")))
        assertNotEquals(key(), key(track.copy(privateCloud = true)))
        assertNotEquals(key(), key(owner = MusicProvider.QQ))
        assertNotEquals(key(), key(tier = AudioQuality.Lossless))
        assertNotEquals(key(), key(revision = "digest/account/replaced"))
        assertNotEquals(key(), key(foreign = false))
    }

    @Test fun qualityMenuPreservesActualAndRestrictionWithoutCertifyingIt() {
        val options = pluginQualityOptions(JSONArray().put(JSONObject().put("quality", "lossless")
            .put("title", "Premium").put("actual", "exhigh").put("restriction", "Login required"))
            .put(JSONObject().put("quality", "future-tier")))
        assertEquals(AudioQuality.Lossless, options.single().quality)
        assertEquals(AudioQuality.Extra, options.single().offeredQuality)
        assertEquals("Login required", options.single().restriction)
        assertEquals("Premium", options.single().pluginTitle)
        val metadata = JSONObject().put("qualities", JSONArray(listOf("standard", "lossless", "sky")))
        assertEquals(AudioQuality.Lossless, pluginQualityOrder(metadata, AudioQuality.HiRes, false, false).first())
        assertEquals(AudioQuality.Spatial, pluginQualityOrder(metadata, AudioQuality.Standard, false, true).first())
    }

    @Test fun scriptLyricsUseNativeTimingAndAnnotationPipeline() {
        val rows = mapOf(
            "yrc" to "[1000,400](1000,200,0)文(1200,200,0)字",
            "qrc" to "[1000,400]文(1000,200)字(1200,200)",
            "krc" to "[1000,400]<0,200,0>文<200,200,0>字",
            "lrcx" to "[kuwo:13]\n[00:01.000]<300,0>文<500,0>字",
        )
        for ((format, text) in rows) {
            val payload = JSONObject().put("main", JSONObject().put("format", format).put("text", text))
                .put("translation", "[00:01.000]Words").put("romanization", "[00:01.000]wen zi")
                .pluginLyrics()
            assertTrue(format, payload.timed.isNotBlank())
            assertTrue(format, payload.translation.contains("Words"))
            assertTrue(format, payload.romanization.contains("wen zi"))
            assertTrue(format, Lyrics.document(payload).lines.any { it.hasPlayableWordTiming })
        }
        val fallback = JSONObject().put("lrc", "[00:01]Good")
            .put("main", JSONObject().put("format", "krc").put("encrypted", true).put("text", "broken"))
            .pluginLyrics()
        assertEquals("[00:01]Good", fallback.original)
        assertTrue(JSONObject().put("instrumental", true).pluginLyrics().instrumental)
    }

    @Test fun completedScriptDownloadRemainsExplicitlyPlayableWithNoActiveOwner() {
        val scope = "plugin-uninstalled-name-" + "b".repeat(64)
        assertEquals("uninstalled-name", OfflineScope.providerOf(scope).sourceId)
        assertEquals(listOf(scope), offlinePlaybackScopes(PlaybackIntent.Download, scope, PlaybackSourceMode.Automatic, null))
        assertFalse(OfflineScope.isPlugin("plugin-../../private"))
        assertTrue(offlinePlaybackScopes(PlaybackIntent.Download, "other", PlaybackSourceMode.Automatic, null).isEmpty())
    }
}
