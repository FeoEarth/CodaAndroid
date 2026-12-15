// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.media3.common.Player
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.json.JSONObject

/** One ordered worker per player. Capture the actual verified stream and its
 * authorization revision. A queued report cannot follow an account switch. */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
internal class ScriptPlayReporter(
    private val player: Player,
    private val resource: () -> ResolvedPlayback?,
) : Player.Listener {
    private class Session(
        val slot: String, val media: PluginMedia, val song: Track, val quality: String?,
        val duration: Long, var position: Long, var playing: Boolean, var progress: Long = 0,
    ) {
        fun sample(now: Long) {
            if (playing) progress += (now - position).coerceAtLeast(0L)
            position = now
        }
    }

    private val events = Channel<() -> Unit>(64)
    private var current: Session? = null

    init {
        player.addListener(this)
        CoroutineScope(Dispatchers.IO).launch {
            for (send in events) runCatching(send)
        }
    }

    private fun submit(session: Session, start: Boolean, completed: Boolean = false) {
        val position = session.position / 1000.0
        val progress = session.progress / 1000.0
        events.trySend {
            val provider = session.media.provider
            val adapter = ScriptPlatformAdapter(provider)
            if (session.media.revision == adapter.revision && PluginHub.allowed(provider, "reports")) {
                val song = session.song.scriptSong()
                val event = JSONObject().put("type", if (start) "start" else "end")
                    .put("song", song).put("position", position)
                if (start) event.put("quality", session.quality)
                else event.put("duration", session.duration / 1000.0).put("progress", progress).put("completed", completed)
                adapter.optional("reports@1", "reportPlayback", event)
                if (start && session.media.revision == PluginHub.revision(provider))
                    adapter.optional("reports@1", "recentPlay", song)
            }
        }
    }

    private fun finish(completed: Boolean) {
        current?.let { submit(it, false, completed) }
        current = null
    }

    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        val session = current ?: return
        if (session.slot == oldPosition.mediaItem?.queueSlotId()) session.sample(oldPosition.positionMs)
        val completed = reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION
        if (completed || session.slot != newPosition.mediaItem?.queueSlotId()) finish(completed)
        else session.position = newPosition.positionMs
    }

    override fun onEvents(player: Player, events: Player.Events) {
        val slot = player.currentMediaItem?.queueSlotId()
        val stream = if (player.isPlaying) resource() else null
        val media = stream?.audio?.pluginMedia
        current?.let { prior ->
            if (prior.slot == slot) prior.sample(player.currentPosition)
            prior.playing = player.isPlaying
            if (player.playbackState == Player.STATE_ENDED) return finish(true)
            if (prior.slot == slot && player.playbackState != Player.STATE_IDLE && (!player.isPlaying ||
                    media?.revision == prior.media.revision && prior.song.id == stream?.origin?.track?.id)) return
            finish(false)
        }
        if (media == null || slot == null || stream.origin.foreignTrack != null ||
            stream.origin.track.playbackProvider != media.provider || !PluginHub.allowed(media.provider, "reports")) return
        val session = Session(slot, media, stream.origin.track, stream.audio.quality?.wire,
            player.duration.takeIf { it > 0 } ?: stream.origin.track.duration, player.currentPosition, true)
        current = session
        submit(session, true)
    }

    fun close() {
        player.removeListener(this)
        current?.sample(player.currentPosition)
        finish(false)
        events.close()
    }
}
