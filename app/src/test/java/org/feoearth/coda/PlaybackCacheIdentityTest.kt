// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class PlaybackCacheIdentityTest {
    private val full = PlaybackCacheIdentity(
        sourceId = "source-7", platform = MusicProvider.QQ, matchedTrackId = "qq:full-track-29",
        sourceRevision = "source-revision-a", accountRevision = "account-revision-a",
        requestedQuality = AudioQuality.Lossless, requestedHighest = false,
        verifiedQuality = AudioQuality.HiRes, durationMs = 172_983, targetDurationMs = 172_983,
        durationEvidence = AudioHeader.DurationEvidence.Actual, integrityVerified = true, preview = false,
        requestedToken = "flac", resourceIdentity = "asset-a",
    )

    private val custom = CustomPlaybackCacheIdentity(
        sourceId = "source-7", sourceRevision = "revision-a", scriptFingerprint = "script-a",
        authorizationFingerprint = "grant-a", requestedTrackId = "track-a", requestedProvider = MusicProvider.QQ,
        matchedTrackId = "qq:track-a", sourcePlatform = "tx", requestedToken = "flac",
        requestedQuality = AudioQuality.Lossless, requestedHighest = false, exact = true,
        targetDurationMs = 172_983, allowActualQualityMismatch = false, minimumActualQuality = AudioQuality.Lossless,
    )

    private val platformMatch = CustomPlatformMatchIdentity(
        sourceId = "source-7", sourceRevision = "revision-a", authorizationFingerprint = "grant-a",
        requestedTrackId = "track-a", requestedProvider = MusicProvider.Netease,
        targetProvider = MusicProvider.QQ, targetAccountFingerprint = "qq-account-a",
        query = "track-fingerprint-a", targetDurationMs = 172_983,
    )

    private val mediaValidation = CustomMediaValidationIdentity(
        sourceId = "source-7", sourceRevision = "revision-a", authorizationFingerprint = "grant-a",
        requestedTrackId = "track-a", requestedProvider = MusicProvider.Netease,
        matchedTrackId = "qq:track-a", sourcePlatform = "tx", targetDurationMs = 172_983,
        resourceAddress = "https://audio.example/song?signature=one",
    )

    private fun expected(actual: PlaybackCacheIdentity = full) = actual.copy(
        verifiedQuality = null, durationMs = null, durationEvidence = AudioHeader.DurationEvidence.Unknown,
    )

    @Test fun identityMatchesOnlyTheSameSourcePlatformTrackRevisionAccountAndRequest() {
        assertTrue(full.matches(expected()))
        assertFalse(full.matches(expected().copy(sourceId = "other-source")))
        assertFalse(full.matches(expected().copy(platform = MusicProvider.Netease)))
        assertFalse(full.matches(expected().copy(matchedTrackId = "qq:29")))
        assertFalse(full.matches(expected().copy(sourceRevision = "source-revision-b")))
        assertFalse(full.matches(expected().copy(accountRevision = "account-revision-b")))
        assertFalse(full.matches(expected().copy(requestedQuality = AudioQuality.Standard)))
        assertFalse(full.matches(expected().copy(requestedHighest = true)))
        assertFalse(full.matches(expected().copy(requestedToken = "flac24bit")))
        assertFalse(full.matches(expected().copy(resourceIdentity = "asset-b")))
    }

    @Test fun cacheIdentityRejectsUnknownDurationPreviewAndUnverifiedResources() {
        assertFalse(full.copy(durationEvidence = AudioHeader.DurationEvidence.Unknown).matches(expected()))
        assertFalse(full.copy(durationMs = 30_000).matches(expected()))
        assertFalse(full.copy(preview = true).matches(expected()))
        assertFalse(full.copy(integrityVerified = false).matches(expected()))
    }

    @Test fun cacheKeyMaterialChangesWithEveryResourceIdentityDimension() {
        val base = full.cacheKeyMaterial()
        listOf(
            full.copy(sourceId = "other"), full.copy(platform = MusicProvider.Netease),
            full.copy(matchedTrackId = "qq:other"), full.copy(sourceRevision = "other"),
            full.copy(accountRevision = "other"), full.copy(requestedQuality = AudioQuality.Extra),
            full.copy(requestedToken = "flac24bit"), full.copy(verifiedQuality = AudioQuality.Lossless),
            full.copy(durationMs = 30_000), full.copy(bufferIdentity = "buffer-b"),
        ).forEach { assertNotEquals(base, it.cacheKeyMaterial()) }
    }

    @Test fun aReSignedAddressNeverKeysTheBufferedBytes() {
        // The resource identity names one request's address, so it decides whether an entry answers
        // that exact request; the bytes themselves are keyed by the asset identity only.
        assertEquals(full.cacheKeyMaterial(), full.copy(resourceIdentity = "asset-b").cacheKeyMaterial())
        assertFalse(full.matches(expected().copy(resourceIdentity = "asset-b")))
        assertFalse(full.matches(expected().copy(bufferIdentity = "buffer-b")))
        assertTrue(full.copy(bufferIdentity = "buffer-a").matches(expected().copy(bufferIdentity = "buffer-a")))
    }

    @Test fun customPlaybackCacheKeyBindsAllRequestAndAuthorizationDimensions() {
        val base = custom.cacheKeyMaterial()
        listOf(
            custom.copy(sourceId = "other"), custom.copy(sourceRevision = "revision-b"),
            custom.copy(scriptFingerprint = "script-b"), custom.copy(authorizationFingerprint = "grant-b"),
            custom.copy(requestedTrackId = "track-b"), custom.copy(requestedProvider = MusicProvider.Netease),
            custom.copy(matchedTrackId = "wy:track-a"), custom.copy(sourcePlatform = "wy"),
            custom.copy(requestedToken = "master24"), custom.copy(requestedQuality = AudioQuality.Standard),
            custom.copy(requestedHighest = true), custom.copy(exact = false), custom.copy(targetDurationMs = 180_000),
            custom.copy(allowActualQualityMismatch = true), custom.copy(minimumActualQuality = AudioQuality.Standard),
            custom.copy(requestedResourceIdentity = "resource-b"),
        ).forEach { assertNotEquals(base, it.cacheKeyMaterial()) }
        assertEquals(base, custom.copy().cacheKeyMaterial())
    }

    @Test fun customPlaybackCacheKeyIsolatedByPlaybackRequestContext() {
        val context = PlaybackRequestContext(resourceId = "resource-a", queueSlotId = "slot-a", requestId = "request-a")
        val base = custom.copy(requestContext = context).cacheKeyMaterial()

        assertEquals(base, custom.copy(requestContext = context.copy()).cacheKeyMaterial())
        listOf(
            context.copy(resourceId = "resource-b"),
            context.copy(queueSlotId = "slot-b"),
            context.copy(requestId = "request-b"),
        ).forEach { changed ->
            assertNotEquals(base, custom.copy(requestContext = changed).cacheKeyMaterial())
        }
        assertNotEquals(base, custom.cacheKeyMaterial())
    }

    @Test fun platformMatchKeyBindsSourceGrantSongTargetProviderAccountQueryAndDuration() {
        val base = platformMatch.cacheKeyMaterial()
        listOf(
            platformMatch.copy(sourceId = "other"), platformMatch.copy(sourceRevision = "revision-b"),
            platformMatch.copy(authorizationFingerprint = "grant-b"), platformMatch.copy(requestedTrackId = "track-b"),
            platformMatch.copy(requestedProvider = MusicProvider.QQ), platformMatch.copy(targetProvider = MusicProvider.Kugou),
            platformMatch.copy(targetAccountFingerprint = "qq-account-b"), platformMatch.copy(query = "track-fingerprint-b"),
            platformMatch.copy(targetDurationMs = 180_000),
        ).forEach { assertNotEquals(base, it.cacheKeyMaterial()) }
    }

    @Test fun mediaValidationKeyBindsSourceGrantSongMatchPlatformExactAddressAndDuration() {
        val base = mediaValidation.cacheKeyMaterial()
        listOf(
            mediaValidation.copy(sourceId = "other"), mediaValidation.copy(sourceRevision = "revision-b"),
            mediaValidation.copy(authorizationFingerprint = "grant-b"), mediaValidation.copy(requestedTrackId = "track-b"),
            mediaValidation.copy(requestedProvider = MusicProvider.QQ), mediaValidation.copy(matchedTrackId = "qq:other"),
            mediaValidation.copy(sourcePlatform = "wy"), mediaValidation.copy(targetDurationMs = 180_000),
            mediaValidation.copy(resourceAddress = "https://audio.example/song?signature=two"),
        ).forEach { assertNotEquals(base, it.cacheKeyMaterial()) }
    }

    @Test fun customCacheScopeIsBoundToSourceRevisionAndPlatformNotOfficialAccount() {
        assertEquals("lx/source-7/source-revision-a/qq",
            customAudioCacheScope("source-7", "source-revision-a", MusicProvider.QQ))
        assertEquals(null, customAudioCacheScope("source-7", null, MusicProvider.QQ))
    }

    @Test fun cachedAudioKeepsItsExactResourceFingerprintAfterSpecificationRoundTrip() {
        val original = OfficialAudio(
            url = URI("https://audio.example/original.flac"), quality = AudioQuality.HiRes,
            bytes = 12_345_678, fileId = "asset-a", bitrate = 1_200_000,
            specification = AudioSpecification("audio/flac", 96_000, 24, 2), durationMs = 172_983, verification = AudioVerification.Verified
        )
        val fingerprint = audioResourceIdentity(original)
        val restored = OfficialAudio(
            url = URI("https://cache.local/track"), quality = original.quality,
            bytes = original.bytes, fileId = original.fileId, bitrate = original.bitrate,
            specification = AudioSpecification("audio/flac"), durationMs = original.durationMs,
            resourceIdentity = fingerprint, verification = AudioVerification.Verified
        )

        assertEquals(fingerprint, audioResourceIdentity(restored))
        assertNotEquals(fingerprint, audioResourceIdentity(restored.copy(resourceIdentity = null)))
    }
}
