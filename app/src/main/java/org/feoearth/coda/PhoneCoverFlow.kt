// SPDX-License-Identifier: AGPL-3.0-or-later
// Ported from Coda 0.1.5 PhoneCoverFlow.swift, IOSMainWindow.swift, and GlassTabBar.swift.
package org.feoearth.coda

import androidx.compose.ui.res.stringResource
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.Home
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal enum class LandscapeShortcut(
    @field:androidx.annotation.StringRes val title: Int,
    val icon: ImageVector,
) {
    Home(R.string.nav_home, Icons.Default.Home),
    Explore(R.string.nav_explore, CodaNavigationIcons.Explore),
    Library(R.string.nav_library, CodaNavigationIcons.Library),
    Cloud(R.string.nav_cloud, PlayerIcons.Cloud),
    Recents(R.string.nav_recent_short, PlayerIcons.Clock),
    Downloads(R.string.nav_downloads, PlayerIcons.Downloads),
    Collections(R.string.nav_collections, PlayerIcons.Star);

    companion object {
        val leading: List<LandscapeShortcut> = listOf(Home, Explore, Library)
        val trailing: List<LandscapeShortcut> = listOf(Cloud, Recents, Downloads, Collections)
        val ordered: List<LandscapeShortcut> = leading + trailing
    }
}

internal object LandscapeChromeMetrics {
    val barHeight: Dp = 52.dp
    val bottomInset: Dp = 12.dp
    val sideInset: Dp = 18.dp
    val clearance: Dp = barHeight + bottomInset
}

/**
 * Which Cover Flow row a [PhoneDestination] corresponds to in phone landscape mode.
 */
internal sealed interface CoverFlowPage {
    data object Playlists : CoverFlowPage
    data object Albums : CoverFlowPage
    data class Songs(val destination: PhoneDestination) : CoverFlowPage
}

internal fun coverFlowPageFor(destination: PhoneDestination): CoverFlowPage? {
    if (destination.searchResults != null) return null
    val entry = destination.collection
    if (entry != null) {
        if (destination.visibleArtistSection != null) return null
        return when (entry.kind) {
            CatalogKind.Playlists, CatalogKind.Albums -> CoverFlowPage.Songs(destination)
            CatalogKind.Artists, CatalogKind.Songs -> null
        }
    }
    return when (destination.page) {
        null -> if (destination.tab == PhoneTab.Library) CoverFlowPage.Playlists else null
        PhonePage.Collections, PhonePage.SavedAlbums -> CoverFlowPage.Albums
        PhonePage.CreatedPlaylists, PhonePage.SavedPlaylists -> CoverFlowPage.Playlists
        PhonePage.Daily, PhonePage.NewSongs, PhonePage.Regional, PhonePage.Trending,
        PhonePage.PluginSongs, PhonePage.LikedSuggestions, PhonePage.SongSuggestions,
        PhonePage.History,
        PhonePage.OnlineHistory,
        PhonePage.Cloud,
        PhonePage.Downloads,
        PhonePage.Favorites,
        PhonePage.Files,
        PhonePage.LikedSongs -> CoverFlowPage.Songs(destination)
        else -> null
    }
}

internal fun landscapeShortcutFor(destination: PhoneDestination): LandscapeShortcut? {
    if (destination.depth == 0) {
        return when (destination.tab) {
            PhoneTab.Home -> LandscapeShortcut.Home
            PhoneTab.Explore -> LandscapeShortcut.Explore
            PhoneTab.Library -> LandscapeShortcut.Library
        }
    }
    if (destination.tab == PhoneTab.Library && destination.collection == null && destination.depth == 1) {
        return when (destination.page) {
            PhonePage.Cloud -> LandscapeShortcut.Cloud
            PhonePage.OnlineHistory, PhonePage.History -> LandscapeShortcut.Recents
            PhonePage.Downloads -> LandscapeShortcut.Downloads
            PhonePage.Collections, PhonePage.SavedAlbums -> LandscapeShortcut.Collections
            else -> null
        }
    }
    return null
}

internal fun landscapeShortcutForCoverFlowPage(page: CoverFlowPage): LandscapeShortcut? = when (page) {
    CoverFlowPage.Playlists -> LandscapeShortcut.Library
    CoverFlowPage.Albums -> LandscapeShortcut.Collections
    is CoverFlowPage.Songs -> if (page.destination.collection != null) null else when (page.destination.page) {
        PhonePage.Cloud -> LandscapeShortcut.Cloud
        PhonePage.OnlineHistory, PhonePage.History -> LandscapeShortcut.Recents
        PhonePage.Downloads -> LandscapeShortcut.Downloads
        PhonePage.Collections, PhonePage.SavedAlbums -> LandscapeShortcut.Collections
        else -> null
    }
}

internal fun destinationForLandscapeShortcut(
    shortcut: LandscapeShortcut,
    currentNavigation: PhoneNavigation,
): PhoneDestination = when (shortcut) {
    LandscapeShortcut.Home -> if (currentNavigation.tab == PhoneTab.Home) PhoneDestination(PhoneTab.Home)
        else currentNavigation.destination(PhoneTab.Home)
    LandscapeShortcut.Explore -> if (currentNavigation.tab == PhoneTab.Explore) PhoneDestination(PhoneTab.Explore)
        else currentNavigation.destination(PhoneTab.Explore)
    LandscapeShortcut.Library -> PhoneDestination(PhoneTab.Library)
    LandscapeShortcut.Cloud -> PhoneDestination(PhoneTab.Library, page = PhonePage.Cloud)
    LandscapeShortcut.Recents -> PhoneDestination(
        PhoneTab.Library,
        page = PhonePage.History,
    )
    LandscapeShortcut.Downloads -> PhoneDestination(PhoneTab.Library, page = PhonePage.Downloads)
    LandscapeShortcut.Collections -> PhoneDestination(
        PhoneTab.Library,
        page = PhonePage.Collections,
    )
}

/**
 * Shared Cover Flow focus memory across phone orientation changes, fold/unfold transitions,
 * and tablet toggles. Persisted via [Saver] across Activity recreation.
 */
@Stable
internal class CoverFlowFocusStore(
    initialEntries: Map<String, String> = emptyMap(),
    initialAlbumId: String? = null,
) {
    private val focusedByKey = mutableStateMapOf<String, String>().apply { putAll(initialEntries) }
    var focusedAlbumId by mutableStateOf(initialAlbumId)

    fun keyOf(page: CoverFlowPage): String = when (page) {
        CoverFlowPage.Playlists -> "playlists"
        CoverFlowPage.Albums -> "albums"
        is CoverFlowPage.Songs -> page.destination.collectionStateKey ?: page.destination.pageStateKey
    }

    fun get(page: CoverFlowPage): String? =
        if (page == CoverFlowPage.Albums) focusedAlbumId else focusedByKey[keyOf(page)]

    fun set(page: CoverFlowPage, id: String) {
        if (page == CoverFlowPage.Albums) focusedAlbumId = id else focusedByKey[keyOf(page)] = id
    }

    fun getByKey(key: String): String? = focusedByKey[key]

    fun setByKey(key: String, id: String) {
        focusedByKey[key] = id
    }

    internal fun snapshotMap(): Map<String, String> = focusedByKey.toMap()

    companion object {
        val Saver: androidx.compose.runtime.saveable.Saver<CoverFlowFocusStore, Any> =
            androidx.compose.runtime.saveable.listSaver(
                save = { store ->
                    val out = ArrayList<String>(1 + store.focusedByKey.size * 2)
                    out.add(store.focusedAlbumId.orEmpty())
                    store.focusedByKey.forEach { (k, v) ->
                        out.add(k)
                        out.add(v)
                    }
                    out
                },
                restore = { raw ->
                    @Suppress("UNCHECKED_CAST")
                    val list = raw as List<String>
                    val album = list.firstOrNull()?.takeIf { it.isNotEmpty() }
                    val map = LinkedHashMap<String, String>()
                    var i = 1
                    while (i + 1 < list.size) {
                        map[list[i]] = list[i + 1]
                        i += 2
                    }
                    CoverFlowFocusStore(map, album)
                },
            )
    }
}

internal val LocalCoverFlowFocusStore = androidx.compose.runtime.staticCompositionLocalOf { CoverFlowFocusStore() }

internal object CoverFlowItemBuilders {
    /** Playlists ordered as in Coda 0.1.5: liked songs first, user-created second, saved third. */
    fun playlists(entries: List<CatalogEntry>): List<CoverFlowItem> {
        val ranked = entries.sortedBy { entry ->
            when {
                entry.likedList -> 0
                entry.owned -> 1
                else -> 2
            }
        }
        return ranked.map { entry ->
            val countPart = entry.knownTrackCount?.let { "$it 首歌" }
            val subtitle = listOfNotNull(entry.provider.label, countPart).joinToString(" · ")
            CoverFlowItem(
                id = "${entry.provider.name}:${entry.id}:${entry.remoteKey.orEmpty()}",
                artwork = entry.artwork,
                title = entry.title,
                subtitle = subtitle,
                providers = listOf(entry.provider),
                target = CoverFlowTarget.Playlist(entry),
            )
        }
    }

    fun collectedAlbums(items: List<CollectedItem>, filter: MusicProvider? = null): List<CoverFlowItem> = items.map { item ->
        val entry = item.displayFor(filter)
        val countPart = entry.knownTrackCount?.let { "$it 首歌" }
        val subtitle = listOfNotNull(
            entry.subtitle.takeIf { it.isNotBlank() },
            countPart,
        ).joinToString(" · ").ifBlank { entry.provider.label }
        CoverFlowItem(
            id = item.id,
            artwork = entry.artwork,
            title = entry.title,
            subtitle = subtitle,
            providers = item.providers,
            target = CoverFlowTarget.Album(entry),
        )
    }

    fun albums(entries: List<CatalogEntry>): List<CoverFlowItem> = entries.map { entry ->
        val countPart = entry.knownTrackCount?.let { "$it 首歌" }
        val subtitle = listOfNotNull(
            entry.subtitle.takeIf { it.isNotBlank() },
            countPart,
        ).joinToString(" · ").ifBlank { entry.provider.label }
        CoverFlowItem(
            id = "${entry.provider.name}:album:${entry.id}:${entry.remoteKey.orEmpty()}",
            artwork = entry.artwork,
            title = entry.title,
            subtitle = subtitle,
            providers = listOf(entry.provider),
            target = CoverFlowTarget.Album(entry),
        )
    }

    fun songs(
        tracks: List<Track>,
        fallbackCover: String? = null,
        source: Long = 0L,
        downloads: List<OfflineAudioRecord>? = null,
    ): List<CoverFlowItem> {
        val seen = HashMap<String, Int>(tracks.size)
        return tracks.mapIndexed { index, track ->
            val repeats = seen[track.id] ?: 0
            seen[track.id] = repeats + 1
            val id = if (repeats == 0) track.id else "${track.id}#$repeats"
            val cover = track.artwork?.takeIf { it.isNotBlank() } ?: fallbackCover
            CoverFlowItem(
                id = id,
                artwork = cover,
                title = track.title,
                subtitle = track.artist.ifBlank { track.album },
                providers = emptyList(),
                target = CoverFlowTarget.TrackItem(
                    track = track,
                    tracks = tracks,
                    index = index,
                    source = source,
                    downloads = downloads,
                ),
            )
        }
    }
}

/**
 * Single source of truth for the visible page's dark/light scheme.
 * Hidden `CollectionScreen` instances underneath Cover Flow or Settings must never override
 * the visible dock or system bar contrast.
 */
internal fun resolvedDisplayedDark(
    systemDark: Boolean,
    showSettings: Boolean,
    coverFlowVisible: Boolean,
    detailDark: Boolean?,
): Boolean = when {
    showSettings || coverFlowVisible -> systemDark
    else -> detailDark ?: systemDark
}

/**
 * Suppresses underlying `RetainedPhoneTabs` and `AnimatedContent` slide animations whenever
 * Cover Flow owns the visible transition (active, entering, or exiting) so ordinary pages
 * never double-slide or flash behind Cover Flow.
 */
internal fun shouldSuppressUnderlyingPageTransition(
    sidebar: Boolean,
    reducedMotion: Boolean,
    coverFlowOwnsTransition: Boolean,
): Boolean = sidebar || reducedMotion || coverFlowOwnsTransition

internal data class CoverFlowExitSnapshot(
    val row: List<CoverFlowItem>,
    val index: Int,
    val forward: Boolean,
)

internal data class CoverFlowNavigationIntent(
    val target: CoverFlowPage,
    val mode: CoverFlowTransitionMode,
    val forward: Boolean,
)

internal data class CoverFlowActiveNavigation(
    val origin: CoverFlowPage,
    val intent: CoverFlowNavigationIntent,
    val navigated: Boolean = false,
    val reversing: Boolean = false,
)

internal enum class CoverFlowNavigationDecision {
    Start,
    Reverse,
    Queued,
    AlreadyActive,
}

/** Serializes page changes, reverses a request to the active origin, and coalesces other targets. */
internal class CoverFlowNavigationCoordinator {
    var active: CoverFlowActiveNavigation? = null
        private set
    private var queued: CoverFlowNavigationIntent? = null

    fun request(from: CoverFlowPage, intent: CoverFlowNavigationIntent): CoverFlowNavigationDecision {
        val current = active
        if (current == null) {
            active = CoverFlowActiveNavigation(from, intent)
            return CoverFlowNavigationDecision.Start
        }
        if (current.reversing) {
            if (intent.target == current.origin) {
                queued = null
                return CoverFlowNavigationDecision.AlreadyActive
            }
            queued = intent
            return CoverFlowNavigationDecision.Queued
        }
        if (intent.target == current.intent.target) {
            queued = null
            return CoverFlowNavigationDecision.AlreadyActive
        }
        if (intent.target == current.origin) {
            active = current.copy(reversing = true)
            queued = null
            return CoverFlowNavigationDecision.Reverse
        }
        queued = intent
        return CoverFlowNavigationDecision.Queued
    }

    fun markNavigated() {
        active = active?.copy(navigated = true)
    }

    fun finish(): CoverFlowNavigationIntent? {
        active = null
        return queued.also { queued = null }
    }

    fun cancel() {
        active = null
        queued = null
    }
}

private data class PendingCoverFlowNavigation(
    val intent: CoverFlowNavigationIntent,
    val navigate: () -> Unit,
)

/**
 * Coordinates full-bleed Cover Flow enter/exit handoff over ordinary pages (matching
 * `PhoneCoverFlow.enter` / `PhoneCoverFlow.exit` in Coda 0.1.5).
 */
@Stable
internal class CoverFlowWindowTransition(
    private val scope: kotlinx.coroutines.CoroutineScope,
) {
    var exitSnapshot by mutableStateOf<CoverFlowExitSnapshot?>(null)
        private set
    val exitProgress = androidx.compose.animation.core.Animatable(0f)
    val enterProgress = androidx.compose.animation.core.Animatable(1f)
    var enterDirection by androidx.compose.runtime.mutableFloatStateOf(1f)
        private set

    val isExiting: Boolean get() = exitSnapshot != null
    val isEntering: Boolean get() = enterProgress.value < 0.999f
    val isActive: Boolean get() = isExiting || isEntering

    private var job: Job? = null

    fun beginExit(snapshot: CoverFlowExitSnapshot, reduceMotion: Boolean, navigate: () -> Unit) {
        if (reduceMotion) {
            cancel()
            navigate()
            return
        }
        job?.cancel()
        exitSnapshot = snapshot
        job = scope.launch {
            enterProgress.snapTo(1f)
            exitProgress.snapTo(0f)
            // Keep opaque Cover Flow covering the screen while the destination ordinary page
            // mounts instantly and status bar insets settle underneath (zero vertical jump).
            delay(20L)
            navigate()
            delay(32L)
            exitProgress.animateTo(
                targetValue = 1f,
                animationSpec = androidx.compose.animation.core.tween(
                    durationMillis = CoverFlowFlipTiming.SLIDE_MS,
                    easing = CoverFlowFlipTiming.slideEasing,
                ),
            )
            exitSnapshot = null
        }
    }

    fun beginEnter(forward: Boolean, reduceMotion: Boolean) {
        job?.cancel()
        exitSnapshot = null
        enterDirection = if (forward) 1f else -1f
        if (reduceMotion) {
            job = scope.launch { enterProgress.snapTo(1f) }
            return
        }
        job = scope.launch {
            enterProgress.snapTo(0f)
            enterProgress.animateTo(
                targetValue = 1f,
                animationSpec = androidx.compose.animation.core.tween(
                    durationMillis = CoverFlowFlipTiming.SLIDE_MS,
                    easing = CoverFlowFlipTiming.slideEasing,
                ),
            )
        }
    }

    fun cancel() {
        job?.cancel()
        job = null
        exitSnapshot = null
        scope.launch {
            exitProgress.snapTo(0f)
            enterProgress.snapTo(1f)
        }
    }
}

@Stable
internal class PhoneCoverFlowControls {
    var onBack: (() -> Unit)? = null
    var onShortcut: ((LandscapeShortcut) -> Unit)? = null
}

private data class CoverFlowResolvedRow(
    val title: String,
    val items: List<CoverFlowItem>,
    val loading: Boolean,
    val emptyMessage: String,
)

@Composable
internal fun PhoneCoverFlowHost(
    model: CodaModel,
    destination: PhoneDestination,
    page: CoverFlowPage,
    collectionTracks: List<Track>? = null,
    previousPage: CoverFlowPage?,
    focusStore: CoverFlowFocusStore,
    controls: PhoneCoverFlowControls,
    windowTransition: CoverFlowWindowTransition,
    darkTheme: Boolean,
    bottomInset: Dp,
    onOpenCollection: (CatalogEntry) -> Unit,
    onOpenPlayer: () -> Unit,
    onNavigateBack: () -> Unit,
    onSelectShortcut: (LandscapeShortcut) -> Unit,
    pageAfterShortcut: (LandscapeShortcut) -> CoverFlowPage?,
    modifier: Modifier = Modifier,
) {
    val floorColor = CoverFlowReflection.floorColor(darkTheme)
    val playback = rememberCoverFlowPlayback(model)
    val flipState = rememberCoverFlowFlipState()
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current

    var displayedPage by remember { mutableStateOf(page) }
    var isTurning by remember { mutableStateOf(false) }
    var isWaiting by remember { mutableStateOf(false) }
    var turnJob by remember { mutableStateOf<Job?>(null) }
    val navigationCoordinator = remember { CoverFlowNavigationCoordinator() }
    var queuedNavigation by remember { mutableStateOf<PendingCoverFlowNavigation?>(null) }
    var reverseCompletion by remember { mutableStateOf<(() -> Unit)?>(null) }
    var reverseMustNavigate by remember { mutableStateOf(false) }

    val downloads by model.downloadManager.downloaded.collectAsState()
    val localTracks = localCoverFlowTracks((page as? CoverFlowPage.Songs)?.destination?.page == PhonePage.Files ||
        (displayedPage as? CoverFlowPage.Songs)?.destination?.page == PhonePage.Files)

    // Dismiss any keyboard when entering landscape Cover Flow.
    LaunchedEffect(Unit) {
        focusManager.clearFocus()
    }

    val enabledProviders = model.musicAccounts.providers
    val cloudRoute = (displayedPage as? CoverFlowPage.Songs)?.destination?.takeIf { it.page == PhonePage.Cloud }
    val scriptClouds = enabledProviders.filter { PluginHub.supports(it, "coda.cloud@1", "getCloudTracks") }
        .associateWith { p ->
            androidx.compose.runtime.key(p) { rememberScriptCloud(p, model.musicAccounts.generation(p),
                cloudRoute != null && (cloudRoute.platform == null || cloudRoute.platform == p)) }
        }

    // Ensure backing data is loaded for the active Cover Flow page.
    LaunchedEffect(displayedPage, enabledProviders, model.subscriptionSessionVersion) {
        when (val active = displayedPage) {
            CoverFlowPage.Albums -> {
                if (enabledProviders.isNotEmpty()) model.aggregateCollections.refresh()
            }
            is CoverFlowPage.Songs -> {
                val dest = active.destination
                val entry = dest.collection
                if (entry != null) {
                    model.loadCollection(entry)
                } else when (dest.page) {
                    PhonePage.Daily, PhonePage.NewSongs, PhonePage.Regional, PhonePage.Trending,
                    PhonePage.PluginSongs, PhonePage.LikedSuggestions, PhonePage.SongSuggestions -> model.aggregateHome.loadAll()
                    PhonePage.LikedSongs -> likedPlaylists(model).forEach { model.loadCollection(it) }
                    PhonePage.OnlineHistory -> {
                        enabledProviders.filter { it.hasOnlineHistory && (dest.platform == null || dest.platform == it) }.forEach { p ->
                            model.loadListening(ListeningPeriod.Recent, p)
                        }
                    }
                    else -> Unit
                }
            }
            CoverFlowPage.Playlists -> Unit
        }
    }

    val labels = androidx.compose.ui.platform.LocalResources.current
    fun resolveRow(targetPage: CoverFlowPage): CoverFlowResolvedRow = when (targetPage) {
        CoverFlowPage.Playlists -> {
            val playlists = model.allEnabledPlaylists()
            CoverFlowResolvedRow(
                title = labels.getString(R.string.nav_library),
                items = CoverFlowItemBuilders.playlists(playlists),
                loading = false,
                emptyMessage = labels.getString(R.string.nav_no_playlists),
            )
        }
        CoverFlowPage.Albums -> {
            val collected = model.aggregateCollections.albums
            CoverFlowResolvedRow(
                title = labels.getString(R.string.nav_all_saved),
                items = CoverFlowItemBuilders.collectedAlbums(collected),
                loading = model.aggregateCollections.isLoading && collected.isEmpty(),
                emptyMessage = labels.getString(R.string.nav_no_saved_albums),
            )
        }
        is CoverFlowPage.Songs -> {
            val dest = targetPage.destination
            val entry = dest.collection
            if (entry != null) {
                val content = model.collectionContent(entry)
                val sourceId = entry.id.takeIf { entry.kind == CatalogKind.Playlists } ?: 0L
                CoverFlowResolvedRow(
                    title = content.details.title?.takeIf { it.isNotBlank() } ?: entry.title,
                    items = CoverFlowItemBuilders.songs(
                        tracks = collectionTracks?.takeIf { targetPage == page } ?: content.tracks,
                        fallbackCover = content.details.artwork ?: entry.artwork,
                        source = sourceId,
                    ),
                    loading = content.loading && content.tracks.isEmpty(),
                    emptyMessage = labels.getString(R.string.nav_no_tracks),
                )
            } else when (dest.page) {
                PhonePage.LikedSongs -> {
                    val lists = likedPlaylists(model).map { model.collectionContent(it).tracks }
                    val tracks = mergeLikedTracks(lists)
                    CoverFlowResolvedRow(
                        title = labels.getString(R.string.nav_liked),
                        items = CoverFlowItemBuilders.songs(tracks),
                        loading = likedPlaylists(model).any { model.collectionContent(it).loading } && tracks.isEmpty(),
                        emptyMessage = labels.getString(R.string.nav_no_liked),
                    )
                }
                PhonePage.Daily, PhonePage.NewSongs, PhonePage.Regional, PhonePage.Trending,
                PhonePage.PluginSongs, PhonePage.LikedSuggestions, PhonePage.SongSuggestions -> {
                    val provider = dest.platform
                        ?: enabledProviders.firstOrNull { it.supportsDailySongs() }
                        ?: model.musicAccounts.baseProvider
                    val home = model.aggregateHome
                    val page = requireNotNull(dest.page)
                    val songs = when (page) {
                        PhonePage.PluginSongs -> home.songsFor(provider, dest.songSlot)
                        PhonePage.Daily -> home.dailyFor(provider)
                        PhonePage.Regional -> home.feedFor(provider, home.regionFeed(provider))
                        else -> home.feedFor(provider, requireNotNull(page.recommendation))
                    }
                    CoverFlowResolvedRow(
                        title = home.songBlock(provider, dest.songSlot)?.title ?: page.titleFor(provider),
                        items = CoverFlowItemBuilders.songs(songs.tracks),
                        loading = songs.loading && songs.tracks.isEmpty(),
                        emptyMessage = labels.getString(R.string.nav_no_tracks),
                    )
                }
                PhonePage.OnlineHistory -> {
                    val recentProviders = enabledProviders.filter { it.hasOnlineHistory && (dest.platform == null || dest.platform == it) }
                    val states = recentProviders.map { model.listeningContent(ListeningPeriod.Recent, it) }
                    val tracks = recentSongs(states)
                    CoverFlowResolvedRow(
                        title = labels.getString(R.string.nav_recents),
                        items = CoverFlowItemBuilders.songs(tracks),
                        loading = states.any { it.loading } && tracks.isEmpty(),
                        emptyMessage = labels.getString(R.string.nav_recent_empty),
                    )
                }
                PhonePage.History -> CoverFlowResolvedRow(
                    title = labels.getString(R.string.nav_recents),
                    items = CoverFlowItemBuilders.songs(model.history),
                    loading = false,
                    emptyMessage = labels.getString(R.string.nav_recent_empty),
                )
                PhonePage.Cloud -> {
                    val tracks = buildList {
                        for (p in enabledProviders) {
                            if (dest.platform == null || dest.platform == p) addAll(scriptClouds[p]?.page?.files.orEmpty().mapNotNull { it.track })
                        }
                    }
                    val loading = scriptClouds.values.any { it.busy }
                    CoverFlowResolvedRow(
                        title = labels.getString(R.string.nav_cloud_title),
                        items = CoverFlowItemBuilders.songs(tracks),
                        loading = loading && tracks.isEmpty(),
                        emptyMessage = labels.getString(R.string.nav_cloud_empty),
                    )
                }
                PhonePage.Downloads -> {
                    val tracks = downloads.map(OfflineAudioRecord::track)
                    CoverFlowResolvedRow(
                        title = labels.getString(R.string.nav_my_downloads),
                        items = CoverFlowItemBuilders.songs(tracks, downloads = downloads),
                        loading = false,
                        emptyMessage = labels.getString(R.string.nav_no_downloads),
                    )
                }
                PhonePage.Favorites -> CoverFlowResolvedRow(
                    title = labels.getString(R.string.media_favorites),
                    items = CoverFlowItemBuilders.songs(model.favorites),
                    loading = false,
                    emptyMessage = labels.getString(R.string.nav_no_favorites),
                )
                PhonePage.Files -> CoverFlowResolvedRow(
                    title = labels.getString(R.string.nav_local_music),
                    items = CoverFlowItemBuilders.songs(localTracks),
                    loading = false,
                    emptyMessage = labels.getString(R.string.nav_no_local),
                )
                else -> CoverFlowResolvedRow(
                    title = dest.pageTitle ?: labels.getString(R.string.nav_library),
                    items = emptyList(),
                    loading = false,
                    emptyMessage = labels.getString(R.string.nav_no_tracks),
                )
            }
        }
    }

    fun initialIdFor(targetPage: CoverFlowPage, items: List<CoverFlowItem>): String? {
        if (targetPage is CoverFlowPage.Songs) {
            val currentId = model.current?.id
            if (currentId != null && items.any { it.id == currentId }) return currentId
        }
        return focusStore.get(targetPage)
    }

    fun startIndexFor(targetPage: CoverFlowPage, items: List<CoverFlowItem>): Int {
        if (items.isEmpty()) return 0
        val id = initialIdFor(targetPage, items)
        return items.indexOfFirst { it.id == id }.takeIf { it >= 0 } ?: 0
    }

    var stablePageTitle by remember { mutableStateOf(resolveRow(displayedPage).title) }

    // External route changes cancel only transitions that do not own the new route.
    LaunchedEffect(page) {
        val active = navigationCoordinator.active
        when {
            active == null -> {
                turnJob?.cancel()
                navigationCoordinator.cancel()
                queuedNavigation = null
                reverseCompletion = null
                reverseMustNavigate = false
                flipState.end()
                displayedPage = page
                isWaiting = false
                isTurning = false
            }
            page == active.intent.target -> {
                if (!active.reversing) displayedPage = page
            }
            active.reversing && page == active.origin -> displayedPage = page
            else -> {
                turnJob?.cancel()
                navigationCoordinator.cancel()
                queuedNavigation = null
                reverseCompletion = null
                reverseMustNavigate = false
                flipState.end()
                displayedPage = page
                isWaiting = false
                isTurning = false
            }
        }
    }

    val reduced by rememberUpdatedState(LocalReducedMotion.current)
    var finishTransition: () -> Unit = {}

    fun startTransition(intent: CoverFlowNavigationIntent, navigate: () -> Unit) {
        val currentPage = displayedPage
        val currentRow = resolveRow(currentPage).items
        val currentIndex = startIndexFor(currentPage, currentRow)
        val isFlip = intent.mode == CoverFlowTransitionMode.Flip
        stablePageTitle = resolveRow(currentPage).title
        if (reduced || (isFlip && currentIndex !in currentRow.indices)) {
            navigationCoordinator.cancel()
            queuedNavigation = null
            isWaiting = false
            isTurning = false
            flipState.end()
            displayedPage = intent.target
            stablePageTitle = resolveRow(intent.target).title
            navigate()
            return
        }

        if (isFlip) {
            val knownNext = resolveRow(intent.target).items
            val backItem = if (knownNext.isNotEmpty()) {
                knownNext[startIndexFor(intent.target, knownNext)]
            } else {
                currentRow[currentIndex]
            }
            flipState.beginFlip(currentRow, currentIndex, backItem, intent.forward)
        } else {
            flipState.beginSlide(currentRow, currentIndex, intent.forward)
        }

        isTurning = true
        turnJob = scope.launch {
            delay(20L)
            displayedPage = intent.target
            navigationCoordinator.markNavigated()
            navigate()

            if (isFlip) {
                delay((CoverFlowFlipTiming.LEAVE_MS - 60).coerceAtLeast(50).toLong())
                val arrived = withTimeoutOrNull(8_000L) {
                    var waitingShown = false
                    val startMs = android.os.SystemClock.uptimeMillis()
                    snapshotFlow { resolveRow(intent.target) }.first { row ->
                        if (!waitingShown && android.os.SystemClock.uptimeMillis() - startMs > 400L) {
                            waitingShown = true
                            isWaiting = true
                        }
                        row.items.isNotEmpty() || !row.loading
                    }
                }
                isWaiting = false
                val arrivedItems = arrived?.items ?: resolveRow(intent.target).items
                if (arrivedItems.isNotEmpty()) {
                    flipState.arriveFlip(arrivedItems, startIndexFor(intent.target, arrivedItems))
                    delay((CoverFlowFlipTiming.ARRIVE_MS + 30).toLong())
                } else {
                    delay(240L)
                }
            } else {
                val arrived = withTimeoutOrNull(4_000L) {
                    snapshotFlow { resolveRow(intent.target) }.first { it.items.isNotEmpty() || !it.loading }
                }
                val nextItems = arrived?.items ?: resolveRow(intent.target).items
                flipState.runSlide(nextItems, startIndexFor(intent.target, nextItems))
                delay((CoverFlowFlipTiming.SLIDE_MS + 30).toLong())
            }

            isWaiting = false
            flipState.fadeOutAndEnd(100)
            finishTransition()
        }
    }

    finishTransition = {
        isWaiting = false
        val nextIntent = navigationCoordinator.finish()
        val pending = queuedNavigation
        queuedNavigation = null
        if (nextIntent != null && pending != null && pending.intent == nextIntent) {
            when (navigationCoordinator.request(displayedPage, nextIntent)) {
                CoverFlowNavigationDecision.Start -> startTransition(nextIntent, pending.navigate)
                else -> isTurning = false
            }
        } else {
            isTurning = false
        }
    }

    fun reverseTransition() {
        if (navigationCoordinator.active == null) return
        turnJob?.cancel()
        isWaiting = false
        isTurning = true
        turnJob = scope.launch {
            flipState.reverseToStart()
            val completed = navigationCoordinator.active
            val shouldNavigate = completed?.navigated == true || reverseMustNavigate
            if (completed?.navigated == true) displayedPage = completed.origin
            val completion = reverseCompletion
            reverseCompletion = null
            reverseMustNavigate = false
            if (shouldNavigate) completion?.invoke()
            flipState.fadeOutAndEnd(100)
            finishTransition()
        }
    }

    fun requestNavigation(
        intent: CoverFlowNavigationIntent,
        navigate: () -> Unit,
        forceNavigateWhenReversing: Boolean = false,
    ) {
        val wasReversing = navigationCoordinator.active?.reversing == true
        when (navigationCoordinator.request(displayedPage, intent)) {
            CoverFlowNavigationDecision.Start -> {
                queuedNavigation = null
                reverseCompletion = null
                reverseMustNavigate = false
                startTransition(intent, navigate)
            }
            CoverFlowNavigationDecision.Reverse -> {
                queuedNavigation = null
                reverseCompletion = navigate
                reverseMustNavigate = forceNavigateWhenReversing
                reverseTransition()
            }
            CoverFlowNavigationDecision.Queued -> {
                queuedNavigation = PendingCoverFlowNavigation(intent, navigate)
                if (wasReversing) {
                    reverseCompletion = null
                    reverseMustNavigate = false
                }
            }
            CoverFlowNavigationDecision.AlreadyActive -> {
                if (navigationCoordinator.active?.reversing == true) {
                    reverseCompletion = navigate
                    reverseMustNavigate = reverseMustNavigate || forceNavigateWhenReversing
                } else {
                    queuedNavigation = null
                }
            }
        }
    }

    fun performFlip(nextPage: CoverFlowPage, forward: Boolean, navigate: () -> Unit) {
        requestNavigation(
            CoverFlowNavigationIntent(nextPage, CoverFlowTransitionMode.Flip, forward),
            navigate,
        )
    }

    fun performSlide(forward: Boolean, nextPage: CoverFlowPage, navigate: () -> Unit) {
        requestNavigation(
            CoverFlowNavigationIntent(nextPage, CoverFlowTransitionMode.Slide, forward),
            navigate,
        )
    }

    fun exitSnapshotFor(row: List<CoverFlowItem>, index: Int, forward: Boolean): CoverFlowExitSnapshot {
        val snapshotRow = if (index in row.indices) {
            row.mapIndexed { itemIndex, item ->
                if (itemIndex == index) {
                    item.copy(
                        playbackVisual = CoverFlowPlaybackVisual(
                            isCurrent = playback.isCurrent(item.target),
                            isPlaying = model.playbackRequested,
                            isLoading = playback.loading(item.target),
                        ),
                    )
                } else {
                    item
                }
            }
        } else {
            row
        }
        return CoverFlowExitSnapshot(snapshotRow, index, forward)
    }

    // Bind landscape chrome controls to this Cover Flow host while active.
    controls.onBack = {
        val active = navigationCoordinator.active
        if (active != null && previousPage != null) {
            requestNavigation(
                CoverFlowNavigationIntent(
                    target = active.origin,
                    mode = active.intent.mode,
                    forward = !active.intent.forward,
                ),
                navigate = onNavigateBack,
            )
        } else if (active != null) {
            requestNavigation(
                CoverFlowNavigationIntent(
                    target = active.origin,
                    mode = active.intent.mode,
                    forward = !active.intent.forward,
                ),
                navigate = {
                    val row = resolveRow(displayedPage).items
                    val index = startIndexFor(displayedPage, row)
                    windowTransition.beginExit(
                        snapshot = exitSnapshotFor(row, index, forward = false),
                        reduceMotion = reduced,
                        navigate = onNavigateBack,
                    )
                },
                forceNavigateWhenReversing = true,
            )
        } else if (previousPage != null) {
            performFlip(previousPage, forward = false, navigate = onNavigateBack)
        } else {
            val row = resolveRow(displayedPage).items
            val idx = startIndexFor(displayedPage, row)
            windowTransition.beginExit(
                snapshot = exitSnapshotFor(row, idx, forward = false),
                reduceMotion = reduced,
                navigate = onNavigateBack,
            )
        }
    }
    controls.onShortcut = { shortcut ->
        val active = navigationCoordinator.active
        val currentShortcut = active?.intent?.target?.let(::landscapeShortcutForCoverFlowPage)
            ?: landscapeShortcutFor(destination)
        val fromIdx = currentShortcut?.let { LandscapeShortcut.ordered.indexOf(it) } ?: 0
        val toIdx = LandscapeShortcut.ordered.indexOf(shortcut)
        val forward = toIdx >= fromIdx
        val targetPage = pageAfterShortcut(shortcut)
        if (targetPage != null) {
            if (active == null && shortcut == currentShortcut) {
                onSelectShortcut(shortcut)
            } else {
                performSlide(forward = forward, nextPage = targetPage) {
                    onSelectShortcut(shortcut)
                }
            }
        } else {
            val exit = {
                val row = resolveRow(displayedPage).items
                val index = startIndexFor(displayedPage, row)
                windowTransition.beginExit(
                    snapshot = exitSnapshotFor(row, index, forward = forward),
                    reduceMotion = reduced,
                    navigate = { onSelectShortcut(shortcut) },
                )
            }
            if (active != null) {
                requestNavigation(
                    CoverFlowNavigationIntent(
                        target = active.origin,
                        mode = active.intent.mode,
                        forward = !active.intent.forward,
                    ),
                    navigate = exit,
                    forceNavigateWhenReversing = true,
                )
            } else {
                exit()
            }
        }
    }

    val resolved = resolveRow(displayedPage)
    LaunchedEffect(isTurning, resolved.title) {
        if (!isTurning) stablePageTitle = resolved.title
    }
    val initialId = remember(displayedPage, resolved.items.size) {
        initialIdFor(displayedPage, resolved.items)
    }
    val titleAlpha by animateFloatAsState(
        targetValue = if (isTurning) 0f else 1f,
        animationSpec = if (!reduced) {
            tween(180, easing = LinearOutSlowInEasing)
        } else {
            snap()
        },
        label = "coverFlowPageTitle",
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .graphicsLayer {
                val p = windowTransition.enterProgress.value
                translationX = if (p < 0.999f) windowTransition.enterDirection * size.width * (1f - p) else 0f
            }
            .background(floorColor),
    ) {
        if (resolved.items.isNotEmpty()) {
            CoverFlowView(
                items = resolved.items,
                initialId = initialId,
                focusKey = focusStore.keyOf(displayedPage),
                playback = playback,
                isPlaying = model.playbackRequested,
                bottomInset = bottomInset,
                showsControls = !isTurning,
                darkTheme = darkTheme,
                onFocus = { id -> focusStore.set(displayedPage, id) },
                onPlay = { item -> playback.toggleOrPlay(item.target) },
                onOpen = { item ->
                    when (val target = item.target) {
                        is CoverFlowTarget.Playlist -> {
                            val nextDest = destination.copy(collection = target.entry, ancestors = null, artistSection = null)
                            performFlip(CoverFlowPage.Songs(nextDest), forward = true) {
                                onOpenCollection(target.entry)
                            }
                        }
                        is CoverFlowTarget.Album -> {
                            val nextDest = destination.copy(collection = target.entry, ancestors = null, artistSection = null)
                            performFlip(CoverFlowPage.Songs(nextDest), forward = true) {
                                onOpenCollection(target.entry)
                            }
                        }
                        is CoverFlowTarget.TrackItem -> {
                            if (model.current?.id == target.track.id) {
                                onOpenPlayer()
                            } else {
                                playback.play(target)
                            }
                        }
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        } else if (!isTurning) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = bottomInset),
                contentAlignment = Alignment.Center,
            ) {
                if (resolved.loading) {
                    CircularProgressIndicator(color = CoverFlowReflection.titleColor(darkTheme))
                } else {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = PlayerIcons.Note,
                            contentDescription = null,
                            tint = CoverFlowReflection.subtitleColor(darkTheme),
                            modifier = Modifier.size(40.dp),
                        )
                        Text(
                            text = resolved.emptyMessage,
                            color = CoverFlowReflection.subtitleColor(darkTheme),
                            fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }

        // 3D Flip & horizontal slide overlay above the live Cover Flow stage.
        CoverFlowFlipOverlay(
            state = flipState,
            playback = playback,
            isPlaying = model.playbackRequested,
            bottomInset = bottomInset,
            darkTheme = darkTheme,
        )

        if (isWaiting) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = CoverFlowReflection.titleColor(darkTheme))
            }
        }

        // Centered top title bar, level with the floating landscape back button.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(coverFlowHorizontalWindowInsets())
                .padding(
                    top = 6.dp,
                    start = LandscapeChromeMetrics.sideInset + 56.dp,
                    end = LandscapeChromeMetrics.sideInset + 56.dp,
                )
                .heightIn(min = 44.dp)
                .alpha(titleAlpha),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (isTurning) stablePageTitle else resolved.title,
                color = CoverFlowReflection.titleColor(darkTheme),
                fontSize = 17.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
        }
    }
}

/**
 * Floating landscape bottom chrome bar (`LandscapeChromeBar` in `GlassTabBar.swift`):
 * leading tab shortcuts + centered Liquid Glass mini player + trailing library shortcuts.
 */
@Composable
internal fun LandscapeChromeBar(
    model: CodaModel,
    insets: WindowInsets,
    current: LandscapeShortcut?,
    shared: PlayerSharedLayout,
    openPlayer: () -> Unit,
    onSelect: (LandscapeShortcut) -> Unit,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .windowInsetsPadding(insets)
            .padding(
                start = LandscapeChromeMetrics.sideInset,
                end = LandscapeChromeMetrics.sideInset,
                bottom = LandscapeChromeMetrics.bottomInset,
            ),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Row(
            modifier = Modifier.height(LandscapeChromeMetrics.barHeight),
            horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LandscapeShortcutGroup(LandscapeShortcut.leading, current, onSelect, compact)
            Box(Modifier.weight(1f).widthIn(max = 440.dp).zIndex(1f)) {
                PhoneMiniPlayer(model, shared, openPlayer, landscape = true, compact = compact)
            }
            LandscapeShortcutGroup(LandscapeShortcut.trailing, current, onSelect, compact)
        }
    }
}

@Composable
private fun LandscapeShortcutGroup(
    shortcuts: List<LandscapeShortcut>,
    current: LandscapeShortcut?,
    onSelect: (LandscapeShortcut) -> Unit,
    compact: Boolean,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        shortcuts.forEach { item ->
            val isCurrent = item == current
            val label = stringResource(item.title)
            val interaction = remember { MutableInteractionSource() }
            FloatingGlassSurface(
                modifier = Modifier
                    .size(if (compact) 40.dp else 44.dp)
                    .semantics {
                        contentDescription = label
                        selected = isCurrent
                    }
                    .clickable(
                        interactionSource = interaction,
                        indication = null,
                        role = Role.Button,
                        onClick = { onSelect(item) },
                    ),
                shape = CircleShape,
                role = GlassRole.Floating,
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = item.icon,
                        contentDescription = null,
                        tint = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(19.dp),
                    )
                }
            }
        }
    }
}

/**
 * Floating circular glass back button at top-left in phone landscape mode (`IOSMainWindow.swift`).
 */
@Composable
internal fun LandscapeBackButton(
    visible: Boolean,
    insets: WindowInsets,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(180)),
        exit = fadeOut(tween(150)),
        modifier = modifier
            .windowInsetsPadding(insets)
            .padding(start = LandscapeChromeMetrics.sideInset, top = 6.dp),
    ) {
        val interaction = remember { MutableInteractionSource() }
        FloatingGlassSurface(
            modifier = Modifier
                .size(44.dp)
                .semantics { contentDescription = "返回" }
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    role = Role.Button,
                    onClick = onBack,
                ),
            shape = CircleShape,
            role = GlassRole.Floating,
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(24.dp),
                )
            }
        }
    }
}
