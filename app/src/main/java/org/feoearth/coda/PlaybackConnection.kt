// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun Context.playbackController(listener: MediaController.Listener? = null): ListenableFuture<MediaController> =
    MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java)))
        .apply { if (listener != null) setListener(listener) }.buildAsync()

internal suspend fun <T> ListenableFuture<T>.awaitResult(): T? = suspendCancellableCoroutine { continuation ->
    addListener({ continuation.resume(runCatching { get() }.getOrNull()) }, Runnable::run)
    continuation.invokeOnCancellation { cancel(false) }
}

/** One in-flight bind per owner. Retrying a connection never retries the command that caused it. */
internal class PlaybackConnection(
    context: Context,
    private val scope: CoroutineScope,
    private val attached: (MediaController) -> Unit,
    private val detached: () -> Unit,
    private val failed: () -> Unit,
    private val bind: (MediaController.Listener) -> ListenableFuture<MediaController> = context::playbackController,
) : MediaController.Listener {
    private val handler = Handler(Looper.getMainLooper())
    private var binding: ListenableFuture<MediaController>? = null
    private var waiting: CompletableDeferred<MediaController?>? = null
    private var retry: Job? = null
    private var attempts = 0
    private var requested = false
    private var foreground = false
    private var closed = false
    var controller: MediaController? = null
        private set

    fun setForeground(visible: Boolean) {
        foreground = visible
        retry?.cancel()
        retry = null
        attempts = 0
        if (visible && requested && controller?.isConnected != true) scope.launch { connect() }
    }

    suspend fun connect(): MediaController? {
        if (closed) return null
        requested = true
        controller?.let { if (it.isConnected) return it else onDisconnected(it) }
        waiting?.let { return it.await()?.takeIf { player -> player === controller && player.isConnected } }
        val result = CompletableDeferred<MediaController?>()
        waiting = result
        val future = runCatching { bind(this) }.getOrNull()
        binding = future
        if (future == null) finish(null)
        else {
            val timeout = Runnable { if (binding === future && waiting === result) finish(null) }
            handler.postDelayed(timeout, 10_000)
            future.addListener({
                handler.removeCallbacks(timeout)
                if (binding === future) finish(runCatching { future.get() }.getOrNull()?.takeIf { it.isConnected })
            }, handler::post)
        }
        return result.await()?.takeIf { it === controller && it.isConnected }
    }

    private fun finish(player: MediaController?) {
        val result = waiting ?: return
        waiting = null
        if (player == null) {
            releaseBinding()
            failed()
            retryIfVisible()
        } else {
            controller = player
            attempts = 0
            attached(player)
        }
        result.complete(player)
    }

    override fun onDisconnected(controller: MediaController) {
        if (controller !== this.controller || closed) return
        detached()
        this.controller = null
        releaseBinding()
        retryIfVisible()
    }

    private fun retryIfVisible() {
        if (!foreground || closed || retry?.isActive == true) return
        val waitMs = 500L shl attempts.coerceAtMost(5)
        attempts++
        retry = scope.launch {
            delay(waitMs)
            retry = null
            if (foreground && controller == null) connect()
        }
    }

    private fun releaseBinding() {
        val old = binding
        binding = null
        old?.let(MediaController::releaseFuture)
    }

    fun close() {
        closed = true
        retry?.cancel()
        if (controller != null) detached()
        controller = null
        waiting?.complete(null)
        waiting = null
        releaseBinding()
        handler.removeCallbacksAndMessages(null)
    }
}

/** Register after the first drawing pass. LifecycleRegistry also replays an existing ON_START.
 * ComponentActivity.onStart() itself can still observe CREATED before the post-start callback. */
internal fun androidx.lifecycle.Lifecycle.observePlaybackVisibility(onVisible: (Boolean) -> Unit) {
    addObserver(androidx.lifecycle.LifecycleEventObserver { _, event ->
        when (event) {
            androidx.lifecycle.Lifecycle.Event.ON_START -> onVisible(true)
            androidx.lifecycle.Lifecycle.Event.ON_STOP -> onVisible(false)
            else -> Unit
        }
    })
}
