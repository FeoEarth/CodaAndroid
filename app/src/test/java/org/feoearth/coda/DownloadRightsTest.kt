// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.URI

class DownloadRightsTest {
    @Test fun explicitLimitsOverrideGrantsAndLegacyAnswersDoNotExport() {
        val grant = JSONObject().put("canExport", true)
        assertEquals(DownloadRights.Device, pluginDownloadRights(null, JSONObject()))
        assertEquals(DownloadRights.Export, pluginDownloadRights(null, grant))
        assertEquals(DownloadRights.Device, pluginDownloadRights(grant, JSONObject().put("exportable", false)))
        for (constraint in listOf(JSONObject().put("encryption", JSONObject().put("scheme", "qmc")),
                JSONObject().put("canDownload", false), JSONObject().put("downloadable", 0),
                JSONObject().put("rights", JSONObject().put("offlineAllowed", false)),
                JSONObject().put("streamOnly", true), JSONObject().put("drm", "widevine"),
                JSONObject().put("previewOnly", true))) {
            assertEquals(DownloadRights.Denied, pluginDownloadRights(grant, constraint))
            assertEquals(DownloadRights.Denied, pluginDownloadRights(constraint, grant))
        }
    }

    @Test fun deviceOwnershipSurvivesReloadAndNeverExposesPrivateOrUnverifiedFiles() {
        val root = kotlin.io.path.createTempDirectory().toFile()
        try {
            val store = OfflineStore(root)
            val track = Track("qq:example", "Song", "Artist")
            val meta = OfflineAudioQualityMeta(AudioQuality.Lossless, mime = "audio/flac", sourceId = "lx",
                sourceRevision = "rev", sourcePlatform = MusicProvider.QQ, matchedTrackId = track.id,
                downloadRights = DownloadRights.Export)
            store.commit(OfflineScope.CUSTOM_SOURCE, track, store.stagingFile("one").apply { writeText("audio") }, meta)
            val saved = OfflineStore(root).allRecords().single()
            assertTrue(saved.deviceOwned)
            assertTrue(saved.exportable)
            assertFalse(saved.copy(state = OfflineAudioState.Missing).deviceOwned)
            assertFalse(saved.copy(track = track.copy(privateCloud = true)).exportable)
            assertFalse(saved.copy(meta = saved.meta.copy(downloadRights = DownloadRights.Denied)).deviceOwned)
            val legacy = saved.copy(meta = saved.meta.copy(downloadRights = null))
            assertTrue(legacy.deviceOwned)
            assertFalse(legacy.exportable)
            val platform = legacy.copy(scope = "qq-42", meta = legacy.meta.copy(sourceId = null))
            assertTrue(platform.deviceOwned)
            assertFalse(platform.exportable)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun tierRestrictionsAndActualMappingsApplyBeforeProbing() {
        val claims = listOf(DetectedQuality(AudioQuality.Master, restriction = "VIP"),
            DetectedQuality(AudioQuality.HiRes, offeredQuality = AudioQuality.Standard),
            DetectedQuality(AudioQuality.Lossless))
        assertEquals(listOf(AudioQuality.Lossless, AudioQuality.HiRes), downloadTiers(claims, AudioQuality.Standard, true))
        assertTrue(downloadTiers(claims, AudioQuality.Master, false).isEmpty())
        assertTrue(downloadTiers(claims, AudioQuality.HiRes, false).isEmpty())
        assertEquals(listOf(AudioQuality.HiRes), downloadTiers(claims, AudioQuality.Standard, false))
    }

    @Test fun cacheReuseNeedsTheSameCertifiedBytesAndSourceGrant() {
        val provider = MusicProvider.QQ
        val uri = URI("https://example.org/audio")
        val asset = DownloadResource(uri, 200, quality = AudioQuality.Lossless, sourcePlatform = provider,
            scriptId = "lx", sourceRevision = "rev", requestedToken = "flac", matchedTrackId = "qq:1", fileId = "url-id", contentIdentity = "etag-1")
        val cached = OfficialAudio(uri, AudioQuality.Lossless, bytes = 200, verification = AudioVerification.Verified,
            sourceId = "lx", sourceRevision = "rev", requestedToken = "flac", matchedTrackId = "qq:1", fileId = "url-id", contentIdentity = "etag-1")
        fun reuse(audio: OfficialAudio) = PlatformDownloadAuthorization.canReuseCachedAudio(provider, asset, audio)
        assertTrue(reuse(cached))
        assertFalse(reuse(cached.copy(sourceRevision = "other")))
        assertFalse(reuse(cached.copy(contentIdentity = "etag-2")))
        assertFalse(reuse(cached.copy(fileId = "other-origin")))
        assertFalse(reuse(cached.copy(preview = true)))
    }

    @Test fun encryptedMovieDataAfterPayloadIsRejected() {
        val temp = File.createTempFile("audio", ".m4a")
        try {
            fun box(type: String, data: ByteArray) = byteArrayOf(0, 0, 0, (data.size + 8).toByte()) +
                type.toByteArray() + data
            val prefix = box("ftyp", "M4A ".toByteArray()) + box("mdat", "enca".toByteArray())
            fun movie(type: String) = box("moov", box("stsd", ByteArray(8) + box(type, ByteArray(28))) +
                box("udta", "enca in metadata".toByteArray()))
            temp.writeBytes(prefix + movie("mp4a"))
            requireClearDownload(temp)
            temp.writeBytes(prefix + movie("enca"))
            assertThrows(DownloadNotAuthorizedException::class.java) { requireClearDownload(temp) }
        } finally {
            temp.delete()
        }
    }
}
