// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.SystemClock
import androidx.media3.common.Player
import java.util.UUID

/** One play per queue occurrence, including a fresh play for repeat-one.
 * Position deltas exclude buffering. Monotonic elapsed time caps seeks and
 * delayed callbacks. The promoted deck takes over at its current position. */
internal class ListeningMeter(private val save: (ListeningEvent, Long) -> Unit) {
    private class Session(val slot: String, val epoch: Long, val track: Track, val start: Long, val duration: Long) {
        val id = UUID.randomUUID().toString()
        // Keep fractions across speed ramps. Rounding every AutoMix callback
        // separately can lose enough time to miss the play threshold.
        private var elapsedMs = 0.0
        val heard get() = elapsedMs.toLong()
        var saved = 0L
        var previousTime = 0L
        var previousPosition = 0L
        var speed = 1f
        var running = false

        fun sample(position: Long, now: Long) {
            if (running) {
                val advanced = (position - previousPosition) / speed.toDouble()
                elapsedMs += minOf(advanced, (now - previousTime).toDouble()).coerceAtLeast(0.0)
            }
            previousPosition = position
            previousTime = now
        }
    }

    private var session: Session? = null

    fun update(slot: QueueSlot?, position: Long, duration: Long, audible: Boolean, now: Long,
        wall: Long, epoch: Long, speed: Float = 1f, ended: Boolean = false) {
        if (session?.epoch != epoch) session = null
        if (session?.slot != slot?.id) finish()
        if (slot == null) return
        if (session == null && audible) {
            // A replacement audio source can have different padding. Use the
            // catalog song's length for the play threshold, as in LocalHistoryRecorder.
            session = Session(slot.id, epoch, slot.track, wall, slot.track.duration.takeIf { it > 0 } ?: duration)
        }
        val current = session ?: return
        current.sample(position, now)
        current.running = audible
        current.speed = speed.coerceAtLeast(.01f)
        if (ended) finish() else checkpoint(current, force = !audible)
    }

    fun discontinuity(oldSlot: String?, before: Long, after: Long, now: Long, completed: Boolean) {
        val current = session ?: return
        if (oldSlot != current.slot) return
        current.sample(before, now)
        if (completed) finish() else current.previousPosition = after
    }

    fun finish() {
        session?.let { checkpoint(it, force = true) }
        session = null
    }

    private fun checkpoint(current: Session, force: Boolean) {
        if (current.heard < ListeningEvent.MINIMUM_MS || current.heard == current.saved) return
        if (!force && current.saved > 0 && current.heard - current.saved < 15_000) return
        save(ListeningEvent(current.id, current.track, current.start, current.heard, current.duration), current.epoch)
        current.saved = current.heard
    }
}

/** Driven by service events and its existing low-frequency ticker, never a UI clock. */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
internal class ListeningRecorder(private val journal: ListeningJournal) {
    private val meter = ListeningMeter(journal::record)

    private var muted = false

    fun muteChanged(player: Player) = muted != (player.volume <= 0f)

    fun sample(player: Player, eligible: Boolean) {
        muted = player.volume <= 0f
        val slot = player.currentMediaItem?.localSlot()
        meter.update(slot, player.contentPosition, player.duration,
            eligible && player.isPlaying && !muted && !player.isPlayingAd,
            SystemClock.elapsedRealtime(), System.currentTimeMillis(), journal.generation,
            player.playbackParameters.speed, player.playbackState == Player.STATE_ENDED)
    }

    fun discontinuity(before: Player.PositionInfo, after: Player.PositionInfo, reason: Int) {
        meter.discontinuity(before.mediaItem?.queueSlotId(), before.contentPositionMs, after.contentPositionMs,
            SystemClock.elapsedRealtime(), reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION ||
                after.mediaItem?.queueSlotId() != before.mediaItem?.queueSlotId())
    }

    fun finish() = meter.finish()
}
