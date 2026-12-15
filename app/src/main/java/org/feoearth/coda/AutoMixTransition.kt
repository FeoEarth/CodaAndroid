// SPDX-License-Identifier: GPL-3.0-only
// MeloX 8dc11423 / Coda v0.1.6 AutoMixDeckTransitionController.
package org.feoearth.coda

import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.*
import kotlin.coroutines.resume
import kotlin.math.*

@UnstableApi
internal suspend fun ExoPlayer.awaitMixReady(timeoutMs: Long): Boolean {
    if (playbackState == Player.STATE_READY) return true
    if (playerError != null || timeoutMs <= 0) return false
    val player = this
    var observer: Player.Listener? = null
    return try {
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { continuation ->
                observer = object : Player.Listener {
                    override fun onEvents(player: Player, events: Player.Events) {
                        if (continuation.isActive &&
                            (player.playbackState == Player.STATE_READY || player.playerError != null ||
                                player.playbackState == Player.STATE_ENDED))
                            continuation.resume(player.playbackState == Player.STATE_READY)
                    }
                }.also(player::addListener)
            }
        } == true
    } finally {
        observer?.let(player::removeListener)
    }
}

@UnstableApi
internal class MixTransition(
    private val out: MixDeck,
    private val deck: MixDeck,
    private val diagnostics: MixDiagnostics,
) {
    private val outgoing get() = out.player
    private val incoming get() = deck.player
    var swapped = false
        private set
    var started = false
        private set

    suspend fun run(plan: MixPlan, valid: () -> Boolean, promote: () -> Unit): MixReason? {
        val description = plan.describe()
        diagnostics.show(MixState.Armed, description)
        deck.apply(plan.frame(0.0, true))
        while (true) {
            val wait = plan.out - outgoing.currentPosition / 1000.0
            if (incoming.playerError != null) return MixReason.Buffer
            if (outgoing.isPlaying && wait <= 0) break
            delay(if (outgoing.isPlaying) ((wait - .1) * 1000).toLong().coerceIn(10, 1000) else 80)
        }
        if (!valid()) return MixReason.Identity
        if (incoming.playbackState != Player.STATE_READY) return MixReason.Buffer
        val startA = outgoing.currentPosition
        val startB = incoming.currentPosition
        val initial = outgoing.currentMediaItemIndex
        var progress = 0.0
        var published = 0.0
        var stalled = 0L
        val minimumStep = max(.004, .08 / max(plan.length, .1))
        started = true
        incoming.play()
        val title = incoming.currentMediaItem?.track()?.title
        MixMonitor.progress.value = MixStatus(0, title)
        while (true) {
            currentCoroutineContext().ensureActive()
            if (incoming.playerError != null || incoming.playbackState == Player.STATE_ENDED) return MixReason.Buffer
            if (!swapped && !valid()) return MixReason.Identity
            val ended = outgoing.currentMediaItemIndex != initial || outgoing.playbackState == Player.STATE_ENDED ||
                !outgoing.playWhenReady && outgoing.currentPosition + 100 >= outgoing.duration
            if (swapped && (ended || outgoing.playerError != null)) break
            val primary = if (swapped) incoming else outgoing
            if (!primary.isPlaying) {
                stalled = 0
                delay(60)
                continue
            }
            if (!swapped && !incoming.playWhenReady) incoming.play()
            if (swapped && !outgoing.playWhenReady && outgoing.currentPosition + 100 < outgoing.duration) outgoing.play()
            val a = mixProgress((outgoing.currentPosition - startA) / 1000.0, plan.length, 1.0, plan.rateA)
            val b = mixProgress((incoming.currentPosition - startB) / 1000.0, plan.length, plan.rateB, 1.0)
            val next = max(progress, min(a, b))
            if (next <= progress) {
                val now = SystemClock.elapsedRealtime()
                if (stalled == 0L) stalled = now
                if (now - stalled > 1200) return MixReason.Buffer
            } else stalled = 0
            progress = next
            val left = plan.frame(progress, false)
            val right = plan.frame(progress, true)
            val pad = mixHeadroom(left, right, out.bus.peak, deck.bus.peak, out.bus.trim, deck.bus.trim)
            out.apply(left.copy(gain = pad))
            deck.apply(right.copy(gain = pad))
            if (progress >= 1 || !swapped && progress >= .5 || progress - published >= minimumStep) {
                if (published == 0.0) diagnostics.start()
                published = progress
                MixMonitor.progress.value = MixStatus((progress * 100).toInt(), title)
                diagnostics.show(MixState.Mixing, "$description · ${(progress * 100).toInt()}%")
            }
            if (!swapped && progress >= .5) {
                if (!valid()) return MixReason.Identity
                swapped = true
                promote()
            }
            if (progress >= 1) break
            delay(20)
        }
        return null
    }
}

internal fun MixPlan.describe() = "%s · %.2fs → %.2fs · %.2fs · %.3f× / %.3f×".format(
    java.util.Locale.ROOT, kind.label, out, entry, length, rateA, rateB)
