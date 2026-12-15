// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.media3.common.Player

/** Actual motion drives the clock. The transport action follows the session's intent,
 * including when audio is suppressed (e.g. transient focus loss). */
internal enum class PlaybackTransport(val requested: Boolean = false, val loading: Boolean = false) {
    Disconnected, Initializing(true, true), Empty, Paused, Buffering(true, true),
    Playing(true), Suppressed(true), Ended, Failed;

    companion object {
        fun read(player: Player, pending: Boolean? = null) = if (pending != null) {
            if (pending) Buffering else Paused
        } else from(
            player.currentMediaItem != null, player.playbackState, player.playWhenReady,
            player.isPlaying, player.playerError != null,
        )

        fun from(hasItem: Boolean, state: Int, wanted: Boolean, moving: Boolean, error: Boolean) = when {
            error -> Failed
            // Clearing the queue may leave playWhenReady set on an ended player.
            !hasItem -> if (wanted && state != Player.STATE_ENDED) Initializing else Empty
            moving -> Playing
            state == Player.STATE_ENDED -> Ended
            !wanted -> Paused
            state == Player.STATE_BUFFERING -> Buffering
            // stop() can retain playWhenReady while leaving no prepare in flight.
            state == Player.STATE_IDLE -> Paused
            else -> Suppressed
        }
    }
}
