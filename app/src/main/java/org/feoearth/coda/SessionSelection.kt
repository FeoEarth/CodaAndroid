// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.ControllerInfo
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import androidx.media3.session.SessionError
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.IdentityHashMap

/** Only the player looper owns selections. Legacy set/prepare/play is a single asynchronous
 * operation. Modern controllers enqueue separate commands, even after a failed set. */
@UnstableApi
internal class SessionSelection {
    private class Request(val owner: ControllerInfo) {
        val result = SettableFuture.create<MediaItemsWithStartPosition>()
        var bound = false
        var deferredPlay = false
        var awaitingTransport = false
    }

    private var pending: Request? = null
    val selecting get() = pending != null
    private var session: MediaSession? = null
    private val blocked = java.util.Collections.newSetFromMap(IdentityHashMap<ControllerInfo, Boolean>())
    private val commands = IdentityHashMap<ControllerInfo, LogTrace>()
    private val handler = Handler(Looper.getMainLooper())

    fun command(session: MediaSession, owner: ControllerInfo, command: Int) {
        this.session = session
        when (command) {
            Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS -> {
                cancel()
                blocked.remove(owner)
                CodaLogger.child()?.let { commands[owner] = it }
            }
            Player.COMMAND_STOP, Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_MEDIA_ITEM, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM -> {
                cancel()
                blocked.remove(owner)
            }
            Player.COMMAND_PLAY_PAUSE -> {
                val request = pending
                if (request == null) {
                    if (owner.controllerVersion != ControllerInfo.LEGACY_CONTROLLER_VERSION) blocked.remove(owner)
                } else if (request.owner !== owner) cancel()
                else if (owner.controllerVersion == ControllerInfo.LEGACY_CONTROLLER_VERSION) {
                    // PLAY_PAUSE is ambiguous here. The actual play/prepare/seek reaches the
                    // queue in this turn, even when prepareFromSearch is still resolving.
                    // A continuation already queued ahead of this post must see the
                    // interruption as well. Only a confirmed play can clear the fence.
                    request.awaitingTransport = true
                    handler.post { if (pending === request && request.awaitingTransport) cancel() }
                }
            }
        }
        if (CodaLogger.enabled()) {
            val trace = commands[owner] ?: PlaybackTimeline.traceFor(session.player.currentMediaItem?.playbackResourceId())
            CodaLogger.event(LogModule.MEDIA, "command.request", value = command.toLong(), trace = trace)
        }
    }

    /** Called at the actual queue mutation, not when a command is merely enqueued. */
    fun intercept(play: Boolean? = null, owner: ControllerInfo? = session?.controllerForCurrentRequest): Boolean {
        owner ?: return false
        if (play == false) {
            if (pending?.owner === owner) cancel()
            else blocked.remove(owner)
            return false
        }
        if (owner in blocked) {
            // A legacy host can send play separately after a failed prepareFromSearch.
            if (play == true) blocked.remove(owner)
            if (CodaLogger.enabled()) CodaLogger.withTrace(commands[owner]) {
                CarDiagnostics.record("command.stale", client = owner)
            }
            return true
        }
        val request = pending?.takeIf { it.owner === owner } ?: return false
        if (play == true) {
            request.awaitingTransport = false
            request.deferredPlay = true
        }
        return true
    }

    fun finished(owner: ControllerInfo, commands: Player.Commands) {
        if (pending?.owner === owner && !commands.contains(Player.COMMAND_SET_MEDIA_ITEM)) return
        val trace = this.commands.remove(owner)
        if (!CodaLogger.enabled() || !commands.contains(Player.COMMAND_SET_MEDIA_ITEM) || owner in blocked) return
        val stage = when {
            owner.controllerVersion != ControllerInfo.LEGACY_CONTROLLER_VERSION -> "media3.set"
            commands.contains(Player.COMMAND_PLAY_PAUSE) -> "legacy.play"
            else -> "legacy.prepare"
        }
        CodaLogger.withTrace(trace) { CarDiagnostics.record(stage, client = owner) }
    }

    fun cancel() {
        val active = pending ?: return
        pending = null
        blocked.add(active.owner)
        active.result.cancel(false)
    }

    // Initial vault hydration is part of readiness. Once a snapshot has been taken it
    // cannot be used after any account, source permission or platform boundary changes.
    fun accountsChanged() { if (pending?.bound == true) cancel() }

    fun disconnect(owner: ControllerInfo) {
        if (pending?.owner === owner) cancel()
        blocked.remove(owner)
        commands.remove(owner)
    }

    fun select(
        scope: CoroutineScope, session: MediaSession, owner: ControllerInfo, access: MediaAccess,
        item: MediaItem?, startIndex: Int, ready: suspend () -> Unit, allowed: () -> Boolean,
        resolve: suspend (MediaItem, MediaQuery?) -> MediaItemsWithStartPosition,
    ): ListenableFuture<MediaItemsWithStartPosition> {
        this.session = session
        cancel()
        val request = Request(owner)
        pending = request
        val meta = item?.requestMetadata
        val voice = meta?.searchQuery != null || item?.mediaId?.isBlank() == true ||
            runCatching { meta?.extras?.containsKey(android.app.SearchManager.QUERY) == true }.getOrDefault(false)
        val stage = if (voice) "play.voice" else "play.id"
        val trace = if (CodaLogger.enabled(LogLevel.ERROR)) {
            commands[owner]?.takeIf { it.generation == CodaLogger.generation } ?: CodaLogger.child()
        } else null
        val started = CarDiagnostics.start()
        // Let Media3 attach the callback before completing even a local/rejected request.
        if (trace != null && CodaLogger.enabled()) CodaLogger.withTrace(trace) {
            CarDiagnostics.record("$stage.start", client = owner)
            CarDiagnostics.record("access.$access", client = owner)
        }
        val job = scope.launch(Dispatchers.Main + CodaLogger.context(trace)) {
            try {
                if (request.awaitingTransport) throw CancellationException()
                if (!access.canBrowse || !allowed() || item == null || meta?.mediaUri != null ||
                    startIndex !in C.INDEX_UNSET..0 || item.localConfiguration != null &&
                    (voice || !item.mediaId.startsWith("auto/") || access !in listOf(MediaAccess.Auto, MediaAccess.App))) {
                    throw SecurityException("不支持此播放请求")
                }
                val query = if (voice) requireNotNull(MediaQuery.parse(meta?.searchQuery, meta?.extras)) else null
                val result = withTimeout(12_000L) {
                    ready()
                    ensureActive()
                    request.bound = true
                    if (!allowed()) throw SecurityException()
                    if (CodaLogger.enabled() && query != null) {
                        val action = when {
                            query.shuffle -> "shuffle"
                            query.resume -> "resume"
                            else -> query.kind.name
                        }
                        CarDiagnostics.record("voice.search.$action", client = owner)
                    }
                    resolve(item, query)
                }
                ensureActive()
                if (pending !== request || request.result.isCancelled || request.awaitingTransport) throw CancellationException()
                if (!allowed()) throw SecurityException()
                val selected = result.mediaItems.getOrNull(result.startIndex) ?: throw IOException("没有匹配的曲目")
                if (CodaLogger.enabled(LogLevel.ERROR)) {
                    PlaybackTimeline.bind(selected.playbackResourceId())
                    CarDiagnostics.record("selection.match", result.mediaItems.size, client = owner)
                }
                pending = null
                blocked.remove(owner)
                // Media3 preserves playWhenReady on set. A successful prepareFromSearch
                // must stay silent even when it replaces a previously playing item.
                if (query != null && session.player.playWhenReady) session.player.pause()
                if (query?.shuffle == true) session.player.shuffleModeEnabled = true
                CarDiagnostics.record(stage, client = owner, started = started)
                if (request.result.set(result) && request.deferredPlay && !session.player.playWhenReady) {
                    if (session.player.playbackState == Player.STATE_IDLE) session.player.prepare()
                    session.player.play()
                }
            } catch (error: Exception) {
                if (pending === request) {
                    pending = null
                    blocked.add(owner)
                }
                val code = when (error) {
                    is TimeoutCancellationException -> SessionError.ERROR_IO
                    is CancellationException -> {
                        request.result.cancel(false)
                        return@launch
                    }
                    is SecurityException -> SessionError.ERROR_PERMISSION_DENIED
                    is IllegalArgumentException -> SessionError.ERROR_BAD_VALUE
                    else -> SessionError.ERROR_IO
                }
                val reason = when (error) {
                    is TimeoutCancellationException, is java.net.SocketTimeoutException -> "selection.timeout"
                    is SecurityException -> "selection.denied"
                    is IllegalArgumentException -> "selection.invalid"
                    else -> "selection.failed"
                }
                CarDiagnostics.record(reason, code, error, owner, started)
                request.result.setException(error)
                runCatching { session.sendError(owner, SessionError(code, "暂时无法播放，请稍后重试")) }
            }
        }
        job.invokeOnCompletion {
            if (pending === request) {
                pending = null
                blocked.add(owner)
            }
            if (!request.result.isDone) request.result.cancel(false)
            if (request.result.isCancelled && trace != null && CodaLogger.enabled()) CodaLogger.withTrace(trace) {
                CarDiagnostics.record("selection.cancelled", client = owner, started = started)
            }
        }
        request.result.addListener({ if (request.result.isCancelled) job.cancel() }, Runnable::run)
        return request.result
    }
}
