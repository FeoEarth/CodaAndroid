// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.media.MediaFormat
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList
import java.io.File
import java.io.IOException
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(UnstableApi::class)
class LxSourceCandidateRacingTest {
    private var previousQuickJsLibrary: String? = null
    private var isolatedQuickJsLibrary: File? = null

    @Before
    fun installFlacDecoderFixture() {
        previousQuickJsLibrary = System.getProperty("coda.quickjs.library")
        val configuredLibrary = requireNotNull(previousQuickJsLibrary) { "QuickJS host library is not configured" }
        isolatedQuickJsLibrary = File.createTempFile("coda-lx-candidates-quickjs-", ".so").also { copy ->
            File(configuredLibrary).copyTo(copy, overwrite = true)
            System.setProperty("coda.quickjs.library", copy.absolutePath)
            LxSource.obtain(org.robolectric.RuntimeEnvironment.getApplication(), testLxPool())
        }
        ShadowMediaCodecList.reset()
        MediaCodecUtil.clearDecoderInfoCache()
        val capabilities = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(MediaFormat.createAudioFormat("audio/flac", 96_000, 2))
            .build()
        ShadowMediaCodecList.addCodec(
            MediaCodecInfoBuilder.newBuilder()
                .setName("OMX.google.flac.decoder")
                .setIsEncoder(false)
                .setCapabilities(capabilities)
                .build(),
        )
        MediaCodecUtil.clearDecoderInfoCache()
    }

    @After
    fun clearFlacDecoderFixture() {
        ShadowMediaCodecList.reset()
        MediaCodecUtil.clearDecoderInfoCache()
        previousQuickJsLibrary?.let { System.setProperty("coda.quickjs.library", it) }
            ?: System.clearProperty("coda.quickjs.library")
        isolatedQuickJsLibrary?.delete()
        isolatedQuickJsLibrary = null
    }

    @Test
    fun importRecoveryCapturesExceptionsButPropagatesAssertionErrors() {
        assertNull(captureImportExceptionOrNull<String> { throw IOException("invalid JSON") })
        val rows = listOf<() -> String>(
            { throw IOException("invalid export row") },
            { "valid source" },
        )
        assertEquals(1, rows.count { captureImportExceptionOrNull(it) != null })
        val fatal = assertThrows(AssertionError::class.java) {
            captureImportExceptionOrNull<String> { throw AssertionError("fatal import error") }
        }
        assertEquals("fatal import error", fatal.message)
    }

    @Test
    fun openSessionFailureReporterPreservesExceptionsAndRethrowsErrors() {
        val recoverable = IOException("recoverable load failure")
        var reported: Exception? = null
        val thrownRecoverable = assertThrows(IOException::class.java) {
            reportOpenSessionFailureAndRethrow(recoverable) { reported = it }
        }
        assertSame(recoverable, thrownRecoverable)
        assertSame(recoverable, reported)

        val fatal = AssertionError("fatal load failure")
        val thrownFatal = assertThrows(AssertionError::class.java) {
            reportOpenSessionFailureAndRethrow(fatal) { reported = it }
        }
        assertSame(fatal, thrownFatal)
        assertTrue(reported is LxEngineFault)
        assertSame(fatal, reported?.cause)
    }

    @Test
    fun malformedJsonFallsBackToRawScriptImport() {
        val lx = LxSource.obtain(RuntimeEnvironment.getApplication())
        val sourceName = "Raw import ${UUID.randomUUID().toString().take(8)}"
        val script = """
            /*
            @name $sourceName
            @version 1
            */
            lx.send(lx.EVENT_NAMES.inited, { sources: {} })
        """.trimIndent()
        try {
            assertEquals(1, lx.importData(script))
            assertTrue(lx.sources.value.any { it.name == sourceName })
        } finally {
            lx.sources.value.filter { it.name == sourceName }.forEach { lx.remove(it.id) }
        }
    }

    @Test
    fun exportImportSkipsOversizedRowAndImportsValidSource() {
        val lx = LxSource.obtain(RuntimeEnvironment.getApplication())
        val sourceName = "Valid import ${UUID.randomUUID().toString().take(8)}"
        val tooLarge = "x".repeat(5 * 1024 * 1024 + 1)
        val validScript = """
            /*
            @name $sourceName
            @version 1
            */
        """.trimIndent()
        val data = JSONObject()
            .put("format", "coda.custom-sources")
            .put("version", 1)
            .put("sources", JSONArray()
                .put(JSONObject().put("name", "Oversized").put("script", tooLarge).put("isEnabled", false))
                .put(JSONObject().put("name", sourceName).put("script", validScript).put("isEnabled", false)))
            .toString()
        try {
            assertEquals(1, lx.importData(data))
            assertTrue(lx.sources.value.any { it.name == sourceName })
        } finally {
            lx.sources.value.filter { it.name == sourceName }.forEach { lx.remove(it.id) }
        }
    }

    @Test
    fun manualDiscoveryAndAutomaticPlaybackKeepVerifiedMediaAfterOneAddressIsDenied() {
        val context = RuntimeEnvironment.getApplication()
        val lx = LxSource.obtain(context)
        val sourceName = "Candidate ${UUID.randomUUID().toString().take(8)}"
        val script = """
            /*
            @name $sourceName
            @version 1
            */
            lx.on(lx.EVENT_NAMES.request, command => {
              if (command.source !== 'wy' || command.action !== 'musicUrl') throw new Error('unexpected request')
              return command.info.type === 'flac'
                ? '$DENIED_URL'
                : '$MEDIA_URL'
            })
            lx.send(lx.EVENT_NAMES.inited, { sources: { wy: {
              type: 'music', actions: ['musicUrl'], qualitys: ['flac', '128k']
            } } })
        """.trimIndent()
        assertEquals(1, lx.importData(script))
        val source = runBlocking {
            withTimeout(10_000) { lx.sources.first { rows -> rows.any { it.name == sourceName } } }
                .first { it.name == sourceName }
        }
        lx.grantOrigins(source.id, listOf(MEDIA_ORIGIN))
        runBlocking {
            withTimeout(10_000) {
                lx.sources.first { rows -> rows.any { it.id == source.id && it.capabilities["wy"] == listOf("flac", "128k") } }
            }
        }
        val authorizedRevision = requireNotNull(lx.sourceRevision(source.id))
        lx.denyOrigins(source.id, listOf(DENIED_ORIGIN))
        val revision = requireNotNull(lx.sourceRevision(source.id))
        assertNotEquals(authorizedRevision, revision)
        val audioBytes = requireNotNull(javaClass.getResourceAsStream(FIXTURE_RESOURCE)).use { it.readBytes() }
        val mediaClient = mediaClient(audioBytes)
        val track = Track(
            id = System.nanoTime().coerceAtLeast(1).toString(),
            title = "Candidate racing fixture",
            artist = "Coda",
            duration = 2_000,
        )

        try {
            val detected = PlaybackStreams.options(
                PlaybackOrigin(
                    track,
                    attempt = PlaybackAttempt.Custom,
                    scriptId = source.id,
                    customProvider = MusicProvider.Netease,
                    customPlatforms = listOf(MusicProvider.Netease),
                    requestPriority = LxRequestPriority.Probe,
                ),
                lx,
                QishuiAudioCache(context.cacheDir),
                PlaybackOutput.current,
                mediaHttpClient = mediaClient,
            )
            assertEquals("A denied single address must not discard the later verified quality",
                listOf(AudioQuality.HiRes), detected.map(DetectedQuality::quality))

            val manual = requireNotNull(lx.audioResource(
                id = source.id,
                track = track,
                quality = AudioQuality.Standard,
                exact = true,
                pinnedProvider = MusicProvider.Netease,
                allowedProviders = setOf(MusicProvider.Netease),
                allowActualQualityMismatch = true,
                resourceDiscovery = true,
                requestPriority = LxRequestPriority.Probe,
                mediaHttpClient = mediaClient,
                candidateTimeoutMs = 2_000,
            ))
            assertTrue(manual.verified)
            assertEquals(AudioQuality.HiRes, manual.quality)
            assertEquals("128k", manual.requestedToken)
            assertEquals(revision, lx.sourceRevision(source.id))

            val playbackStarted = System.nanoTime()
            val automatic = requireNotNull(lx.audioResource(
                id = source.id,
                track = track,
                quality = AudioQuality.Lossless,
                exact = false,
                pinnedProvider = MusicProvider.Netease,
                allowedProviders = setOf(MusicProvider.Netease),
                allowActualQualityMismatch = false,
                requestPriority = LxRequestPriority.Playback,
                requestContext = PlaybackRequestContext(
                    "candidate-resource-${UUID.randomUUID()}",
                    "candidate-slot-${UUID.randomUUID()}",
                    "candidate-request-${UUID.randomUUID()}",
                ),
                mediaHttpClient = mediaClient,
                candidateTimeoutMs = 2_000,
            ))
            val measuredMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - playbackStarted)
            assertTrue("Automatic selection must keep the complete verified media", automatic.verified)
            assertEquals(AudioQuality.HiRes, automatic.quality)
            assertEquals("128k", automatic.requestedToken)
            assertEquals(revision, lx.sourceRevision(source.id))
            assertTrue("Measured parse-to-verified time must be recorded", measuredMs > 0)
            assertNotNull(automatic.responseMs)
            assertTrue("The source's response metric must include actual work", automatic.responseMs!! > 0)
            lx.setEnabled(source.id, false)
            assertNotEquals("Disabling a source must invalidate its playback revision", revision,
                lx.sourceRevision(source.id))
        } finally {
            lx.remove(source.id)
        }
    }

    @Test
    fun spatialPlaybackScansEveryDeclaredTokenOnceAndOrdinaryPlaybackStillStagesItsTarget() {
        val context = RuntimeEnvironment.getApplication()
        val lx = LxSource.obtain(context)
        val sourceName = "Spatial tokens ${UUID.randomUUID().toString().take(8)}"
        val tokenOrder = listOf("flac24bit", "flac", "320k", "128k")
        var sourceId: String? = null
        val probedPaths = java.util.concurrent.CopyOnWriteArrayList<String>()
        val script = """
            /*
            @name $sourceName
            @version 1
            */
            let callbackCount = 0
            lx.on(lx.EVENT_NAMES.request, command => {
              if (command.action !== 'musicUrl' || command.source !== 'wy') throw new Error('unexpected platform')
              const call = ++callbackCount
              return '$MEDIA_ORIGIN/' + command.source + '/' + command.info.type + '-' + call + '.flac'
            })
            lx.send(lx.EVENT_NAMES.inited, { sources: {
              wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k', '320k', 'flac', 'flac24bit'] },
              tx: { type: 'music', actions: ['musicUrl'], qualitys: ['128k', '320k', 'flac', 'flac24bit'] }
            } })
        """.trimIndent()

        try {
            assertEquals(1, lx.importData(script))
            val source = runBlocking {
                withTimeout(10_000) { lx.sources.first { rows -> rows.any { it.name == sourceName } } }
                    .first { it.name == sourceName }
            }
            sourceId = source.id
            lx.grantOrigins(source.id, listOf(MEDIA_ORIGIN))
            runBlocking {
                withTimeout(10_000) {
                    lx.sources.first { rows -> rows.any {
                        it.id == source.id && it.capabilities["wy"] == listOf("128k", "320k", "flac", "flac24bit") &&
                            it.capabilities["tx"] == listOf("128k", "320k", "flac", "flac24bit")
                    } }
                }
            }

            val audioBytes = requireNotNull(javaClass.getResourceAsStream(FIXTURE_RESOURCE)).use { it.readBytes() }
            val mediaClient = mediaClient(audioBytes) { path -> probedPaths += path }
            val track = Track(
                id = System.nanoTime().coerceAtLeast(1).toString(),
                title = "Spatial token scan fixture",
                artist = "Coda",
                duration = 2_000,
            )
            val origin = PlaybackOrigin(
                track,
                attempt = PlaybackAttempt.Custom,
                scriptId = source.id,
                customProvider = MusicProvider.Netease,
                requestedQuality = AudioQuality.Lossless,
                customPlatforms = listOf(MusicProvider.Netease),
                requestPriority = LxRequestPriority.Playback,
            )

            val spatial = PlaybackStreams.resolve(
                origin = origin,
                quality = AudioQuality.Lossless,
                highest = false,
                lx = lx,
                qishuiCache = QishuiAudioCache(context.cacheDir),
                preferSpatialAudio = true,
                mediaHttpClient = mediaClient,
            )
            val spatialCalls = observedTokenCalls(probedPaths)
            assertEquals(AudioQuality.HiRes, spatial.audio.quality)
            assertEquals(MusicProvider.Netease, spatial.origin.customProvider)
            assertEquals("A spatial comparison must probe one complete token set", 4, spatialCalls.size)
            assertEquals("The callback sequence numbers must be contiguous", (1..4).toList(), spatialCalls.map { it.first })
            assertEquals("Each declared tier must be probed once", tokenOrder.toSet(), spatialCalls.map { it.second }.toSet())
            assertEquals(4, spatialCalls.map { it.second }.distinct().size)
            assertTrue("The exact platform pin must be preserved", probedPaths.all { it.startsWith("/wy/") })

            probedPaths.clear()
            val ordinary = PlaybackStreams.resolve(
                origin = origin,
                quality = AudioQuality.Lossless,
                highest = false,
                lx = lx,
                qishuiCache = QishuiAudioCache(context.cacheDir),
                preferSpatialAudio = false,
                mediaHttpClient = mediaClient,
            )
            val ordinaryCalls = observedTokenCalls(probedPaths)
            assertEquals(AudioQuality.HiRes, ordinary.audio.quality)
            assertEquals("flac", ordinary.audio.requestedToken)
            assertTrue("A verified result must not be probed twice", ordinaryCalls.isEmpty())

            val cold = track.copy(id = (track.id.toLong() + 1).toString())
            val providers = listOf(MusicProvider.Netease)
            val coordinator = PlaybackSourceQueryCoordinator(cold, PlaybackSourceGeneration(cold.id, 1), 1L) { request ->
                val selection = request.detail as PlaybackSelection.Script
                val token = requireNotNull(selection.token)
                val audio = requireNotNull(lx.audioResource(source.id, cold, requireNotNull(selection.quality),
                    pinnedProvider = MusicProvider.Netease, pinnedToken = token, exact = true,
                    resourceDiscovery = true, allowActualQualityMismatch = true,
                    requestPriority = LxRequestPriority.Probe, mediaHttpClient = mediaClient))
                PlaybackSourceQueryResponse(listOf(customTierResult(cold, source.name, source.id,
                    MusicProvider.Netease, token, audio)))
            }
            fun inventory() = lx.tierInventory(cold, providers).filter { selectionSourceId(it.selection) == source.id }
            runBlocking {
                repeat(3) {
                    val rows = inventory()
                    assertEquals(4, rows.size)
                    val tree = requireNotNull(coordinator.queryInitial(rows) {}.tree)
                    assertTrue(tree.canQueryRemaining())
                    assertNull(bestPlaybackSource(tree.options(), cold))
                }
                assertTrue("Opening and re-entering the picker must be free", probedPaths.isEmpty())
                val single = inventory().first { (it.selection as PlaybackSelection.Script).token == "flac" }
                val result = requireNotNull(coordinator.queryTier(single) {})
                assertEquals(PlaybackSourceState.Available, result.state)
                assertEquals(AudioQuality.HiRes, result.facts?.verifiedQuality)
                assertEquals(listOf(5 to "flac"), observedTokenCalls(probedPaths))
                assertEquals(PlaybackSourceState.Available, coordinator.queryTier(single) {}?.state)
                repeat(2) { coordinator.queryInitial(inventory()) {} }
                var snapshot = PlaybackSourceQuerySnapshot()
                coordinator.queryRemaining { snapshot = it }
                val tree = requireNotNull(snapshot.tree)
                assertTrue(!tree.canQueryRemaining())
                coordinator.queryRemaining {}
                assertEquals(listOf(5 to "flac", 6 to "flac24bit"), observedTokenCalls(probedPaths))
            }
            val fromDownload = lx.audioResource(source.id, cold, AudioQuality.Lossless, exact = true,
                pinnedProvider = MusicProvider.Netease, pinnedToken = "flac", allowActualQualityMismatch = true,
                resourceDiscovery = true, requestPriority = LxRequestPriority.Download, mediaHttpClient = mediaClient)
            assertEquals("flac", fromDownload?.requestedToken)
            assertEquals(2, observedTokenCalls(probedPaths).size)
            probedPaths.clear()
            val fresh = track.copy(id = (track.id.toLong() + 2).toString())
            PlaybackStreams.resolve(origin = origin.copy(track = fresh), quality = AudioQuality.Lossless, highest = false, lx = lx,
                qishuiCache = QishuiAudioCache(context.cacheDir), preferSpatialAudio = false, mediaHttpClient = mediaClient)
            assertEquals("Cold fixed-quality playback stops after the target token",
                listOf(7 to "flac"), observedTokenCalls(probedPaths))
        } finally {
            sourceId?.let { lx.remove(it) }
        }
    }

    private fun observedTokenCalls(paths: List<String>): List<Pair<Int, String>> = paths.distinct().map { path ->
        val filename = path.substringAfterLast('/').removeSuffix(".flac")
        val separator = filename.lastIndexOf('-')
        require(separator > 0) { "Unexpected callback URL path: $path" }
        filename.substring(separator + 1).toInt() to filename.substring(0, separator)
    }.sortedBy { it.first }

    private fun mediaClient(audioBytes: ByteArray, observePath: (String) -> Unit = {}): OkHttpClient = lxMediaClient.newBuilder()
        .addInterceptor { chain ->
            val request: Request = chain.request()
            check(request.url.scheme == "https" && request.url.host == MEDIA_HOST)
            observePath(request.url.encodedPath)
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "audio/flac")
                .body(audioBytes.toResponseBody("audio/flac".toMediaType()))
                .build()
        }
        .build()

    private companion object {
        const val MEDIA_HOST = "media.example.com"
        const val MEDIA_ORIGIN = "https://media.example.com"
        const val MEDIA_URL = "https://media.example.com/full.flac"
        const val DENIED_ORIGIN = "https://blocked.example.com"
        const val DENIED_URL = "https://blocked.example.com/denied.flac"
        const val FIXTURE_RESOURCE = "/third-party-download-playback-e2e.flac"
    }
}
