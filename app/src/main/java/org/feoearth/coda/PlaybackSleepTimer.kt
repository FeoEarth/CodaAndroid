// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal sealed interface SleepTimerState {
    data object Off : SleepTimerState
    data object EndOfTrack : SleepTimerState
    data class Countdown(val deadline: Long) : SleepTimerState
}

/** Owned by PlaybackService on the application looper. Only the countdown can span deck swaps. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PlaybackSleepTimer(
    private val handler: Handler,
    private val player: () -> ExoPlayer,
    private val pause: () -> Unit,
    private val resetMix: () -> Unit,
) : Player.Listener {
    companion object {
        // The UI and playback service share a process. A timer must never survive process death.
        private val updates = MutableStateFlow<SleepTimerState>(SleepTimerState.Off)
        val state = updates.asStateFlow()
        fun endOfTrack() = Bundle().apply { putBoolean("endOfTrack", true) }
        fun minutes(value: Int) = Bundle().apply { putInt("minutes", value) }
    }

    val stopsAtEnd get() = state.value == SleepTimerState.EndOfTrack

    private val timeout = Runnable {
        update(SleepTimerState.Off)
        pause()
    }

    fun schedule(args: Bundle): Boolean {
        val minutes = args.getInt("minutes", -1)
        val next = when {
            args.getBoolean("endOfTrack") && !args.containsKey("minutes") -> SleepTimerState.EndOfTrack
            args.getBoolean("endOfTrack") -> return false
            minutes == 0 -> SleepTimerState.Off
            minutes in 1..180 -> SleepTimerState.Countdown(SystemClock.elapsedRealtime() + minutes * 60_000L)
            else -> return false
        }
        if (next != SleepTimerState.Off && player().currentMediaItem == null) return false
        update(next)
        return true
    }

    private fun update(next: SleepTimerState) {
        if (next == state.value) return
        handler.removeCallbacks(timeout)
        val wasStopping = stopsAtEnd
        updates.value = next
        if (next is SleepTimerState.Countdown) {
            handler.postDelayed(timeout, next.deadline - SystemClock.elapsedRealtime())
        }
        if (wasStopping == stopsAtEnd) return
        val deck = player()
        // Pause in the playback engine before repeat, shuffle or gapless advancement.
        // A manual skip keeps the timer armed for the newly selected track.
        if (stopsAtEnd) deck.addListener(this) else deck.removeListener(this)
        deck.setPauseAtEndOfMediaItems(stopsAtEnd)
        resetMix()
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
            update(SleepTimerState.Off)
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        if (mediaItem == null) update(SleepTimerState.Off)
    }

    fun close() {
        handler.removeCallbacks(timeout)
        if (stopsAtEnd) {
            val deck = player()
            deck.removeListener(this)
            deck.setPauseAtEndOfMediaItems(false)
        }
        updates.value = SleepTimerState.Off
    }
}
