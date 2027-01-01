// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope

/** One replace-queue intent at a time. The controller and pending state belong
 * to the main looper. Workers only read an immutable snapshot of the rows. */
internal class PlaybackRequests(
    private val scope: CoroutineScope,
    private val connect: suspend () -> MediaController?,
    private val cancelSelections: () -> Unit,
    private val retireContinuation: () -> Unit,
    private val onError: (String?) -> Unit,
) {
    private class Pending(val job: Job, val provider: MusicProvider?)
    private var request by mutableStateOf<Pending?>(null)
    val pending get() = request != null

    // An occurrence, not just a track ID. No replay on return from the background or a UI mode change.
    private val selections = MutableSharedFlow<String>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val localSelections = selections.asSharedFlow()

    fun cancel() {
        val previous = request
        request = null
        previous?.job?.cancel()
    }

    fun stop(controller: MediaController?) {
        // Cancel both the queue build and any earlier catalog fetch before stopping the session.
        beginSelection()
        RuntimeAccess.selected(null)
        if (controller?.isConnected == true) {
            controller.stop()
        } else {
            // The service may already be playing while the activity is reconnecting.
            PlaybackDeck.current.value?.player?.run {
                pause()
                stop()
            }
        }
    }

    /** Claim a selection before fetching a playlist or radio page. Waiting
     * until its rows arrive would let the previous encoding change the queue
     * and invalidate the new selection's generation check. */
    fun beginSelection() {
        cancel()
        cancelSelections()
    }

    // A provider or account can be replaced while preparing a large playlist.
    // Leave other platforms, local playback and the active timeline untouched.
    fun invalidate(provider: MusicProvider) {
        if (request?.provider == provider) cancel()
    }

    fun <T> play(
        rows: List<T>, index: Int, provider: MusicProvider? = null, fromRemote: Boolean = false, item: (T) -> MediaItem,
    ) {
        if (index !in rows.indices) return
        // Some callers expose a reversed view or a snapshot list from Compose.
        val snapshot = rows.toList()
        submit(index, provider, fromRemote) {
            supervisorScope {
                // Bind and prepare concurrently. An encoding error belongs to
                // this command, not to the lifetime of the shared connection.
                val worker = async(Dispatchers.Default) {
                    snapshot.map { row ->
                        ensureActive()
                        item(row)
                    }
                }
                val player = connect()
                if (player == null) {
                    worker.cancel()
                    null
                } else player to worker.await()
            }
        }
    }

    // A listening feed already has occurrence IDs. Its continuation must be
    // installed after retiring the previous queue and before any new player events.
    fun playPrepared(items: List<MediaItem>, index: Int, provider: MusicProvider) {
        if (index in items.indices) submit(index, provider) { connect()?.let { it to items } }
    }

    private fun submit(
        index: Int, provider: MusicProvider?, fromRemote: Boolean = false,
        prepare: suspend () -> Pair<MediaController, List<MediaItem>>?,
    ) {
        beginSelection()
        val next = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext.job
            try {
                val (player, items) = prepare() ?: return@launch
                ensureActive()
                if (request?.job !== self || !player.isConnected) return@launch
                request = null
                retireContinuation()
                onError(null)
                val slot = items[index].queueSlotId()
                RuntimeAccess.selected(slot)
                player.setMediaItems(items, index, 0)
                player.prepare()
                player.play()
                if (!fromRemote && slot != null) selections.tryEmit(slot)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ensureActive()
                if (request != null && request?.job !== self) return@launch
                CodaLogger.event(LogModule.PLAYBACK, "queue.request.failed", LogLevel.ERROR, error = failure)
                onError("播放队列加载失败")
            } finally {
                if (request?.job === self) request = null
            }
        }
        request = Pending(next, provider)
        if (!next.start() && request?.job === next) request = null
    }
}
