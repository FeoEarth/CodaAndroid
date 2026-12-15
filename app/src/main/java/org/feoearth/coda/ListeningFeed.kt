// SPDX-License-Identifier: AGPL-3.0-or-later
// Feed state and request fields follow Coda v0.1.5 QishuiListeningScenes.swift.
package org.feoearth.coda

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.Player
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import org.json.JSONObject

internal data class ListeningScene(val title: String, val mode: String, val id: Int? = null) {
    companion object {
        val default = ListeningScene("默认推荐", "default")
        val preferences = listOf(default, ListeningScene("熟悉模式", "familiar"), ListeningScene("新鲜模式", "fresh"))
    }
}

/** Serializable field of historical CatalogEntry snapshots. */
data class QishuiRadio(val id: String, val flow: Int, val trigger: String) : java.io.Serializable {
    private companion object { const val serialVersionUID = 1L }
}

internal sealed interface ListeningFeed {
    data class Scene(val value: ListeningScene) : ListeningFeed
    data class Radio(val value: QishuiRadio) : ListeningFeed
}

internal data class ListeningFeedState(
    val kind: ListeningFeed, val startedAt: Long, val count: Int = 0, val cursor: String = "", val more: Boolean = true,
)

internal data class ListeningFeedPage(val tracks: List<Track>, val state: ListeningFeedState)

internal data class ListeningHistoryItem(val id: String, val position: Long, val duration: Long) {
    fun json(): JSONObject = JSONObject().put("type", "track").put("media_id", id)
        .put("played_mills", position).put("duration", duration / 1000)
}

internal class ListeningQueueContinuation(
    private val scope: CoroutineScope, private val controls: PlaybackQueueControls,
) {
    var pendingMode by mutableStateOf<String?>(null)
        private set
    var activeMode by mutableStateOf<String?>(null)
        private set
    var sceneIssue by mutableStateOf<SceneIssue?>(null)
        private set
    var sceneFailureCode by mutableStateOf<String?>(null)
        private set

    private fun sceneFailure(error: Throwable?) {
        sceneIssue = error?.sceneIssue()
        sceneFailureCode = error.homeCode
    }
    private var revision = 0L
    var error by mutableStateOf<String?>(null)
        private set
    var provider by mutableStateOf<MusicProvider?>(null)
        private set
    private data class Session(val adapter: ScriptPlatformAdapter) {
        fun valid() = adapter.revision == PluginHub.revision(adapter.provider)

        fun feed(state: ListeningFeedState, history: List<ListeningHistoryItem>, excluded: Set<String>): ListeningFeedPage {
            check(valid())
            return ScriptDiscovery(adapter).sceneFeed(state, history, excluded)
        }
    }

    private data class Active(val session: Session, val state: ListeningFeedState, val slots: Set<String>)
    private var active: Active? = null
    private var loading: Job? = null
    private var selection: Job? = null
    private var nextRequest = 0L
    private val played = linkedMapOf<String, ListeningHistoryItem>()

    fun reset() {
        active = null
        provider = null
        revision++
        activeMode = null
        pendingMode = null
        loading?.cancel()
        selection?.cancel()
        selection = null
        loading = null
        played.clear()
        nextRequest = 0
        sceneFailure(null)
        error = null
    }

    fun start(kind: ListeningFeed, source: MusicProvider, play: (List<Track>) -> Set<String>) {
        val session = source.scriptPlatform()?.let(::Session) ?: return
        if (source != provider) reset()
        provider = source
        val mode = (kind as? ListeningFeed.Scene)?.value?.mode
        if (mode != null && mode == pendingMode) return
        val request = ++revision
        selection?.cancel()
        pendingMode = mode
        sceneFailure(null)
        error = null
        val state = ListeningFeedState(kind, System.currentTimeMillis() / 1000)
        selection = scope.launch {
            try {
                val page = runInterruptible(Dispatchers.IO) { session.feed(state, emptyList(), emptySet()) }
                if (request != revision || !session.valid()) return@launch
                if (page.tracks.isEmpty()) throw TrackUnavailable("${source.label}暂时没有推荐歌曲")
                selection = null
                val slots = play(page.tracks)
                provider = source
                active = Active(session, page.state, slots)
                activeMode = mode
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (request == revision && session.valid()) {
                    if (kind is ListeningFeed.Scene) sceneFailure(failure)
                    error = message(failure)
                }
            } finally {
                if (request == revision) pendingMode = null
            }
        }
    }

    val isActive get() = active != null

    fun record(track: Track?, position: Long) {
        if (active == null || track == null || track.playbackProvider != provider || track.duration <= 0 || position <= 0) return
        val id = track.remoteKey
        played.remove(id)
        played[id] = ListeningHistoryItem(id, position.coerceAtMost(track.duration), track.duration)
        if (played.size > 20) played.remove(played.keys.first())
    }

    fun update(player: Player, track: Track?, queue: List<QueueSlot>) {
        val current = active ?: return
        // A car selection can replace the queue while the phone is attached.
        if (!current.session.valid() || queue.none { it.id in current.slots }) { reset(); return }
        record(track, player.currentPosition)
        if (!current.state.more || loading?.isActive == true || System.currentTimeMillis() < nextRequest ||
            !player.needsQueueContinuation()) return
        val continuationId = player.currentMediaItem?.queueSlotId() ?: return
        val excluded = queue.mapTo(mutableSetOf()) { it.track.id }
        val history = played.values.toList().asReversed()
        loading = scope.launch {
            try {
                val page = runInterruptible(Dispatchers.IO) { current.session.feed(current.state, history, excluded) }
                if (active != current || !current.session.valid()) return@launch
                sceneFailure(null)
                error = null
                active = current.copy(state = page.state, slots = queue.mapTo(hashSetOf(), QueueSlot::id))
                nextRequest = System.currentTimeMillis() + if (page.tracks.isEmpty()) 5_000 else 1_000
                if (page.tracks.isNotEmpty()) controls.extend(page.tracks, continuationId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (active == current && current.session.valid()) {
                    val issue = failure.sceneIssue()
                    if (current.state.kind is ListeningFeed.Scene) sceneFailure(failure)
                    nextRequest = if (issue == SceneIssue.Retry) System.currentTimeMillis() + 10_000 else Long.MAX_VALUE
                    error = message(failure)
                }
            }
        }
    }

    private fun message(error: Exception) = when (error) {
        is PluginFailure, is TrackUnavailable -> error.localizedMessage.orEmpty()
        else -> "${provider?.label.orEmpty()}暂时无法载入下一批推荐"
    }
}
