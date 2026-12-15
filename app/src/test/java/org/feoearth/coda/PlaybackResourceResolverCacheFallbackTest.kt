package org.feoearth.coda

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(UnstableApi::class)
class PlaybackResourceResolverCacheFallbackTest {
    @Test
    fun spatialFallbackIdentityMatchesACompleteCacheEntryThroughReadComplete() {
        val context = RuntimeEnvironment.getApplication()
        val settings = Library(context).preferences
        val cacheWasEnabled = settings.getBoolean("enable-audio-cache", true)
        val automaticCacheWasEnabled = settings.getBoolean("automatic-audio-cache", true)
        val cacheLimitMegabytes = settings.getInt("audio-cache-megabytes", 5000)
        settings.edit()
            .putBoolean("enable-audio-cache", true)
            .putBoolean("automatic-audio-cache", false)
            .putInt("audio-cache-megabytes", 50)
            .apply()
        val cache = StreamingAudioCache.obtain(context)
        val bytes = requireNotNull(javaClass.getResourceAsStream(FIXTURE_RESOURCE)).use { it.readBytes() }
        val specification = requireNotNull(AudioHeader.specification(bytes))
        val duration = requireNotNull(AudioHeader.duration(bytes, bytes.size.toLong()).milliseconds)
        val track = Track(
            id = "netease:spatial-cache-${UUID.randomUUID()}",
            title = "Spatial fallback cache fixture",
            artist = "Fixture",
            duration = duration,
        )
        val account = PlaybackStreams.accountRevision(MusicProvider.Netease)
        val scope = requireNotNull(officialAudioCacheScope(MusicProvider.Netease, account))
        val localFile = File.createTempFile("spatial-fallback-cache-", ".flac", context.cacheDir).apply {
            writeBytes(bytes)
        }
        var cacheKey: String? = null
        try {
            val preference = PlaybackPreference(
                quality = AudioQuality.Spatial,
                highest = false,
                sourceMode = PlaybackSourceMode.Automatic,
                preferSpatialAudio = true,
            )
            val fallbackQuality = requireNotNull(spatialFallbackQuality(preference, MusicProvider.Netease))
            assertEquals(AudioQuality.HiRes, fallbackQuality)
            val audio = OfficialAudio(
                url = localFile.toURI(),
                quality = fallbackQuality,
                bytes = bytes.size.toLong(),
                bitrate = specification.bitrate,
                fileId = "fallback-${UUID.randomUUID()}",
                verification = AudioVerification.Verified,
                specification = specification,
                durationMs = duration,
                durationEvidence = AudioHeader.DurationEvidence.Actual,
            )
            val resourceIdentity = audioResourceIdentity(audio)
            val storedIdentity = PlaybackCacheIdentity(
                sourceId = null,
                platform = MusicProvider.Netease,
                matchedTrackId = track.id,
                sourceRevision = null,
                accountRevision = account.cacheFingerprint(),
                requestedQuality = fallbackQuality,
                requestedHighest = false,
                verifiedQuality = fallbackQuality,
                durationMs = duration,
                targetDurationMs = track.duration,
                durationEvidence = AudioHeader.DurationEvidence.Actual,
                integrityVerified = true,
                preview = false,
                resourceIdentity = resourceIdentity,
            )
            val cacheRequest = cache.remember(
                request = DataSpec(Uri.parse("https://cache-fill.local/${track.id}")),
                scope = scope,
                id = track.id,
                audio = audio,
                identity = storedIdentity,
            )
            cacheKey = requireNotNull(cacheRequest.key)
            val dataSource = cache.factory(FileDataSource.Factory()).createDataSource()
            try {
                dataSource.open(cacheRequest)
                val buffer = ByteArray(16 * 1024)
                while (dataSource.read(buffer, 0, buffer.size) >= 0) Unit
            } finally {
                dataSource.close()
            }
            assertTrue("The fixture must populate every cache byte before identity lookup", cache.isCompletelyCached(cacheKey!!))

            val inventory = LocalPlaybackSources(OfflineStore.obtain(context), cache, LxSource.obtain(context),
                probe = { _, _ -> error("Cache browsing may not issue a media probe") }, decodes = { true })
            val row = inventory.options(track).single()
            assertTrue(row.facts?.cached == true)
            assertEquals(fallbackQuality, row.facts?.verifiedQuality)
            val remote = row.copy(selection = PlaybackSelection.Platform(MusicProvider.Netease, fallbackQuality),
                facts = requireNotNull(row.facts).copy(cached = false))
            assertEquals(row, bestPlaybackSource(listOf(remote, row), track))
            assertNull(bestPlaybackSource(listOf(row.copy(facts = row.facts?.copy(verifiedQuality = null))), track))
            val acquired = inventory.acquire(track, requireNotNull(row.localKey))
            try {
                assertEquals(cacheKey, acquired.stream.cacheKey)
                assertTrue(acquired.stream.offline)
            } finally {
                cache.releasePin(requireNotNull(acquired.pin))
            }

            val originalSpatialIdentity = PlaybackCacheIdentity(
                sourceId = null,
                platform = MusicProvider.Netease,
                matchedTrackId = track.id,
                sourceRevision = null,
                accountRevision = account.cacheFingerprint(),
                requestedQuality = AudioQuality.Spatial,
                requestedHighest = false,
                verifiedQuality = null,
                durationMs = null,
                targetDurationMs = track.duration,
                durationEvidence = AudioHeader.DurationEvidence.Unknown,
                integrityVerified = true,
                preview = false,
                resourceIdentity = resourceIdentity,
            )
            val query = spatialFallbackCacheQuery(originalSpatialIdentity, fallbackQuality, highest = false)
            assertEquals(fallbackQuality, query.quality)
            assertEquals(resourceIdentity, query.expectedIdentity.resourceIdentity)
            assertEquals(account.cacheFingerprint(), query.expectedIdentity.accountRevision)
            assertEquals(MusicProvider.Netease, query.expectedIdentity.platform)

            val hit = cache.readComplete(
                request = DataSpec(Uri.parse("https://cache.local/${track.id}")),
                scope = scope,
                id = track.id,
                quality = query.quality,
                highest = false,
                offline = false,
                provider = MusicProvider.Netease,
                expectedIdentity = query.expectedIdentity,
                preferSpatialAudio = false,
            )
            assertNotNull("Fallback quality and identity must hit the real complete-cache reader", hit)
            assertEquals(fallbackQuality, requireNotNull(hit).second.quality)
            assertEquals(resourceIdentity, hit.second.resourceIdentity)

            val wrongSpatialIdentity = cache.readComplete(
                request = DataSpec(Uri.parse("https://cache.local/${track.id}")),
                scope = scope,
                id = track.id,
                quality = AudioQuality.Spatial,
                highest = false,
                offline = false,
                provider = MusicProvider.Netease,
                expectedIdentity = originalSpatialIdentity,
                preferSpatialAudio = true,
            )
            assertNull("A normal-tier cache entry must not satisfy the original Spatial request identity", wrongSpatialIdentity)
        } finally {
            cacheKey?.let(cache::discard)
            localFile.delete()
            settings.edit()
                .putBoolean("enable-audio-cache", cacheWasEnabled)
                .putBoolean("automatic-audio-cache", automaticCacheWasEnabled)
                .putInt("audio-cache-megabytes", cacheLimitMegabytes)
                .apply()
        }
    }

    private companion object {
        const val FIXTURE_RESOURCE = "/third-party-download-playback-e2e.flac"
    }
}
