// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.HeartRating
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Rating
import androidx.media3.common.ThumbRating
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.ControllerInfo
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

@UnstableApi
internal open class SystemMediaCallback(
    private val context: Context,
    private val scope: CoroutineScope,
    private val library: Library,
    private val queue: PlaybackQueueController,
    private val awaitQueue: suspend () -> Unit,
    private val awaitRuntime: suspend () -> Unit,
    private val local: LocalMediaBrowser? = null,
) : MediaLibrarySession.Callback {
    private val catalog = SystemMediaCatalog(library, awaitRuntime, local = local)
    private data class Search(val request: MediaQuery, val accounts: Map<MusicProvider, PlaybackAccount>, val tracks: List<Track>)
    // Framework MediaBrowser and MediaController are separate Binder clients. A verified
    // legacy UID/package must be able to play an id returned to its own browser.
    private data class SearchOwner(val uid: Int, val name: String, val client: ControllerInfo?)
    private fun owner(info: ControllerInfo) = SearchOwner(info.uid, info.packageName,
        info.takeUnless { it.uid >= 0 && it.controllerVersion == ControllerInfo.LEGACY_CONTROLLER_VERSION })
    private val searches = android.util.LruCache<SearchOwner, Search>(8)
    private val pending = mutableMapOf<ControllerInfo, ListenableFuture<LibraryResult<Void>>>()
    private var commandRevision = 0L
    private class Resumption(val controller: ControllerInfo)
    private var resuming: Resumption? = null

    // Browser and transport are independent connections, even when Media3 reports the same
    // package and UID. Never share a grant by package name or by ControllerInfo.equals().
    private val autoConnections = java.util.Collections.newSetFromMap(
        java.util.IdentityHashMap<ControllerInfo, Boolean>())

    protected fun access(session: MediaSession, controller: ControllerInfo): MediaAccess =
        if (controller in autoConnections) MediaAccess.Auto else context.accessFor(session, controller)

    override fun onConnect(session: MediaSession, controller: ControllerInfo): MediaSession.ConnectionResult {
        val started = CarDiagnostics.start()
        val access = context.accessFor(session, controller)
        if (CodaLogger.enabled(LogLevel.ERROR)) CodaLogger.withTrace(CodaLogger.child()) {
            CarDiagnostics.record("connect.$access", if (access == MediaAccess.Denied) SessionError.ERROR_PERMISSION_DENIED else 0,
                client = controller, started = started)
            val bridge = if (controller.controllerVersion == ControllerInfo.LEGACY_CONTROLLER_VERSION) "legacy" else "media3"
            // Media3 filters unavailable commands before any player callback reaches the app.
            // Report the grant at connect time, without claiming a filtered request was sent.
            CarDiagnostics.record("$bridge.search." + if (access.canBrowse) "available" else "restricted", client = controller)
        }
        if (access == MediaAccess.Auto) autoConnections.add(controller)
        if (access == MediaAccess.Denied) return MediaSession.ConnectionResult.reject()
        return MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
            .setAvailableSessionCommands(access.sessionCommands())
            .setAvailablePlayerCommands(access.playerCommands()).build()
    }

    override fun onDisconnected(session: MediaSession, controller: ControllerInfo) {
        CarDiagnostics.record("disconnect", client = controller)
        queue.selection.disconnect(controller)
        autoConnections.remove(controller)
        if (resuming?.controller === controller) {
            resuming = null
            commandRevision++
        }
        searches.remove(owner(controller))
        pending.remove(controller)?.cancel(false)
    }

    protected fun forgetLegacyConnections() {
        // The transport may own a pending selection without ever browsing under
        // that Binder identity. Retire it alongside this host's browser connections.
        autoConnections.removeAll {
            if (it.controllerVersion != ControllerInfo.LEGACY_CONTROLLER_VERSION) return@removeAll false
            queue.selection.disconnect(it)
            true
        }
        val owner = resuming?.controller
        if (owner?.packageName == AUTO_PACKAGE && owner.controllerVersion == ControllerInfo.LEGACY_CONTROLLER_VERSION) {
            resuming = null
            commandRevision++
        }
    }

    override fun onMediaButtonEvent(session: MediaSession, controllerInfo: ControllerInfo, intent: Intent): Boolean {
        val reject = context.accessFor(session, controllerInfo) == MediaAccess.Denied &&
            !(controllerInfo.uid < 0 && controllerInfo.packageName == context.packageName && intent.isSessionAction(session.id))
        CarDiagnostics.record("button", if (reject) SessionError.ERROR_PERMISSION_DENIED else 0, client = controllerInfo)
        if (reject) return true
        // Some steering wheels emit SKIP_* instead of NEXT/PREVIOUS. Media3 handles the
        // standard transport keys, including headset-hook timing and double taps.
        val key = hardwareKey(intent)
        if (key == android.view.KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD || key == android.view.KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD) {
            commandRevision++
            queue.selection.cancel()
            if (key == android.view.KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD) session.player.seekToNextMediaItem()
            else session.player.seekToPrevious()
            return true
        }
        return false
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onPlayerCommandRequest(session: MediaSession, controller: ControllerInfo, playerCommand: Int): Int {
        queue.selection.command(session, controller, playerCommand)
        // A pause/stop can arrive while a slow lookup or the initial queue read is still pending.
        when (playerCommand) {
            Player.COMMAND_PLAY_PAUSE, Player.COMMAND_STOP, Player.COMMAND_SET_MEDIA_ITEM,
            Player.COMMAND_CHANGE_MEDIA_ITEMS, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> commandRevision++
        }
        return SessionResult.RESULT_SUCCESS
    }

    override fun onPlayerInteractionFinished(session: MediaSession, controller: ControllerInfo, playerCommands: Player.Commands) {
        queue.selection.finished(controller, playerCommands)
    }

    override fun onPlaybackResumption(
        mediaSession: MediaSession, controller: ControllerInfo, isForPlayback: Boolean,
    ): ListenableFuture<MediaItemsWithStartPosition> {
        CarDiagnostics.record(if (isForPlayback) "resume" else "recent", client = controller)
        if (!isForPlayback) return scope.mediaFuture {
            awaitQueue()
            if (!catalog.enabled()) throw IOException("资料库不可用")
            val saved = queue.capture()
            val track = saved.arrangement.slots.firstOrNull { it.id == saved.currentId }?.track
                ?.takeUnless { it.privateCloud } ?: throw IOException("没有最近播放")
            val position = saved.position
            MediaItemsWithStartPosition(listOf(context.recentItem(track, position)), 0, position)
        }
        val blocked = queue.selection.intercept(play = true, owner = controller)
        val revision = ++commandRevision
        val request = Resumption(controller)
        resuming = request
        val result = SettableFuture.create<MediaItemsWithStartPosition>()
        // Complete on the player looper after Media3 has attached its listener. Media3 invokes
        // play even on a failed future, so a late response must also suppress its implicit play.
        val job = scope.launch(Dispatchers.Main) {
            awaitQueue()
            if (!result.isCancelled) queue.completeResumption(result, !blocked && revision == commandRevision && catalog.enabled())
        }
        job.invokeOnCompletion {
            if (resuming === request) resuming = null
            if (!result.isDone) queue.completeResumption(result, current = false)
        }
        return result
    }

    protected fun allowed(session: MediaSession, controller: ControllerInfo) =
        access(session, controller).canBrowse && catalog.enabled()

    override fun onGetLibraryRoot(
        session: MediaLibrarySession, browser: ControllerInfo, params: LibraryParams?,
    ): ListenableFuture<LibraryResult<MediaItem>> {
        if (!allowed(session, browser)) return denied()
        val root = MediaItem.Builder().setMediaId(LIBRARY_ROOT)
            .setMediaMetadata(MediaMetadata.Builder().setTitle("Coda 资料库")
                .setIsBrowsable(true).setIsPlayable(false).setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED).build())
            .build()
        return Futures.immediateFuture(LibraryResult.ofItem(root, params))
    }

    override fun onGetChildren(
        session: MediaLibrarySession, browser: ControllerInfo, parentId: String,
        page: Int, pageSize: Int, params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        if (!allowed(session, browser)) return denied()
        if (page < 0 || pageSize <= 0 || parentId.length > 1300) return badRequest()
        if (local != null) return scope.mediaFuture {
            withContext(Dispatchers.IO) {
                try { LibraryResult.ofItemList(local.children(parentId, page, pageSize), params) }
                catch (_: IllegalArgumentException) { LibraryResult.ofError(SessionError.ERROR_BAD_VALUE) }
            }
        }
        if (parentId != LIBRARY_ROOT) return badRequest()
        return scope.mediaFuture {
            val tracks = catalog.libraryTracks()
            LibraryResult.ofItemList(tracks.mediaPage(page, pageSize).map(Track::libraryItem), params)
        }
    }

    private suspend fun knownTrack(controller: ControllerInfo, id: String): Track? {
        if (id.isBlank() || id.length > 512) return null
        val search = searches.get(owner(controller))?.takeIf { it.accounts == catalog.accounts() }
        search?.tracks?.firstOrNull { it.localUri == null && it.systemId() == id }?.let { return it }
        if (local != null) return withContext(Dispatchers.IO) {
            local.track(id) ?: search?.tracks?.firstOrNull { it.systemId() == id && it.localUri != null }
                ?.let { context.localMusic.index.find(it.id, visibleOnly = true)?.track }
        }
        val tracks = catalog.libraryTracks()
        return withContext(Dispatchers.Default) { tracks.firstOrNull { it.systemId() == id } }
    }

    override fun onGetItem(
        session: MediaLibrarySession, browser: ControllerInfo, mediaId: String,
    ): ListenableFuture<LibraryResult<MediaItem>> {
        if (!allowed(session, browser)) return denied()
        if (mediaId == LIBRARY_ROOT) return onGetLibraryRoot(session, browser, null)
        return scope.mediaFuture {
            if (local != null && (mediaId == "coda.favorites" || mediaId.startsWith("coda.local."))) {
                withContext(Dispatchers.IO) { local.item(mediaId) }?.let { return@mediaFuture LibraryResult.ofItem(it, null) }
            }
            knownTrack(browser, mediaId)?.let { LibraryResult.ofItem(it.libraryItem(), null) }
                ?: LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
        }
    }

    override fun onSearch(
        session: MediaLibrarySession, browser: ControllerInfo, query: String, params: LibraryParams?,
    ): ListenableFuture<LibraryResult<Void>> {
        if (!allowed(session, browser)) {
            CarDiagnostics.record("search.denied", SessionError.ERROR_PERMISSION_DENIED, client = browser)
            if (query.isNotEmpty()) session.notifySearchResultChanged(browser, query, 0, params)
            return denied()
        }
        val request = MediaQuery.parse(query, params?.extras)?.takeUnless { it.resume } ?: run {
            CarDiagnostics.record("search.invalid", SessionError.ERROR_BAD_VALUE, client = browser)
            if (query.isNotEmpty()) session.notifySearchResultChanged(browser, query, 0, params)
            return badRequest()
        }
        pending.remove(browser)?.cancel(false)
        searches.remove(owner(browser))
        val result = scope.mediaFuture {
            val started = CarDiagnostics.start()
            CarDiagnostics.record("search.start", client = browser)
            val tracks = try {
                catalog.find(request)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                CarDiagnostics.record("search.cancelled", client = browser, started = started)
                throw cancelled
            } catch (error: Exception) {
                logFailure(LogModule.MEDIA, "search", error)
                emptyList()
            }
            CarDiagnostics.record("search.results", tracks.size, client = browser, started = started)
            searches.put(owner(browser), Search(request, catalog.accounts(), tracks))
            if (query.isNotEmpty()) session.notifySearchResultChanged(browser, query, tracks.size, params)
            LibraryResult.ofVoid(params)
        }
        pending[browser] = result
        result.addListener({ pending.remove(browser, result) }, Runnable::run)
        return result
    }

    override fun onGetSearchResult(
        session: MediaLibrarySession, browser: ControllerInfo, query: String, page: Int, pageSize: Int, params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        if (!allowed(session, browser)) {
            CarDiagnostics.record("search.denied", SessionError.ERROR_PERMISSION_DENIED, client = browser)
            return denied()
        }
        val request = MediaQuery.parse(query, params?.extras)
        if (page < 0 || pageSize <= 0 || request == null || request.resume) {
            CarDiagnostics.record("search.invalid", SessionError.ERROR_BAD_VALUE, client = browser)
            return badRequest()
        }
        val result = searches.get(owner(browser))?.takeIf {
            it.request.query == request.query && it.accounts == catalog.accounts()
        } ?: run {
            CarDiagnostics.record("search.stale", SessionError.ERROR_BAD_VALUE, client = browser)
            return badRequest()
        }
        val items = result.tracks.mediaPage(page, pageSize).map(Track::libraryItem)
        CarDiagnostics.record("search.result", items.size, client = browser)
        return Futures.immediateFuture(LibraryResult.ofItemList(items, params))
    }

    override fun onSetMediaItems(
        mediaSession: MediaSession, controller: ControllerInfo, mediaItems: MutableList<MediaItem>,
        startIndex: Int, startPositionMs: Long,
    ): ListenableFuture<MediaItemsWithStartPosition> {
        val access = access(mediaSession, controller)
        val item = mediaItems.singleOrNull()
        if (access == MediaAccess.App && (item == null || item.queueSlotId() != null &&
                item.requestMetadata.searchQuery == null)) {
            CarDiagnostics.record("selection.app", mediaItems.size, client = controller)
            queue.selection.cancel()
            commandRevision++
            return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
        }
        commandRevision++
        return queue.selection.select(scope, mediaSession, controller, access, item, startIndex, awaitRuntime,
            { allowed(mediaSession, controller) }) { target, query ->
            resolveSelection(controller, access, target, query, startPositionMs)
        }
    }

    protected open suspend fun resolveSelection(
        controller: ControllerInfo, access: MediaAccess, item: MediaItem, query: MediaQuery?, startPositionMs: Long,
    ): MediaItemsWithStartPosition {
        if (query?.resume == true) {
            awaitQueue()
            queue.resumeItems()?.let { restored ->
                if (!query.shuffle) return restored
                val providers = catalog.accounts().keys.toList()
                val eligible = restored.mediaItems.indices.filter { index ->
                    val candidate = restored.mediaItems[index]
                    candidate.radioState() == null && candidate.track()?.let { visible(it, providers) } == true
                }
                if (eligible.isNotEmpty()) return MediaItemsWithStartPosition(restored.mediaItems, eligible.random(), 0L)
            }
        }
        val results = when {
            query == null -> listOfNotNull(knownTrack(controller, item.mediaId))
            query.resume -> catalog.libraryTracks()
            else -> catalog.find(query)
        }
        if (results.isEmpty()) throw IOException("没有匹配的曲目")
        return withContext(Dispatchers.Default) {
            val index = if (query?.shuffle == true) results.indices.random() else 0
            val position = startPositionMs.coerceIn(0L, results[index].duration.coerceAtLeast(0L))
            MediaItemsWithStartPosition(results.map(Track::searchItem), index, position)
        }
    }

    override fun onSetRating(
        session: MediaSession, controller: ControllerInfo, rating: Rating,
    ) = onSetRating(session, controller, session.player.currentMediaItem?.mediaId.orEmpty(), rating)

    override fun onSetRating(
        session: MediaSession, controller: ControllerInfo, mediaId: String, rating: Rating,
    ): ListenableFuture<SessionResult> {
        if (!allowed(session, controller)) return error(SessionError.ERROR_PERMISSION_DENIED)
        val track = session.player.currentMediaItem?.takeIf { it.mediaId == mediaId }?.track()
            ?: return error(SessionError.ERROR_BAD_VALUE)
        val wanted = when (rating) {
            is HeartRating -> rating.isHeart
            is ThumbRating -> rating.isThumbsUp
            else -> return error(SessionError.ERROR_NOT_SUPPORTED)
        }
        return scope.mediaFuture {
            setLocalFavorite(track, wanted && rating.isRated)
        }
    }

    /** Platform mutations always require a target selected in the in-app favorite panel. */
    private suspend fun setLocalFavorite(track: Track, desired: Boolean? = null): SessionResult = try {
        library.setFavorite(track, desired)
        SessionResult(SessionResult.RESULT_SUCCESS)
    } catch (_: IOException) {
        SessionResult(SessionError.ERROR_IO)
    }

    private fun Player.playExisting() {
        if (playbackState == Player.STATE_ENDED) seekToDefaultPosition()
        if (playbackState == Player.STATE_IDLE) prepare()
        play()
    }

    // A Bluetooth signal has lower priority than every pending user or host request.
    suspend fun resumeInVehicle(approve: () -> Boolean): Boolean {
        val revision = commandRevision
        awaitQueue()
        // The queue read may complete between ExoPlayer's mutation and its batched onEvents.
        // Refresh the forwarding player before inspecting its cursor and after requesting play.
        queue.refreshTransport()
        val player = queue.sessionPlayer
        if (revision != commandRevision || resuming != null || queue.selection.selecting ||
            !catalog.enabled() || player.currentMediaItem == null || player.playerError != null ||
            player.playWhenReady || !approve()) return false
        player.playExisting()
        queue.refreshTransport()
        return player.playWhenReady
    }

    fun control(session: MediaSession, controller: ControllerInfo, action: String, args: Bundle): ListenableFuture<SessionResult> {
        val access = access(session, controller)
        if (!access.canBrowse || !catalog.enabled() || action == DESKTOP_ACTION && access != MediaAccess.App) {
            CarDiagnostics.record("control.denied", SessionError.ERROR_PERMISSION_DENIED, client = controller)
            return error(SessionError.ERROR_PERMISSION_DENIED)
        }
        val command = if (action == DESKTOP_ACTION) args.getString("command") else action
        val revision = if (command in listOf("voice", "play", "pause", "previous", "next")) ++commandRevision else commandRevision
        return scope.mediaFuture {
            if (command != "voice") awaitQueue()
            val player = session.player
            if ((command == SHUFFLE_ACTION || command == REPEAT_ACTION) &&
                player.currentMediaItem?.mediaMetadata?.extras?.containsKey(RADIO_MODE_KEY) == true)
                return@mediaFuture SessionResult(SessionError.ERROR_NOT_SUPPORTED)
            if (command == "voice") {
                val item = MediaItem.Builder().setRequestMetadata(MediaItem.RequestMetadata.Builder().setExtras(args).build()).build()
                val selection = onSetMediaItems(session, controller, mutableListOf(item), 0, 0)
                val selecting = commandRevision
                val result = selection.awaitResult() ?: return@mediaFuture SessionResult(
                    if (selection.isCancelled) SessionError.INFO_CANCELLED else SessionError.ERROR_BAD_VALUE)
                if (selecting != commandRevision) return@mediaFuture SessionResult(SessionError.INFO_CANCELLED)
                player.setMediaItems(result.mediaItems, result.startIndex, result.startPositionMs)
            }
            val item = player.currentMediaItem ?: return@mediaFuture SessionResult(SessionError.ERROR_INVALID_STATE)
            when (command) {
                "play", "voice" -> {
                    if (command == "play" && revision != commandRevision) return@mediaFuture SessionResult(SessionError.INFO_CANCELLED)
                    player.playExisting()
                }
                "pause" -> player.pause()
                "next" -> player.seekToNextMediaItem()
                "previous" -> player.seekToPrevious()
                FAVORITE_ACTION -> return@mediaFuture setLocalFavorite(
                    item.track() ?: return@mediaFuture SessionResult(SessionError.ERROR_BAD_VALUE))
                SHUFFLE_ACTION -> player.shuffleModeEnabled = !player.shuffleModeEnabled
                REPEAT_ACTION -> player.repeatMode = nextRepeatMode(player.repeatMode)
                else -> return@mediaFuture SessionResult(SessionError.ERROR_BAD_VALUE)
            }
            SessionResult(SessionResult.RESULT_SUCCESS)
        }
    }

    private fun error(code: Int) = Futures.immediateFuture(SessionResult(code))
    private fun <T> denied() = Futures.immediateFuture(LibraryResult.ofError<T>(SessionError.ERROR_PERMISSION_DENIED))
    private fun <T> badRequest() = Futures.immediateFuture(LibraryResult.ofError<T>(SessionError.ERROR_BAD_VALUE))
}
