// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.os.Looper
import android.os.Bundle
import androidx.media3.common.MediaMetadata
import androidx.media3.common.FlagSet
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class UiPositionPollingLifecycleTest {
    class Host : ComponentActivity()

    @Test fun firstDrawBeforeOnStartAndLateRegistrationBothCatchUp() {
        val owner = object : LifecycleOwner { override val lifecycle = LifecycleRegistry(this) }
        val phases = mutableListOf<Boolean>()
        owner.lifecycle.currentState = Lifecycle.State.CREATED
        owner.lifecycle.observePlaybackVisibility { phases += it }
        assertTrue(phases.isEmpty())
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        owner.lifecycle.currentState = Lifecycle.State.CREATED
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        assertEquals(listOf(true, false, true), phases)
        var late = false
        owner.lifecycle.observePlaybackVisibility { late = it }
        assertTrue(late)
    }

    private class Deck {
        var moving = true
        var state = Player.STATE_READY
        fun transition(resource: String, slot: String, at: Long) {
            position = at
            item = item.buildUpon().setMediaMetadata(MediaMetadata.Builder().setExtras(Bundle().apply {
                putString(RESOURCE_KEY, resource)
                putString(QUEUE_SLOT_KEY, slot)
            }).build()).build()
            emit(Player.EVENT_POSITION_DISCONTINUITY)
        }

        fun emit(event: Int) {
            val events = Player.Events(FlagSet.Builder().add(event).build())
            listeners.toList().forEach { it.onEvents(player, events) }
        }
        var broken = false
        var position = 0L
        var reads = 0
        var item = MediaItem.fromUri("file:///test.mp3")
        val listeners = mutableSetOf<Player.Listener>()
        val player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args!![0]
                "hashCode" -> System.identityHashCode(proxy)
                "addListener" -> listeners.add(args!![0] as Player.Listener)
                "removeListener" -> listeners.remove(args!![0] as Player.Listener)
                "getCurrentMediaItem" -> item
                "getPlaybackState" -> state
                "isPlaying" -> moving && state == Player.STATE_READY
                "getPlayWhenReady" -> moving
                "getPlayerError" -> null
                "getDuration" -> 90_000L
                "getContentPosition" -> { reads++; check(!broken); position }
                "getPlaybackParameters" -> PlaybackParameters.DEFAULT
                else -> error(method.name)
            }
        } as Player
    }

    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    @Test fun returningFromBackgroundUsesPostStartAndReadsTheMovingDeckEvenWithAStaleController() {
        val scope = MainScope()
        val deck = Deck()
        val stale = Deck().apply { moving = false }
        val decks = MutableStateFlow<PlaybackDeck?>(PlaybackDeck(deck.player))
        val clock = PlaybackClock(scope, { stale.player }, decks)
        val host = Robolectric.buildActivity(Host::class.java).setup()
        try {
            // The old LaunchedEffect returned here and received no new key until pause/resume.
            assertFalse(PlaybackTransport.read(stale.player) == PlaybackTransport.Playing)
            assertEquals(PlaybackTransport.Playing, PlaybackTransport.read(deck.player))
            host.get().lifecycle.observePlaybackVisibility(clock::setForeground)
            clock.setDemand(fullPlayer = true, dock = false)
            advance(20)
            repeat(4) {
                deck.position += 200
                advance(200)
                assertEquals(deck.position, clock.position)
            }
            host.pause().stop()
            val reads = deck.reads
            deck.position = 8_500
            advance(2_000)
            assertEquals(reads, deck.reads)
            host.restart().start().resume()
            advance(10)
            assertTrue(host.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            assertEquals(8500L, clock.position)
            assertEquals(1.0, clock.lyrics.rate, 0.0)
            deck.position += 200
            advance(200)
            assertEquals(deck.position, clock.position)
            clock.setDemand(false, false)
            val hidden = deck.reads
            advance(2_000)
            assertEquals(hidden, deck.reads)
        } finally {
            host.pause().stop().destroy()
            scope.cancel()
        }
    }

    @Test fun minimizedPlayerUsesOneClockAtTwoSamplesPerSecondAndNoneWhileHidden() {
        val scope = MainScope()
        val deck = Deck()
        val clock = PlaybackClock(scope, { null }, MutableStateFlow(PlaybackDeck(deck.player)))
        try {
            clock.setForeground(true)
            clock.setDemand(fullPlayer = true, dock = false)
            advance(10)
            // Minimize the full player, then hide the app.
            clock.setDemand(fullPlayer = false, dock = false)
            clock.setDemand(fullPlayer = false, dock = true)
            val baseline = deck.reads
            repeat(20) {
                deck.position += 500
                advance(500)
                assertEquals(deck.position, clock.position)
            }
            assertEquals(20, deck.reads - baseline)
            clock.setForeground(false)
            val locked = deck.reads
            deck.position += 10_000
            advance(10_000)
            assertEquals(locked, deck.reads)
            clock.setForeground(true)
            advance(10)
            assertEquals(deck.position, clock.position)
            clock.setDemand(fullPlayer = true, dock = false)
            deck.position += 200
            advance(200)
            assertEquals(deck.position, clock.position)
        } finally {
            clock.setForeground(false)
            scope.cancel()
        }
    }

    @Test fun samplingRecoversAndReanchorsOnSeekReplacementAndPromotionWithoutAdvancingWhilePaused() {
        val scope = MainScope()
        val first = Deck()
        var controller: Player? = first.player
        val decks = MutableStateFlow<PlaybackDeck?>(null)
        val clock = PlaybackClock(scope, { controller }, decks)
        try {
            clock.setDemand(false, true)
            clock.setForeground(true)
            advance(1)
            first.broken = true
            advance(500)
            first.broken = false
            first.position = 12_000
            advance(1_000)
            assertEquals(first.position, clock.position)
            controller = null
            clock.connectionChanged()
            assertEquals(PlaybackTransport.Disconnected, clock.transport)
            controller = first.player
            clock.connectionChanged()
            assertEquals(PlaybackTransport.Playing, clock.transport)
            first.position = 1_700
            clock.refresh(discontinuity = true)
            assertEquals(1700L, clock.position)
            val slider = PlayerSliderState(holdOnRelease = false)
            slider.move(.5f)
            assertEquals(45_000, slider.elapsed(clock.position, clock.duration))
            slider.release()
            assertEquals(clock.position, slider.elapsed(clock.position, clock.duration))
            var intent: Boolean? = true
            decks.value = PlaybackDeck(first.player) { intent }
            advance(5)
            assertEquals(PlaybackTransport.Buffering, clock.transport)
            intent = false
            clock.refresh()
            assertEquals(PlaybackTransport.Paused, clock.transport)
            val paused = first.reads
            advance(2_000)
            assertEquals(paused, first.reads)
            assertEquals(0.0, clock.lyrics.rate, 0.0)
            val second = Deck().apply { position = 4_100 }
            val epoch = clock.epoch
            decks.value = PlaybackDeck(second.player)
            advance(5)
            assertTrue(clock.epoch > epoch)
            assertTrue(first.listeners.isEmpty())
            assertEquals(4100L, clock.position)
            second.position = 4600
            advance(500)
            assertEquals(4600L, clock.position)
            advance(500)
            assertEquals(4600L, clock.position)
        } finally {
            clock.setForeground(false)
            scope.cancel()
        }
    }

    @Test fun media3EventsResumeTheClockAcrossBufferingSourceRollbackAndAutomaticTransition() {
        val scope = MainScope()
        val deck = Deck()
        var pending: Boolean? = null
        val intent: (String?) -> Boolean? = { if (it == "new") pending else null }
        val clock = PlaybackClock(scope, { null })
        try {
            PlaybackDeck.attach(deck.player, intent)
            clock.setForeground(true)
            clock.setDemand(true, false)
            advance(5)
            deck.transition("old", "slot", 15_000)
            val before = clock.epoch
            assertEquals("old", clock.lyrics.resource)
            deck.state = Player.STATE_BUFFERING
            deck.emit(Player.EVENT_PLAYBACK_STATE_CHANGED)
            assertEquals(PlaybackTransport.Buffering, clock.transport)
            val reads = deck.reads
            advance(1_000)
            assertEquals(reads, deck.reads)
            deck.state = Player.STATE_READY
            deck.emit(Player.EVENT_PLAYBACK_STATE_CHANGED)
            deck.position += 200
            advance(200)
            assertEquals(15_200, clock.position)
            pending = true
            deck.transition("new", "slot", 15_200)
            assertTrue(clock.epoch > before)
            assertEquals(PlaybackTransport.Buffering, clock.transport)
            pending = false
            PlaybackDeck.transportChanged(deck.player)
            advance(5)
            assertEquals(PlaybackTransport.Paused, clock.transport)
            // Rollback to same occurrence. No controller event and no manual pause/resume.
            pending = null
            deck.transition("old", "slot", 15_200)
            deck.position += 200
            advance(200)
            assertEquals(15_400, clock.position)
            deck.transition("next", "next-slot", 25)
            assertEquals("next", clock.lyrics.resource)
            assertEquals(25, clock.position)
            deck.position = 225
            advance(200)
            assertEquals(225, clock.position)
            deck.moving = false
            deck.emit(Player.EVENT_IS_PLAYING_CHANGED)
            assertEquals(0.0, clock.lyrics.rate, 0.0)
            deck.moving = true
            deck.emit(Player.EVENT_IS_PLAYING_CHANGED)
            deck.position = 425
            advance(200)
            assertEquals(425, clock.position)
        } finally {
            clock.setForeground(false)
            PlaybackDeck.detach(deck.player)
            scope.cancel()
        }
    }
}
