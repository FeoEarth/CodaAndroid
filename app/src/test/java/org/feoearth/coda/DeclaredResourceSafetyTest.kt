// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheWriter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * The fast path must not weaken the three guarantees that were already strict: a preview is never
 * served or buffered, a resource the player failed is never handed out again, and an unconfirmed
 * resource is never a download source.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(UnstableApi::class)
class DeclaredResourceSafetyTest {
    private val payload = ByteArray(8_192) { ((it * 31 + 11) and 0xff).toByte() }

    @Before fun resetTrust() = AudioClaimTrust.reset()

    @After fun clearTrust() {
        AudioClaimTrust.reset()
        StreamingAudioCache.resetForTests()
    }

    private fun enabledCache(context: Context): StreamingAudioCache {
        Library(context).preferences.edit()
            .putBoolean("enable-audio-cache", true)
            .putBoolean("automatic-audio-cache", false)
            .putInt("audio-cache-megabytes", 100)
            .commit()
        return StreamingAudioCache.obtain(context).also { it.clear() }
    }

    @Test
    fun aDeclaredPreviewIsStillRejectedOnTheFastPath() {
        val suffix = UUID.randomUUID().toString()
        val track = Track("qq:preview-$suffix", "Preview fixture", "Artist", duration = 2_000L)
        val source = CustomAudioSource(
            id = "preview-source-$suffix", name = "Preview fixture", importedFrom = null, enabled = true,
            capabilities = mapOf("tx" to listOf("flac24bit")),
        )
        val preference = PlaybackPreference(
            AudioQuality.HiRes, highest = false, sourceMode = PlaybackSourceMode.ThirdParty,
        )
        var preview = true
        // A source that already proved this tier may declare it; the preview check must still hold.
        repeat(3) { index ->
            AudioClaimTrust.observe(
                source.id, AudioQuality.HiRes, AudioQuality.HiRes, "preview-revision-$suffix", "tx",
                evidence = "recording-$index",
            )
        }
        val routing = fixtureRouting(
            platformOrder = { listOf(MusicProvider.QQ) },
            usable = { true },
            customSources = { listOf(source) },
        ) { origin, requested, _ ->
            ResolvedPlayback(
                origin = origin,
                audio = OfficialAudio(
                    url = URI("https://preview.invalid/$suffix.flac"),
                    quality = AudioQuality.HiRes,
                    verification = AudioVerification.Declared,
                    declaredQuality = AudioQuality.HiRes,
                    fileId = "preview-file-$suffix",
                    sourceId = source.id,
                    sourcePlatform = "tx",
                    matchedTrackId = track.id,
                    sourceRevision = "preview-revision-$suffix",
                    requestedToken = "flac24bit",
                    requestedQuality = AudioQuality.HiRes,
                    preview = preview,
                ),
                preference = requested,
            )
        }

        assertThrows(TrackUnavailable::class.java) {
            runBlocking {
                routing.custom(track, source.id, preference, verification = AudioVerificationPolicy.Fast)
            }
        }

        preview = false
        val served = runBlocking {
            routing.custom(track, source.id, preference, verification = AudioVerificationPolicy.Fast)
        }
        assertEquals("A complete declared resource is still served", AudioVerification.Declared, served.audio.verification)
        assertFalse(served.audio.verified)
    }

    @Test
    fun aPreviewIsNeverBufferedAheadOfPlayback() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val cache = enabledCache(context)
        val suffix = UUID.randomUUID().toString()
        val track = Track("qq:prefetch-preview-$suffix", "Preview prefetch fixture", "Artist", duration = 2_000L)
        val source = CustomAudioSource(
            id = "prefetch-preview-source-$suffix", name = "Preview prefetch fixture", importedFrom = null,
            enabled = true, capabilities = mapOf("tx" to listOf("flac24bit")),
        )
        val preference = PlaybackPreference(
            AudioQuality.HiRes, highest = false, sourceMode = PlaybackSourceMode.ThirdParty,
        )
        val requestPreferences = context.getSharedPreferences("preview-prefetch-$suffix", Context.MODE_PRIVATE)
            .apply { edit().putBoolean("alternate-streams", true).commit() }
        val preview = OfficialAudio(
            url = URI("https://preview.invalid/$suffix.flac"),
            quality = AudioQuality.HiRes,
            bytes = payload.size.toLong(),
            verification = AudioVerification.Declared,
            declaredQuality = AudioQuality.HiRes,
            fileId = "preview-file-$suffix",
            sourceId = source.id,
            sourcePlatform = "tx",
            matchedTrackId = track.id,
            sourceRevision = "preview-revision-$suffix",
            requestedToken = "flac24bit",
            requestedQuality = AudioQuality.HiRes,
            preview = true,
        )
        val lookups = AtomicInteger()
        // A source that already proved this tier may declare it; a preview must still never be read.
        repeat(3) { index ->
            AudioClaimTrust.observe(
                source.id, AudioQuality.HiRes, AudioQuality.HiRes, "preview-revision-$suffix", "tx",
                evidence = "recording-$index",
            )
        }
        val routing = fixtureRouting(
            platformOrder = { listOf(MusicProvider.QQ) },
            usable = { true },
            customSources = { listOf(source) },
        ) { origin, requested, _ ->
            lookups.incrementAndGet()
            ResolvedPlayback(
                origin = origin.copy(
                    customProvider = MusicProvider.QQ,
                    matchedTrackId = track.id,
                    requestedQuality = requested.quality,
                    requestedToken = "flac24bit",
                ),
                audio = preview,
                preference = requested,
            )
        }
        val opened = CompletableDeferred<DataSpec>()
        val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefetcher = QueuePrefetcher(
            context = context,
            scope = workerScope,
            preferences = requestPreferences,
            audioCache = cache,
            qishuiAudio = QishuiAudioCache(context.cacheDir),
            upstreamFactory = BytesDataSourceFactory(payload, onOpen = { opened.complete(it) }),
            routing = routing,
            prefetchAllowedOverride = { true },
            offlineDownloadOverride = { _, _ -> false },
        )
        try {
            prefetcher.update(
                QueuePrefetchRequest(
                    currentTrackId = "current-$suffix", upcoming = listOf(track), preference = preference,
                ),
            )
            assertNull("A preview must never be read ahead of playback", withTimeoutOrNull(3_000) { opened.await() })
            assertTrue("The prefetch must really have asked the source", lookups.get() >= 1)
            assertEquals("A preview must never be buffered", 0L, cache.bytes())
            assertEquals("A preview must never create an unconfirmed entry", 0, cache.pruneProvisional())
        } finally {
            prefetcher.cancel()
            workerScope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun aFailedResourceIsNeverServedAgain() {
        val suffix = UUID.randomUUID().toString()
        val track = Track("qq:recovery-$suffix", "Recovery fixture", "Artist", duration = 2_000L)
        val preference = PlaybackPreference(
            AudioQuality.HiRes, highest = false, sourceMode = PlaybackSourceMode.Automatic,
        )
        val lookups = AtomicInteger()
        // The short-term cache only keeps an uninspected resource of a source that proved its claim.
        repeat(3) { index ->
            AudioClaimTrust.observe(
                MusicProvider.QQ.name, AudioQuality.HiRes, AudioQuality.HiRes,
                platform = MusicProvider.QQ.name, evidence = "recording-$index",
            )
        }
        val routing = fixtureRouting(
            platformOrder = { listOf(MusicProvider.QQ) },
            usable = { true },
        ) { origin, requested, _ ->
            lookups.incrementAndGet()
            ResolvedPlayback(
                origin = origin,
                audio = OfficialAudio(
                    url = URI("https://recovery.invalid/$suffix.flac"),
                    quality = AudioQuality.HiRes,
                    verification = AudioVerification.Declared,
                    declaredQuality = AudioQuality.HiRes,
                    fileId = "recovery-file-$suffix",
                    requestedQuality = AudioQuality.HiRes,
                ),
                preference = requested,
            )
        }
        val scheduler = PlaybackResolutionScheduler(routing, configuration = { emptyList() })
        try {
            val first = runBlocking {
                scheduler.resolve(
                    track, preference, alternates = false, priority = ResolutionPriority.Playback,
                    verification = AudioVerificationPolicy.Fast,
                )
            }
            assertEquals(1, lookups.get())
            assertTrue(scheduler.covers(track, preference, false, verification = AudioVerificationPolicy.Fast))

            val recovery = requireNotNull(StreamRecovery().afterFailure(first, refresh = false))
            assertFalse(
                "A failed resource must be rejected by the next attempt",
                recovery.state.rejected[first.origin]?.accepts(first.audio) ?: true,
            )

            assertTrue("A failed resource must leave the short-term cache", scheduler.invalidateFailed(first))
            assertFalse(scheduler.covers(track, preference, false, verification = AudioVerificationPolicy.Fast))

            val second = runBlocking {
                scheduler.resolve(
                    track, preference, alternates = false, priority = ResolutionPriority.Playback,
                    verification = AudioVerificationPolicy.Fast,
                )
            }
            assertEquals("A failed resource must not be served again", 2, lookups.get())
            assertNotSame(first, second)
        } finally {
            scheduler.close()
        }
    }

    @Test
    fun anUnconfirmedResourceIsNeverADownloadSourceUntilItIsCertified() {
        val context = RuntimeEnvironment.getApplication()
        val cache = enabledCache(context)
        val suffix = UUID.randomUUID().toString()
        val account = PlaybackAccount(null, "")
        val track = Track("qq:download-$suffix", "Download fixture", "Artist", duration = 2_000L)
        val scope = requireNotNull(officialAudioCacheScope(MusicProvider.QQ, account))
        val fileId = "download-file-$suffix"
        fun audio(verification: AudioVerification) = OfficialAudio(
            url = URI("https://download.invalid/$suffix.flac"),
            quality = AudioQuality.HiRes,
            bytes = payload.size.toLong(),
            verification = verification,
            declaredQuality = AudioQuality.HiRes,
            fileId = fileId,
            matchedTrackId = track.id,
            requestedQuality = AudioQuality.HiRes,
        )
        fun identity(
            audio: OfficialAudio,
            integrityVerified: Boolean,
            durationMs: Long? = null,
            durationEvidence: AudioHeader.DurationEvidence = AudioHeader.DurationEvidence.Unknown,
        ) = PlaybackCacheIdentity(
            sourceId = null, platform = MusicProvider.QQ, matchedTrackId = track.id, sourceRevision = null,
            accountRevision = account.cacheFingerprint(), requestedQuality = AudioQuality.HiRes,
            requestedHighest = false, verifiedQuality = audio.quality, durationMs = durationMs,
            targetDurationMs = track.duration, durationEvidence = durationEvidence,
            integrityVerified = integrityVerified, preview = false,
        )
        // Exactly what a download builds once the platform has authorized this asset.
        val downloadIdentity = PlaybackCacheIdentity(
            sourceId = null, platform = MusicProvider.QQ, matchedTrackId = track.id, sourceRevision = null,
            accountRevision = account.cacheFingerprint(), requestedQuality = AudioQuality.HiRes,
            requestedHighest = false, verifiedQuality = null, durationMs = null,
            targetDurationMs = track.duration, durationEvidence = AudioHeader.DurationEvidence.Unknown,
            integrityVerified = true, preview = false,
        )
        val authorized = DownloadResource(
            uri = URI("https://download.invalid/$suffix.flac"),
            bytes = payload.size.toLong(),
            quality = AudioQuality.HiRes,
            durationMs = track.duration,
            fileId = fileId,
            sourcePlatform = MusicProvider.QQ,
            matchedTrackId = track.id,
        )
        val export = File(context.cacheDir, "download-export-$suffix.bin")
        var key: String? = null
        try {
            val declared = audio(AudioVerification.Declared)
            val spec = cache.remember(
                DataSpec(Uri.parse(declared.url.toASCIIString())), scope, track.id, declared,
                identity(declared, integrityVerified = false),
            )
            key = requireNotNull(spec.key)
            buffer(cache, spec)
            assertTrue("The buffered bytes are still unconfirmed", cache.isProvisional(key!!))
            assertNull(
                "An unconfirmed resource must never satisfy a download",
                cache.findReusableForDownload(scope, track.id, authorized, MusicProvider.QQ, downloadIdentity),
            )
            assertFalse("An unconfirmed resource must never be exported", cache.exportToFile(key!!, export))

            val confirmed = audio(audioVerification(inspected = true, declared = AudioQuality.HiRes, actual = AudioQuality.HiRes))
                .copy(
                    specification = AudioSpecification("audio/flac", 96_000, 24, 2),
                    durationMs = track.duration,
                    durationEvidence = AudioHeader.DurationEvidence.Actual,
                )
            assertTrue(cache.certify(
                key!!, scope, track.id, confirmed,
                identity(confirmed, integrityVerified = true, durationMs = track.duration,
                    durationEvidence = AudioHeader.DurationEvidence.Actual),
            ))
            val reusable = cache.findReusableForDownload(scope, track.id, authorized, MusicProvider.QQ, downloadIdentity)
            assertNotNull("A confirmed resource becomes a download source", reusable)
            assertEquals(key, reusable!!.first)
            assertTrue(cache.exportToFile(key!!, export))
            assertArrayEquals("A download must receive exactly the buffered bytes", payload, export.readBytes())
        } finally {
            key?.let(cache::discard)
            export.delete()
        }
    }

    /** Buffers the whole payload under [spec] exactly as the prefetcher would. */
    private fun buffer(cache: StreamingAudioCache, spec: DataSpec) {
        CacheWriter(
            cache.createPrefetchDataSource(BytesDataSourceFactory(payload)),
            spec,
            ByteArray(4 * 1024),
            null,
        ).cache()
    }

    private class BytesDataSourceFactory(
        private val bytes: ByteArray,
        private val onOpen: (DataSpec) -> Unit = {},
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = object : DataSource {
            private var opened: DataSpec? = null
            private var position = 0

            override fun addTransferListener(transferListener: TransferListener) = Unit

            override fun open(dataSpec: DataSpec): Long {
                if (dataSpec.position > bytes.size) throw IOException("fixture range starts beyond its payload")
                opened = dataSpec
                position = dataSpec.position.toInt()
                onOpen(dataSpec)
                return (bytes.size - position).toLong()
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (opened == null) throw IOException("fixture data source is not open")
                if (position >= bytes.size) return -1
                val count = minOf(length, bytes.size - position)
                bytes.copyInto(buffer, offset, position, position + count)
                position += count
                return count
            }

            override fun getUri(): Uri? = opened?.uri

            override fun getResponseHeaders(): Map<String, List<String>> = emptyMap()

            override fun close() {
                opened = null
            }
        }
    }
}
