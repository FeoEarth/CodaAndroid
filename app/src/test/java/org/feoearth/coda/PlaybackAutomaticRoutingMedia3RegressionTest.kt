// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import androidx.media3.common.util.Clock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackAutomaticRoutingMedia3RegressionTest {
    private data class Event(val name: String, val atNs: Long, val detail: String = "")

    private var previousQuickJsLibrary: String? = null
    private var isolatedQuickJsLibrary: File? = null
    private val sourceIds = mutableListOf<String>()

    @Before
    fun setUpMediaFixtures() {
        previousQuickJsLibrary = System.getProperty("coda.quickjs.library")
        val configuredLibrary = requireNotNull(previousQuickJsLibrary) { "QuickJS host library is not configured" }
        isolatedQuickJsLibrary = File.createTempFile("coda-routing-media3-", ".so").also { copy ->
            File(configuredLibrary).copyTo(copy, overwrite = true)
            System.setProperty("coda.quickjs.library", copy.absolutePath)
            LxSource.obtain(org.robolectric.RuntimeEnvironment.getApplication(), testLxPool())
        }
        StreamingAudioCache.resetForTests()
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
    fun tearDownMediaFixtures() {
        val context = RuntimeEnvironment.getApplication()
        val lx = LxSource.obtain(context)
        sourceIds.forEach(lx::remove)
        sourceIds.clear()
        StreamingAudioCache.resetForTests()
        ShadowMediaCodecList.reset()
        MediaCodecUtil.clearDecoderInfoCache()
        previousQuickJsLibrary?.let { System.setProperty("coda.quickjs.library", it) }
            ?: System.clearProperty("coda.quickjs.library")
        isolatedQuickJsLibrary?.delete()
        isolatedQuickJsLibrary = null
    }

    @Test
    fun ordinaryRouteAndManualSwitchReachRealMedia3PlaybackWithStageTimings() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val lx = LxSource.obtain(context)
        val suffix = UUID.randomUUID().toString()
        val trackExternalId = "playback-regression-$suffix"
        val track = Track("qq:$trackExternalId", "Playback regression fixture", "Test artist", duration = 2_000L)
        val preference = PlaybackPreference(AudioQuality.Standard, highest = false, sourceMode = PlaybackSourceMode.Automatic)
        val settings = context.getSharedPreferences("playback-regression-$suffix", Context.MODE_PRIVATE)
        settings.edit().putBoolean("enable-audio-cache", false).putBoolean("alternate-streams", true).commit()
        val fastUrl = "$MEDIA_ORIGIN/$suffix-fast/128k.flac"
        val slowPath = "/$suffix-slow/128k.flac"
        val fastSource = installSource(lx, "Fast candidate $suffix", fastUrl, trackExternalId)
        val slowSource = installSource(lx, "Slow candidate $suffix", "$MEDIA_ORIGIN$slowPath", trackExternalId)
        val fixtureBytes = requireNotNull(javaClass.getResourceAsStream(FLAC_FIXTURE)).use { it.readBytes() }
        val requests = CopyOnWriteArrayList<Request>()
        val events = CopyOnWriteArrayList<Event>()
        val slowStarted = CountDownLatch(1)
        val slowRelease = CountDownLatch(1)
        val slowFinished = CountDownLatch(1)
        val fastVerified = CountDownLatch(1)
        val candidateCalls = AtomicInteger()
        val resolvedAtNs = AtomicLong(0L)
        val resolutionCompleted = CountDownLatch(1)
        val fastResourceUrl = AtomicReference<String?>()
        val readyCount = AtomicInteger()
        val playingCount = AtomicInteger()
        val playerFailure = AtomicReference<Throwable?>()
        val firstReady = CountDownLatch(1)
        val firstPlaying = CountDownLatch(1)
        val manualPlaying = CountDownLatch(1)
        val manualSwitchStartedAtNs = AtomicLong(0L)
        val manualReadyAtNs = AtomicLong(0L)
        val manualPlayingAtNs = AtomicLong(0L)
        val positionAt500 = AtomicLong(-1L)
        val firstHttpPlaybackRequest = AtomicReference<Request?>()
        val audioSinkPlayCalls = AtomicInteger()
        val audioSinkPositionUs = AtomicLong(-1L)
        val audioDecoderName = AtomicReference<String?>()
        val startNs = AtomicLong(0L)
        var player: ExoPlayer? = null
        var playbackThread: HandlerThread? = null
        var sourceSwitch: PlaybackSourceSwitch? = null
        var switchScope: CoroutineScope? = null
        var resolver: PlaybackResourceResolver? = null
        val mediaClient = fixtureMediaClient(
            fixtureBytes, requests, events, firstHttpPlaybackRequest,
            slowPath, slowSource.id, slowStarted, slowRelease,
        )
        fastResourceUrl.set(fastUrl)

        fun mark(name: String, detail: String = "") {
            events += Event(name, System.nanoTime(), detail)
        }

        fun timeline(): String = events.sortedBy(Event::atNs).joinToString("\n") { event ->
            val elapsedMs = ((event.atNs - startNs.get()).coerceAtLeast(0L)) / 1_000_000L
            "+${elapsedMs}ms ${event.name}${event.detail.takeIf(String::isNotBlank)?.let { " [$it]" }.orEmpty()}"
        }

        val routing = fixtureRouting(
            platformOrder = { listOf(MusicProvider.QQ) },
            usable = { false },
            customSources = { listOf(slowSource, fastSource) },
        ) { origin, requested, _ ->
            val id = requireNotNull(origin.scriptId)
            candidateCalls.incrementAndGet()
            mark("candidate.started", "source=$id token=${origin.requestedToken ?: "128k"}")
            val audio = try {
                requireNotNull(lx.audioResource(
                    id = id,
                    track = track,
                    quality = origin.requestedQuality ?: requested.quality,
                    exact = origin.resourceDiscovery,
                    pinnedProvider = origin.customProvider ?: MusicProvider.QQ,
                    pinnedToken = origin.requestedToken,
                    allowedProviders = setOf(MusicProvider.QQ),
                    allowActualQualityMismatch = origin.resourceDiscovery,
                    resourceDiscovery = origin.resourceDiscovery,
                    requestPriority = if (origin.resourceDiscovery) LxRequestPriority.Probe else LxRequestPriority.Playback,
                    requiredResourceIdentity = origin.resourceIdentity,
                    requestContext = origin.requestContext,
                    mediaHttpClient = mediaClient,
                )) { "fixture source returned no verified resource: $id" }
            } finally {
                if (id == slowSource.id) {
                    mark("candidate.finished", "source=$id")
                    slowFinished.countDown()
                }
            }
            val identity = audio.resourceIdentity ?: audioResourceIdentity(audio)
            val verifiedAudio = audio.copy(resourceIdentity = identity)
            val resolvedOrigin = origin.copy(
                customProvider = MusicProvider.QQ,
                matchedTrackId = verifiedAudio.matchedTrackId,
                requestedQuality = verifiedAudio.requestedQuality,
                requestedToken = verifiedAudio.requestedToken,
                verifiedQuality = verifiedAudio.quality,
                resourceIdentity = identity,
            )
            mark("candidate.verified", "source=$id token=${verifiedAudio.requestedToken} actual=${verifiedAudio.quality} full=${verifiedAudio.verified}")
            if (id == fastSource.id) fastVerified.countDown()
            ResolvedPlayback(resolvedOrigin, verifiedAudio, preference = requested, accepted = listOfNotNull(verifiedAudio.quality))
        }

        val audioCache = StreamingAudioCache.obtain(context)
        val playbackResolver = PlaybackResourceResolver(
            context = context,
            preferences = settings,
            audioCache = audioCache,
            qishuiAudio = QishuiAudioCache(context.cacheDir),
            lx = lx,
            routing = routing,
            playbackPreference = { preference },
            recoveryFor = { null },
        )
        resolver = playbackResolver

        try {
            val item = track.mediaItem()
            val resourceId = requireNotNull(item.playbackResourceId())
            val httpFactory = OkHttpDataSource.Factory(mediaClient).setUserAgent("Coda Android")
                .setDefaultRequestProperties(mapOf("X-Fixture-Playback" to "1"))
            val observedHttpFactory = DataSource.Factory {
                val delegate = httpFactory.createDataSource()
                object : DataSource by delegate {
                    private val firstRead = AtomicBoolean(false)
                    override fun open(dataSpec: DataSpec): Long {
                        mark("media3.datasource.open.start", "uri=${dataSpec.uri} position=${dataSpec.position} length=${dataSpec.length}")
                        return delegate.open(dataSpec).also { mark("media3.datasource.open.complete", "resolvedUri=${delegate.uri} length=$it") }
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = delegate.read(buffer, offset, length).also { count ->
                        if (count > 0 && firstRead.compareAndSet(false, true)) mark("media3.datasource.first-bytes", "bytes=$count uri=${delegate.uri}")
                    }
                    override fun close() {
                        try { delegate.close() } finally { mark("media3.datasource.close") }
                    }
                }
            }
            val upstream = DefaultDataSource.Factory(context, observedHttpFactory)
            val resolving = ResolvingDataSource.Factory(audioCache.factory(upstream)) { spec ->
                mark("resolver.started", "uri=${spec.uri} position=${spec.position} key=${spec.key?.take(100)}")
                val resolved = playbackResolver.resolve(spec)
                resolvedAtNs.compareAndSet(0L, System.nanoTime())
                resolutionCompleted.countDown()
                mark("resolver.completed", "uri=${resolved.uri} resource=$resourceId")
                resolved
            }

            playbackThread = HandlerThread("coda-playback-regression-media3").apply { start() }
            val handler = Handler(requireNotNull(playbackThread).looper)
            val playerReady = CompletableFuture<ExoPlayer>()
            handler.post {
                runCatching {
                    ExoPlayer.Builder(context)
                        .setLooper(handler.looper)
                        .setClock(Clock.DEFAULT)
                        .setRenderersFactory(object : DefaultRenderersFactory(context) {
                            override fun buildAudioSink(
                                context: Context,
                                enableFloatOutput: Boolean,
                                enableAudioTrackPlaybackParams: Boolean,
                            ): AudioSink = ProgressingAudioSink(requireNotNull(
                                super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams),
                            ), Clock.DEFAULT, audioSinkPlayCalls, audioSinkPositionUs)
                        })
                        .setMediaSourceFactory(DefaultMediaSourceFactory(resolving))
                        .setAudioAttributes(AudioAttributes.DEFAULT, false)
                        .build()
                }.onSuccess { playerReady.complete(it) }.onFailure { playerReady.completeExceptionally(it) }
            }
            player = playerReady.get(10, TimeUnit.SECONDS)
            val livePlayer = requireNotNull(player)
            startNs.set(System.nanoTime())
            mark("playback.requested", "track=${track.id} resource=$resourceId")
            handler.post {
                livePlayer.addAnalyticsListener(object : AnalyticsListener {
                    override fun onAudioDecoderInitialized(
                        eventTime: AnalyticsListener.EventTime,
                        decoderName: String,
                        initializedTimestampMs: Long,
                        initializationDurationMs: Long,
                    ) {
                        audioDecoderName.compareAndSet(null, decoderName)
                        mark("media3.audio-decoder-initialized", "decoder=$decoderName durationMs=$initializationDurationMs")
                    }
                })
                livePlayer.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        val label = when (playbackState) {
                            Player.STATE_IDLE -> "IDLE"
                            Player.STATE_BUFFERING -> "BUFFERING"
                            Player.STATE_READY -> "READY"
                            Player.STATE_ENDED -> "ENDED"
                            else -> playbackState.toString()
                        }
                        mark("media3.state", label)
                        if (playbackState == Player.STATE_READY) {
                            readyCount.incrementAndGet()
                            firstReady.countDown()
                            if (sourceSwitch?.preparing == true && manualReadyAtNs.compareAndSet(0L, System.nanoTime())) {
                                mark("manual-switch.media3-ready")
                            }
                            val currentId = livePlayer.currentMediaItem?.playbackResourceId()
                            val stream = playbackResolver.lookup(currentId)
                            val expectedDuration = stream?.origin?.track?.duration ?: 0L
                            val complete = stream != null && !stream.audio.preview &&
                                (expectedDuration <= 0L || PlaybackDuration.matches(expectedDuration, livePlayer.duration))
                            sourceSwitch?.takeIf { it.preparing }?.prepared(currentId, complete)
                        }
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        mark("media3.isPlaying", isPlaying.toString())
                        if (isPlaying) {
                            when (playingCount.incrementAndGet()) {
                                1 -> firstPlaying.countDown()
                                else -> {
                                    manualPlayingAtNs.compareAndSet(0L, System.nanoTime())
                                    mark("manual-switch.isPlaying-restored")
                                    manualPlaying.countDown()
                                }
                            }
                        }
                    }

                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        playerFailure.set(error)
                        mark("media3.error", "${error.errorCodeName}: ${error.message}")
                    }
                })
                livePlayer.repeatMode = Player.REPEAT_MODE_ONE
                livePlayer.setMediaItem(item)
                livePlayer.prepare()
                livePlayer.play()
            }

            assertTrue("fast verified candidate was not produced; ${timeline()}", fastVerified.await(20, TimeUnit.SECONDS))
            assertTrue("slow candidate was not in flight with the fast candidate; ${timeline()}", slowStarted.await(5, TimeUnit.SECONDS))
            assertTrue("ordinary route waited for an unresolved slow candidate; error=${playerFailure.get()}\n${timeline()}",
                resolutionCompleted.await(EXPECTED_FAST_RESOLUTION_BUDGET_MS, TimeUnit.MILLISECONDS))
            slowRelease.countDown()
            assertTrue("slow candidate did not finish after release; ${timeline()}", slowFinished.await(5, TimeUnit.SECONDS))
            assertTrue("Media3 never reached STATE_READY; error=${playerFailure.get()}\n${timeline()}", firstReady.await(20, TimeUnit.SECONDS))
            assertTrue("Media3 never reported isPlaying=true; error=${playerFailure.get()}\n${timeline()}", firstPlaying.await(10, TimeUnit.SECONDS))

            advancePlayerLooper(50L)
            val positionBaseline = onPlayerThread(handler) { livePlayer.currentPosition }
            mark("media3.position-baseline", "positionMs=$positionBaseline")
            positionAt500.set(positionBaseline)
            val progressDeadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (positionAt500.get() - positionBaseline < 500L && System.nanoTime() < progressDeadlineNs) {
                advancePlayerLooper(50L)
                val position = onPlayerThread(handler) { livePlayer.currentPosition }
                positionAt500.set(position)
                mark("media3.position-sampled", "positionMs=$position deltaMs=${position - positionBaseline}")
                if (position - positionBaseline < 500L) Thread.sleep(5L)
            }
            val measuredProgressMs = positionAt500.get() - positionBaseline
            assertTrue("Media3 playback position did not advance by 500ms; baseline=${positionBaseline}ms " +
                "player=${positionAt500.get()}ms delta=${measuredProgressMs}ms " +
                "sink=${audioSinkPositionUs.get()}us sinkPlayCalls=${audioSinkPlayCalls.get()} " +
                "error=${playerFailure.get()}\n${timeline()}",
                measuredProgressMs >= 500L)

            val autoStream = requireNotNull(playbackResolver.lookup(resourceId))
            assertEquals("automatic play must keep the first candidate that meets the target", fastSource.id, autoStream.origin.scriptId)
            assertEquals("actual media quality must beat the request-token label", AudioQuality.HiRes, autoStream.audio.quality)
            assertEquals("128k", autoStream.audio.requestedToken)
            assertTrue("the real LxSource probe must request the fast fixture URL",
                requests.any { it.url.toString() == fastUrl })
            assertTrue("the losing slow candidate must finish independently after the verified fast resource resolves",
                events.any { it.name == "candidate.finished" && it.detail.contains(slowSource.id) })
            assertEquals("fast verified stream must remain available after the other candidate fails",
                fastSource.id, requireNotNull(playbackResolver.lookup(resourceId)).origin.scriptId)
            assertTrue("Media3 must read bytes from the verified URI", events.any { it.name == "media3.datasource.first-bytes" })
            assertTrue("Media3 audio decoder initialization was not observed; error=${playerFailure.get()}\n${timeline()}",
                !audioDecoderName.get().isNullOrBlank())
            assertTrue("audio sink never started playback; calls=${audioSinkPlayCalls.get()}", audioSinkPlayCalls.get() > 0)
            assertTrue("position must advance, not merely remain in STATE_READY",
                measuredProgressMs >= 500L)

            val manualPreference = preference.copy(exact = true)
            val manuallySelected = routing.custom(
                original = track,
                script = fastSource.id,
                preference = manualPreference,
                exactProvider = MusicProvider.QQ,
                exactToken = "128k",
                resourceDiscovery = true,
            )
            assertEquals(AudioQuality.HiRes, manuallySelected.audio.quality)
            assertEquals("128k", manuallySelected.audio.requestedToken)
            val callsAfterDiscovery = candidateCalls.get()
            val fastProbePath = "/$suffix-fast/128k.flac"
            val probeRequestsBeforePlaybackStreams = requests.count { it.url.encodedPath == fastProbePath && it.header("X-Fixture-Playback") == null }
            // This is the unresolved manual discovery request; the verified audio carries the resulting identity.
            val manualThroughPlaybackStreams = PlaybackStreams.resolve(
                origin = manuallySelected.origin.copy(resourceIdentity = null),
                quality = manualPreference.quality,
                highest = false,
                lx = lx,
                qishuiCache = QishuiAudioCache(context.cacheDir),
                exactCustom = true,
            )
            assertTrue("manual discovery must retain a verified resource identity",
                !manuallySelected.audio.resourceIdentity.isNullOrBlank())
            assertEquals("PlaybackStreams must return the already verified resource identity",
                manuallySelected.audio.resourceIdentity, manualThroughPlaybackStreams.audio.resourceIdentity)
            assertEquals("PlaybackStreams must reuse the Lx verified-resource cache without re-probing",
                probeRequestsBeforePlaybackStreams, requests.count { it.url.encodedPath == fastProbePath && it.header("X-Fixture-Playback") == null })
            val manualDone = CompletableFuture<String?>()
            val switchId = requireNotNull(item.playbackResourceId())
            val transport = object : SourceSwitchTransport {
                override fun current(): SourceSwitchCursor? = onPlayerThread(handler) {
                    val currentId = livePlayer.currentMediaItem?.playbackResourceId() ?: return@onPlayerThread null
                    SourceSwitchCursor(currentId, livePlayer.contentPosition.coerceAtLeast(0L), livePlayer.playWhenReady,
                        livePlayer.playbackState == Player.STATE_READY)
                }

                override fun attachment(audio: ResolvedPlayback): SourceAttachment {
                    val replacement = track.mediaItem()
                    val replacementId = requireNotNull(replacement.playbackResourceId())
                    return SourceAttachment(replacementId) { offset ->
                        playbackResolver.prepare(replacementId, audio)
                        onPlayerThread(handler) {
                            livePlayer.stop()
                            livePlayer.setMediaItem(replacement)
                            livePlayer.seekTo(offset)
                            livePlayer.playWhenReady = false
                            livePlayer.prepare()
                        }
                    }
                }

                override fun restore(cursor: SourceSwitchCursor) {
                    onPlayerThread(handler) {
                        livePlayer.stop()
                        livePlayer.setMediaItem(item)
                        livePlayer.seekTo(cursor.position)
                        livePlayer.playWhenReady = cursor.playing
                        livePlayer.prepare()
                    }
                }

                override fun finish(playing: Boolean) {
                    onPlayerThread(handler) { livePlayer.playWhenReady = playing }
                }
            }
            switchScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val switch = PlaybackSourceSwitch(switchScope!!, onChange = {})
            sourceSwitch = switch
            manualSwitchStartedAtNs.set(System.nanoTime())
            mark("manual-switch.requested", "source=${fastSource.id} token=128k")
            switch.start(
                id = switchId,
                transport = transport,
                find = { manualThroughPlaybackStreams },
                validate = playbackResolver::validate,
                unchanged = { false },
                attempted = { it.audio.quality == AudioQuality.HiRes },
                retry = false,
                success = { "manual resource reached Media3 READY" },
                done = { manualDone.complete(it) },
            )
            // Media3 schedules delayed renderer work when seeking into the replacement.
            // A blocking get alone freezes Robolectric's clock until the real prepare timeout.
            val manualDeadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
            while (!manualDone.isDone && System.nanoTime() < manualDeadlineNs) {
                advancePlayerLooper(10L)
                Thread.sleep(5)
            }
            assertEquals("manual resource should commit only after Media3 prepared it", "manual resource reached Media3 READY",
                manualDone.get(15, TimeUnit.SECONDS))
            assertTrue("playWhenReady=true was not restored after manual replacement; ${timeline()}",
                manualPlaying.await(10, TimeUnit.SECONDS))
            val manualPlayingIntent = onPlayerThread(handler) { livePlayer.playWhenReady }
            assertTrue("manual replacement lost the original playWhenReady intent", manualPlayingIntent)
            assertEquals("manual attachment must reuse the verified discovery result rather than probe again",
                callsAfterDiscovery, candidateCalls.get())

            val initialResolutionMs = (resolvedAtNs.get() - startNs.get()) / 1_000_000L
            val firstReadyMs = events.firstOrNull { it.name == "media3.state" && it.detail == "READY" }
                ?.let { (it.atNs - startNs.get()) / 1_000_000L }
            val firstPlayingMs = events.firstOrNull { it.name == "media3.isPlaying" && it.detail == "true" }
                ?.let { (it.atNs - startNs.get()) / 1_000_000L }
            val position500Ms = events.firstOrNull { it.name == "media3.position-sampled" }
                ?.let { (it.atNs - startNs.get()) / 1_000_000L }
            val manualReadyMs = manualReadyAtNs.get().takeIf { it > 0L }
                ?.let { (it - manualSwitchStartedAtNs.get()) / 1_000_000L }
            val manualPlayingMs = manualPlayingAtNs.get().takeIf { it > 0L }
                ?.let { (it - manualSwitchStartedAtNs.get()) / 1_000_000L }
            println("PLAYBACK_DIAGNOSTIC_TIMELINE\n${timeline()}")
            println("PLAYBACK_DIAGNOSTIC_METRICS click->resolve=${initialResolutionMs}ms, " +
                "click->STATE_READY=${firstReadyMs}ms, click->isPlaying=${firstPlayingMs}ms, " +
                "click->500ms-position=${position500Ms}ms, measuredProgress=${measuredProgressMs}ms, " +
                "manual->STATE_READY=${manualReadyMs}ms, " +
                "manual->isPlaying=${manualPlayingMs}ms, readyEvents=${readyCount.get()}, playingEvents=${playingCount.get()}, " +
                "actualQuality=${autoStream.audio.quality}, token=${autoStream.audio.requestedToken}, " +
                "decoder=${audioDecoderName.get()}, sinkPlayCalls=${audioSinkPlayCalls.get()}, " +
                "probeRange=${requests.firstOrNull { it.url.encodedPath == fastProbePath }?.header("Range")}, " +
                "probeAuthorizationPresent=${requests.firstOrNull { it.url.encodedPath == fastProbePath }?.header("Authorization") != null}, " +
                "playbackRange=${firstHttpPlaybackRequest.get()?.header("Range")}, " +
                "playbackAuthorizationPresent=${firstHttpPlaybackRequest.get()?.header("Authorization") != null}")

            assertNotNull("HTTP media playback request was not observed", firstHttpPlaybackRequest.get())
            assertEquals("Media3 must open the exact URL verified by the candidate probe",
                fastResourceUrl.get(), firstHttpPlaybackRequest.get()?.url?.toString())
            assertTrue("ordinary playback should not wait for the full slow-candidate grace window: ${initialResolutionMs}ms\n${timeline()}",
                initialResolutionMs < EXPECTED_FAST_RESOLUTION_BUDGET_MS)
            assertTrue("must measure through Media3 STATE_READY and real playback progress", firstReadyMs != null &&
                firstPlayingMs != null && position500Ms != null)
            assertTrue("must emit manual-switch READY and isPlaying timing markers", manualReadyMs != null && manualPlayingMs != null)
        } finally {
            slowRelease.countDown()
            sourceSwitch?.close()
            switchScope?.cancel()
            resolver?.releaseAllLeases()
            player?.let { live ->
                playbackThread?.let { thread ->
                    onPlayerThread(Handler(thread.looper)) { live.release() }
                } ?: live.release()
            }
            playbackThread?.quitSafely()
            println("PLAYBACK_DIAGNOSTIC_FINAL\n${timeline()}")
        }
    }

    private suspend fun installSource(lx: LxSource, name: String, mediaUrl: String, expectedSongId: String): CustomAudioSource {
        val script = """
            /*
            @name $name
            @version 1
            */
            lx.on(lx.EVENT_NAMES.request, command => {
              const info = command.info && command.info.musicInfo
              if (command.source !== 'tx' || command.action !== 'musicUrl' ||
                  command.info.type !== '128k' || !info || info.source !== 'tx' ||
                  info.songmid !== '$expectedSongId') {
                throw new Error('fixture received an unexpected music identity')
              }
              return '$mediaUrl'
            })
            lx.send(lx.EVENT_NAMES.inited, { sources: { tx: {
              type: 'music', actions: ['musicUrl'], qualitys: ['128k']
            } } })
        """.trimIndent()
        assertEquals(1, lx.importData(script))
        val imported = lx.sources.value.last()
        sourceIds += imported.id
        lx.grantOrigins(imported.id, listOf(MEDIA_ORIGIN))
        withTimeout(10_000L) {
            lx.sources.first { rows -> rows.any { it.id == imported.id && it.capabilities["tx"] == listOf("128k") } }
        }
        return requireNotNull(lx.find(imported.id))
    }

    private fun fixtureMediaClient(
        bytes: ByteArray,
        seen: MutableList<Request>,
        events: MutableList<Event>,
        firstPlaybackRequest: AtomicReference<Request?>,
        slowPath: String,
        slowSourceId: String,
        slowStarted: CountDownLatch,
        slowRelease: CountDownLatch,
    ): OkHttpClient = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
        val request = chain.request()
        seen += request
        if (request.url.host != MEDIA_HOST || request.url.scheme != "https") {
            throw IOException("unexpected fixture URL ${request.url}")
        }
        if (request.url.encodedPath == slowPath) {
            events += Event("candidate.probe.started", System.nanoTime(), "source=$slowSourceId url=${request.url}")
            slowStarted.countDown()
            if (!slowRelease.await(20, TimeUnit.SECONDS)) throw IOException("fixture slow-candidate gate timed out")
            events += Event("candidate.failed", System.nanoTime(), "source=$slowSourceId simulated probe failure after fast resolution")
            throw IOException("fixture slow candidate failed after the fast result")
        }
        val isPlaybackRequest = request.header("X-Fixture-Playback") != null
        if (isPlaybackRequest && firstPlaybackRequest.compareAndSet(null, request)) {
            events += Event("http.playback.request", System.nanoTime(),
                "${request.method} ${request.url.encodedPath} range=${request.header("Range")} ua=${request.header("User-Agent")}")
        } else if (!isPlaybackRequest && request.url.encodedPath.endsWith("/128k.flac")) {
            // Exercise a genuinely in-flight loser. Scheduling the slow worker first
            // is insufficient: a fast response can cancel it before the HTTP call.
            if (!slowStarted.await(EXPECTED_FAST_RESOLUTION_BUDGET_MS, TimeUnit.MILLISECONDS)) {
                throw IOException("fixture did not observe both candidate probes within the resolution budget")
            }
            events += Event("candidate.probe.http", System.nanoTime(),
                "${request.method} ${request.url.encodedPath} range=${request.header("Range")} authorizationPresent=${request.header("Authorization") != null}")
        }
        val range = request.header("Range")
        if (range == null) {
            return@Interceptor Response.Builder()
                .request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "audio/flac")
                .header("Content-Length", bytes.size.toString())
                .body(bytes.toResponseBody("audio/flac".toMediaType())).build()
        }
        val parsed = Regex("^bytes=(\\d*)-(\\d*)$").matchEntire(range)
            ?: throw IOException("unexpected Range header $range")
        val start = parsed.groupValues[1].toLongOrNull()
            ?: (bytes.size - (parsed.groupValues[2].toLongOrNull() ?: 0L)).coerceAtLeast(0L)
        val end = parsed.groupValues[2].toLongOrNull()?.takeIf { parsed.groupValues[1].isNotEmpty() }
            ?.coerceAtMost(bytes.lastIndex.toLong()) ?: bytes.lastIndex.toLong()
        if (start > end || start >= bytes.size) {
            return@Interceptor Response.Builder()
                .request(request).protocol(Protocol.HTTP_1_1).code(416).message("Range Not Satisfiable")
                .header("Content-Range", "bytes */${bytes.size}")
                .body(ByteArray(0).toResponseBody("audio/flac".toMediaType())).build()
        }
        val from = start.toInt()
        val toExclusive = end.toInt() + 1
        val body = bytes.copyOfRange(from, toExclusive)
        Response.Builder()
            .request(request).protocol(Protocol.HTTP_1_1).code(206).message("Partial Content")
            .header("Content-Type", "audio/flac")
            .header("Content-Length", body.size.toString())
            .header("Content-Range", "bytes $from-${toExclusive - 1}/${bytes.size}")
            .body(body.toResponseBody("audio/flac".toMediaType())).build()
    }).build()

    private fun <T> onPlayerThread(handler: Handler, block: () -> T): T {
        if (Looper.myLooper() == handler.looper) return block()
        val result = CompletableFuture<T>()
        handler.post {
            runCatching(block).onSuccess { result.complete(it) }.onFailure { result.completeExceptionally(it) }
        }
        return result.get(10, TimeUnit.SECONDS)
    }

    private fun advancePlayerLooper(durationMs: Long) {
        ShadowSystemClock.advanceBy(durationMs, TimeUnit.MILLISECONDS)
        // ExoPlayer owns and retires its background loopers on stop. Only the main
        // looper is paused in this test, and advancing the clock wakes the other threads.
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private class ProgressingAudioSink(
        delegate: AudioSink,
        private val clock: Clock,
        private val playCalls: AtomicInteger,
        private val positionUs: AtomicLong,
    ) : ForwardingAudioSink(delegate) {
        private var basePositionUs = 0L
        private var playingSinceMs = 0L
        private var playing = false

        override fun play() {
            if (!playing) playingSinceMs = clock.elapsedRealtime()
            playing = true
            playCalls.incrementAndGet()
            super.play()
        }

        override fun pause() {
            capturePosition()
            playing = false
            super.pause()
        }

        override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
            val elapsedPositionUs = if (playing) {
                basePositionUs + (clock.elapsedRealtime() - playingSinceMs).coerceAtLeast(0L) * 1_000L
            } else basePositionUs
            return maxOf(super.getCurrentPositionUs(sourceEnded), elapsedPositionUs).also(positionUs::set)
        }

        override fun flush() {
            basePositionUs = 0L
            playingSinceMs = clock.elapsedRealtime()
            super.flush()
        }

        override fun reset() {
            basePositionUs = 0L
            playing = false
            super.reset()
        }

        private fun capturePosition() {
            val positionUs = getCurrentPositionUs(false)
            if (positionUs >= 0L) basePositionUs = positionUs
        }
    }

    private companion object {
        const val MEDIA_HOST = "playback-regression.example"
        const val MEDIA_ORIGIN = "https://$MEDIA_HOST"
        const val FLAC_FIXTURE = "/third-party-download-playback-e2e.flac"
        const val EXPECTED_FAST_RESOLUTION_BUDGET_MS = 2_200L
    }
}
