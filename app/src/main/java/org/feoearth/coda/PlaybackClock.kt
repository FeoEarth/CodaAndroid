// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

/** Service and activity share the main looper. Never retain the outgoing AutoMix deck. */
internal class PlaybackDeck(val player: Player, val pending: (String?) -> Boolean? = { null }) {
    companion object {
        private val active = MutableStateFlow<PlaybackDeck?>(null)
        val current: StateFlow<PlaybackDeck?> get() = active
        fun attach(player: Player, pending: (String?) -> Boolean?) { active.value = PlaybackDeck(player, pending) }
        fun transportChanged(player: Player) {
            val deck = active.value?.takeIf { it.player === player } ?: return
            active.value = PlaybackDeck(player, deck.pending)
        }
        fun detach(player: Player) { if (active.value?.player === player) active.value = null }
    }
}

private fun Player.playbackLength(item: MediaItem?): Long =
    duration.takeIf { it > 0 } ?: item?.mediaMetadata?.durationMs?.takeIf { it > 0 } ?: 0L

/** Main-thread only. Controller events wake the clock but cannot overwrite a live deck's position. */
internal class PlaybackClock(
    private val scope: CoroutineScope,
    private val controller: () -> Player?,
    private val decks: StateFlow<PlaybackDeck?> = PlaybackDeck.current,
    private val onMediaChanged: (Player, Boolean) -> Unit = { _, _ -> },
) {
    var transport by mutableStateOf(PlaybackTransport.Disconnected)
        private set
    var position by mutableLongStateOf(0)
        private set
    var duration by mutableLongStateOf(0)
        private set
    var lyrics by mutableStateOf(LyricPlaybackClock())
        private set
    var epoch by mutableLongStateOf(0)
        private set
    private var foreground = false
    private var interval = 0L
    private var ticker: Job? = null
    private var binding: Job? = null
    private var bound: Player? = null
    private var failed = false
    private var driftSamples = 0
    private var sampledSlot: String? = null
    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (player !== bound) return
            refresh(events.contains(Player.EVENT_POSITION_DISCONTINUITY), media = true)
        }
    }

    fun setForeground(visible: Boolean) {
        if (visible == foreground) return
        foreground = visible
        if (visible) {
            binding = scope.launch {
                decks.collect { deck ->
                    val changed = bound !== deck?.player
                    if (changed) bind(deck?.player)
                    refresh(discontinuity = changed || deck == null, media = true)
                }
            }
        } else {
            binding?.cancel()
            binding = null
            bind(null)
            freeze()
            schedule()
        }
    }

    private fun bind(player: Player?) {
        bound?.removeListener(listener)
        bound = player
        player?.addListener(listener)
        epoch++
    }

    fun setDemand(fullPlayer: Boolean, dock: Boolean) {
        val next = when {
            fullPlayer -> 200L
            dock -> 500L
            else -> 0L
        }
        if (interval == next) return
        interval = next
        ticker?.cancel()
        ticker = null
        refresh()
    }

    fun connectionChanged() {
        epoch++
        refresh(discontinuity = true, media = true)
    }

    fun refresh(discontinuity: Boolean = false, media: Boolean = false) {
        if (!foreground) return
        sample(discontinuity, media)
        schedule()
    }

    /**
     * The cold Media3 placeholder does not expose SEEK_IN_CURRENT_MEDIA_ITEM. An indexed
     * seek on the active deck updates its masked content position even in IDLE. Media3
     * retains it through prepare, and the queue checkpoints the same discontinuity.
     * Never send a second command to a controller that may still show the previous deck.
     */
    fun seek(positionMs: Long, expectedEpoch: Long = epoch): Boolean {
        if (!foreground || expectedEpoch != epoch) return false
        val deck = decks.value?.player
        if (deck !== bound) return false
        val player = deck ?: controller() ?: return false
        val item = player.currentMediaItem ?: return false
        val resource = lyrics.resource ?: return false
        if (item.playbackResourceId() != resource || item.queueSlotId() != sampledSlot) return false
        val index = player.currentMediaItemIndex
        if (index < 0) return false
        val length = player.playbackLength(item)
        val target = positionMs.coerceIn(0L, length.takeIf { it > 0 } ?: Long.MAX_VALUE)
        val revision = lyrics.revision
        player.seekTo(index, target)
        // Some players dispatch the discontinuity synchronously, others at the end of
        // the looper batch. Publish the new cursor before the slider releases its thumb.
        if (lyrics.revision == revision) refresh(discontinuity = true)
        return true
    }

    private fun freeze() {
        lyrics = lyrics.resample(position / 1000.0, 0.0, duration / 1000.0, System.nanoTime(), true)
    }

    private fun needed() = foreground && interval > 0 && (failed || transport == PlaybackTransport.Playing)

    private fun schedule() {
        if (!needed()) {
            ticker?.cancel()
            ticker = null
        } else if (ticker?.isActive != true) {
            ticker = scope.launch {
                while (isActive && needed()) {
                    delay(if (failed) 1_000L else interval)
                    sample(discontinuity = failed, media = failed)
                }
            }
        }
    }

    private fun sample(discontinuity: Boolean, media: Boolean) {
        try {
            val deck = decks.value
            val remote = controller()
            val player = deck?.player ?: remote
            if (player == null) {
                if (transport != PlaybackTransport.Disconnected) freeze()
                transport = PlaybackTransport.Disconnected
                failed = false
                return
            }
            val item = player.currentMediaItem
            val resource = item?.playbackResourceId()
            val slot = item?.queueSlotId()
            val pending = deck?.pending?.invoke(resource)
            val state = PlaybackTransport.read(player, pending)
            val offset = player.contentPosition.coerceAtLeast(0)
            val length = player.playbackLength(item)
            val rate = if (state == PlaybackTransport.Playing) player.playbackParameters.speed.toDouble() else 0.0
            val now = System.nanoTime()
            val changed = resource != lyrics.resource || slot != sampledSlot
            sampledSlot = slot
            val drift = offset / 1000.0 - lyrics.position(now)
            if (discontinuity || changed || length != duration || rate != lyrics.rate ||
                abs(drift) >= .12 || rate == 0.0 && abs(drift) >= .001) {
                lyrics = lyrics.resample(offset / 1000.0, rate, length / 1000.0, now, discontinuity || changed, resource)
            }
            position = offset
            duration = length
            transport = state
            if (changed) epoch++
            if (media || changed) onMediaChanged(player, discontinuity || changed)
            // A projected session can legitimately trail one event. Diagnose persistent divergence only.
            if (!media && deck != null && remote != null) {
                val mismatch = try {
                    remote.isPlaying != player.isPlaying ||
                        remote.currentMediaItem?.playbackResourceId() != resource ||
                        abs(remote.contentPosition - offset) > 1_500L
                } catch (_: Exception) {
                    // A disappearing controller must never slow down a healthy deck.
                    true
                }
                driftSamples = if (mismatch) (driftSamples + 1).coerceAtMost(4) else 0
                if (driftSamples == 3) CodaLogger.event(LogModule.PLAYBACK, "clock.controller.drift", LogLevel.WARN)
            }
            if (failed) CodaLogger.event(LogModule.PLAYBACK, "clock.recovered")
            failed = false
        } catch (error: Exception) {
            if (!failed) {
                freeze()
                CodaLogger.event(LogModule.PLAYBACK, "clock.sample.failed", LogLevel.WARN, error = error)
            }
            failed = true
        }
    }
}
