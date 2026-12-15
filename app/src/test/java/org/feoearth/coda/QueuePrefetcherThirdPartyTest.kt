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
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(UnstableApi::class)
class QueuePrefetcherThirdPartyTest {
    private companion object {
        // PlaybackRouting's real source race allows 18 seconds; leave headroom for suite contention and cache startup.
        const val UPSTREAM_WAIT_TIMEOUT_MS = 25_000L
    }

    @After
    fun resetAudioCacheAfterTest() {
        StreamingAudioCache.resetForTests()
    }

    @Before
    fun resetAudioCacheBeforeTest() {
        StreamingAudioCache.resetForTests()
    }

    @Test
    fun updateRoutesAndCachesThirdPartyStreamsInThirdPartyAndAutomaticModes() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val settings = Library(context).preferences
        settings.edit()
            .putBoolean("enable-audio-cache", true)
            .putBoolean("automatic-audio-cache", false)
            .putInt("audio-cache-megabytes", 100)
            .commit()
        val audioCache = StreamingAudioCache.obtain(context)
        assertTrue(audioCache.isEnabled())
        assertEquals(100_000_000L, audioCache.effectiveBudgetBytes())
        val payload = ByteArray(8_192) { ((it * 29 + 7) and 0xff).toByte() }

        for (mode in listOf(PlaybackSourceMode.ThirdParty, PlaybackSourceMode.Automatic)) {
            val suffix = "${mode.wire}-${UUID.randomUUID()}"
            val scheme = if (mode == PlaybackSourceMode.ThirdParty) "http" else "https"
            val sourceId = "prefetch-source-$suffix"
            val sourceRevision = "revision-$suffix"
            val resourceIdentity = "fixture-resource-$suffix"
            val token = "flac24bit"
            val track = Track("qq:prefetch-$suffix", "Prefetch fixture", "Test artist", duration = 2_000L)
            val source = CustomAudioSource(
                id = sourceId,
                name = "Prefetch fixture source",
                importedFrom = null,
                enabled = true,
                capabilities = mapOf("tx" to listOf(token)),
            )
            val preference = PlaybackPreference(AudioQuality.HiRes, highest = false, sourceMode = mode)
            val requestPreferences = context.getSharedPreferences("prefetch-$suffix", Context.MODE_PRIVATE)
            // A disabled official platform must not gate an independently enabled custom source.
            requestPreferences.edit()
                .putStringSet(
                    "music-disabled-platforms-v1",
                    if (mode == PlaybackSourceMode.Automatic) setOf(MusicProvider.QQ.name) else emptySet(),
                )
                .putBoolean("alternate-streams", true)
                .commit()

            val resolvedModes = CopyOnWriteArrayList<PlaybackSourceMode>()
            val resolvedOrigins = CopyOnWriteArrayList<PlaybackOrigin>()
            val routing = fixtureRouting(
                platformOrder = { listOf(MusicProvider.QQ) },
                usable = { it !in readPlatformDirectory(requestPreferences).disabled },
                customSources = { listOf(source) },
            ) { origin, requested, _ ->
                resolvedModes += requested.sourceMode
                resolvedOrigins += origin
                val audio = OfficialAudio(
                    url = URI("$scheme://prefetch.invalid/$suffix.flac"),
                    quality = AudioQuality.HiRes,
                    bytes = payload.size.toLong(),
                    verification = AudioVerification.Verified,
                    fileId = "fixture-file-$suffix",
                    specification = AudioSpecification("audio/flac", 96_000, 24, 2),
                    durationMs = track.duration,
                    durationEvidence = AudioHeader.DurationEvidence.Actual,
                    sourceId = sourceId,
                    sourcePlatform = "tx",
                    matchedTrackId = track.id,
                    sourceRevision = sourceRevision,
                    requestedQuality = requested.quality,
                    requestedToken = token,
                    resourceIdentity = resourceIdentity,
                )
                ResolvedPlayback(
                    origin = origin.copy(
                        customProvider = MusicProvider.QQ,
                        matchedTrackId = track.id,
                        requestedQuality = requested.quality,
                        requestedToken = token,
                        verifiedQuality = AudioQuality.HiRes,
                        resourceIdentity = resourceIdentity,
                    ),
                    audio = audio,
                    preference = requested,
                )
            }

            val opened = CompletableDeferred<DataSpec>()
            val closed = CompletableDeferred<Unit>()
            val upstream = FixtureBytesDataSourceFactory(
                bytes = payload,
                onOpen = { opened.complete(it) },
                onClose = { closed.complete(Unit) },
            )
            val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val prefetcher = QueuePrefetcher(
                context = context,
                scope = workerScope,
                preferences = requestPreferences,
                audioCache = audioCache,
                qishuiAudio = QishuiAudioCache(context.cacheDir),
                upstreamFactory = upstream,
                routing = routing,
                prefetchAllowedOverride = { true },
                offlineDownloadOverride = { _, _ -> false },
            )
            var cachedKey: String? = null
            val export = File(context.cacheDir, "prefetch-export-$suffix.bin")
            try {
                prefetcher.update(
                    QueuePrefetchRequest(
                        currentTrackId = "current-$suffix",
                        upcoming = listOf(track),
                        preference = preference,
                    ),
                )

                val openedSpec = withTimeoutOrNull(UPSTREAM_WAIT_TIMEOUT_MS) { opened.await() }
                    ?: throw AssertionError(
                        "QueuePrefetcher did not open upstream for $mode; " +
                            "resolvedModes=${resolvedModes.toList()}, " +
                            "originScriptIds=${resolvedOrigins.map(PlaybackOrigin::scriptId)}",
                    )
                withTimeout(UPSTREAM_WAIT_TIMEOUT_MS) { closed.await() }
                assertEquals("$scheme://prefetch.invalid/$suffix.flac", openedSpec.uri.toString())
                val identity = requireNotNull(decodePlaybackDataSourceContext(
                    openedSpec.httpRequestHeaders[PLAYBACK_DATA_SOURCE_CONTEXT_HEADER],
                ))
                assertEquals(sourceRevision, identity.resourceId)
                assertEquals(sourceId, identity.requestScope?.sourceId)
                assertEquals(SourceResumeKind.Probe, identity.requestScope?.kind)
                assertEquals(listOf(mode), resolvedModes.toList())
                assertEquals(1, resolvedOrigins.size)
                assertEquals(sourceId, resolvedOrigins.single().scriptId)
                assertEquals(LxRequestPriority.Probe, resolvedOrigins.single().requestPriority)

                val customScope = requireNotNull(customAudioCacheScope(sourceId, sourceRevision, MusicProvider.QQ))
                val expectedIdentity = PlaybackCacheIdentity(
                    sourceId = sourceId,
                    platform = MusicProvider.QQ,
                    matchedTrackId = track.id,
                    sourceRevision = sourceRevision,
                    accountRevision = PlaybackAccount(null, "").cacheFingerprint(),
                    requestedQuality = preference.quality,
                    requestedHighest = preference.highest,
                    verifiedQuality = AudioQuality.HiRes,
                    durationMs = track.duration,
                    targetDurationMs = track.duration,
                    durationEvidence = AudioHeader.DurationEvidence.Actual,
                    integrityVerified = true,
                    preview = false,
                    requestedToken = token,
                    resourceIdentity = resourceIdentity,
                )
                var cached: Pair<String, OfficialAudio>? = null
                withTimeout(5_000) {
                    while (cached == null) {
                        cached = audioCache.readComplete(
                            request = DataSpec(Uri.parse("https://cache.local/${track.id}")),
                            scope = customScope,
                            id = track.id,
                            quality = preference.quality,
                            highest = preference.highest,
                            offline = false,
                            provider = MusicProvider.QQ,
                            expectedIdentity = expectedIdentity,
                        )
                        if (cached == null) delay(10)
                    }
                }
                val cachedEntry = requireNotNull(cached)
                cachedKey = cachedEntry.first
                assertTrue(audioCache.isCompletelyCached(cachedEntry.first))
                assertEquals(payload.size.toLong(), cachedEntry.second.bytes)
                assertEquals(sourceId, cachedEntry.second.sourceId)
                assertEquals(sourceRevision, cachedEntry.second.sourceRevision)
                assertEquals(track.id, cachedEntry.second.matchedTrackId)
                assertEquals(token, cachedEntry.second.requestedToken)
                assertEquals(resourceIdentity, cachedEntry.second.resourceIdentity)
                assertTrue(audioCache.exportToFile(cachedEntry.first, export))
                assertArrayEquals(payload, export.readBytes())
            } finally {
                prefetcher.cancel()
                workerScope.coroutineContext[Job]?.cancelAndJoin()
                cachedKey?.let(audioCache::discard)
                export.delete()
            }
        }
    }

    @Test
    fun partialCacheEntrySurvivesReadUntilWriterCompletes() {
        val context = RuntimeEnvironment.getApplication()
        val settings = Library(context).preferences
        settings.edit()
            .putBoolean("enable-audio-cache", true)
            .putBoolean("automatic-audio-cache", false)
            .putInt("audio-cache-megabytes", 100)
            .commit()
        val audioCache = StreamingAudioCache.obtain(context)
        val payload = ByteArray(1_024) { it.toByte() }
        val track = Track("qq:partial-cache-read", "Partial cache", "Test artist", duration = 2_000L)
        val sourceId = "partial-cache-source"
        val sourceRevision = "partial-cache-revision"
        val scope = requireNotNull(customAudioCacheScope(sourceId, sourceRevision, MusicProvider.QQ))
        val audio = OfficialAudio(
            url = URI("https://prefetch.invalid/partial-cache.flac"),
            quality = AudioQuality.HiRes,
            bytes = payload.size.toLong(),
            verification = AudioVerification.Verified,
            fileId = "partial-cache-file",
            specification = AudioSpecification("audio/flac", 96_000, 24, 2),
            durationMs = track.duration,
            durationEvidence = AudioHeader.DurationEvidence.Actual,
            sourceId = sourceId,
            sourcePlatform = "tx",
            matchedTrackId = track.id,
            sourceRevision = sourceRevision,
            requestedQuality = AudioQuality.HiRes,
            requestedToken = "flac24bit",
            resourceIdentity = "partial-cache-resource",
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
            resourceIdentity = "partial-cache-resource",
        )
        val cachedSpec = audioCache.remember(
            DataSpec(Uri.parse(audio.url.toASCIIString())), scope, track.id, audio, identity,
        )
        val key = requireNotNull(cachedSpec.key)
        fun readComplete() = audioCache.readComplete(
            request = DataSpec(Uri.parse("https://cache.local/${track.id}")),
            scope = scope,
            id = track.id,
            quality = AudioQuality.HiRes,
            highest = false,
            provider = MusicProvider.QQ,
            expectedIdentity = identity,
        )
        try {
            // This read races a real prefetch: metadata exists, but CacheWriter has not finished.
            assertTrue(readComplete() == null)
            CacheWriter(
                audioCache.createPrefetchDataSource(FixtureBytesDataSourceFactory(payload, onOpen = {}, onClose = {})),
                cachedSpec,
                ByteArray(128),
                null,
            ).cache()

            val completed = requireNotNull(readComplete())
            assertEquals(key, completed.first)
            assertEquals(payload.size.toLong(), completed.second.bytes)
            assertTrue(audioCache.isCompletelyCached(key))
        } finally {
            audioCache.discard(key)
        }
    }

    @Test
    fun oldOperationCannotCancelReplacementWriter() {
        val context = RuntimeEnvironment.getApplication()
        val settings = Library(context).preferences
        settings.edit()
            .putBoolean("enable-audio-cache", true)
            .putBoolean("automatic-audio-cache", false)
            .putInt("audio-cache-megabytes", 100)
            .commit()
        val audioCache = StreamingAudioCache.obtain(context)
        val payload = ByteArray(512) { it.toByte() }
        val factory = FixtureBytesDataSourceFactory(payload, onOpen = {}, onClose = {})
        val suffix = UUID.randomUUID()
        val oldKey = "operation-old-$suffix"
        val replacementKey = "operation-replacement-$suffix"
        fun writer(key: String) = CacheWriter(
            audioCache.createPrefetchDataSource(factory),
            DataSpec.Builder().setUri(Uri.parse("https://cache.local/$key")).setKey(key).build(),
            ByteArray(128),
            null,
        )
        val oldJob = Job()
        val replacementJob = Job()
        val old = QueuePrefetchOperation(oldJob)
        val replacement = QueuePrefetchOperation(replacementJob)
        val oldWriter = writer(oldKey)
        val replacementWriter = writer(replacementKey)
        try {
            assertTrue(old.publish(oldWriter))
            assertTrue(replacement.publish(replacementWriter))
            old.cancel()

            assertTrue(oldJob.isCancelled)
            assertTrue(!replacementJob.isCancelled)
            assertTrue(runCatching { oldWriter.cache() }.exceptionOrNull() is IOException)
            replacementWriter.cache()
        } finally {
            old.cancel()
            replacement.cancel()
            audioCache.discard(oldKey)
            audioCache.discard(replacementKey)
        }
    }

    private class FixtureBytesDataSourceFactory(
        private val bytes: ByteArray,
        private val onOpen: (DataSpec) -> Unit,
        private val onClose: () -> Unit,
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
