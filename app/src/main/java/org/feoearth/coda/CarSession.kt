// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.core.net.toUri
import android.os.Bundle
import androidx.compose.runtime.snapshotFlow
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException

internal const val TRASH_ACTION = "coda.car.trash"

@UnstableApi
internal fun CarRow.mediaItem(pixels: Int = 512): MediaItem {
    val icon = when (id) {
        CAR_HOME -> "auto_home"
        CAR_EXPLORE -> "auto_explore"
        CAR_RADIO -> "auto_radio"
        CAR_MINE, "auto/more1", "auto/more2", "auto/more3" -> "auto_library"
        else -> null
    }
    val artwork = icon?.let { "android.resource://${BuildConfig.APPLICATION_ID}/drawable/$it".toUri() } ?: CarArtwork.uri(art, pixels)
    val metadata = MediaMetadata.Builder().setTitle(title.take(180)).setSubtitle(subtitle.take(180))
        .setIsBrowsable(!playable).setIsPlayable(playable).setArtworkUri(artwork)
        .setMediaType(when {
            playable -> MediaMetadata.MEDIA_TYPE_MUSIC
            entry?.kind == CatalogKind.Albums -> MediaMetadata.MEDIA_TYPE_ALBUM
            entry?.kind == CatalogKind.Artists -> MediaMetadata.MEDIA_TYPE_ARTIST
            entry?.kind == CatalogKind.Playlists -> MediaMetadata.MEDIA_TYPE_PLAYLIST
            else -> MediaMetadata.MEDIA_TYPE_FOLDER_MIXED
        })
    if (playable) metadata.setArtist(subtitle.take(180)).setDurationMs(durationMs).setAlbumTitle(album?.take(180))
    // Hosts choose the final layout. Keep song controls in a list and supply a grid hint
    // only for browsable collections with a cover.
    val style = when {
        icon != null -> MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_CATEGORY_LIST_ITEM
        entry != null && artwork != null -> MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM
        else -> null
    }
    if (group != null || style != null || positionMs != null) metadata.setExtras(Bundle().apply {
        if (positionMs != null && durationMs != null) putPlaybackProgress(positionMs, durationMs)
        if (group != null) putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, group)
        if (style != null) putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_SINGLE_ITEM, style)
    })
    return MediaItem.Builder().setMediaId(id).setMediaMetadata(metadata.build()).build()
}

@UnstableApi
internal open class CarSession(
    private val context: Context, private var player: Player, private val queue: PlaybackQueueController,
    private val scope: CoroutineScope, private val library: Library,
    private val ready: suspend () -> Unit, private val hasCustomDownloads: () -> Boolean,
    private val awaitQueue: suspend () -> Unit = ready,
    private val runtimeAvailable: () -> Boolean = { true },
) : SystemMediaCallback(context, scope, library, queue, awaitQueue, ready, LocalMediaBrowser(library, context.localMusic)), Player.Listener {
    private fun carBrowser(info: ControllerInfo) = when (access(session, info)) {
        MediaAccess.App, MediaAccess.Auto -> true
        else -> false
    }

    private lateinit var session: MediaLibrarySession
    private val network = context.getSystemService(ConnectivityManager::class.java)
    private val catalog = CarCatalog(context, library, scope, ::access, ::online)
    private var radio = PlaybackRadio(player, queue, scope, ::access, ::online)
    private data class BrowserHints(
        val auto: Boolean = false, val limit: Int = 4, val pixels: Int = 512, val foldersOnly: Boolean = false,
    )
    private val browsers = java.util.IdentityHashMap<ControllerInfo, BrowserHints>()
    private val connectionOwner = Any()
    private var displayTabs = AndroidAutoSettings.read(library.preferences).tabs()
    private val requests = java.util.IdentityHashMap<ControllerInfo, MutableSet<Job>>()
    private data class SearchDelivery(val browser: ControllerInfo, val query: String, val page: CarPage?, val code: Int)
    private var delivering: SearchDelivery? = null
    private val browsed = linkedSetOf<String>()
    private var refresh: Job? = null
    private var registration: Job? = null
    private var connectivity: Job? = null
    @Volatile private var connected = false
    private var closed = false
    @Volatile private var generation = 0L

    private fun online() = connected

    private fun access(): CarAccess {
        val directory = readPlatformDirectory(library.preferences)
        val revisions = directory.order.filterNot { it in directory.disabled }.associateWith(PlaybackStreams::accountRevision)
        val accounts = revisions.mapNotNull { (provider, account) ->
            val uid = account.id ?: return@mapNotNull null
            if (account.credentialFingerprint.isEmpty() || expiredMusicAccounts[provider] == uid) null
            else provider to account
        }.toMap()
        val providers = revisions.keys.filter { it in accounts ||
            directory.guestEnabled(it) && revisions[it]?.id == null }
        return CarAccess(providers, accounts, hasCustomDownloads() || OfflineStore.obtain(context).hasDeviceCustomFiles, generation, directory.disabled)
    }

    fun start(value: MediaLibrarySession) {
        session = value
        player.addListener(this)
        library.preferences.registerOnSharedPreferenceChangeListener(preferences)
        library.listPreferences.registerOnSharedPreferenceChangeListener(preferences)
        // Neither root nor tab subscriptions wait on ConnectivityService.
        refreshConnectivity()
        registration = scope.launch(Dispatchers.IO) {
            runRequest { network.observeNetworkChanges(connection) }.onFailure {
                CodaLogger.event(LogModule.AUTO, "network.observe", LogLevel.WARN, error = it)
                return@launch
            }
            try {
                awaitCancellation()
            } finally {
                runCatching { network.unregisterNetworkCallback(connection) }
            }
        }
        scope.launch {
            OfflineStore.indexChanges.collect {
                catalog.changed(CAR_DOWNLOADS)
                notify(CAR_DOWNLOADS)
            }
        }
        scope.launch { snapshotFlow { expiredMusicAccounts.toMap() }.drop(1).collect { invalidateAccounts() } }
    }

    fun attachDeck(deck: Player) {
        player.removeListener(this)
        radio.invalidate()
        player = deck
        radio = PlaybackRadio(deck, queue, scope, ::access, ::online)
        player.addListener(this)
        queueChanged()
        updateRadio()
    }

    fun queueChanged() {
        notify(CAR_QUEUE)
        notify(CAR_MINE)
        notify(CAR_RADIO)
        notify(AUTO_RECENT)
    }

    fun runtimeChanged() {
        notify(CAR_QUEUE)
        carTabs.forEach { notify(it.id) }
        notify(AUTO_RECENT)
    }

    fun close() {
        radio.invalidate()
        closed = true
        browsers.clear()
        updateCarConnection()
        queue.selection.cancel()
        requests.values.flatMap { it.toList() }.forEach { it.cancel() }
        player.removeListener(this)
        library.preferences.unregisterOnSharedPreferenceChangeListener(preferences)
        library.listPreferences.unregisterOnSharedPreferenceChangeListener(preferences)
        registration?.cancel()
        connectivity?.cancel()
        catalog.clear()
        CarArtwork.clear()
    }

    private val connection = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = update()
        override fun onLost(network: Network) = update()
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = update()
        private fun update() {
            scope.launch { if (!closed) refreshConnectivity() }
        }
    }

    private fun refreshConnectivity() {
        connectivity?.cancel()
        connectivity = scope.launch {
            val available = withContext(Dispatchers.IO) { DownloadManager.readNetworkState(context).connected }
            if (closed || available == connected) return@launch
            connected = available
            notifyBrowsed()
            if (available) radio.update() else radio.invalidate()
        }
    }

    private val preferences = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        when {
            closed -> Unit
            key == null -> {
                if (prefs === library.listPreferences) {
                    catalog.changed(CAR_RECENT)
                    notify(CAR_RECENT)
                    catalog.changed(CAR_FAVORITES)
                    notify(CAR_FAVORITES)
                } else {
                    refreshTabs()
                    invalidateAccounts()
                }
            }
            key.startsWith("music-") -> invalidateAccounts()
            key == AndroidAutoSettings.COLUMNS -> refreshTabs()
            key == Library.HISTORY -> {
                catalog.changed(CAR_RECENT)
                notify(CAR_RECENT)
            }
            key == Library.FAVORITES || key == Library.LOCAL -> {
                val id = if (key == Library.LOCAL) CAR_LOCAL else CAR_FAVORITES
                catalog.changed(id)
                notify(id)
            }
        }
    }

    private fun refreshTabs() {
        displayTabs = AndroidAutoSettings.read(library.preferences).tabs()
        notify(CAR_ROOT)
        for (index in 1..3) notify("auto/more$index")
    }

    fun localChanged() {
        catalog.changed(CAR_LOCAL)
        notify(CAR_LOCAL)
        if (!closed && session.getSubscribedControllers("coda.local.Songs").isNotEmpty()) {
            session.notifyChildrenChanged("coda.local.Songs", Int.MAX_VALUE, null)
        }
    }

    fun invalidateAccounts() {
        generation++
        radio.invalidate()
        catalog.clear()
        CarArtwork.clear()
        queue.selection.accountsChanged()
        refresh?.cancel()
        refresh = scope.launch {
            // Session and directory changes are committed separately during a platform switch.
            delay(180)
            if (queue.carConnected && runtimeAvailable()) {
                player.currentMediaItem?.localSlot()?.takeIf(access()::permits)?.let { CarArtwork.uri(it.track.artwork) }
            }
            notifyBrowsed()
        }
    }

    private fun notify(id: String) {
        if (!closed && id in browsed) session.notifyChildrenChanged(id, Int.MAX_VALUE, null)
    }

    private fun notifyBrowsed() = browsed.toList().forEach(::notify)

    override fun onEvents(player: Player, events: Player.Events) {
        if (closed || player !== this.player) return
        if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_TIMELINE_CHANGED,
                Player.EVENT_REPEAT_MODE_CHANGED, Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED)) {
            notify(CAR_QUEUE)
            notify(CAR_MINE)
            notify(AUTO_RECENT)
        } else if (events.contains(Player.EVENT_POSITION_DISCONTINUITY) ||
            events.contains(Player.EVENT_IS_PLAYING_CHANGED) && !player.isPlaying) {
            notify(AUTO_RECENT)
        }
        if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_PLAY_WHEN_READY_CHANGED,
                Player.EVENT_PLAYBACK_STATE_CHANGED)) {
            notify(CAR_RADIO)
            updateRadio()
        }
    }

    fun updateRadio() {
        radio.update()
    }

    override fun onDisconnected(session: MediaSession, controller: ControllerInfo) {
        super.onDisconnected(session, controller)
        if (browsers.remove(controller) != null) updateCarConnection()
        requests.remove(controller)?.toList()?.forEach { it.cancel() }
    }

    // A framework browser may disappear without a Media3 onDisconnected callback. onUnbind
    // runs only after the last client of this service action has gone away.
    fun legacyUnbound() {
        CarDiagnostics.record("unbind.legacy")
        val clients = browsers.keys.toList() + requests.keys.filter { it.packageName == AUTO_PACKAGE && it !in browsers }
        clients.filter { it.controllerVersion == ControllerInfo.LEGACY_CONTROLLER_VERSION }
            .forEach { onDisconnected(session, it) }
        forgetLegacyConnections()
    }

    private fun updateCarConnection() {
        val attached = browsers.values.any { it.auto }
        if (queue.carConnected == attached) return
        AndroidAutoSettings.updateConnection(connectionOwner, attached)
        queue.carConnected = attached
        CodaLogger.event(LogModule.AUTO, if (attached) "browser.attached" else "browser.detached")
    }

    private fun <T> request(
        controller: ControllerInfo, stage: String, failure: ((Exception) -> T)? = null,
        parent: String? = null, work: suspend () -> T,
    ): ListenableFuture<T> {
        val started = CarDiagnostics.start()
        val result = SettableFuture.create<T>()
        val job = scope.launch(CodaLogger.context()) {
            try {
                if (CodaLogger.enabled()) CarDiagnostics.record("$stage.start", client = controller, parent = parent)
                val value = withTimeout(12_000) { work() }
                CarDiagnostics.record(stage, client = controller, started = started, parent = parent)
                result.set(value)
            } catch (error: Exception) {
                // A cancelled shared catalog flight (account change) is not a disconnected
                // browser. Complete its pending legacy Result, including search notification.
                if (error is CancellationException && error !is TimeoutCancellationException && !isActive) {
                    if (CodaLogger.enabled()) CarDiagnostics.record("$stage.cancelled", client = controller, started = started)
                    result.cancel(false)
                    return@launch
                }
                val code = errorCode(error)
                CarDiagnostics.record(stage, code, error, controller, started, parent)
                if (failure != null) result.set(failure(error))
                else {
                    if (!closed) runCatching { session.sendError(controller, SessionError(code, "暂时无法播放，请稍后重试")) }
                    result.setException(error)
                }
            }
        }
        requests.getOrPut(controller) { mutableSetOf() }.add(job)
        job.invokeOnCompletion {
            requests[controller]?.let { jobs ->
                jobs.remove(job)
                if (jobs.isEmpty()) requests.remove(controller)
            }
            if (!result.isDone) result.cancel(false)
        }
        result.addListener({ if (result.isCancelled) job.cancel() }, Runnable::run)
        return result
    }

    private suspend fun <T> read(queueOnly: Boolean = false, block: suspend CarNavigation.() -> T): T {
        if (queueOnly) awaitQueue() else {
            ready()
            connectivity?.join()
        }
        val state = access()
        val repeat = when (player.repeatMode) {
            Player.REPEAT_MODE_ALL -> QueueRepeat.All
            Player.REPEAT_MODE_ONE -> QueueRepeat.One
            else -> QueueRepeat.Off
        }
        val navigation = CarNavigation(state, queue.snapshot(), repeat, player.playWhenReady, catalog)
        val value = withContext(Dispatchers.IO) {
            if (state != access()) throw SecurityException()
            catalog.verify(state)
            navigation.block()
        }
        currentCoroutineContext().ensureActive()
        if (closed || state != access()) throw SecurityException()
        return value
    }

    private fun <T : Any> error(e: Exception): LibraryResult<T> = LibraryResult.ofError(errorCode(e))

    private fun errorCode(e: Exception) = when (e) {
        is SecurityException -> SessionError.ERROR_PERMISSION_DENIED
        is IllegalArgumentException -> SessionError.ERROR_BAD_VALUE
        else -> SessionError.ERROR_IO
    }

    override fun onGetLibraryRoot(
        session: MediaLibrarySession, browser: ControllerInfo, params: LibraryParams?,
    ): ListenableFuture<LibraryResult<MediaItem>> {
        val started = CarDiagnostics.start()
        if (!allowed(session, browser)) {
            CarDiagnostics.record("root.access", SessionError.ERROR_PERMISSION_DENIED, client = browser)
            return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_PERMISSION_DENIED))
        }
        if (!carBrowser(browser)) return super.onGetLibraryRoot(session, browser, params)
        val auto = access(session, browser) == MediaAccess.Auto
        val hints = params?.extras
        browsers[browser] = BrowserHints(
            auto, hints?.getInt(MediaConstants.EXTRAS_KEY_ROOT_CHILDREN_LIMIT, 4)?.takeIf { it in 1..4 } ?: 4,
            carArtSize(hints?.getInt(MediaConstants.EXTRAS_KEY_MEDIA_ART_SIZE_PIXELS) ?: 0),
            hints?.getBoolean(MediaConstants.EXTRA_KEY_ROOT_CHILDREN_BROWSABLE_ONLY) == true,
        )
        if (auto && !queue.carConnected) {
            // Do not re-publish a restored timeline on the synchronous legacy root call.
            scope.launch(Dispatchers.Main) { if (!closed) updateCarConnection() }
        }
        val id = when {
            params?.isOffline == true -> AUTO_OFFLINE
            params?.isRecent == true -> AUTO_RECENT
            else -> CAR_ROOT
        }
        val root = LibraryParams.Builder().setRecent(params?.isRecent == true).setOffline(params?.isOffline == true)
            .setSuggested(params?.isSuggested == true).setExtras(Bundle().apply {
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
            }).build()
        CarDiagnostics.record("root", client = browser, started = started, parent = id)
        return Futures.immediateFuture(LibraryResult.ofItem(CarRow(id, "Coda 音乐").mediaItem(), root))
    }

    // The legacy service calls onGetRoot synchronously, then onLoadChildren AND onSubscribe
    // (which validates the parent via onGetItem). Keep all three paths independent of ready().
    private fun landingPage(id: String, hints: BrowserHints): CarPage? {
        if (id == AUTO_RECENT) {
            // Opening a recent root must not fan out to the online listening histories.
            val current = player.currentMediaItem?.localSlot()?.takeIf {
                !hints.foldersOnly && runtimeAvailable() && access().permits(it)
            }
            return CarPage(listOfNotNull(current?.let {
                it.track.carSongRow("$CAR_QUEUE/${it.id}").copy(positionMs = player.contentPosition)
            }, CarRow(CAR_RECENT, "最近播放")).take(hints.limit))
        }
        val tabs = if (hints.auto) displayTabs else carTabs
        return carLandingPage(id, hints.limit, tabs) { tab ->
            val state = if (runtimeAvailable()) access() else CarAccess(emptyList(), emptyMap(), false)
            val slot = player.currentMediaItem?.localSlot()?.takeIf(state::permits)
            carMenu(tab, state, slot?.track, slot?.radio?.mode, player.playWhenReady)
        }
    }

    override fun onGetChildren(
        session: MediaLibrarySession, browser: ControllerInfo, parentId: String,
        page: Int, pageSize: Int, params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        if (!allowed(session, browser) || !carBrowser(browser)) return super.onGetChildren(session, browser, parentId, page, pageSize, params)
        val stage = "children"
        val started = CarDiagnostics.start()
        if (page < 0 || pageSize <= 0 || parentId.length > 1300) {
            CarDiagnostics.record(stage, SessionError.ERROR_BAD_VALUE, client = browser, parent = parentId)
            return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_BAD_VALUE))
        }
        val hints = browsers[browser] ?: BrowserHints()
        browsed.add(parentId)
        if (browsed.size > 96) browsed.remove(browsed.first())
        val landing = try {
            landingPage(parentId, hints)
        } catch (e: Exception) {
            CarDiagnostics.record(stage, errorCode(e), e, browser, started, parentId)
            return Futures.immediateFuture(error(e))
        }
        if (landing != null) {
            val items = landing.slice(parentId, page, pageSize).map { it.mediaItem(hints.pixels) }
            if (parentId == CAR_RADIO && page == 0 && items.isEmpty() && runtimeAvailable()) {
                CarDiagnostics.record(stage, SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED, client = browser, parent = parentId)
                return Futures.immediateFuture(LibraryResult.ofError(SessionError(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED,
                    "请在停车后用手机登录支持漫游的音乐平台")))
            }
            CarDiagnostics.record(stage, client = browser, started = started, parent = parentId)
            return Futures.immediateFuture(LibraryResult.ofItemList(items, params))
        }
        return request(browser, stage, ::error, parentId) {
            val items = read(queueOnly = parentId.substringBefore('~') == CAR_QUEUE) {
                rows(parentId, hints.limit, page, pageSize).map { it.mediaItem(hints.pixels) }
            }
            LibraryResult.ofItemList(items, params)
        }
    }

    override fun onGetItem(session: MediaLibrarySession, browser: ControllerInfo, mediaId: String): ListenableFuture<LibraryResult<MediaItem>> {
        if (!allowed(session, browser) || !carBrowser(browser)) return super.onGetItem(session, browser, mediaId)
        carLandingItem(mediaId)?.let { return Futures.immediateFuture(LibraryResult.ofItem(it.mediaItem(), null)) }
        val pixels = browsers[browser]?.pixels ?: 512
        return request(browser, "item", ::error, mediaId) { LibraryResult.ofItem(read(queueOnly = mediaId.startsWith("$CAR_QUEUE/")) { item(mediaId).mediaItem(pixels) }, null) }
    }

    override fun onSubscribe(
        session: MediaLibrarySession, browser: ControllerInfo, parentId: String, params: LibraryParams?,
    ): ListenableFuture<LibraryResult<Void>> {
        val result = super.onSubscribe(session, browser, parentId, params)
        if (!CodaLogger.enabled(LogLevel.ERROR)) return result
        result.addListener({
            try {
                CarDiagnostics.record("subscribe", Futures.getDone(result).resultCode, client = browser, parent = parentId)
            } catch (error: Exception) {
                CarDiagnostics.record("subscribe", errorCode(error), error, browser, parent = parentId)
            }
        }, Runnable::run)
        return result
    }

    // Media3 1.11.1's legacy bridge ignores the onSearch future and calls getSearchResult
    // inline on notification (even for zero matches). Deliver the same snapshot or failure
    // during that call only. Never re-run a failed lookup or retain it across an account change.
    private fun deliverSearch(browser: ControllerInfo, query: String, params: LibraryParams?, page: CarPage?, code: Int) {
        delivering = SearchDelivery(browser, query, page, code)
        try {
            if (query.isNotEmpty()) session.notifySearchResultChanged(browser, query, page?.rows?.size ?: 0, params)
        } finally {
            delivering = null
        }
    }

    private fun searchId(query: String, params: LibraryParams?): String? =
        MediaQuery.parse(query, params?.extras)?.takeUnless { it.resume }?.let { carSearchId(it.keyword, it.kind) }

    override fun onSearch(
        session: MediaLibrarySession, browser: ControllerInfo, query: String, params: LibraryParams?,
    ): ListenableFuture<LibraryResult<Void>> {
        if (!carBrowser(browser)) return super.onSearch(session, browser, query, params)
        if (!allowed(session, browser)) {
            CarDiagnostics.record("search.denied", SessionError.ERROR_PERMISSION_DENIED, client = browser)
            deliverSearch(browser, query, params, null, SessionError.ERROR_PERMISSION_DENIED)
            return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_PERMISSION_DENIED))
        }
        return request(browser, "search", { failure ->
            deliverSearch(browser, query, params, null, errorCode(failure))
            error(failure)
        }) {
            val id = requireNotNull(searchId(query, params))
            val page = read { children(id) }
            deliverSearch(browser, query, params, page, LibraryResult.RESULT_SUCCESS)
            LibraryResult.ofVoid(params)
        }
    }

    override fun onGetSearchResult(
        session: MediaLibrarySession, browser: ControllerInfo, query: String, page: Int, pageSize: Int, params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        if (!allowed(session, browser) || !carBrowser(browser)) {
            return super.onGetSearchResult(session, browser, query, page, pageSize, params)
        }
        val id = searchId(query, params)
        if (id == null || page < 0 || pageSize <= 0) {
            CarDiagnostics.record("search.invalid", SessionError.ERROR_BAD_VALUE, client = browser)
            return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_BAD_VALUE))
        }
        val delivery = delivering?.takeIf { it.browser === browser && it.query == query }
            ?: return onGetChildren(session, browser, id, page, pageSize, params)
        val matches = delivery.page ?: return Futures.immediateFuture(LibraryResult.ofError(delivery.code))
        val pixels = browsers[browser]?.pixels ?: 512
        return request(browser, "search.result", ::error) {
            val account = access()
            val items = withContext(Dispatchers.Default) { matches.slice(id, page, pageSize).map { it.mediaItem(pixels) } }
            if (closed || account != access()) throw SecurityException()
            LibraryResult.ofItemList(items, params)
        }
    }

    private fun existing(slot: String, resume: Boolean): MediaItemsWithStartPosition {
        val index = queue.indexOf(slot)
        require(index >= 0)
        val target = player.getMediaItemAt(index).sessionItem().buildUpon()
            .setUri("coda-queue:$slot").setTag(ExistingQueueSelection(slot, resume)).build()
        val position = if (resume && player.currentMediaItemIndex == index) player.contentPosition else 0L
        return MediaItemsWithStartPosition(listOf(target), 0, position)
    }

    override suspend fun resolveSelection(
        controller: ControllerInfo, access: MediaAccess, item: MediaItem, query: MediaQuery?, startPositionMs: Long,
    ): MediaItemsWithStartPosition {
        if (!carBrowser(controller) || query == null && !item.mediaId.startsWith("auto/")) {
            return super.resolveSelection(controller, access, item, query, startPositionMs)
        }
        val choice = read {
            val plan = if (query != null) voice(query) else select(item.mediaId)
            when (plan) {
                is CarSelection.Slot, is CarSelection.Advance -> plan to emptyList()
                is CarSelection.ListStart -> {
                    require(plan.index in plan.songs.indices)
                    plan to plan.songs.map {
                        require(this.access.permits(it.track, it.download))
                        it.slot().copy(radio = plan.radio).toMediaItem()
                    }
                }
            }
        }
        return when (val plan = choice.first) {
            is CarSelection.Slot -> existing(plan.id, plan.resume)
            is CarSelection.Advance -> {
                val next = radio.next(plan.current) ?: throw IOException("暂时没有下一首")
                existing(next.id, false)
            }
            is CarSelection.ListStart -> {
                val index = if (query?.shuffle == true && plan.radio == null) plan.songs.indices.random() else plan.index
                val start = startPositionMs.coerceIn(0L, plan.songs[index].track.duration.coerceAtLeast(0L))
                MediaItemsWithStartPosition(choice.second, index, start)
            }
        }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onPlayerCommandRequest(session: MediaSession, controller: ControllerInfo, playerCommand: Int): Int {
        if ((playerCommand == Player.COMMAND_SET_REPEAT_MODE || playerCommand == Player.COMMAND_SET_SHUFFLE_MODE) &&
            player.currentMediaItem?.radioState() != null && access(session, controller) != MediaAccess.App) {
            CarDiagnostics.record("command.radio", SessionError.ERROR_NOT_SUPPORTED, client = controller)
            return SessionError.ERROR_NOT_SUPPORTED
        }
        return super.onPlayerCommandRequest(session, controller, playerCommand)
    }

    override fun onCustomCommand(
        session: MediaSession, controller: ControllerInfo, command: SessionCommand, args: Bundle,
    ): ListenableFuture<SessionResult> {
        if (command.customAction in setOf(FAVORITE_ACTION, SHUFFLE_ACTION, REPEAT_ACTION, DESKTOP_ACTION)) {
            if (command.customAction == DESKTOP_ACTION && access(session, controller) == MediaAccess.App) {
                if (args.getString("command") in listOf("pause", "previous", "next", "voice")) queue.selection.cancel()
                val origin = args.commandTrace()
                if (origin != null) return CodaLogger.withTrace(origin) {
                    control(session, controller, command.customAction, args)
                }
            }
            return control(session, controller, command.customAction, args)
        }
        val item = player.currentMediaItem
        val radio = item?.radioState()
        if (allowed(session, controller) && command.customAction == TRASH_ACTION && radio?.mode?.canDislike == true) {
            return request(controller, "radio.trash", {
                SessionResult(SessionError.ERROR_IO)
            }) {
                read {
                    require(radio.allowed(access))
                    val song = requireNotNull(item.track())
                    val adapter = radio.mode.provider.scriptPlatform()
                    require(song.playbackProvider == radio.mode.provider)
                    if (adapter != null) ScriptDiscovery(adapter).dislike(song, false)
                    else unsupportedPlatform()
                }
                val current = item.queueSlotId()
                if (current != null && this@CarSession.radio.next(current) != null) player.seekToNextMediaItem()
                SessionResult(SessionResult.RESULT_SUCCESS)
            }
        }
        return Futures.immediateFuture(SessionResult(SessionError.ERROR_PERMISSION_DENIED))
    }
}
