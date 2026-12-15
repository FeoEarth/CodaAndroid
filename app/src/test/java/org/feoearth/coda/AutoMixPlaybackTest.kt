// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.media.AudioTrack
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.Process
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.shadows.ShadowMediaCodecList
import org.robolectric.shadows.ShadowMediaExtractor
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal fun mixWave(seconds: Int, marker: Int, beat: Boolean = false): ByteArray {
    val bytes = 44100 * 4 * seconds
    val data = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
    data.put("RIFF".toByteArray()).putInt(bytes + 36).put("WAVEfmt ".toByteArray()).putInt(16)
        .putShort(1).putShort(2).putInt(44100).putInt(176400).putShort(4).putShort(16)
        .put("data".toByteArray()).putInt(bytes)
    if (beat) {
        val kick = ShortArray(22050) { i ->
            val t = i / 44100.0
            (marker * 12 * exp(-t / .02) * sin(2 * PI * 55 * t)).toInt().toShort()
        }
        repeat(bytes / 4) { i ->
            val v = kick[i % kick.size]
            val sample = if (i / kick.size % 4 == 0) v else (.6 * v).toInt().toShort()
            data.putShort(sample).putShort(sample)
        }
        return data.array()
    }
    repeat(bytes / 2) { data.putShort((if (it % 100 < 50) marker else -marker).toShort()) }
    return data.array()
}

/** Real service, controller, progressive Media3 WAV extractor, two ExoPlayers and sink.
 * Only Android services, codecs, clock and the finite output devices are Robolectric shadows. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ClockedPcmTrack::class])
@androidx.annotation.OptIn(UnstableApi::class)
class AutoMixPlaybackTest {
    @Test fun serviceOverlapsTwoWavesAndPromotesTheSameQueueOccurrence() = play(false)
    @Test fun analyzedWavesMixWithoutSkippingTheirAttack() = play(true)

    @Test fun lateStartShortensOnlyTheAvailableOverlap() = play(false, late = true)
    @Test fun rhythmicTracksUseTheMeasuredBeatGrid() = play(true, beat = true)
    @Test fun explicitGaplessFallbackLeavesMedia3InCharge() = play(false, gapless = true)

    @Test fun endOfTrackTimerPreventsOverlapAndAdvancement() = play(false, stopAtEnd = true)

    private fun play(
        analyze: Boolean, beat: Boolean = false, gapless: Boolean = false, late: Boolean = false,
        stopAtEnd: Boolean = false,
    ) {
        val app = RuntimeEnvironment.getApplication()
        val prefs = Library(app).preferences
        prefs.edit().clear().putBoolean(MIX_ENABLED, true).putBoolean(MIX_NORMALIZE, false)
            .putInt(MIX_EARLY, if (beat) 0 else 4).putInt(MIX_BARS, if (beat) 4 else 8)
            .putString(MIX_FALLBACK, (if (gapless) MixFallback.Gapless else MixFallback.Crossfade).name)
            .putBoolean(MIX_AUDIO, true).putStringSet("music-guest-platforms-v1", emptySet()).commit()
        val files = (1..2).map { marker ->
            File.createTempFile("automix", ".wav", app.cacheDir).also { it.writeBytes(mixWave(48, if (beat) 900 else 700 * marker, beat)) }
        }
        // Robolectric does not implement native extractor I/O. Feed the analysis extractor
        // the actual PCM from the generated files. Media3 still parses both WAVs itself.
        if (analyze) files.forEach { file ->
            val pcm = file.readBytes().let { it.copyOfRange(44, it.size) }
            ShadowMediaExtractor.addTrack(
                org.robolectric.shadows.util.DataSource.toDataSource(app, Uri.fromFile(file)),
                MediaFormat.createAudioFormat("audio/raw", 44100, 2), pcm)
        }
        val recordings = files.mapIndexed { index, file ->
            Track("local:$index", "播放链路 $index", "Coda", duration = 48000, localUri = Uri.fromFile(file).toString())
        }
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder().setName("OMX.google.raw.decoder").setIsEncoder(false)
            .setCapabilities(MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                .setMediaFormat(MediaFormat.createAudioFormat("audio/raw", 44100, 2)).build()).build())
        MediaCodecUtil.clearDecoderInfoCache()
        val writes = ConcurrentHashMap<AudioTrack, AtomicLong>()
        val listener = ShadowAudioTrack.OnAudioDataWrittenListener { track, data, _ ->
            writes.computeIfAbsent(track) { AtomicLong() }.addAndGet(data.size.toLong())
        }
        ShadowAudioTrack.addAudioDataListener(listener)
        val lifecycle = Robolectric.buildService(PlaybackService::class.java).create()
        try {
            val self = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                app.packageName, Process.myPid(), Process.myUid(), 1, 1, true, Bundle.EMPTY, true)
            val session = requireNotNull(lifecycle.get().onGetSession(self))
            val future = MediaController.Builder(app, session.token).buildAsync()
            try {
                val controller = future.completed()
                controller.setMediaItems(recordings.map { it.mediaItemFrom(9) }, 0, if (late) 41800 else if (beat) 0 else if (analyze) 22000 else 29000)
                controller.prepare()
                controller.play()
                idleUntil { shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
                    controller.isPlaying || controller.playerError != null }
                assertNull(controller.playerError)
                if (stopAtEnd) {
                    val result = controller.sendCustomCommand(
                        SessionCommand(SLEEP_TIMER, Bundle.EMPTY), PlaybackSleepTimer.endOfTrack()
                    ).completed()
                    assertEquals(SessionResult.RESULT_SUCCESS, result.resultCode)
                }
                val next = session.player.getMediaItemAt(1).queueSlotId()
                val start = System.nanoTime()
                val states = linkedSetOf<String>()
                var overlap = 0
                var handoffs = 0
                var previous = 0
                var seam = 0L
                val main = shadowOf(Looper.getMainLooper())
                for (step in 0 until 5500) {
                    main.idleFor(10, TimeUnit.MILLISECONDS)
                    Thread.sleep(if (beat || writes.size >= 2) 5 else 2)
                    if (writes.keys.count { it.playState == AudioTrack.PLAYSTATE_PLAYING && it.playbackHeadPosition > 0 } > 1)
                        overlap += 10
                    if (controller.currentMediaItemIndex != previous) {
                        handoffs++
                        previous = controller.currentMediaItemIndex
                        seam = controller.currentPosition
                    }
                    states += MixMonitor.debug.value.substringBefore(" · ")
                    if (stopAtEnd && !controller.playWhenReady) break
                    if (controller.currentMediaItemIndex == 1 && controller.currentPosition >= 7000 &&
                        (gapless || MixMonitor.summary.value.contains("完成 1/1"))) break
                }
                val report = "states=$states heads=${writes.size} PCM=${writes.values} overlapMs=$overlap " +
                    "handoffs=$handoffs seamMs=$seam wallMs=${(System.nanoTime()-start)/1000000} " +
                    "pos=${controller.currentPosition} error=${controller.playerError} ${MixMonitor.summary.value}"
                println(report)
                assertNull(report, session.player.playerError)
                if (stopAtEnd) {
                    assertEquals(report, SleepTimerState.Off, PlaybackSleepTimer.state.value)
                    assertFalse(report, session.player.playWhenReady)
                    assertTrue(report, controller.currentPosition >= 47_900)
                    assertEquals(report, 0, handoffs)
                    assertEquals(report, 0, overlap)
                    assertFalse(report, MixState.Mixing.label in states)
                    assertEquals(report, 2, controller.mediaItemCount)
                    return
                }
                if (analyze) assertFalse(report, MixMonitor.summary.value.contains("分析成功 0/"))
                if (gapless) {
                    assertFalse(report, MixState.Mixing.label in states)
                    assertEquals(report, 0, overlap)
                    assertTrue(report, MixMonitor.summary.value.contains("→ 普通切歌"))
                    assertTrue(report, MixMonitor.summary.value.contains("触发 0/1"))
                } else {
                    assertTrue(report, MixState.Mixing.label in states && overlap >= 3000)
                    assertTrue(report, MixMonitor.summary.value.contains("完成 1/1"))
                    assertTrue(report, if (beat) seam >= 1500 else seam in 1100..6500)
                    if (late) assertTrue(report, MixMonitor.summary.value.contains("已错过计划切入点"))
                    if (beat) assertTrue(report, MixMonitor.summary.value.contains("对拍"))
                }
                assertEquals(report, 1, handoffs)
                assertEquals(report, next, session.player.currentMediaItem?.queueSlotId())
                assertEquals(report, 2, session.player.mediaItemCount)
                assertEquals(report, 1f, session.player.playbackParameters.speed, .0001f)
                assertEquals(report, 1f, session.player.volume, .0001f)
                assertTrue(report, controller.isPlaying && controller.currentPosition >= 7000)
                controller.pause()
            } finally {
                MediaController.releaseFuture(future)
            }
        } finally {
            lifecycle.destroy()
            ShadowAudioTrack.removeAudioDataListener(listener)
            ShadowMediaCodecList.reset()
            MediaCodecUtil.clearDecoderInfoCache()
            files.forEach(File::delete)
        }
    }
}
