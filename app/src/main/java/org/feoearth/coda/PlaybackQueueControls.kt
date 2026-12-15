package org.feoearth.coda

import android.os.Bundle
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

internal const val EDIT_PLAYBACK_QUEUE = "coda.queue.edit"
internal const val PLAYBACK_HANDOFF = "coda.queue.handoff"

internal class PlaybackQueueControls(private val controller: () -> MediaController?) {
    val state = PlayerQueue.state

    fun insert(track: Track, intent: PlaybackIntent, next: Boolean, offlineScope: String? = null) {
        edit(if (next) "next" else "append") {
            putString("track", track.toJson().toString())
            putString("intent", intent.name)
            putString(OFFLINE_SCOPE_KEY, offlineScope)
        }
    }

    fun extend(tracks: List<Track>, continuationId: String) {
        edit("extend") {
            putStringArrayList("tracks", ArrayList(tracks.map { it.toJson().toString() }))
            putString("slot", continuationId)
        }
    }

    fun move(move: QueueMove) {
        edit("move") {
            putLong("generation", move.generation)
            putString("from", move.from)
            putString("to", move.to)
            putString("current", move.expectedCurrent)
        }
    }

    // seekToPrevious() can restart the current song after a few seconds. A card
    // swipe always changes occurrences, even when both slots hold the same song.
    fun skipArtwork(source: String, target: String, skip: ArtworkSkip): Boolean {
        val player = controller()?.takeIf { it.isConnected } ?: return false
        if (player.currentMediaItem?.queueSlotId() != source) return false
        val next = skip == ArtworkSkip.Next
        val index = if (next) player.nextMediaItemIndex else player.previousMediaItemIndex
        if (index !in 0 until player.mediaItemCount || player.getMediaItemAt(index).queueSlotId() != target) return false
        if (next) player.seekToNextMediaItem() else player.seekToPreviousMediaItem()
        return true
    }

    fun select(id: String) {
        RuntimeAccess.selected(id)
        edit("select") { putString("slot", id) }
    }
    fun remove(id: String) { edit("remove") { putString("slot", id) } }
    fun dropProvider(provider: MusicProvider) { edit("drop-provider") { putString("provider", provider.name) } }
    fun retry(resourceId: String) { edit("retry") { putString("resource", resourceId) } }

    suspend fun publish(account: Long) = handoff(Bundle().apply { putLong("account", account) })

    suspend fun resume(offer: PlaybackOffer) {
        val request = UUID.randomUUID().toString()
        activeResume.set(request)
        try {
            handoff(Bundle().apply {
                putLong("account", offer.account)
                putString("device", offer.deviceID)
                putString("offer", HandoffCodec.encodeOffer(offer).toString())
                putString("resumeRequest", request)
            })
        } finally {
            activeResume.compareAndSet(request, null)
        }
    }

    companion object {
        // Cancelling a MediaController future does not necessarily cancel work
        // already dispatched to the service. Only the latest explicit resume may commit.
        private val activeResume = AtomicReference<String?>()
        fun isCurrentResume(request: String?) = request != null && request == activeResume.get()
    }

    private suspend fun handoff(args: Bundle) {
        if (handoffAccountId() != args.getLong("account")) throw IOException("同步账号已切换")
        val player = controller()?.takeIf { it.isConnected } ?: throw IOException("播放器正在连接")
        val future = player.sendCustomCommand(SessionCommand(PLAYBACK_HANDOFF, Bundle.EMPTY), args)
        val result = suspendCancellableCoroutine { continuation ->
            future.addListener({ continuation.resume(runCatching { future.get() }.getOrNull()) }, Runnable::run)
            continuation.invokeOnCancellation { future.cancel(false) }
        }
        if (result?.resultCode != SessionResult.RESULT_SUCCESS) {
            throw IOException(result?.extras?.getString("notice") ?: "播放接续失败")
        }
    }

    private fun edit(action: String, fill: Bundle.() -> Unit): ListenableFuture<SessionResult>? =
        controller()?.sendCustomCommand(SessionCommand(EDIT_PLAYBACK_QUEUE, Bundle.EMPTY),
            Bundle().apply { putString("action", action); fill() })
}
