// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.media.MediaFormat
import android.net.Uri
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.After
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
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackResourceResolverOfflineE2ETest {
    private var previousQuickJsLibrary: String? = null
    private var isolatedQuickJsLibrary: File? = null

    @Before
    fun installFlacDecoderFixture() {
        previousQuickJsLibrary = System.getProperty("coda.quickjs.library")
        val configuredLibrary = requireNotNull(previousQuickJsLibrary) { "QuickJS host library is not configured" }
        isolatedQuickJsLibrary = File.createTempFile("coda-e2e-quickjs-", ".so").also { copy ->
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
    @Config(shadows = [ClockedPcmTrack::class])
    fun downloadedCrossPlatformMixKeepsSourceAuthorityAndRequiresNoNetwork() = mixCustom(true)

    @Test
    @Config(shadows = [ClockedPcmTrack::class])
    fun completeThirdPartyStreamsMixWithoutRepeatingABilledLookupOrDownload() = mixCustom(false)

    @Test
    @Config(shadows = [ClockedPcmTrack::class])
    fun coldThirdPartyChargesOncePerPlayedTrack() = mixCustom(false, warm = false)

    private fun mixCustom(download: Boolean, warm: Boolean = true) {
        val lx = LxSource.obtain(RuntimeEnvironment.getApplication())
        assertEquals(1, lx.importData("""
            /*
            @name AutoMix offline fixture
            @version 1
            */
            lx.on(lx.EVENT_NAMES.request, () => { throw new Error("unexpected lookup") })
            lx.send(lx.EVENT_NAMES.inited, { sources: { tx: {
              type: 'music', actions: ['musicUrl'], qualitys: ['flac']
            } } })
        """.trimIndent()))
        val id = lx.sources.value.last().id
        lx.grantOrigins(id, listOf(MEDIA_ORIGIN))
        try {
            runBlocking {
                withTimeout(10_000) {
                    lx.sources.first { rows -> rows.any { it.id == id && "tx" in it.capabilities } }
                }
            }
            if (download) MixStreamFixture.play(warm = true, offlineSource = id)
            else MixStreamFixture.play(warm = warm, paidSource = id)
        } finally {
            lx.remove(id)
        }
    }

    @Test
    fun downloadsAuthorizedThirdPartyResourceAndReadsItOfflineThroughMedia3() {
        val context = RuntimeEnvironment.getApplication()
        val lx = LxSource.obtain(context)
        assertThrows(UnknownHostException::class.java) { lxPublicDns.lookup("127.0.0.1") }

        val audioBytes = requireNotNull(javaClass.getResourceAsStream(FIXTURE_RESOURCE)).use { it.readBytes() }
        val trackExternalId = "fixture-${UUID.randomUUID()}"
        val script = """
            /*
            @name $SOURCE_NAME
            @version 1
            */
            lx.on(lx.EVENT_NAMES.request, command => {
              const info = command.info && command.info.musicInfo
              if (command.source !== 'tx' || command.action !== 'musicUrl' ||
                  command.info.type !== 'flac24bit' || !info || info.source !== 'tx' ||
                  info.songmid !== '$trackExternalId') {
                throw new Error('fixture received an unexpected music identity')
              }
              return '$MEDIA_URL'
            })
            lx.send(lx.EVENT_NAMES.inited, { sources: { tx: {
              type: 'music', actions: ['musicUrl'], qualitys: ['flac24bit']
            } } })
        """.trimIndent()
        assertEquals(1, lx.importData(script))
        val imported = lx.sources.value.last()
        lx.grantOrigins(imported.id, listOf(MEDIA_ORIGIN))
        try {
            runBlocking {
                withTimeout(10_000) {
                    lx.sources.first { rows -> rows.any { it.id == imported.id && "tx" in it.capabilities } }
                }
            }
        } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
            val detail = "source=${lx.find(imported.id)} status=${lx.statuses.value[imported.id]} " +
                "import=${lx.importReports.value[imported.id]}"
            lx.remove(imported.id)
            throw AssertionError("Timed out waiting for LX capabilities after network grant: $detail", error)
        }
        val source = requireNotNull(lx.find(imported.id))
        assertEquals(listOf("flac24bit"), source.capabilities["tx"])
        assertTrue(lx.permits(source.id, URI.create(MEDIA_URL)))
        assertFalse(lx.permits(source.id, URI.create(UNAPPROVED_URL)))
        assertThrows(IOException::class.java) { lx.checkAddress(source.id, URI.create("http://$MEDIA_HOST/e2e.flac")) }
        lx.access.denyOrigins(source.id, listOf(UNAPPROVED_ORIGIN))
        val sourceRevision = requireNotNull(lx.sourceRevision(source.id))

        val track = Track(
            id = "qq:$trackExternalId",
            title = "Offline fixture title",
            artist = "Offline fixture artist",
            duration = 2_000L,
        )
        val selection = DownloadSourceSelection(
            mode = DownloadSelectionMode.Source,
            sourceId = source.id,
            provider = MusicProvider.QQ,
            sourceRevision = sourceRevision,
            matchedTrackId = track.id,
        )
        val seenRequests = CopyOnWriteArrayList<Request>()
        val mediaClient = fixtureMediaClient(audioBytes, seenRequests)
        val store = OfflineStore.obtain(context)
        val staging = store.stagingFile("third-party-e2e-${UUID.randomUUID()}")
        var resolver: PlaybackResourceResolver? = null

        try {
            val resource = runBlocking {
                DownloadExecutor.resolveResourceForSelection(
                    context = context,
                    provider = MusicProvider.QQ,
                    scope = OfflineScope.CUSTOM_SOURCE,
                    track = track,
                    requested = AudioQuality.HiRes,
                    alwaysHighest = false,
                    selection = selection,
                    mediaHttpClient = mediaClient,
                )
            }
            assertEquals(source.id, resource.scriptId)
            assertEquals(MusicProvider.QQ, resource.sourcePlatform)
            assertEquals(track.id, resource.matchedTrackId)
            assertEquals(sourceRevision, resource.sourceRevision)
            assertEquals("flac24bit", resource.requestedToken)
            assertEquals(audioBytes.size.toLong(), resource.bytes)
            assertEquals(AudioQuality.HiRes, resource.quality)
            assertTrue(resource.resourceIdentity.orEmpty().isNotBlank())
            assertTrue(seenRequests.any { it.url.encodedPath == "/e2e.flac" && it.header("Range") != null })

            val exactSelection = selection.copy(
                mode = DownloadSelectionMode.Resolved,
                requestedToken = requireNotNull(resource.requestedToken),
                resourceIdentity = requireNotNull(resource.resourceIdentity),
                actualQuality = resource.quality,
            )
            assertThrows(TrackUnavailable::class.java) {
                runBlocking {
                    DownloadExecutor.resolveResourceForSelection(
                        context, MusicProvider.QQ, OfflineScope.CUSTOM_SOURCE, track, AudioQuality.HiRes,
                        false, exactSelection.copy(resourceIdentity = "stale-resource-identity"), mediaClient,
                    )
                }
            }
            val selectedResource = runBlocking {
                DownloadExecutor.resolveResourceForSelection(
                    context, MusicProvider.QQ, OfflineScope.CUSTOM_SOURCE, track, AudioQuality.HiRes,
                    false, exactSelection, mediaClient,
                )
            }
            assertEquals(resource.resourceIdentity, selectedResource.resourceIdentity)

            val redirected = selectedResource.copy(uri = URI.create(REDIRECT_URL))
            val requestsBeforeRedirect = seenRequests.size
            assertThrows(CustomSourceAccessDenied::class.java) {
                runBlocking {
                    AudioTransfer(
                        resource = redirected,
                        partial = store.stagingFile("denied-redirect-${UUID.randomUUID()}"),
                        authorize = { target -> lx.checkAddress(source.id, target) },
                        mediaHttpClient = mediaClient,
                    ).downloadDetailed { }
                }
            }
            assertEquals(requestsBeforeRedirect + 1, seenRequests.size)
            assertFalse(seenRequests.any { it.url.host == UNAPPROVED_HOST })

            val loopbackRedirect = selectedResource.copy(uri = URI.create(LOOPBACK_REDIRECT_URL))
            val requestsBeforeLoopbackRedirect = seenRequests.size
            assertThrows(IOException::class.java) {
                runBlocking {
                    AudioTransfer(
                        resource = loopbackRedirect,
                        partial = store.stagingFile("loopback-redirect-${UUID.randomUUID()}"),
                        authorize = { target -> lx.checkAddress(source.id, target) },
                        mediaHttpClient = mediaClient,
                    ).downloadDetailed { }
                }
            }
            assertEquals(requestsBeforeLoopbackRedirect + 1, seenRequests.size)
            assertFalse(seenRequests.any { it.url.host == "127.0.0.1" })

            val transfer = runBlocking {
                AudioTransfer(
                    resource = selectedResource,
                    partial = staging,
                    authorize = { target -> lx.checkAddress(source.id, target) },
                    mediaHttpClient = mediaClient,
                ).downloadDetailed { }
            }
            assertEquals(audioBytes.size.toLong(), transfer.bytes)
            assertEquals(Hashing.sha256Hex(audioBytes), transfer.sha256)
            assertTrue(staging.readBytes().contentEquals(audioBytes))

            val wrongLength = staging.copyTo(File(context.cacheDir, "wrong-length-${UUID.randomUUID()}.flac"), overwrite = true)
            try {
                assertThrows(InvalidAudioTransfer::class.java) {
                    DownloadExecutor.validateStagedAudio(
                        wrongLength, track, selectedResource.copy(bytes = selectedResource.bytes + 1),
                        AudioQuality.HiRes, alwaysHighest = false, sha256 = transfer.sha256,
                    )
                }
            } finally {
                wrongLength.delete()
            }

            val meta = DownloadExecutor.validateStagedAudio(
                staging, track, selectedResource, AudioQuality.HiRes, alwaysHighest = false, sha256 = transfer.sha256,
            )
            assertEquals(AudioQuality.HiRes, meta.quality)
            assertEquals("audio/flac", meta.mime)
            assertEquals(96_000, meta.sampleRate)
            assertEquals(24, meta.bitDepth)
            assertEquals(2_000L, meta.durationMs)
            assertEquals(audioBytes.size.toLong(), meta.bytes)
            assertEquals(transfer.sha256, meta.sha256)
            assertEquals(source.id, meta.sourceId)
            assertEquals(MusicProvider.QQ, meta.sourcePlatform)
            assertEquals(track.id, meta.matchedTrackId)
            assertEquals(sourceRevision, meta.sourceRevision)
            assertEquals("flac24bit", meta.requestedToken)
            assertEquals(selectedResource.resourceIdentity, meta.resourceIdentity)

            val committed = store.commit(OfflineScope.CUSTOM_SOURCE, track, staging, meta)
            assertEquals(OfflineScope.CUSTOM_SOURCE, committed.scope)
            assertTrue(store.verifyIntegrity(OfflineScope.CUSTOM_SOURCE, track.id, deepHash = true))
            val downloadedFile = requireNotNull(store.playableFile(OfflineScope.CUSTOM_SOURCE, track.id))
            assertTrue(downloadedFile.isFile)
            assertEquals(audioBytes.size.toLong(), downloadedFile.length())

            val lease = requireNotNull(store.acquireLease(OfflineScope.CUSTOM_SOURCE, track.id))
            try {
                val boundOrigin = PlaybackOrigin(
                    track = track,
                    attempt = PlaybackAttempt.Custom,
                    scriptId = source.id,
                    customProvider = MusicProvider.QQ,
                    matchedTrackId = track.id,
                    resourceIdentity = requireNotNull(selectedResource.resourceIdentity),
                )
                assertTrue(offlineLeaseMatchesRequestIdentity(lease, boundOrigin))
                assertFalse(offlineLeaseMatchesRequestIdentity(lease, boundOrigin.copy(scriptId = "different-source")))
                assertFalse(offlineLeaseMatchesRequestIdentity(lease, boundOrigin.copy(customProvider = MusicProvider.Kugou)))
                assertFalse(offlineLeaseMatchesRequestIdentity(lease, boundOrigin.copy(matchedTrackId = "qq:other-track")))
                assertFalse(offlineLeaseMatchesRequestIdentity(lease, boundOrigin.copy(resourceIdentity = "different-resource")))
            } finally {
                store.releaseLease(lease.token)
            }
            assertTrue(
                customOfflineSourceAuthorityMatches(
                    sourceId = source.id,
                    sourceRevision = sourceRevision,
                    sourcePlatform = MusicProvider.QQ,
                    matchedTrackId = track.id,
                    enabledSources = listOf(source),
                    currentSourceRevision = lx::sourceRevision,
                ),
            )
            assertFalse(
                customOfflineSourceAuthorityMatches(
                    sourceId = source.id,
                    sourceRevision = "stale-revision",
                    sourcePlatform = MusicProvider.QQ,
                    matchedTrackId = track.id,
                    enabledSources = listOf(source),
                    currentSourceRevision = lx::sourceRevision,
                ),
            )

            val resourceId = "resolver-e2e-${UUID.randomUUID()}"
            val queueSlotId = "resolver-slot-${UUID.randomUUID()}"
            val requestKey = track.toJson()
                .put(RESOURCE_KEY, resourceId)
                .put(QUEUE_SLOT_KEY, queueSlotId)
                .put(PLAYBACK_INTENT, PlaybackIntent.Normal.name)
                .toString()
            val requestUri = Uri.Builder()
                .scheme("coda-platform")
                .authority("song")
                .appendPath(track.id)
                .appendQueryParameter("coda-attempt", PlaybackAttempt.Custom.name)
                .appendQueryParameter(RESOURCE_KEY, resourceId)
                .build()
            val request = DataSpec.Builder().setUri(requestUri).setKey(requestKey).build()
            val routing = fixtureRouting(
                platformOrder = { listOf(MusicProvider.Netease) },
                usable = { true },
                customSources = { lx.sources.value.filter { it.id == source.id } },
            ) { _, _, _ -> throw AssertionError("A verified third-party offline record must not resolve online") }
            val offlineAudioProbe: (URI, Long) -> OfficialAudio? = { uri, duration ->
                val file = File(uri)
                val bytes = file.inputStream().use { it.readBytes() }
                val specification = AudioHeader.specification(bytes)
                val reading = AudioHeader.duration(bytes, file.length())
                if (specification == null || reading.evidence != AudioHeader.DurationEvidence.Actual) null
                else OfficialAudio(
                    url = uri,
                    quality = specification.tier(specification.bitrate),
                    bytes = file.length(),
                    bitrate = specification.bitrate,
                    verification = AudioVerification.Verified,
                    specification = specification,
                    durationMs = reading.milliseconds,
                    durationEvidence = reading.evidence,
                ).takeIf { duration <= 0L || it.durationMs?.let { actual -> PlaybackDuration.matches(duration, actual) } == true }
            }
            val playbackResolver = PlaybackResourceResolver(
                context = context,
                preferences = context.getSharedPreferences("resolver-e2e-preferences", Context.MODE_PRIVATE),
                audioCache = StreamingAudioCache.obtain(context),
                qishuiAudio = QishuiAudioCache(context.cacheDir),
                lx = lx,
                routing = routing,
                playbackPreference = {
                    PlaybackPreference(AudioQuality.HiRes, highest = false, sourceMode = PlaybackSourceMode.ThirdParty)
                },
                recoveryFor = { null },
                offlineAudioProbe = offlineAudioProbe,
                offlineSupportsDecoder = { it.hasDecoder() },
                offlineSourceSnapshot = { lx.sources.value },
            )
            resolver = playbackResolver

            val preparedId = "prepared-e2e-${UUID.randomUUID()}"
            val preparedSlot = "prepared-slot-${UUID.randomUUID()}"
            val requestedQuality = selectedResource.requestedToken?.let(CustomSourceScript::qualityOf)
                ?: selectedResource.quality
            val preparedContext = PlaybackRequestContext(preparedId, preparedSlot, "request-$preparedId")
            val preparedAudio = OfficialAudio(
                url = selectedResource.uri,
                quality = selectedResource.quality,
                bytes = selectedResource.bytes,
                bitrate = selectedResource.bitrate,
                fileId = selectedResource.fileId,
                estimatedBitrate = selectedResource.estimatedBitrate,
                specification = AudioSpecification(
                    selectedResource.mime ?: "audio/flac",
                    selectedResource.sampleRate ?: 0,
                    selectedResource.bitDepth ?: 0,
                    selectedResource.channels ?: 0,
                    selectedResource.bitrate,
                ),
                durationMs = selectedResource.durationMs,
                durationEvidence = AudioHeader.DurationEvidence.Actual,
                sourceId = selectedResource.scriptId,
                sourcePlatform = CustomSourceScript.platform(selectedResource.sourcePlatform),
                matchedTrackId = selectedResource.matchedTrackId,
                sourceRevision = selectedResource.sourceRevision,
                requestedToken = selectedResource.requestedToken,
                requestedQuality = requestedQuality,
                resourceIdentity = selectedResource.resourceIdentity, verification = AudioVerification.Verified
            )
            val preparedStream = ResolvedPlayback(
                origin = PlaybackOrigin(
                    track = track,
                    attempt = PlaybackAttempt.Custom,
                    scriptId = selectedResource.scriptId,
                    customProvider = selectedResource.sourcePlatform,
                    matchedTrackId = selectedResource.matchedTrackId,
                    requestedQuality = requestedQuality,
                    requestedToken = selectedResource.requestedToken,
                    resourceIdentity = selectedResource.resourceIdentity,
                    requestContext = preparedContext,
                ),
                audio = preparedAudio,
                accepted = listOfNotNull(selectedResource.quality),
            )
            playbackResolver.prepare(preparedId, preparedStream)
            playbackResolver.releaseAllLeases(setOf(preparedId))
            val preparedRequestKey = track.toJson()
                .put(RESOURCE_KEY, preparedId)
                .put(QUEUE_SLOT_KEY, preparedSlot)
                .put(PLAYBACK_INTENT, PlaybackIntent.Normal.name)
                .toString()
            val preparedRequestUri = Uri.Builder()
                .scheme("coda-platform")
                .authority("song")
                .appendPath(track.id)
                .appendQueryParameter("coda-attempt", PlaybackAttempt.Custom.name)
                .appendQueryParameter(RESOURCE_KEY, preparedId)
                .build()
            val wrongSlotKey = track.toJson()
                .put(RESOURCE_KEY, preparedId)
                .put(QUEUE_SLOT_KEY, "different-$preparedSlot")
                .put(PLAYBACK_INTENT, PlaybackIntent.Normal.name)
                .toString()
            val wrongSlotRequest = DataSpec.Builder().setUri(preparedRequestUri).setKey(wrongSlotKey).build()
            assertThrows("prepared resources must not cross queue-slot identities", TrackUnavailable::class.java) {
                playbackResolver.resolve(wrongSlotRequest)
            }
            val preparedRequest = DataSpec.Builder().setUri(preparedRequestUri).setKey(preparedRequestKey).build()
            val deliveredRequest = playbackResolver.resolve(preparedRequest)
            val delivered = requireNotNull(playbackResolver.lookup(preparedId))
            assertThrows(TrackUnavailable::class.java) { playbackResolver.resolveStandby(wrongSlotRequest) }
            val standbyRequest = playbackResolver.resolveStandby(preparedRequest)
            assertEquals(deliveredRequest.uri, standbyRequest.uri)
            assertEquals(deliveredRequest.httpRequestHeaders, standbyRequest.httpRequestHeaders)
            assertEquals(delivered.origin.requestContext, playbackResolver.lookup(preparedId)?.origin?.requestContext)
            assertEquals("prepared stream URL must be delivered without another route lookup",
                selectedResource.uri, URI(deliveredRequest.uri.toString()))
            assertEquals(selectedResource.resourceIdentity, delivered.facts().resourceIdentity)
            assertEquals(selectedResource.scriptId, delivered.origin.scriptId)
            assertEquals(selectedResource.sourcePlatform, delivered.origin.customProvider)
            val mediaContext = requireNotNull(decodePlaybackDataSourceContext(
                deliveredRequest.httpRequestHeaders[PLAYBACK_DATA_SOURCE_CONTEXT_HEADER],
            ))
            val authorizedScope = requireNotNull(mediaContext.requestScope)
            assertEquals(preparedId, mediaContext.resourceId)
            assertThrows(TrackUnavailable::class.java) {
                playbackResolver.authorizeMediaRequest(
                    mediaContext.copy(requestScope = authorizedScope.copy(resourceIdentity = "wrong-identity")),
                    selectedResource.uri,
                )
            }
            assertThrows(TrackUnavailable::class.java) {
                playbackResolver.authorizeMediaRequest(
                    mediaContext.copy(requestScope = authorizedScope.copy(requestedToken = "wrong-token")),
                    selectedResource.uri,
                )
            }
            assertThrows(TrackUnavailable::class.java) {
                playbackResolver.authorizeMediaRequest(
                    mediaContext.copy(requestScope = authorizedScope.copy(trackId = "qq:other-track")),
                    selectedResource.uri,
                )
            }
            assertThrows(TrackUnavailable::class.java) {
                playbackResolver.authorizeMediaRequest(
                    mediaContext.copy(requestScope = authorizedScope.copy(
                        requestContext = authorizedScope.requestContext?.copy(resourceId = "other-resource"),
                    )),
                    selectedResource.uri,
                )
            }

            val media3Requests = CopyOnWriteArrayList<Request>()
            val authorizedMediaHosts = CopyOnWriteArrayList<String>()
            val playbackHttp = playbackMediaHttpClient(
                authorize = { context, uri ->
                    authorizedMediaHosts += uri.host
                    playbackResolver.authorizeMediaRequest(context, uri)
                },
                resolvePublicHost = { listOf(InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))) },
                baseClient = lxMediaClient,
            ).newBuilder().addInterceptor(Interceptor { chain ->
                val outgoing = chain.request()
                media3Requests += outgoing
                assertEquals(MEDIA_HOST, outgoing.url.host)
                assertEquals("/e2e.flac", outgoing.url.encodedPath)
                assertNull("playback context is internal and must not reach the media server",
                    outgoing.header(PLAYBACK_DATA_SOURCE_CONTEXT_HEADER))
                mediaResponse(outgoing, audioBytes)
            }).build()
            val media3DataSource = OkHttpDataSource.Factory(playbackHttp)
                .setUserAgent("Coda Android").createDataSource()
            val deliveredBytes = ByteArray(audioBytes.size)
            try {
                assertEquals(audioBytes.size.toLong(), media3DataSource.open(deliveredRequest))
                var offset = 0
                while (offset < deliveredBytes.size) {
                    val count = media3DataSource.read(deliveredBytes, offset, deliveredBytes.size - offset)
                    if (count < 0) break
                    offset += count
                }
                assertEquals(audioBytes.size, offset)
            } finally {
                media3DataSource.close()
            }
            assertTrue("Media3 must read exactly the pre-verified resource", deliveredBytes.contentEquals(audioBytes))
            assertEquals(1, media3Requests.size)
            assertEquals(listOf(MEDIA_HOST), authorizedMediaHosts.toList())
            playbackResolver.releaseAllLeases()
            assertThrows("a retired period cannot authorize another HTTP hop", TrackUnavailable::class.java) {
                playbackResolver.authorizeMediaRequest(mediaContext, selectedResource.uri)
            }

            val requestCountBeforeOfflinePlayback = seenRequests.size
            val resolvedRequest = playbackResolver.resolve(request)
            val played = requireNotNull(playbackResolver.lookup(resourceId))
            val standby = playbackResolver.resolveStandby(request)
            assertEquals(resolvedRequest.uri, standby.uri)
            assertEquals(played.origin.requestContext, playbackResolver.lookup(resourceId)?.origin?.requestContext)
            assertEquals("file", resolvedRequest.uri.scheme)
            assertEquals(downloadedFile.absolutePath, File(URI(resolvedRequest.uri.toString())).absolutePath)
            assertTrue(played.offline)
            assertTrue(played.origin.local)
            assertEquals(source.id, played.origin.scriptId)
            assertEquals(MusicProvider.QQ, played.origin.customProvider)
            assertEquals(track.id, played.origin.matchedTrackId)
            assertEquals(selectedResource.resourceIdentity, played.facts().resourceIdentity)
            assertEquals("tx", played.audio.sourcePlatform)
            assertNull(played.account)
            assertNull(played.accountRevision?.id)
            assertEquals(queueSlotId, played.origin.requestContext?.queueSlotId)
            assertTrue(store.hasActiveLease(downloadedFile))

            // Transport consent alone must neither invalidate a download nor cause a network read.
            lx.setHttpAllowed(source.id, true)
            playbackResolver.validate(played)
            lx.setHttpAllowed(source.id, false)
            playbackResolver.validate(played)

            val dataSource = FileDataSource()
            val playedBytes = ByteArray(audioBytes.size)
            try {
                dataSource.open(standby)
                var offset = 0
                while (offset < playedBytes.size) {
                    val count = dataSource.read(playedBytes, offset, playedBytes.size - offset)
                    if (count < 0) break
                    offset += count
                }
                assertEquals(audioBytes.size, offset)
            } finally {
                dataSource.close()
            }
            assertTrue("Media3 must read the exact downloaded FLAC bytes", playedBytes.contentEquals(audioBytes))
            assertEquals("Offline resolution and FileDataSource playback must not add media requests", requestCountBeforeOfflinePlayback, seenRequests.size)

            lx.revokeNetwork(source.id)
            playbackResolver.validate(played)
            assertTrue(committed.deviceOwned)
            assertTrue(committed.exportable)
            assertEquals(resolvedRequest.uri, playbackResolver.resolve(request).uri)
            assertEquals(requestCountBeforeOfflinePlayback, seenRequests.size)
        } finally {
            resolver?.releaseAllLeases()
            staging.delete()
            store.remove(OfflineScope.CUSTOM_SOURCE, track.id)
            lx.remove(source.id)
        }
        assertFalse(store.verifyIntegrity(OfflineScope.CUSTOM_SOURCE, track.id, deepHash = true))
    }

    private fun installTestSource(lx: LxSource): CustomAudioSource {
        val sourceId = "resolver-${UUID.randomUUID()}"
        val script = """
            /*
            @name Resolver fixture $sourceId
            @version 1
            */
            lx.on(lx.EVENT_NAMES.request, () => { throw new Error('unexpected online request') })
            lx.send(lx.EVENT_NAMES.inited, { sources: { tx: {
              type: 'music', actions: ['musicUrl'], qualitys: ['flac24bit']
            } } })
        """.trimIndent()
        assertEquals(1, lx.importData(script))
        val imported = lx.sources.value.last()
        lx.grantOrigins(imported.id, listOf(MEDIA_ORIGIN))
        runBlocking {
            withTimeout(10_000) {
                lx.sources.first { rows -> rows.any { it.id == imported.id && "tx" in it.capabilities } }
            }
        }
        return requireNotNull(lx.find(imported.id))
    }

    @Test fun renewedUrlWithDifferentIdentityFallsBackOnceAndRangeReopensUseTheNewResource() =
        resolveWithPriorPlatform(PlaybackSourceMode.Automatic, prepared = false)

    @Test fun customModeIgnoresPreviousManualPlatformSelection() =
        resolveWithPriorPlatform(PlaybackSourceMode.ThirdParty, prepared = true)

    @Test fun customModeOverridesAutomaticRecoverySnapshotBeforeContactingPlatform() =
        resolveWithPriorPlatform(PlaybackSourceMode.ThirdParty, prepared = false)

    private fun resolveWithPriorPlatform(mode: PlaybackSourceMode, prepared: Boolean) {
        val context = RuntimeEnvironment.getApplication()
        val lx = LxSource.obtain(context)
        val source = installTestSource(lx)
        val revision = requireNotNull(lx.sourceRevision(source.id))
        val track = Track("123", "测试歌曲", "测试歌手", duration = 240_000)
        val id = UUID.randomUUID().toString()
        val slot = UUID.randomUUID().toString()
        val priorPreference = PlaybackPreference(AudioQuality.HiRes, highest = false)
        val audio = OfficialAudio(URI("https://media.example.org/song?signature=old"), AudioQuality.HiRes,
            verification = AudioVerification.Verified, durationMs = track.duration,
            specification = AudioSpecification("audio/flac", 96_000, 24, 2))
        val previous = ResolvedPlayback(PlaybackOrigin(track, resourceIdentity = audioResourceIdentity(audio)),
            audio, preference = priorPreference, manual = prepared)
        val recovery = if (prepared) null else requireNotNull(StreamRecovery().afterFailure(previous, refresh = true)).state
        val calls = CopyOnWriteArrayList<PlaybackOrigin>()
        val routing = fixtureRouting({ listOf(MusicProvider.Netease) }, { true }, { listOf(source) }) { origin, pref, _ ->
            calls += origin
            val resource = if (origin.scriptId == null) audio.copy(url = URI("https://media.example.org/song?signature=new"))
            else audio.copy(url = URI(MEDIA_URL), sourceId = source.id, sourceRevision = revision,
                sourcePlatform = "tx", matchedTrackId = "qq:123", requestedToken = "flac24bit")
            ResolvedPlayback(origin, resource, preference = pref)
        }
        val scheduler = PlaybackResolutionScheduler(routing, customSources = { listOf(source) }, sourceRevision = lx::sourceRevision)
        val resolver = PlaybackResourceResolver(
            context, context.getSharedPreferences("recovery-$id", Context.MODE_PRIVATE), StreamingAudioCache.obtain(context),
            QishuiAudioCache(context.cacheDir), lx, routing, { priorPreference.copy(sourceMode = mode) }, { recovery },
            scheduler = scheduler,
        )
        try {
            if (prepared) resolver.prepare(id, previous)
            val attempt = if (prepared) PlaybackAttempt.Official else PlaybackAttempt.Refresh
            val request = DataSpec.Builder().setUri(Uri.Builder().scheme("coda-platform").authority("song")
                .appendPath(id).appendQueryParameter(RESOURCE_KEY, id)
                .appendQueryParameter("coda-attempt", attempt.name).build())
                .setKey(track.toJson().put(RESOURCE_KEY, id).put(QUEUE_SLOT_KEY, slot).toString()).build()
            assertEquals(MEDIA_URL, resolver.resolve(request).uri.toString())
            val result = requireNotNull(resolver.lookup(id))
            assertEquals(source.id, result.origin.scriptId)
            assertEquals(mode, result.preference?.sourceMode)
            assertEquals(slot, result.origin.requestContext?.queueSlotId)
            assertEquals(audioResourceIdentity(result.audio), result.origin.resourceIdentity)
            assertEquals(MEDIA_URL, resolver.resolve(request.subrange(128)).uri.toString())
            assertEquals(if (mode == PlaybackSourceMode.ThirdParty) listOf(source.id) else listOf(null, source.id),
                calls.map { it.scriptId })
            assertNull(calls.last().resourceIdentity)
            if (mode == PlaybackSourceMode.Automatic) assertEquals(previous.origin.resourceIdentity, calls.first().resourceIdentity)
        } finally {
            resolver.close()
            scheduler.close()
            lx.remove(source.id)
        }
    }

    @Test
    fun offlineSpatialAdaptationUsesVerifiedLocalCandidateWithoutNetworkAndKeepsCurrentLeaseWhenNone() {
        val context = RuntimeEnvironment.getApplication()
        val lx = LxSource.obtain(context)
        val source = installTestSource(lx)
        val revision = requireNotNull(lx.sourceRevision(source.id))
        val bytes = requireNotNull(javaClass.getResourceAsStream(FIXTURE_RESOURCE)).use { it.readBytes() }
        val specification = requireNotNull(AudioHeader.specification(bytes))
        val durationMs = requireNotNull(AudioHeader.duration(bytes, bytes.size.toLong()).milliseconds)
        val track = Track(
            id = "qq:spatial-offline-${UUID.randomUUID()}",
            title = "Offline Spatial adaptation",
            artist = "Fixture",
            duration = durationMs,
        )
        val storeRoot = File(context.cacheDir, "spatial-offline-store-${UUID.randomUUID()}")
        val store = OfflineStore(storeRoot)
        val staging = store.stagingFile("spatial-offline-${UUID.randomUUID()}")
        val fileIdentity = "verified-offline-${UUID.randomUUID()}"
        var oldLease: OfflinePlaybackLease? = null
        var resolver: PlaybackResourceResolver? = null
        var replacement: LocalSpatialReplacement? = null
        try {
            staging.writeBytes(bytes)
            store.commit(
                OfflineScope.CUSTOM_SOURCE,
                track,
                staging,
                OfflineAudioQualityMeta(
                    quality = AudioQuality.HiRes,
                    mime = specification.mime,
                    sampleRate = specification.sampleRate,
                    bitDepth = specification.bitsPerSample,
                    channels = specification.channels,
                    bytes = bytes.size.toLong(),
                    durationMs = durationMs,
                    sha256 = Hashing.sha256Hex(bytes),
                    sourceId = source.id,
                    sourcePlatform = MusicProvider.QQ,
                    matchedTrackId = track.id,
                    sourceRevision = revision,
                    resourceIdentity = fileIdentity,
                ),
            )
            val localFile = requireNotNull(store.playableFile(OfflineScope.CUSTOM_SOURCE, track.id))
            oldLease = requireNotNull(store.acquireLease(OfflineScope.CUSTOM_SOURCE, track.id))
            var onlineCalls = 0
            val routing = fixtureRouting(
                platformOrder = { listOf(MusicProvider.Netease) },
                usable = { true },
                customSources = { lx.sources.value.filter { it.id == source.id } },
            ) { _, _, _ ->
                onlineCalls += 1
                throw AssertionError("Offline spatial adaptation must never resolve online")
            }
            val probe: (URI, Long) -> OfficialAudio? = { uri, _ ->
                val local = File(uri)
                val reading = AudioHeader.duration(local.readBytes(), local.length())
                OfficialAudio(
                    url = uri,
                    quality = AudioQuality.HiRes,
                    bytes = local.length(),
                    verification = AudioVerification.Verified,
                    specification = specification,
                    durationMs = reading.milliseconds,
                    durationEvidence = reading.evidence,
                )
            }
            fun newResolver(
                audioProbe: (URI, Long) -> OfficialAudio?,
                decoderProbe: (AudioSpecification) -> Boolean = { true },
            ) = PlaybackResourceResolver(
                context = context,
                preferences = context.getSharedPreferences("spatial-offline-${UUID.randomUUID()}", Context.MODE_PRIVATE),
                audioCache = StreamingAudioCache.obtain(context),
                qishuiAudio = QishuiAudioCache(context.cacheDir),
                lx = lx,
                routing = routing,
                playbackPreference = {
                    PlaybackPreference(AudioQuality.HiRes, highest = false, sourceMode = PlaybackSourceMode.ThirdParty,
                        preferSpatialAudio = true)
                },
                recoveryFor = { null },
                offlineAudioProbe = audioProbe,
                offlineSupportsDecoder = decoderProbe,
                offlineSourceSnapshot = { lx.sources.value },
                offlineStoreFor = { store },
            )
            val resolverInstance = newResolver(probe)
            resolver = resolverInstance
            val preference = PlaybackPreference(
                AudioQuality.HiRes, highest = false, sourceMode = PlaybackSourceMode.ThirdParty,
                preferSpatialAudio = true,
            )
            val origin = PlaybackOrigin(
                track = track,
                attempt = PlaybackAttempt.Custom,
                local = true,
                scriptId = source.id,
                customProvider = MusicProvider.QQ,
                matchedTrackId = track.id,
            )
            val syntheticSpatialCurrent = ResolvedPlayback(
                origin = origin,
                audio = OfficialAudio(
                    url = File(context.cacheDir, "currently-playing-spatial.flac").toURI(),
                    quality = AudioQuality.Spatial,
                    bytes = bytes.size.toLong(),
                    verification = AudioVerification.Verified,
                    specification = specification,
                    durationMs = durationMs,
                    durationEvidence = AudioHeader.DurationEvidence.Actual,
                    sourceId = source.id,
                    sourcePlatform = "tx",
                    matchedTrackId = track.id,
                    sourceRevision = revision,
                    resourceIdentity = fileIdentity,
                ),
                offline = true,
            )
            val route = PlaybackOutput.snapshot()
            val output = PlaybackOutputSnapshot(AudioOutputCapabilities(channels = 2), { false }, route.generation)
            val cacheRequest = DataSpec(Uri.parse("https://cache.local/${track.id}"))
            val requestsBefore = onlineCalls

            val localRow = resolverInstance.localSources.options(track).single()
            assertEquals("已下载的文件", localRow.title)
            assertEquals(AudioQuality.HiRes, localRow.facts?.verifiedQuality)
            assertEquals("browsing releases temporary leases", 1, store.activeLeaseCount())
            val chosen = resolverInstance.reserveLocal(track, requireNotNull(localRow.localKey))
            assertEquals(2, store.activeLeaseCount())
            assertTrue(chosen.stream.manual)
            assertEquals(source.id, chosen.stream.audio.sourceId)
            resolverInstance.releaseLocalSpatialReplacement(chosen)
            assertEquals(1, store.activeLeaseCount())
            assertEquals(requestsBefore, onlineCalls)

            val recoverableProbeResolver = newResolver(audioProbe = { _, _ ->
                throw IllegalStateException("temporary probe failure")
            })
            assertNull(recoverableProbeResolver.findLocalSpatialReplacement(
                current = syntheticSpatialCurrent.copy(
                    audio = syntheticSpatialCurrent.audio.copy(resourceIdentity = "probe-error-current"),
                ),
                outputSnapshot = output,
                preference = preference,
                intent = PlaybackIntent.Normal,
                requestedOfflineScope = null,
                cacheRequest = cacheRequest,
                formatCanBeSpatialized = { false },
            ))
            assertEquals("a recoverable probe exception releases only its candidate lease", 1, store.activeLeaseCount())

            val recoverableDecoderResolver = newResolver(probe) { throw IllegalStateException("temporary decoder failure") }
            assertNull(recoverableDecoderResolver.findLocalSpatialReplacement(
                current = syntheticSpatialCurrent.copy(
                    audio = syntheticSpatialCurrent.audio.copy(resourceIdentity = "decoder-error-current"),
                ),
                outputSnapshot = output,
                preference = preference,
                intent = PlaybackIntent.Normal,
                requestedOfflineScope = null,
                cacheRequest = cacheRequest,
                formatCanBeSpatialized = { false },
            ))
            assertEquals("a recoverable decoder exception releases only its candidate lease", 1, store.activeLeaseCount())

            val fatalProbeResolver = newResolver(audioProbe = { _, _ -> throw AssertionError("fatal probe failure") })
            val fatalProbeError = assertThrows(AssertionError::class.java) {
                fatalProbeResolver.findLocalSpatialReplacement(
                    current = syntheticSpatialCurrent.copy(
                        audio = syntheticSpatialCurrent.audio.copy(resourceIdentity = "fatal-probe-current"),
                    ),
                    outputSnapshot = output,
                    preference = preference,
                    intent = PlaybackIntent.Normal,
                    requestedOfflineScope = null,
                    cacheRequest = cacheRequest,
                    formatCanBeSpatialized = { false },
                )
            }
            assertEquals("fatal probe error is propagated unchanged", "fatal probe failure", fatalProbeError.message)
            assertEquals("fatal probe error still releases its uncommitted candidate lease", 1, store.activeLeaseCount())

            assertNull(resolverInstance.findLocalSpatialReplacement(
                current = syntheticSpatialCurrent,
                outputSnapshot = output,
                preference = preference,
                intent = PlaybackIntent.Normal,
                requestedOfflineScope = null,
                cacheRequest = cacheRequest,
                formatCanBeSpatialized = { false },
            ))
            assertEquals("no different verified candidate must not release the active playback lease", 1, store.activeLeaseCount())
            assertTrue(store.hasActiveLease(localFile))

            replacement = requireNotNull(resolverInstance.findLocalSpatialReplacement(
                current = syntheticSpatialCurrent.copy(
                    audio = syntheticSpatialCurrent.audio.copy(resourceIdentity = "incompatible-current-spatial-resource"),
                ),
                outputSnapshot = output,
                preference = preference,
                intent = PlaybackIntent.Normal,
                requestedOfflineScope = null,
                cacheRequest = cacheRequest,
                formatCanBeSpatialized = { false },
            ))
            assertEquals(AudioQuality.HiRes, replacement!!.stream.audio.quality)
            assertTrue(replacement!!.stream.offline)
            val adaptationId = "local-adaptation-${UUID.randomUUID()}"
            val queueSlot = "local-adaptation-slot-${UUID.randomUUID()}"
            resolverInstance.prepareLocalSpatialReplacement(adaptationId, replacement!!)
            val requestUri = Uri.Builder()
                .scheme("coda-platform")
                .authority("song")
                .appendPath(track.id)
                .appendQueryParameter("coda-attempt", PlaybackAttempt.Custom.name)
                .appendQueryParameter(RESOURCE_KEY, adaptationId)
                .build()
            val requestKey = track.toJson()
                .put(RESOURCE_KEY, adaptationId)
                .put(QUEUE_SLOT_KEY, queueSlot)
                .put(PLAYBACK_INTENT, PlaybackIntent.Normal.name)
                .toString()
            val resolved = resolverInstance.resolve(DataSpec.Builder().setUri(requestUri).setKey(requestKey).build())
            assertEquals("file", resolved.uri.scheme)
            assertEquals(localFile.absolutePath, File(URI(resolved.uri.toString())).absolutePath)
            assertTrue(resolverInstance.isLocalSpatialAdaptationResource(adaptationId))
            assertEquals("neither discovery nor prepared resolution may invoke the online route", requestsBefore, onlineCalls)
            assertEquals("the old playback lease stays held until the player releases its resource", 2, store.activeLeaseCount())

            val uncommitted = requireNotNull(resolverInstance.findLocalSpatialReplacement(
                current = syntheticSpatialCurrent.copy(
                    audio = syntheticSpatialCurrent.audio.copy(resourceIdentity = "uncommitted-current-spatial-resource"),
                ),
                outputSnapshot = output,
                preference = preference,
                intent = PlaybackIntent.Normal,
                requestedOfflineScope = null,
                cacheRequest = cacheRequest,
                formatCanBeSpatialized = { false },
            ))
            val uncommittedId = "uncommitted-local-adaptation-${UUID.randomUUID()}"
            resolverInstance.prepareLocalSpatialReplacement(uncommittedId, uncommitted)
            assertEquals("prepared but uncommitted replacement keeps its lease until cleanup", 3, store.activeLeaseCount())
            resolverInstance.releaseUncommittedLocalReplacement(uncommittedId)
            assertEquals("failed/cancelled prepared replacement releases only its lease", 2, store.activeLeaseCount())
        } finally {
            replacement?.let { resolver?.releaseLocalSpatialReplacement(it) }
            resolver?.releaseAllLeases()
            oldLease?.let { store.releaseLease(it.token) }
            store.remove(OfflineScope.CUSTOM_SOURCE, track.id)
            staging.delete()
            storeRoot.deleteRecursively()
            lx.remove(source.id)
        }
    }

    private fun fixtureMediaClient(audioBytes: ByteArray, seen: MutableList<Request>): OkHttpClient =
        lxMediaClient.newBuilder().addInterceptor(Interceptor { chain ->
            val request = chain.request()
            seen += request
            check(request.url.scheme == "https") { "The fixture must exercise HTTPS URLs" }
            check(request.url.host == MEDIA_HOST) { "Unexpected or unauthorized media host: ${request.url.host}" }
            when (request.url.encodedPath) {
                "/redirect.flac" -> Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", UNAPPROVED_URL)
                    .body(ByteArray(0).toResponseBody("text/plain".toMediaType()))
                    .build()
                "/redirect-loopback.flac" -> Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", LOOPBACK_TARGET_URL)
                    .body(ByteArray(0).toResponseBody("text/plain".toMediaType()))
                    .build()
                "/e2e.flac" -> mediaResponse(request, audioBytes)
                else -> throw AssertionError("Unexpected fixture request path ${request.url.encodedPath}")
            }
        }).build()

    private fun mediaResponse(request: Request, bytes: ByteArray): Response {
        val range = request.header("Range")
        if (range == null) {
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "audio/flac")
                .header("Content-Length", bytes.size.toString())
                .body(bytes.toResponseBody("audio/flac".toMediaType()))
                .build()
        }
        val parsed = Regex("^bytes=(\\d*)-(\\d*)$").matchEntire(range)
            ?: throw AssertionError("Unexpected byte range: $range")
        val requestedStart = parsed.groupValues[1].toLongOrNull()
        val requestedEnd = parsed.groupValues[2].toLongOrNull()
        val start = when {
            requestedStart != null -> requestedStart
            requestedEnd != null -> (bytes.size - requestedEnd).coerceAtLeast(0).toLong()
            else -> throw AssertionError("Empty byte range: $range")
        }
        val end = if (requestedStart == null) bytes.lastIndex.toLong()
            else (requestedEnd ?: bytes.lastIndex.toLong()).coerceAtMost(bytes.lastIndex.toLong())
        if (start > end || start >= bytes.size) {
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(416)
                .message("Range Not Satisfiable")
                .header("Content-Range", "bytes */${bytes.size}")
                .body(ByteArray(0).toResponseBody("audio/flac".toMediaType()))
                .build()
        }
        val from = start.toInt()
        val toExclusive = end.toInt() + 1
        val body = bytes.copyOfRange(from, toExclusive)
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(206)
            .message("Partial Content")
            .header("Content-Type", "audio/flac")
            .header("Content-Range", "bytes $from-${toExclusive - 1}/${bytes.size}")
            .body(body.toResponseBody("audio/flac".toMediaType()))
            .build()
    }

    private companion object {
        const val SOURCE_NAME = "Third-party download/playback E2E fixture"
        const val MEDIA_HOST = "media.example.com"
        const val UNAPPROVED_HOST = "unapproved.example.com"
        const val MEDIA_ORIGIN = "https://media.example.com"
        const val UNAPPROVED_ORIGIN = "https://unapproved.example.com"
        const val MEDIA_URL = "https://media.example.com/e2e.flac"
        const val REDIRECT_URL = "https://media.example.com/redirect.flac"
        const val LOOPBACK_REDIRECT_URL = "https://media.example.com/redirect-loopback.flac"
        const val LOOPBACK_TARGET_URL = "https://127.0.0.1/e2e.flac"
        const val UNAPPROVED_URL = "https://unapproved.example.com/e2e.flac"
        const val FIXTURE_RESOURCE = "/third-party-download-playback-e2e.flac"
    }
}
