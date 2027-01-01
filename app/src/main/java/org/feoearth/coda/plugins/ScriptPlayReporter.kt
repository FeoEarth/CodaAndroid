// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.media3.common.Player
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.json.JSONObject

internal class ScriptPlaybackReport(val platform: ScriptPlatformAdapter, val song: Track, val quality: String?) {
    fun matches(other: ScriptPlaybackReport?) = other != null && song.id == other.song.id &&
        platform.provider == other.platform.provider && platform.revision == other.platform.revision
}

internal fun ResolvedPlayback.playbackReport(durationMs: Long): ScriptPlaybackReport? {
    val song = origin.track
    if (audio.preview || origin.local || offline || origin.foreignTrack != null ||
        song.duration > 0 && !PlaybackDuration.matches(song.duration, durationMs)) return null
    val provider = song.playbackProvider ?: return null
    if (!PluginHub.allowed(provider, "reports") || PlaybackAccounts.version(provider).expired) return null
    val platform = ScriptPlatformAdapter(provider)
    val media = audio.pluginMedia
    if (media != null) {
        if (media.provider != provider || media.revision != platform.revision) return null
    } else {
        // LX keeps the original catalogue song in origin.track. Its matched id and
        // source revision identify the audio only, never the reporting account.
        if (origin.scriptId == null || provider !in MusicProvider.entries) return null
    }
    return ScriptPlaybackReport(platform, song, audio.quality?.wire)
}

/** One ordered worker per player. A queued report cannot follow an account switch. */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
internal class ScriptPlayReporter(
    private val player: Player,
    private val currentReport: () -> ScriptPlaybackReport?,
) : Player.Listener {
    private class Session(
        val slot: String, val report: ScriptPlaybackReport,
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
            val adapter = session.report.platform
            val provider = adapter.provider
            if (adapter.revision == PluginHub.revision(provider) && PluginHub.allowed(provider, "reports")) {
                val song = session.report.song.scriptSong()
                val event = JSONObject().put("type", if (start) "start" else "end")
                    .put("song", song).put("position", position)
                if (start) event.put("quality", session.report.quality)
                else event.put("duration", session.duration / 1000.0).put("progress", progress).put("completed", completed)
                adapter.optional("reports@1", "reportPlayback", event)
                if (start && adapter.revision == PluginHub.revision(provider))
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
        val report = if (player.isPlaying) currentReport() else null
        current?.let { prior ->
            if (prior.slot == slot) prior.sample(player.currentPosition)
            prior.playing = player.isPlaying
            if (player.playbackState == Player.STATE_ENDED) return finish(true)
            if (prior.slot == slot && player.playbackState != Player.STATE_IDLE &&
                (!player.isPlaying || prior.report.matches(report))) return
            finish(false)
        }
        if (report == null || slot == null) return
        val session = Session(slot, report,
            player.duration.takeIf { it > 0 } ?: report.song.duration, player.currentPosition, true)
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
