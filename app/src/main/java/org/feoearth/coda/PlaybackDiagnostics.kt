// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.SystemClock
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData

/** Only the primary deck contributes events. An AutoMix promotion changes the deck in place. */
@UnstableApi
internal class PlaybackDiagnostics(private val deck: () -> Player) : AnalyticsListener {
    private val player get() = deck()
    private val window by lazy(LazyThreadSafetyMode.NONE) { Timeline.Window() }
    private fun trace() = PlaybackTimeline.traceFor(player.currentMediaItem?.playbackResourceId())

    fun failure(id: String?, error: androidx.media3.common.PlaybackException) {
        val trace = PlaybackTimeline.traceFor(id)
        when (classifyPlaybackFailure(error)) {
            PlaybackFailureKind.Cancelled, PlaybackFailureKind.Timeout, PlaybackFailureKind.Unavailable ->
                logFailure(LogModule.PLAYBACK, "player", error, trace = trace)
            else -> CodaLogger.event(LogModule.PLAYBACK, "player.error", LogLevel.ERROR,
                value = error.errorCode.toLong(), error = error, trace = trace)
        }
    }

    override fun onAudioDecoderInitialized(
        eventTime: AnalyticsListener.EventTime,
        decoderName: String,
        initializedTimestampMs: Long,
        initializationDurationMs: Long,
    ) {
        if (CodaLogger.enabled()) {
            CodaLogger.event(LogModule.PLAYBACK, "decoder.initialize", elapsedMs = initializationDurationMs,
                trace = trace())
        }
    }

    override fun onAudioInputFormatChanged(
        eventTime: AnalyticsListener.EventTime,
        format: Format,
        decoderReuseEvaluation: DecoderReuseEvaluation?,
    ) {
        if (CodaLogger.enabled()) CodaLogger.event(LogModule.PLAYBACK, "decoder.sample.rate",
            value = format.sampleRate.toLong(), trace = trace())
    }

    override fun onMediaItemTransition(
        eventTime: AnalyticsListener.EventTime, mediaItem: MediaItem?, reason: Int,
    ) {
        if (!CodaLogger.enabled()) return
        PlaybackPerformance.startItem(
            mediaItem?.playbackResourceId(), eventTime.realtimeMs,
            repeat = reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT,
            startPositionMs = eventTime.currentPlaybackPositionMs,
        )
    }

    override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, playbackState: Int) {
        if (!CodaLogger.enabled()) return
        PlaybackPerformance.onState(
            when (playbackState) {
                Player.STATE_IDLE -> PlaybackPerformance.BufferState.Idle
                Player.STATE_BUFFERING -> PlaybackPerformance.BufferState.Buffering
                Player.STATE_READY -> PlaybackPerformance.BufferState.Ready
                else -> PlaybackPerformance.BufferState.Ended
            },
            eventTime.realtimeMs, eventTime.currentPlaybackPositionMs,
        )
    }

    override fun onPlayWhenReadyChanged(
        eventTime: AnalyticsListener.EventTime, playWhenReady: Boolean, reason: Int,
    ) {
        if (!CodaLogger.enabled()) return
        if (playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) {
            val id = player.currentMediaItem?.playbackResourceId() ?: return
            PlaybackPerformance.startItem(id, eventTime.realtimeMs, startPositionMs = eventTime.currentPlaybackPositionMs)
            PlaybackPerformance.onPlayRequested(eventTime.realtimeMs, trace())
        } else if (!playWhenReady) {
            PlaybackPerformance.onPause(eventTime.realtimeMs)
            if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS) {
                CodaLogger.event(LogModule.PLAYBACK, "focus.lost", LogLevel.WARN, trace = trace())
            }
        }
    }

    override fun onPlaybackSuppressionReasonChanged(eventTime: AnalyticsListener.EventTime, playbackSuppressionReason: Int) {
        if (!CodaLogger.enabled()) return
        val stage = when (playbackSuppressionReason) {
            Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS -> "focus.transient"
            Player.PLAYBACK_SUPPRESSION_REASON_NONE -> "suppression.cleared"
            else -> "playback.suppressed"
        }
        CodaLogger.event(LogModule.PLAYBACK, stage, value = playbackSuppressionReason.toLong(), trace = trace())
    }

    override fun onIsPlayingChanged(eventTime: AnalyticsListener.EventTime, isPlaying: Boolean) {
        // The player entering the playing state is a state, not audio output: it is recorded
        // as its own stage and never reported as first audio.
        if (CodaLogger.enabled()) PlaybackPerformance.onPlaying(isPlaying, eventTime.realtimeMs)
    }

    override fun onAudioPositionAdvancing(
        eventTime: AnalyticsListener.EventTime, playoutStartSystemTimeMs: Long,
    ) {
        if (!CodaLogger.enabled()) return
        val index = eventTime.windowIndex
        if (index !in 0 until eventTime.timeline.windowCount) return
        val source = eventTime.timeline.getWindow(index, window).mediaItem.playbackResourceId() ?: return
        if (source != player.currentMediaItem?.playbackResourceId()) return
        // Media3 supplies a wall-clock estimate. Convert once and reject clock jumps or
        // estimates outside this occurrence rather than mixing it with elapsedRealtime.
        val estimate = SystemClock.elapsedRealtime() - (System.currentTimeMillis() - playoutStartSystemTimeMs)
        PlaybackPerformance.onAudioOutput(eventTime.realtimeMs, estimate)
    }

    override fun onLoadStarted(
        eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData,
        retryCount: Int,
    ) {
        if (CodaLogger.enabled()) PlaybackPerformance.onLoadStarted(eventTime.realtimeMs)
    }

    override fun onLoadCompleted(
        eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData,
    ) {
        if (CodaLogger.enabled()) PlaybackPerformance.onLoadCompleted(
            loadEventInfo.bytesLoaded, loadEventInfo.loadDurationMs, eventTime.realtimeMs,
        )
    }

    override fun onLoadCanceled(
        eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData,
    ) {
        if (CodaLogger.enabled()) PlaybackPerformance.onLoadCanceled(
            loadEventInfo.bytesLoaded, loadEventInfo.loadDurationMs, eventTime.realtimeMs,
        )
    }

    override fun onBandwidthEstimate(
        eventTime: AnalyticsListener.EventTime, totalLoadTimeMs: Int, totalBytesLoaded: Long,
        bitrateEstimate: Long,
    ) {
        if (CodaLogger.enabled()) PlaybackPerformance.onBandwidthEstimate(bitrateEstimate / 8L, eventTime.realtimeMs)
    }
}
