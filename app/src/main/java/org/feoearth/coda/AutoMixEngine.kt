// SPDX-License-Identifier: GPL-3.0-only
// Adapted from MeloX 8dc11423 and Coda v0.1.6 AutoMixPlaybackCoordinator.
package org.feoearth.coda

import android.content.SharedPreferences
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.*
import kotlin.math.*

@UnstableApi
internal class MixDeck(val player: ExoPlayer, val bus: MixBus) {
    private var base: Float? = null
    private var appliedSpeed: Float? = null

    fun apply(frame: MixFrame) {
        if (base == null) base = player.volume
        val volume = requireNotNull(base) * frame.level.toFloat()
        if (volume != player.volume) player.volume = volume
        val speed = frame.speed.toFloat()
        if (player.playbackParameters.speed != speed) {
            // ExoPlayer can dispatch the parameter-change event synchronously.
            appliedSpeed = speed
            player.setPlaybackSpeed(speed)
        }
        bus.update(frame)
    }

    val manualSpeed get() = player.playbackParameters.speed != (appliedSpeed ?: 1f)

    fun clear() {
        base?.let { player.volume = it }
        base = null
        val restore = player.playbackParameters.speed == appliedSpeed
        appliedSpeed = null
        if (restore) player.setPlaybackSpeed(1f)
        bus.update(null)
    }
}

/** One attempt per pair of *occurrences*. Only the current deck owns the session.
 * The standby's single prepared MediaItem becomes part of a fresh timeline at handoff. */
@UnstableApi
internal class AutoMixEngine(
    private val scope: CoroutineScope,
    prefs: SharedPreferences,
    private var active: MixDeck,
    private val decoder: MixDecoder,
    private val build: (MixBus) -> ExoPlayer,
    private val promote: (MixDeck) -> Unit,
    private val switching: () -> Boolean,
) : Player.Listener {
    private val enabled = prefs.getBoolean(MIX_ENABLED, false)
    private val options = MixOptions.read(prefs)
    private val diagnostics = MixDiagnostics()
    private var job: Job? = null
    private var expiry: Job? = null
    private var other: MixDeck? = null
    private var run: MixTransition? = null
    private var closed = false
    private var watching: String? = null
    private var currentId: String? = null
    private var durationMs = 0L
    private val player get() = active.player
    private val duration get() = player.duration / 1000.0
    private val remaining get() = (player.duration - player.currentPosition) / 1000.0
    val ownsPreload get() = enabled && (!options.smart || !options.online)
    fun matches(prefs: SharedPreferences) = enabled == prefs.getBoolean(MIX_ENABLED, false) &&
        options == MixOptions.read(prefs)

    init {
        MixMonitor.enabled = enabled
        player.addListener(this)
        reset()
    }

    private fun nextItem(): MediaItem? {
        if (player.repeatMode == Player.REPEAT_MODE_ONE) return null
        val i = player.nextMediaItemIndex
        return if (i < 0 || i == player.currentMediaItemIndex) null else player.getMediaItemAt(i)
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (player !== this.player || closed) return
        val changed = events.contains(Player.EVENT_TIMELINE_CHANGED) && run?.swapped != true &&
            (watching != nextItem()?.playbackResourceId() || currentId != player.currentMediaItem?.playbackResourceId() ||
                durationMs <= 0 && player.duration > 0)
        if (changed || events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION,
                Player.EVENT_POSITION_DISCONTINUITY, Player.EVENT_REPEAT_MODE_CHANGED,
                Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED, Player.EVENT_PLAYER_ERROR) ||
            events.contains(Player.EVENT_PLAYBACK_PARAMETERS_CHANGED) && (run == null || active.manualSpeed)) {
            reset()
        } else if (events.contains(Player.EVENT_IS_PLAYING_CHANGED)) {
            expiry?.cancel()
            if (!player.isPlaying) {
                other?.player?.pause()
                diagnostics.show(MixState.Paused)
                expiry = scope.launch { delay(20000); if (!player.isPlaying) reset() }
            } else if (job?.isActive != true) reset()
        }
    }

    private fun retire() {
        val deck = other ?: return
        other = null
        deck.player.release()
        deck.bus.loads.reserve(null)
        CodaLogger.event(LogModule.PLAYBACK, "automix.release")
    }

    fun reset() {
        expiry?.cancel()
        job?.cancel()
        if (run?.started == true && !closed) diagnostics.fallback(MixReason.Interrupted)
        run = null
        MixMonitor.progress.value = null
        retire()
        active.clear()
        val current = player.currentMediaItem
        val next = nextItem()
        watching = next?.playbackResourceId()
        currentId = current?.playbackResourceId()
        durationMs = player.duration
        val candidate = enabled && !closed && current != null && next != null &&
            current.track()?.id != next.track()?.id &&
            player.playerError == null && player.playbackState != Player.STATE_ENDED && !switching()
        val exclusive = active.bus.loads.reserve(if (candidate) next.localConfiguration?.customCacheKey else null)
        if (closed || !enabled || !player.isPlaying || current == null) return
        if (!candidate) {
            active.bus.loads.reserve(null)
            diagnostics.show(MixState.Protected, when {
                next == null -> MixReason.NoNext
                next.track()?.id == current.track()?.id -> MixReason.SameTrack
                else -> MixReason.Manual
            }.label)
            return
        }
        job = scope.launch {
            yield()
            try {
                prepare(current, next, exclusive)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CodaLogger.event(LogModule.PLAYBACK, "automix.error", LogLevel.WARN, error = e)
                diagnostics.fallback(MixReason.Error)
            } finally {
                // A superseding reset synchronously takes ownership of both decks.
                if (isActive) {
                    val handedOff = run?.swapped == true
                    retire()
                    active.clear()
                    MixMonitor.progress.value = null
                    run = null
                    // Keep the successor reserved across reset. Waking the promoted
                    // deck's speculative loader here races the next standby.
                    if (handedOff) reset() else active.bus.loads.reserve(null)
                }
            }
        }
    }

    private fun matches(next: MediaItem) = !switching() &&
        player.currentMediaItem?.playbackResourceId() == currentId &&
        nextItem()?.playbackResourceId() == next.playbackResourceId()

    private suspend fun prepare(current: MediaItem, next: MediaItem, exclusive: Boolean) {
        val guard = decoder.protection(current) ?: decoder.protection(next) ?: when {
            player.playbackParameters.speed != 1f -> MixReason.Manual
            (player.audioFormat?.channelCount ?: 0) > 2 -> MixReason.Output
            duration <= 1 -> MixReason.Duration
            else -> null
        }
        if (guard != null) return diagnostics.show(MixState.Protected, guard.label)
        diagnostics.opportunity(currentId, watching)
        diagnostics.show(MixState.Waiting, "结束前 ${options.lead} 秒准备")
        while (remaining > options.lead || !player.isPlaying) {
            delay(if (!player.isPlaying) 200 else ((remaining - options.lead) * 1000).toLong().coerceIn(20, 5000))
        }
        if (!matches(next)) return
        // If enabled mid-song, don't open another stream over Media3's existing load.
        if (!exclusive && withContext(Dispatchers.IO) { decoder.buffered(next) != Long.MAX_VALUE })
            return diagnostics.fallback(MixReason.Buffer)
        if (options.smart && options.fallback == MixFallback.Gapless) {
            // Do not prepare and discard a billed stream when a normal transition
            // is already certain. Media3 can load the occurrence itself.
            val reason = withContext(Dispatchers.IO) {
                when {
                    decoder.constrained() -> MixReason.Power
                    !decoder.canGrow(current) -> MixReason.Partial
                    !options.online && decoder.buffered(current) != Long.MAX_VALUE -> MixReason.Offline
                    else -> null
                }
            }
            if (reason != null) return diagnostics.fallback(reason, "普通切歌")
        }
        val bus = MixBus().apply { primary = false }
        val deck = MixDeck(build(bus), bus)
        other = deck
        val incoming = deck.player
        val start = SystemClock.elapsedRealtime()
        diagnostics.show(MixState.Preparing)
        incoming.setAudioAttributes(player.audioAttributes, false)
        incoming.volume = player.volume
        // Even the first buffer queued before STATE_READY gets the entry EQ.
        deck.apply(options.curve.frame(0.0, true))
        incoming.setMediaItem(next)
        incoming.prepare()
        if (!incoming.awaitMixReady(((remaining - 1) * 1000).toLong().coerceAtMost(30000)))
            return diagnostics.fallback(MixReason.Buffer)
        diagnostics.prepared(SystemClock.elapsedRealtime() - start)
        val outgoingId = decoder.identity(current)
        val bound = decoder.identity(next) ?: return diagnostics.fallback(MixReason.Identity)
        fun valid() = matches(next) && decoder.identity(current) == outgoingId && decoder.identity(next) == bound &&
            decoder.protection(current) == null && decoder.protection(next) == null
        if (!valid()) return diagnostics.fallback(decoder.protection(next) ?: MixReason.Identity)
        if ((incoming.audioFormat?.channelCount ?: 0) > 2) return diagnostics.fallback(MixReason.Output)
        val seconds = incoming.duration.takeIf { it > 0 }?.div(1000.0)
            ?: (next.track()?.duration ?: 0L) / 1000.0
        val prep = MixPreparation(decoder, options, diagnostics, { incoming.bufferedPosition }) { remaining }
        var plan = prep.plan(current, next, duration, seconds) ?: return
        if (!valid()) return diagnostics.fallback(MixReason.Identity)
        // Coda starts on the first tick >= the seam and measures progress from
        // the actual playback heads. A late analysis can still fit the full plan.
        if (plan.out < player.currentPosition / 1000.0 - .1 &&
            contentDuration(plan.length, 1.0, plan.rateA) > remaining + .1) {
            plan = prep.late(duration, seconds) ?: return
        }
        if (plan.entry > 0) {
            incoming.seekTo((plan.entry * 1000).roundToLong())
            if (!incoming.awaitMixReady(((remaining - 1) * 1000).toLong().coerceAtMost(10000)))
                return diagnostics.fallback(MixReason.Buffer)
        }
        diagnostics.plan()
        diagnostics.show(MixState.Planned, plan.describe())
        val transition = MixTransition(active, deck, diagnostics)
        run = transition
        val failure = transition.run(plan, ::valid) { handover(deck) }
        if (failure != null) diagnostics.fallback(failure) else diagnostics.finish(plan.describe())
    }

    private fun handover(deck: MixDeck) {
        val old = player
        old.pauseAtEndOfMediaItems = true
        val i = old.nextMediaItemIndex
        val incoming = deck.player
        val items = List(old.mediaItemCount) { old.getMediaItemAt(it) }
        // A short incoming song can already be buffered through EOF. Reserve its
        // real successor *before* adding that period to the promoted timeline.
        val successor = old.currentTimeline.getNextWindowIndex(i, old.repeatMode, old.shuffleModeEnabled)
        if (successor in items.indices && successor != i)
            deck.bus.loads.reserve(items[successor].localConfiguration?.customCacheKey)
        if (i > 0) incoming.addMediaItems(0, items.subList(0, i))
        if (i < items.lastIndex) incoming.addMediaItems(items.subList(i + 1, items.size))
        incoming.repeatMode = old.repeatMode
        incoming.setShuffleOrder(PlaybackShuffleOrder(old.currentTimeline.playbackOrder(true)))
        incoming.shuffleModeEnabled = old.shuffleModeEnabled
        old.removeListener(this)
        other = active
        active = deck
        CodaLogger.event(LogModule.NETWORK, "automix.standby.requests", value = deck.bus.networkOpens.get().toLong())
        promote(deck)
        incoming.addListener(this)
    }

    fun close() {
        closed = true
        player.removeListener(this)
        reset()
        MixMonitor.summary.value = ""
        MixMonitor.enabled = false
        MixMonitor.debug.value = "等待播放"
    }
}
