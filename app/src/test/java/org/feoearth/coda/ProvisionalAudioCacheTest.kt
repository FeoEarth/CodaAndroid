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
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

/**
 * Cross-module behaviour of the temporary buffer that lets a declared resource be read ahead of
 * playback: it must be usable by the player, invisible to every certified reader, upgraded in
 * place once the media is confirmed, and dropped precisely when its source loses trust.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(UnstableApi::class)
class ProvisionalAudioCacheTest {
    private val payload = ByteArray(8_192) { ((it * 29 + 7) and 0xff).toByte() }

    @Before fun resetCacheBefore() {
        StreamingAudioCache.resetForTests()
        AudioClaimTrust.reset()
    }

    @After fun resetCacheAfter() {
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

    private inner class Fixture(
        val context: Context, val cache: StreamingAudioCache, val suffix: String,
        val sourceId: String = "provisional-source-$suffix",
        val sourceRevision: String = "provisional-revision-$suffix",
        val token: String = "flac24bit",
    ) {
        val track = Track("qq:provisional-$suffix", "Provisional fixture", "Artist", duration = 2_000L)
        val resourceIdentity = "provisional-resource-$suffix"
        val scope = requireNotNull(customAudioCacheScope(sourceId, sourceRevision, MusicProvider.QQ))

        fun audio(verification: AudioVerification, declared: AudioQuality? = AudioQuality.HiRes) = OfficialAudio(
            url = URI("https://provisional.invalid/$suffix.flac"),
            quality = AudioQuality.HiRes,
            bytes = payload.size.toLong(),
            verification = verification,
            declaredQuality = declared,
            fileId = "provisional-file-$suffix",
            sourceId = sourceId,
            sourcePlatform = "tx",
            matchedTrackId = track.id,
            sourceRevision = sourceRevision,
            requestedQuality = AudioQuality.HiRes,
            requestedToken = token,
            resourceIdentity = resourceIdentity,
        )

        fun identity(
            audio: OfficialAudio,
            integrityVerified: Boolean,
            durationMs: Long? = null,
            durationEvidence: AudioHeader.DurationEvidence = AudioHeader.DurationEvidence.Unknown,
        ) = PlaybackCacheIdentity(
            sourceId = sourceId,
            platform = MusicProvider.QQ,
            matchedTrackId = track.id,
            sourceRevision = sourceRevision,
            accountRevision = PlaybackAccount(null, "").cacheFingerprint(),
            requestedQuality = AudioQuality.HiRes,
            requestedHighest = false,
            verifiedQuality = audio.quality,
            durationMs = durationMs,
            targetDurationMs = track.duration,
            durationEvidence = durationEvidence,
            integrityVerified = integrityVerified,
            preview = false,
            requestedToken = token,
            resourceIdentity = resourceIdentity,
        )

        fun confirmed(audio: OfficialAudio, actual: AudioQuality = AudioQuality.HiRes) = audio.copy(
            quality = actual,
            verification = audioVerification(true, audio.declaredQuality, actual),
            specification = AudioSpecification("audio/flac", 96_000, 24, 2),
            durationMs = track.duration,
            durationEvidence = AudioHeader.DurationEvidence.Actual,
        )

        fun read(expectedIdentity: PlaybackCacheIdentity, quality: AudioQuality = AudioQuality.HiRes) = cache.readComplete(
            request = DataSpec(Uri.parse("https://cache.local/${track.id}")),
            scope = scope,
            id = track.id,
            quality = quality,
            highest = false,
            provider = MusicProvider.QQ,
            expectedIdentity = expectedIdentity,
        )

        /** Buffers the whole payload under [spec] exactly as the prefetcher would. */
        fun buffer(spec: DataSpec) {
            CacheWriter(
                cache.createPrefetchDataSource(BytesDataSourceFactory(payload)),
                spec,
                ByteArray(4 * 1024),
                null,
            ).cache()
        }
    }

    @Test
    fun declaredPrefetchBuffersAheadOfPlaybackWithoutBecomingAVerifiedResource() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val cache = enabledCache(context)
        val fixture = Fixture(context, cache, UUID.randomUUID().toString())
        val source = CustomAudioSource(
            id = fixture.sourceId, name = "Declared prefetch fixture", importedFrom = null, enabled = true,
            capabilities = mapOf("tx" to listOf(fixture.token)),
        )
        val preference = PlaybackPreference(AudioQuality.HiRes, highest = false, sourceMode = PlaybackSourceMode.ThirdParty)
        // Skipping the up-front probe is earned by real media: this source already proved its claim.
        repeat(3) { index ->
            AudioClaimTrust.observe(
                fixture.sourceId, AudioQuality.HiRes, AudioQuality.HiRes, fixture.sourceRevision, "tx",
                evidence = "recording-$index",
            )
        }
        val requestPreferences = context.getSharedPreferences("declared-prefetch-${fixture.suffix}", Context.MODE_PRIVATE)
            .apply { edit().putBoolean("alternate-streams", true).commit() }
        val routing = fixtureRouting(
            platformOrder = { listOf(MusicProvider.QQ) },
            usable = { true },
            customSources = { listOf(source) },
        ) { origin, requested, _ ->
            ResolvedPlayback(
                origin = origin.copy(
                    customProvider = MusicProvider.QQ,
                    matchedTrackId = fixture.track.id,
                    requestedQuality = requested.quality,
                    requestedToken = fixture.token,
                    resourceIdentity = fixture.resourceIdentity,
                ),
                audio = fixture.audio(AudioVerification.Declared),
                preference = requested,
            )
        }
        val opened = CompletableDeferred<DataSpec>()
        val closed = CompletableDeferred<Unit>()
        val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefetcher = QueuePrefetcher(
            context = context,
            scope = workerScope,
            preferences = requestPreferences,
            audioCache = cache,
            qishuiAudio = QishuiAudioCache(context.cacheDir),
            upstreamFactory = BytesDataSourceFactory(payload, onOpen = { opened.complete(it) }, onClose = { closed.complete(Unit) }),
            routing = routing,
            prefetchAllowedOverride = { true },
            offlineDownloadOverride = { _, _ -> false },
        )
        val export = File(context.cacheDir, "declared-export-${fixture.suffix}.bin")
        var key: String? = null
        try {
            prefetcher.update(
                QueuePrefetchRequest(currentTrackId = "current-${fixture.suffix}", upcoming = listOf(fixture.track), preference = preference),
            )
            val openedSpec = withTimeout(25_000) { opened.await() }
            withTimeout(25_000) {
                closed.await()
                // TeeDataSource closes the upstream before closing (and committing) the cache sink.
                // Wait for this fixture's prefetch worker before inspecting the final span.
                requireNotNull(workerScope.coroutineContext[Job]).children.toList().joinAll()
            }
            key = requireNotNull(openedSpec.key) { "A declared resource must still be buffered under its own key" }
            // Closing the upstream does not imply that the cache sink committed its final span.
            withTimeout(25_000) { workerScope.coroutineContext[Job]!!.children.toList().forEach { it.join() } }
            assertFalse("The completed prefetch must release its pin", cache.isPinned(key!!))
            assertTrue("The declared resource must be buffered ahead of playback", cache.isCompletelyCached(key!!))

            val declaredIdentity = fixture.identity(fixture.audio(AudioVerification.Declared), integrityVerified = false)
            assertTrue("Buffered bytes are provisional until the media is confirmed", cache.isProvisional(key))
            assertNull("A provisional entry must never satisfy a certified read", fixture.read(declaredIdentity))
            assertFalse("A provisional entry must never become a download source", cache.exportToFile(key!!, export))

            val confirmed = fixture.confirmed(fixture.audio(AudioVerification.Declared))
            val certifiedIdentity = fixture.identity(
                confirmed, integrityVerified = true, durationMs = fixture.track.duration,
                durationEvidence = AudioHeader.DurationEvidence.Actual,
            )
            assertTrue("Playback evidence must upgrade the buffered entry in place", cache.certify(
                key!!, fixture.scope, fixture.track.id, confirmed, certifiedIdentity,
            ))
            assertFalse("An upgraded entry is a certified resource again", cache.isProvisional(key))
            assertTrue("Certification must reuse the bytes already buffered", cache.isCompletelyCached(key!!))
            requireNotNull(cache.analysisBytes(key!!)).use { bytes ->
                val data = ByteArray(payload.size)
                var offset = 0
                while (offset < data.size) {
                    val read = bytes.readAt(offset.toLong(), data, offset, data.size - offset)
                    assertTrue(read > 0)
                    offset += read
                }
                assertArrayEquals(payload, data)
            }

            val hit = fixture.read(certifiedIdentity)
            assertNotNull("A certified entry must satisfy the same request", hit)
            assertEquals(key, hit!!.first)
            assertEquals(AudioQuality.HiRes, hit.second.quality)
            assertEquals(fixture.resourceIdentity, hit.second.resourceIdentity)
            assertTrue(cache.exportToFile(key!!, export))
            assertArrayEquals(payload, export.readBytes())

            // A second certification of an already certified entry changes nothing.
            assertFalse(cache.certify(key!!, fixture.scope, fixture.track.id, confirmed, certifiedIdentity))
        } finally {
            prefetcher.cancel()
            workerScope.coroutineContext[Job]?.cancelAndJoin()
            key?.let(cache::discard)
            export.delete()
        }
    }

    @Test
    fun aSourceWithoutAFileIdOnlyBuffersTheRequestThatProducedTheBytes() {
        val context = RuntimeEnvironment.getApplication()
        val cache = enabledCache(context)
        val fixture = Fixture(context, cache, UUID.randomUUID().toString())
        // A Bodian-style resource: no file id at all, and an address the source re-signs.
        val declared = fixture.audio(AudioVerification.Declared).copy(fileId = null, tierCode = "bodian/2000")
        val keys = mutableListOf<String>()
        try {
            val spec = cache.remember(
                DataSpec(Uri.parse(declared.url.toASCIIString())), fixture.scope, fixture.track.id, declared,
                fixture.identity(declared, integrityVerified = false),
            )
            val key = requireNotNull(spec.key) {
                "A source that exposes no file id must still be able to buffer ahead of playback"
            }
            keys += key
            fixture.buffer(spec)
            assertTrue("The whole payload must be buffered under the isolated request", cache.isCompletelyCached(key))
            assertTrue("Buffered bytes stay provisional until the media is confirmed", cache.isProvisional(key))

            // Nothing proves a re-signed address serves the same bytes, so it must not reuse them.
            val resigned = declared.copy(
                url = URI("https://provisional.invalid/${fixture.suffix}.flac?signature=second"),
                resourceIdentity = "resigned-${fixture.suffix}",
            )
            val resignedSpec = cache.remember(
                DataSpec(Uri.parse(resigned.url.toASCIIString())), fixture.scope, fixture.track.id, resigned,
                fixture.identity(resigned, integrityVerified = false).copy(resourceIdentity = resigned.resourceIdentity),
            )
            val resignedKey = requireNotNull(resignedSpec.key)
            keys += resignedKey
            assertNotEquals("A re-signed address must never reuse bytes nobody can prove are the same", key, resignedKey)

            // A digest of the address is not a content identity either, so it stays isolated.
            val digestOnly = declared.copy(fileId = customPlaybackResourceId(declared.url))
            val digestSpec = cache.remember(
                DataSpec(Uri.parse(digestOnly.url.toASCIIString())), fixture.scope, fixture.track.id, digestOnly,
                fixture.identity(digestOnly, integrityVerified = false),
            )
            assertEquals("An address digest must never become a content identity", key, digestSpec.key)

            // Another variant of the same song is another request and must never share those bytes.
            val otherVariant = declared.copy(tierCode = "bodian/320")
            val otherSpec = cache.remember(
                DataSpec(Uri.parse(otherVariant.url.toASCIIString())), fixture.scope, fixture.track.id, otherVariant,
                fixture.identity(otherVariant, integrityVerified = false),
            )
            keys += requireNotNull(otherSpec.key)
            assertNotEquals("A different variant must never share a buffer key", key, otherSpec.key)

            // Playback confirms another request; these bytes were never fetched for it.
            assertFalse("Only the request that produced the bytes may certify them", cache.certify(
                key, fixture.scope, fixture.track.id, fixture.confirmed(resigned),
                fixture.identity(
                    fixture.confirmed(resigned), integrityVerified = true, durationMs = fixture.track.duration,
                    durationEvidence = AudioHeader.DurationEvidence.Actual,
                ).copy(resourceIdentity = resigned.resourceIdentity),
            ))
            assertTrue("The entry stays provisional until its own request confirms it", cache.isProvisional(key))

            // Playback confirms the very request that produced the bytes, so they are certified.
            val confirmed = fixture.confirmed(declared)
            val certifiedIdentity = fixture.identity(
                confirmed, integrityVerified = true, durationMs = fixture.track.duration,
                durationEvidence = AudioHeader.DurationEvidence.Actual,
            )
            assertTrue("The buffered bytes must be certified in place", cache.certify(
                key, fixture.scope, fixture.track.id, confirmed, certifiedIdentity,
            ))
            assertFalse(cache.isProvisional(key))
            assertTrue(cache.isCompletelyCached(key))
            val hit = fixture.read(certifiedIdentity)
            assertNotNull("A certified entry must satisfy the same request", hit)
            assertEquals(key, hit!!.first)
        } finally {
            keys.forEach(cache::discard)
        }
    }

    @Test
    fun anotherAssetNeverCertifiesTheBytesThatWereBuffered() {
        val context = RuntimeEnvironment.getApplication()
        val cache = enabledCache(context)
        val fixture = Fixture(context, cache, UUID.randomUUID().toString())
        val declared = fixture.audio(AudioVerification.Declared).copy(fileId = null, tierCode = "bodian/2000")
        var key: String? = null
        try {
            val spec = cache.remember(
                DataSpec(Uri.parse(declared.url.toASCIIString())), fixture.scope, fixture.track.id, declared,
                fixture.identity(declared, integrityVerified = false),
            )
            key = requireNotNull(spec.key)
            fixture.buffer(spec)

            val foreign = fixture.confirmed(declared.copy(tierCode = "bodian/320"))
            val foreignIdentity = fixture.identity(
                foreign, integrityVerified = true, durationMs = fixture.track.duration,
                durationEvidence = AudioHeader.DurationEvidence.Actual,
            )
            assertFalse("Only the asset that was buffered may be certified", cache.certify(
                key, fixture.scope, fixture.track.id, foreign, foreignIdentity,
            ))
            assertTrue("The entry stays provisional and is pruned on its own", cache.isProvisional(key))
        } finally {
            key?.let(cache::discard)
        }
    }

    @Test
    fun aDisprovedSourceLosesOnlyItsUnconfirmedBytes() {
        val context = RuntimeEnvironment.getApplication()
        val cache = enabledCache(context)
        val suffix = UUID.randomUUID().toString()
        val sharedSourceId = "disproved-source-$suffix"
        val sharedRevision = "disproved-revision-$suffix"
        val unconfirmed = Fixture(context, cache, "$suffix-a", sourceId = sharedSourceId, sourceRevision = sharedRevision)
        val certified = Fixture(context, cache, "$suffix-b", sourceId = sharedSourceId, sourceRevision = sharedRevision)
        val otherSource = Fixture(context, cache, "$suffix-c", sourceId = "other-source-$suffix")
        val keys = mutableListOf<String>()
        try {
            val declared = unconfirmed.audio(AudioVerification.Declared)
            val provisionalSpec = cache.remember(
                DataSpec(Uri.parse(declared.url.toASCIIString())), unconfirmed.scope, unconfirmed.track.id,
                declared, unconfirmed.identity(declared, integrityVerified = false),
            )
            val provisionalKey = requireNotNull(provisionalSpec.key)
            keys += provisionalKey
            unconfirmed.buffer(provisionalSpec)

            val confirmedAudio = certified.confirmed(certified.audio(AudioVerification.Declared))
            val certifiedIdentity = certified.identity(
                confirmedAudio, integrityVerified = true, durationMs = certified.track.duration,
                durationEvidence = AudioHeader.DurationEvidence.Actual,
            )
            val upgradedSpec = cache.remember(
                DataSpec(Uri.parse(confirmedAudio.url.toASCIIString())), certified.scope, certified.track.id,
                certified.audio(AudioVerification.Declared), certified.identity(certified.audio(AudioVerification.Declared), integrityVerified = false),
            )
            val upgradedKey = requireNotNull(upgradedSpec.key)
            keys += upgradedKey
            certified.buffer(upgradedSpec)
            assertTrue(cache.certify(upgradedKey, certified.scope, certified.track.id, confirmedAudio, certifiedIdentity))

            val foreign = otherSource.audio(AudioVerification.Declared)
            val foreignSpec = cache.remember(
                DataSpec(Uri.parse(foreign.url.toASCIIString())), otherSource.scope, otherSource.track.id,
                foreign, otherSource.identity(foreign, integrityVerified = false),
            )
            val foreignKey = requireNotNull(foreignSpec.key)
            keys += foreignKey
            otherSource.buffer(foreignSpec)

            // Both fixtures share one source identity; only the unconfirmed entry may be dropped.
            val removed = cache.discardProvisional(
                unconfirmed.sourceId, MusicProvider.QQ.name, unconfirmed.sourceRevision, AudioQuality.HiRes,
            )
            assertEquals("Only the unconfirmed entry of the disproved source may be dropped", 1, removed)
            assertFalse(cache.isProvisional(provisionalKey))
            assertNull(unconfirmed.read(unconfirmed.identity(declared, integrityVerified = false)))
            assertNotNull("A certified entry must survive a trust downgrade", certified.read(certifiedIdentity))
            assertTrue("Another source keeps its own buffered bytes", cache.isProvisional(foreignKey))
            assertEquals(
                "A different declared tier is a different record",
                0,
                cache.discardProvisional(unconfirmed.sourceId, MusicProvider.QQ.name, unconfirmed.sourceRevision, AudioQuality.Lossless),
            )
        } finally {
            keys.forEach(cache::discard)
        }
    }

    @Test
    fun anInspectedMismatchIsCachedAsTheRealTierItServes() {
        val context = RuntimeEnvironment.getApplication()
        val cache = enabledCache(context)
        val fixture = Fixture(context, cache, UUID.randomUUID().toString())
        // The source claimed HiRes; the media was inspected and really serves Standard.
        val mismatched = fixture.audio(audioVerification(true, AudioQuality.HiRes, AudioQuality.Standard))
            .copy(quality = AudioQuality.Standard)
        assertTrue(mismatched.verified)
        assertFalse(mismatched.claimAccurate)
        val identity = fixture.identity(
            mismatched, integrityVerified = true, durationMs = fixture.track.duration,
            durationEvidence = AudioHeader.DurationEvidence.Actual,
        )
        var key: String? = null
        try {
            val spec = cache.remember(
                DataSpec(Uri.parse(mismatched.url.toASCIIString())), fixture.scope, fixture.track.id, mismatched, identity,
            )
            key = requireNotNull(spec.key)
            assertFalse("An inspected resource is never provisional", cache.isProvisional(key))
            fixture.buffer(spec)
            val hit = fixture.read(identity, quality = AudioQuality.Standard)
            assertNotNull("A mismatch resource is a complete, verified resource", hit)
            assertEquals("It must participate under the tier it really serves", AudioQuality.Standard, hit!!.second.quality)
            assertNull(
                "It must never satisfy the tier its source claimed",
                fixture.read(identity, quality = AudioQuality.HiRes),
            )
        } finally {
            key?.let(cache::discard)
        }
    }

    @Test
    fun anUntrustedResourceIsNeverBuffered() {
        val context = RuntimeEnvironment.getApplication()
        val cache = enabledCache(context)
        val fixture = Fixture(context, cache, UUID.randomUUID().toString())
        val unknown = fixture.audio(AudioVerification.Unknown, declared = null)
        assertFalse(unknown.trustedForPlayback)
        val spec = cache.remember(
            DataSpec(Uri.parse(unknown.url.toASCIIString())), fixture.scope, fixture.track.id,
            unknown, fixture.identity(unknown, integrityVerified = false),
        )
        assertNull("An untrusted resource must not receive a cache key", spec.key)
        val preview = fixture.audio(AudioVerification.Declared).copy(preview = true)
        val previewSpec = cache.remember(
            DataSpec(Uri.parse(preview.url.toASCIIString())), fixture.scope, fixture.track.id,
            preview, fixture.identity(preview, integrityVerified = false),
        )
        assertNull("A preview must never be buffered", previewSpec.key)
    }

    @Test
    fun unconfirmedEntriesExpireOnTheirOwn() {
        val context = RuntimeEnvironment.getApplication()
        val cache = enabledCache(context)
        val fixture = Fixture(context, cache, UUID.randomUUID().toString())
        val declared = fixture.audio(AudioVerification.Declared)
        var key: String? = null
        try {
            val spec = cache.remember(
                DataSpec(Uri.parse(declared.url.toASCIIString())), fixture.scope, fixture.track.id,
                declared, fixture.identity(declared, integrityVerified = false),
            )
            key = requireNotNull(spec.key)
            fixture.buffer(spec)
            assertEquals("A fresh provisional entry is kept", 0, cache.pruneProvisional())
            assertTrue(cache.isProvisional(key!!))
            assertEquals(1, cache.pruneProvisional(now = System.currentTimeMillis() + 31 * 60_000L))
            assertFalse(cache.isProvisional(key!!))
            assertNull(fixture.read(fixture.identity(declared, integrityVerified = false)))
        } finally {
            key?.let(cache::discard)
        }
    }

    private class BytesDataSourceFactory(
        private val bytes: ByteArray,
        private val onOpen: (DataSpec) -> Unit = {},
        private val onClose: () -> Unit = {},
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
                if (opened != null) onClose()
                opened = null
            }
        }
    }
}
