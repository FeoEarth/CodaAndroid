// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackSleepTimerTest {
    private lateinit var deck: ExoPlayer
    private lateinit var timer: PlaybackSleepTimer
    private var resets = 0
    private var pauses = 0

    @Before fun setup() {
        deck = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
        timer = PlaybackSleepTimer(Handler(Looper.getMainLooper()), { deck }, { pauses++ }, { resets++ })
        deck.setMediaItems(listOf(MediaItem.fromUri("file:///one.wav"), MediaItem.fromUri("file:///two.wav")))
    }

    @After fun cleanup() {
        timer.close()
        deck.release()
    }

    @Test fun manualSkipPreservesTimerAndQueueModesUntilCancelledOrCleared() {
        deck.repeatMode = Player.REPEAT_MODE_ONE
        deck.shuffleModeEnabled = true
        assertTrue(timer.schedule(PlaybackSleepTimer.endOfTrack()))
        assertTrue(timer.schedule(PlaybackSleepTimer.endOfTrack()))
        assertEquals(1, resets)
        deck.seekTo(1, 0)
        assertEquals(1, deck.currentMediaItemIndex)
        assertTrue(deck.pauseAtEndOfMediaItems)
        assertTrue(timer.stopsAtEnd)
        assertEquals(Player.REPEAT_MODE_ONE, deck.repeatMode)
        assertTrue(deck.shuffleModeEnabled)
        assertTrue(timer.schedule(PlaybackSleepTimer.minutes(0)))
        assertFalse(deck.pauseAtEndOfMediaItems)
        assertEquals(2, resets)
        timer.schedule(PlaybackSleepTimer.endOfTrack())
        deck.clearMediaItems()
        assertFalse(timer.stopsAtEnd)
        assertFalse(timer.schedule(PlaybackSleepTimer.endOfTrack()))
    }

    @Test fun replacingOrCancellingCountdownDisarmsItsCallback() {
        val main = shadowOf(Looper.getMainLooper())
        timer.schedule(PlaybackSleepTimer.minutes(15))
        timer.schedule(PlaybackSleepTimer.endOfTrack())
        main.idleFor(16, TimeUnit.MINUTES)
        assertEquals(0, pauses)
        assertTrue(timer.stopsAtEnd)
        timer.schedule(PlaybackSleepTimer.minutes(45))
        assertFalse(deck.pauseAtEndOfMediaItems)
        assertFalse(timer.schedule(Bundle.EMPTY))
        timer.schedule(PlaybackSleepTimer.minutes(0))
        main.idleFor(46, TimeUnit.MINUTES)
        assertEquals(0, pauses)
        timer.schedule(PlaybackSleepTimer.minutes(90))
        main.idleFor(90, TimeUnit.MINUTES)
        assertEquals(1, pauses)
        assertEquals(SleepTimerState.Off, PlaybackSleepTimer.state.value)
    }
}
