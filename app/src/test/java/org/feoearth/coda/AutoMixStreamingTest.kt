// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.media.AudioTrack
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Looper
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation
import org.robolectric.shadows.ShadowMediaExtractor
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.shadows.ShadowMediaCodecList

// The Android native extractor is unavailable on the JVM. Supply it precisely the PCM
// from the committed RIFF prefix. Robolectric's default MediaDataSource map conflates files.
@Implements(MediaExtractor::class)
class MixWaveExtractor : ShadowMediaExtractor() {
    @Implementation
    override fun setDataSource(mediaDataSource: MediaDataSource) {
        val header = ByteArray(44)
        require(mediaDataSource.readAt(0, header, 0, 44) == 44 && String(header, 0, 4) == "RIFF")
        val pcm = ByteArray(minOf(96 * 176400L, mediaDataSource.size - 44).toInt())
        var n = 0
        while (n < pcm.size) {
            val size = mediaDataSource.readAt(44L + n, pcm, n, pcm.size - n)
            require(size > 0)
            n += size
        }
        val key = "mix-${System.identityHashCode(mediaDataSource)}"
        addTrack(org.robolectric.shadows.util.DataSource.toDataSource(key),
            MediaFormat.createAudioFormat("audio/raw", 44100, 2), pcm)
        super.setDataSource(key)
    }
}

/** No live platform or paid endpoint. Real resolver, Media3 cache, progressive loading,
 * two ExoPlayers, playback clocks and transfer at the first hole. The upstream and device are fixtures. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ClockedPcmTrack::class])
@androidx.annotation.OptIn(UnstableApi::class)
class AutoMixStreamingTest {
    @Config(shadows = [ClockedPcmTrack::class, MixWaveExtractor::class])
    @Test fun coldFixedFadeResolvesAndPlaysWithoutAnalysisOrDuplicatePrefix() = MixStreamFixture.play(false)
    @Test fun pauseAndSeekBeforeMidpointRetainsOutgoing() = MixStreamFixture.play(true, seekAt = 20)
    @Test fun pauseAndSeekAfterMidpointRetainsIncoming() = MixStreamFixture.play(true, seekAt = 70)
    @Test fun promotedDeckReservesNextOccurrenceBeforeRestoringTimeline() =
        MixStreamFixture.play(false, cacheEnabled = false, chain = true)
    @Test fun failedStandbyUnblocksTheOriginalPlaylistAndReusesTheLookup() =
        MixStreamFixture.play(false, failStandby = true)
    @Config(shadows = [ClockedPcmTrack::class, MixWaveExtractor::class])
    @Test fun smartUsesCommittedIncomingPrefixWithoutAnotherStream() = MixStreamFixture.play(false, smart = true)
    @Test fun coldWithCacheDisabled() = MixStreamFixture.play(false, cacheEnabled = false)
    @Test fun completelyCachedStreamsMixWithOnlineAnalysisDisabled() = MixStreamFixture.play(true)
}

@androidx.annotation.OptIn(UnstableApi::class)
internal object MixStreamFixture {
    fun play(warm: Boolean, offlineSource: String? = null, paidSource: String? = null, cacheEnabled: Boolean = true,
             recordings: RecordingServer? = null, smart: Boolean = false, seekAt: Int? = null,
             defaultOptions: Boolean = false, chain: Boolean = false, matchTempo: Boolean = false,
             failStandby: Boolean = false) {
        val app = RuntimeEnvironment.getApplication()
        val prefs = Library(app).preferences
        prefs.edit().clear().putBoolean(MIX_ENABLED, true).putBoolean(MIX_NORMALIZE, false)
            .putString(MIX_METHOD, (if (smart) MixMethod.Smart else MixMethod.Crossfade).name)
            .apply {
                if (smart && !defaultOptions) putInt(MIX_CONFIDENCE, 36).putInt(MIX_BARS, 4).putInt(MIX_EARLY, 0)
            }
            .putBoolean(MIX_ONLINE, smart).putBoolean("alternate-streams", false).putBoolean("enable-audio-cache", cacheEnabled).commit()
        StreamingAudioCache.resetForTests()
        val cache = StreamingAudioCache.obtain(app).also { it.clear() }
        val waves = recordings?.waves ?: buildMap {
            put("1111", if (smart) mixWave(48, 900, true) else mixWave(48, 700))
            put("2222", if (smart) mixWave(95, 900, true) else mixWave(if (chain) 23 else 95, 1400))
            if (chain) put("3333", mixWave(48, 2100))
        }
        val store = OfflineStore.obtain(app)
        val lx = LxSource.obtain(app)
        val queue = waves.keys.mapIndexed { i, id ->
            val track = Track(if (paidSource == null) id else "qq:$id", "音频 $i", "Coda",
                duration = (waves.getValue(id).size - 44L) * 1000 / 176400)
            if (offlineSource == null) track.mediaItem() else {
                // Netease queue items mapped to the QQ recording in the authorized download.
                val file = store.stagingFile("mix-$id").also { it.writeBytes(waves.getValue(id)) }
                store.commit(OfflineScope.CUSTOM_SOURCE, track, file, OfflineAudioQualityMeta(
                    AudioQuality.Lossless, mime = "audio/wav", sampleRate = 44100, bitDepth = 16,
                    channels = 2, durationMs = track.duration, sourceId = offlineSource,
                    sourcePlatform = MusicProvider.QQ, matchedTrackId = "qq:$id",
                    sourceRevision = requireNotNull(lx.sourceRevision(offlineSource)), requestedToken = "flac"))
                QueueSlot(QueueSlot.newId(), track, intent = PlaybackIntent.Download,
                    offlineScope = OfflineScope.CUSTOM_SOURCE).toMediaItem()
            }
        }
        val reads = CopyOnWriteArrayList<Pair<String, Long>>()
        val lookups = AtomicInteger()
        val provider = if (paidSource == null) MusicProvider.Netease else MusicProvider.QQ
        val routing = fixtureRouting(platformOrder = { listOf(provider) }, usable = { true },
            customSources = { lx.sources.value.filter { it.id == paidSource } }) { origin, requested, _ ->
            lookups.incrementAndGet()
            val track = origin.track
            val id = track.id.removePrefix("qq:")
            val audio = OfficialAudio(URI("https://media.example.com/$id"), AudioQuality.Lossless,
                bytes = waves.getValue(id).size.toLong(), verification = AudioVerification.Verified,
                fileId = "fixture-$id", specification = AudioSpecification("audio/raw", 44100, 16, 2),
                durationMs = track.duration, durationEvidence = AudioHeader.DurationEvidence.Actual)
            if (paidSource == null) ResolvedPlayback(origin, audio, preference = requested)
            else ResolvedPlayback(origin.copy(customProvider = provider, matchedTrackId = track.id,
                requestedQuality = requested.quality, requestedToken = "flac", verifiedQuality = AudioQuality.Lossless,
                resourceIdentity = "fixture-$id"), audio.copy(sourceId = paidSource, sourcePlatform = "tx",
                matchedTrackId = track.id, sourceRevision = lx.sourceRevision(paidSource),
                requestedQuality = requested.quality, requestedToken = "flac", resourceIdentity = "fixture-$id"),
                preference = requested)
        }
        val scheduler = PlaybackResolutionScheduler(routing)
        val mode = if (paidSource == null) PlaybackSourceMode.Official else PlaybackSourceMode.ThirdParty
        val preference = { PlaybackPreference(AudioQuality.Lossless, false, sourceMode = mode) }
        val resolver = PlaybackResourceResolver(app, prefs, cache, QishuiAudioCache(app.cacheDir),
            lx, routing, preference, { null }, offlineAudioProbe = { uri, duration ->
                OfficialAudio(uri, AudioQuality.Lossless, bytes = java.io.File(uri).length(),
                    verification = AudioVerification.Verified, specification = AudioSpecification("audio/raw", 44100, 16, 2),
                    durationMs = duration, durationEvidence = AudioHeader.DurationEvidence.Actual)
            }, offlineSupportsDecoder = { it.mime == "audio/raw" }, scheduler = scheduler)
        val upstream = DataSource.Factory {
            SelectedDataSource { request ->
                if (request.uri.scheme == "file") return@SelectedDataSource DefaultDataSource.Factory(app) to request
                val id = requireNotNull(request.uri.lastPathSegment)
                reads.add(id to request.position)
                if (failStandby && id == "2222" && reads.count { it.first == id } == 1)
                    throw java.io.FileNotFoundException("standby interrupted before first byte")
                if (recordings == null) DataSource.Factory { ByteArrayDataSource(waves.getValue(id)) } to request
                else recordings.upstream to request.withUri(recordings.uri(id))
            }
        }
        val source = ResolvingDataSource.Factory(cache.factory(upstream), ResolvingDataSource.Resolver(resolver::resolve))
        val decks = mutableListOf<ExoPlayer>()
        fun build(bus: MixBus): ExoPlayer {
            val factory = MixDeckSource(bus, source, ResolvingDataSource.Factory(
                cache.factory(upstream, joinWriter = true), ResolvingDataSource.Resolver(resolver::resolveStandby)))
            val renderers = object : DefaultRenderersFactory(app) {
                override fun buildAudioSink(context: Context, enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean): AudioSink =
                    SpectrumAudioSink(DefaultAudioSink.Builder(context).build(), null, bus)
            }
            return ExoPlayer.Builder(app, renderers).setMediaSourceFactory(DefaultMediaSourceFactory(factory)).build().also(decks::add)
        }
        val devices = ConcurrentHashMap.newKeySet<AudioTrack>()
        val audible = ConcurrentHashMap.newKeySet<AudioTrack>()
        val listener = ShadowAudioTrack.OnAudioDataWrittenListener { device, data, _ ->
            devices.add(device)
            if (data.any { it.toInt() != 0 }) audible.add(device)
        }
        ShadowAudioTrack.addAudioDataListener(listener)
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder().setName("OMX.google.raw.decoder").setIsEncoder(false)
            .setCapabilities(MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                .setMediaFormat(MediaFormat.createAudioFormat("audio/raw", 44100, 2)).build()).build())
        MediaCodecUtil.clearDecoderInfoCache()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val bus = MixBus()
        var primary = MixDeck(build(bus), bus)
        var prefix = 0L
        var promoted = 0
        var atSeam = -1
        val decoder = MixDecoder(app, cache, resolver, smart)
        val engine = AutoMixEngine(scope, prefs, primary, decoder, ::build, { deck ->
            prefix = decoder.binding(queue[1])?.cacheKey?.let(cache::prefixBytes) ?: 0
            primary.bus.primary = false
            primary = deck
            primary.bus.primary = true
            atSeam = MixMonitor.progress.value?.percent ?: -1
            promoted++
            assertEquals(queue[promoted].queueSlotId(), deck.player.currentMediaItem?.queueSlotId())
        }, { false })
        try {
            if (warm && offlineSource == null) {
                val buffer = ByteArray(64 * 1024)
                for (item in queue) {
                    val config = requireNotNull(item.localConfiguration)
                    val request = DataSpec.Builder().setUri(config.uri).setKey(config.customCacheKey).build()
                    val loader = source.createDataSource()
                    try {
                        loader.open(request)
                        while (loader.read(buffer, 0, buffer.size) > 0) Unit
                    } finally {
                        loader.close()
                    }
                    assertTrue(cache.isCompletelyCached(requireNotNull(decoder.binding(item)?.cacheKey)))
                }
                assertEquals(2, reads.size)
                reads.clear()
            }
            primary.player.setMediaItems(queue, 0, if (chain || failStandby) 31000 else if (warm) 32000 else if (smart || recordings != null) 0 else 12000)
            primary.player.prepare()
            primary.player.play()
            val main = shadowOf(Looper.getMainLooper())
            val states = linkedSetOf<String>()
            var overlap = 0
            val progress = mutableSetOf<Int>()
            var gains = false
            var rates = false
            val count = if (chain) 2 else 1
            var completed = 0
            for (step in 0 until 6600) {
                main.idleFor(10, TimeUnit.MILLISECONDS)
                // Give the real Media3 loader and renderer time to run between virtual clock steps.
                Thread.sleep(if (devices.size >= 2) 4 else 2)
                MixMonitor.progress.value?.let {
                    // Media3 can advance across several percent in a single position update.
                    // Verify the first observed crossing, including every tick before promotion.
                    assertEquals(completed + if (it.percent < 50) 0 else 1, promoted)
                    progress.add(it.percent)
                    if (it.percent in 30..70 && decks.size == 2 &&
                        decks[0].playbackParameters.speed > 1.005f && decks[1].playbackParameters.speed < .995f)
                        rates = true
                    if (seekAt != null && it.percent >= seekAt) {
                        val keep = if (seekAt < 50) 0 else 1
                        assertEquals(keep, promoted)
                        primary.player.pause()
                        repeat(30) { main.idleFor(10, TimeUnit.MILLISECONDS); Thread.sleep(2) }
                        assertTrue(decks.none { player -> player.isPlaying })
                        assertEquals(it, MixMonitor.progress.value)
                        primary.player.seekTo(1000)
                        repeat(30) { main.idleFor(10, TimeUnit.MILLISECONDS); Thread.sleep(2) }
                        assertNull(MixMonitor.progress.value)
                        assertTrue(decks[1 - keep].isReleased)
                        assertSame(decks[keep], primary.player)
                        assertFalse(primary.player.isReleased)
                        assertEquals(queue[keep].queueSlotId(), primary.player.currentMediaItem?.queueSlotId())
                        assertEquals(1f, primary.player.volume, .001f)
                        assertEquals(1f, primary.player.playbackParameters.speed, .001f)
                        assertNull(primary.bus.frame)
                        assertTrue(MixMonitor.summary.value.contains("播放中断"))
                        assertTrue(reads.isEmpty())
                        return
                    }
                    if (it.percent in 30..70 && decks.size == 2 && decks.all { deck -> deck.volume in .01f..0.99f })
                        gains = true
                }
                if (MixMonitor.progress.value == null) completed = promoted
                states += MixMonitor.debug.value.substringBefore(" · ")
                if (audible.count { it.playState == AudioTrack.PLAYSTATE_PLAYING && it.playbackHeadPosition > 0 } >= 2)
                    overlap += 10
                if (failStandby && primary.player.currentMediaItemIndex == 1 && primary.player.currentPosition > 2000) break
                if (primary.player.playerError != null ||
                    promoted == count && primary.player.currentPosition > 9000 && MixMonitor.summary.value.contains("完成 $count/$count")) break
            }
            val report = "warm=$warm paid=${paidSource != null} downloaded=${offlineSource != null} states=$states heads=${devices.size} overlapMs=$overlap promoted=$promoted " +
                "smart=$smart seam=$atSeam steps=${progress.size} cachedAtSeam=$prefix lookups=$lookups opens=$reads pos=${primary.player.currentPosition} " +
                "error=${primary.player.playerError?.cause} ${MixMonitor.summary.value}"
            println(report)
            assertNull(report, seekAt)
            if (failStandby) {
                assertEquals(report, 2, decks.size)
                assertTrue(report, decks[1].isReleased)
                assertSame(report, decks[0], primary.player)
                assertEquals(report, 0, promoted)
                assertEquals(report, 0, overlap)
                assertEquals(report, 2, lookups.get())
                assertEquals(report, 2, reads.count { it.first == "2222" })
                assertEquals(report, 1, primary.player.currentMediaItemIndex)
                assertTrue(report, primary.player.isPlaying && primary.player.currentPosition > 2000)
                assertEquals(report, 1f, primary.player.volume, .001f)
                assertNull(report, MixMonitor.progress.value)
                return
            }
            if (chain) {
                assertTrue(report, MixMonitor.summary.value.contains("完成 2/2"))
                assertEquals(report, 3, lookups.get())
                assertEquals(report, listOf("2222" to 0L, "3333" to 0L), reads.filter { it.first != "1111" })
                assertEquals(report, 3, decks.size)
                assertTrue(report, decks.take(2).all { it.isReleased })
                assertEquals(report, 3, primary.player.mediaItemCount)
                assertEquals(report, 2, primary.player.currentMediaItemIndex)
                assertEquals(report, 2, promoted)
                assertNull(report, MixMonitor.progress.value)
                return
            }
            val total = waves.getValue("2222").size.toLong()
            if (offlineSource != null) {
                val binding = requireNotNull(decoder.binding(queue[1]))
                assertTrue(report, binding.offline && binding.origin.local)
                assertEquals(report, offlineSource, binding.origin.scriptId)
                assertEquals(report, "qq:2222", binding.origin.matchedTrackId)
                assertTrue(report, reads.isEmpty())
            } else if (warm) {
                assertEquals(report, total, prefix)
                assertEquals(report, paidSource, decoder.binding(queue[1])?.origin?.scriptId)
                assertTrue(report, reads.isEmpty())
            } else {
                assertTrue(report, prefix in 0..total)
                if (smart) {
                    assertTrue(report, MixMonitor.summary.value.contains("分析成功 2/2"))
                    if (recordings == null) {
                        assertTrue(report, prefix in 32L * 176400 until total)
                        assertTrue(report, MixMonitor.summary.value.contains("局部分析"))
                    }
                    val expected = if (defaultOptions) "分析置信度不足 → 回退交叉淡化" else "智能对拍"
                    assertTrue(report, MixMonitor.summary.value.contains(expected))
                } else assertTrue(report, MixMonitor.summary.value.contains("分析成功 0/0"))
                assertEquals(report, listOf("2222" to 0L), reads.filter { it.first == "2222" })
            }
            assertTrue(report, overlap >= 2500)
            if (matchTempo) assertTrue(report, rates)
            assertTrue(report, MixMonitor.summary.value.contains("完成 1/1"))
            assertEquals(report, 1, promoted)
            assertEquals(report, if (offlineSource == null) 2 else 0, lookups.get())
            assertEquals(report, if (recordings == null) 0 else 1, primary.bus.networkOpens.get())
            assertTrue(report, atSeam in 50..75 && progress.size >= 20 && gains)
            // A nonzero BeatNet entry seek can replace the prebuffered AudioTrack.
            assertEquals(report, 2, decks.size)
            assertTrue(report, audible.size >= 2)
            assertEquals(report, queue[1].queueSlotId(), primary.player.currentMediaItem?.queueSlotId())
            assertNull(report, MixMonitor.progress.value)
            assertTrue(report, decks.first().isReleased)
            assertEquals(report, 1f, primary.player.volume, .001f)
            assertEquals(report, 1f, primary.player.playbackParameters.speed, .001f)
            assertTrue(report, primary.player.isPlaying && primary.player.currentPosition > 9000)
        } finally {
            engine.close()
            primary.player.release()
            scope.cancel()
            val keys = queue.mapNotNull { decoder.binding(it)?.cacheKey }
            resolver.close()
            assertFalse(keys.any(cache::isPinned))
            scheduler.close()
            if (offlineSource != null) waves.keys.forEach { store.remove(OfflineScope.CUSTOM_SOURCE, it) }
            ShadowAudioTrack.removeAudioDataListener(listener)
            ShadowMediaCodecList.reset()
            MediaCodecUtil.clearDecoderInfoCache()
            StreamingAudioCache.resetForTests()
        }
    }
}
