// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheWriter
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.UUID

/**
 * The buffering path a strategy change has to keep honest: bytes read ahead of playback are read
 * by the player from the buffer, an interrupted read-ahead is resumed instead of restarted, and a
 * second playback of the same asset costs no network at all.
 *
 * Both the read-ahead path and the playback path share one [RecordingUpstream], so a strategy that
 * reads something twice shows up here as an extra open or an extra byte.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(UnstableApi::class)
class PlaybackBufferReuseTest {
    private val payload = ByteArray(8_192) { ((it * 31 + 11) and 0xff).toByte() }

    @Before fun resetBefore() {
        StreamingAudioCache.resetForTests()
        AudioClaimTrust.reset()
    }

    @After fun resetAfter() {
        StreamingAudioCache.resetForTests()
        AudioClaimTrust.reset()
    }

    private fun enabledCache(context: Context): StreamingAudioCache {
        Library(context).preferences.edit()
            .putBoolean("enable-audio-cache", true)
            .putBoolean("automatic-audio-cache", false)
            .putInt("audio-cache-megabytes", 100)
            .commit()
        return StreamingAudioCache.obtain(context).also { it.clear() }
    }

    private class Asset(suffix: String) {
        val track = Track("qq:buffer-$suffix", "Buffer fixture", "Artist", duration = 2_000L)
        val sourceId = "buffer-source-$suffix"
        val sourceRevision = "buffer-revision-$suffix"
        val url = URI("https://buffer.invalid/$suffix.flac")
        val audio = OfficialAudio(
            url = url,
            quality = AudioQuality.HiRes,
            bytes = 8_192L,
            verification = audioVerification(true, AudioQuality.HiRes, AudioQuality.HiRes),
            declaredQuality = AudioQuality.HiRes,
            fileId = "buffer-file-$suffix",
            sourceId = sourceId,
            sourcePlatform = "tx",
            matchedTrackId = track.id,
            sourceRevision = sourceRevision,
            requestedQuality = AudioQuality.HiRes,
            requestedToken = "flac24bit",
            resourceIdentity = "buffer-resource-$suffix",
            specification = AudioSpecification("audio/flac", 96_000, 24, 2),
            durationMs = track.duration,
            durationEvidence = AudioHeader.DurationEvidence.Actual,
        )
        val identity = PlaybackCacheIdentity(
            sourceId = sourceId,
            platform = MusicProvider.QQ,
            matchedTrackId = track.id,
            sourceRevision = sourceRevision,
            accountRevision = PlaybackAccount(null, "").cacheFingerprint(),
            requestedQuality = AudioQuality.HiRes,
            requestedHighest = false,
            verifiedQuality = AudioQuality.HiRes,
            durationMs = track.duration,
            targetDurationMs = track.duration,
            durationEvidence = AudioHeader.DurationEvidence.Actual,
            integrityVerified = true,
            preview = false,
            requestedToken = "flac24bit",
            resourceIdentity = "buffer-resource-$suffix",
        )
        val scope = requireNotNull(customAudioCacheScope(sourceId, sourceRevision, MusicProvider.QQ))
    }

    private fun readAll(source: DataSource, spec: DataSpec): ByteArray {
        val out = ByteArrayOutputStream()
        source.open(spec)
        try {
            val buffer = ByteArray(4 * 1024)
            while (true) {
                val read = source.read(buffer, 0, buffer.size)
                if (read < 0) break
                out.write(buffer, 0, read)
            }
        } finally {
            source.close()
        }
        return out.toByteArray()
    }

    private fun bufferAhead(cache: StreamingAudioCache, upstream: DataSource.Factory, spec: DataSpec) {
        CacheWriter(cache.createPrefetchDataSource(upstream), spec, ByteArray(1_024), null).cache()
    }

    @Test
    fun bytesBufferedAheadAreReadByPlaybackWithoutReadingThemAgain() {
        val context = RuntimeEnvironment.getApplication()
        val cache = enabledCache(context)
        val asset = Asset(UUID.randomUUID().toString())
        val upstream = RecordingUpstream(payload)
        var key: String? = null
        try {
            val spec = cache.remember(
                DataSpec(Uri.parse(asset.url.toASCIIString())), asset.scope, asset.track.id, asset.audio, asset.identity,
            )
            key = requireNotNull(spec.key) { "A verified asset must be bufferable" }
            bufferAhead(cache, upstream, spec)
            assertTrue("The read-ahead must own the whole asset", cache.isCompletelyCached(key))

            val played = readAll(cache.factory(upstream).createDataSource(), spec)
            assertArrayEquals("Playback must serve the buffered bytes unchanged", payload, played)
            assertEquals("Playback must not open the network for a buffered asset", 1, upstream.opens.size)
            assertEquals(payload.size.toLong(), upstream.bytesRead)
        } finally {
            key?.let(cache::discard)
        }
    }

    @Test
    fun aSecondPlaybackOfTheSameAssetCostsNoNetwork() {
        val context = RuntimeEnvironment.getApplication()
        val cache = enabledCache(context)
        val asset = Asset(UUID.randomUUID().toString())
        val upstream = RecordingUpstream(payload)
        var key: String? = null
        try {
            val spec = cache.remember(
                DataSpec(Uri.parse(asset.url.toASCIIString())), asset.scope, asset.track.id, asset.audio, asset.identity,
            )
            key = requireNotNull(spec.key)
            bufferAhead(cache, upstream, spec)
            val playback = cache.factory(upstream)
            assertArrayEquals(payload, readAll(playback.createDataSource(), spec))
            assertArrayEquals(payload, readAll(playback.createDataSource(), spec))
            assertEquals("A replay must be served from the buffer", 1, upstream.opens.size)
            assertEquals(payload.size.toLong(), upstream.bytesRead)
        } finally {
            key?.let(cache::discard)
        }
    }

    @Test
    fun anInterruptedReadAheadIsResumedWithoutReadingTheBufferedBytesAgain() {
        val context = RuntimeEnvironment.getApplication()
        val cache = enabledCache(context)
        val asset = Asset(UUID.randomUUID().toString())
        val upstream = RecordingUpstream(payload).apply {
            reportLength = false
            interruptAfterBytes = 4_096L
        }
        var key: String? = null
        try {
            val spec = cache.remember(
                DataSpec(Uri.parse(asset.url.toASCIIString())), asset.scope, asset.track.id, asset.audio, asset.identity,
            )
            key = requireNotNull(spec.key)
            val failure = runCatching { bufferAhead(cache, upstream, spec) }.exceptionOrNull()
            assertNotNull("The fixture must interrupt the read-ahead", failure)
            assertEquals(4_096L, upstream.bytesRead)
            assertFalse("An interrupted read-ahead owns only a prefix", cache.isCompletelyCached(key))

            val played = readAll(cache.factory(upstream).createDataSource(), spec)
            assertArrayEquals("Playback must still deliver the whole asset", payload, played)
            val playbackOpens = upstream.opens.drop(1)
            assertTrue("Playback must only ask for what was not buffered yet",
                playbackOpens.isNotEmpty() && playbackOpens.all { it.position >= 4_096L })
            assertEquals("No byte may be read from the network twice", payload.size.toLong(), upstream.bytesRead)
            assertTrue("Playback finishes the entry it read", cache.isCompletelyCached(key))
        } finally {
            key?.let(cache::discard)
        }
    }
}
