// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.doOnAttach
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.collect

internal val LocalRequestDownloadNotificationPermission = compositionLocalOf<(() -> Unit)?> { null }

/** Simple on/off setting: the player hides the status bar and the navigation bar while expanded. */
internal const val HIDE_PLAYER_SYSTEM_BARS = "player-hide-system-bars"

class MainActivity : ComponentActivity() {
    private var uiReady = false
    private var tvActive = false
    private val model by viewModels<CodaModel>()
    private var pendingDestination by mutableStateOf<String?>(null)
    private var voice: Job? = null
    private var pendingSearch by mutableStateOf<String?>(null)
    private var pendingOpenDownloads by mutableStateOf(false)
    private var pendingOpenDownloadTasks by mutableStateOf(false)
    private var notificationPermissionPrompted = false
    private var deferredComponentsStarted by mutableStateOf(false)
    private var startupDrawObserver: ViewTreeObserver? = null
    private var startupDrawListener: ViewTreeObserver.OnDrawListener? = null

    private val downloadNotificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            val manager = DownloadManager.obtain(applicationContext)
            DownloadNotificationManager.update(applicationContext, manager.tasks.value, force = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (RuntimeSafety.pendingRecovery) {
            showStartupRecovery { startUi(savedInstanceState) }
        } else startUi(savedInstanceState)
    }

    private fun startUi(savedInstanceState: Bundle?) {
        RuntimeSafety.firstActivity(application)
        uiReady = true
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) model.loginForeground.setActive(true)
        if (savedInstanceState == null && RuntimeSafety.mode.simpleGraphics) {
            android.widget.Toast.makeText(this, "${RuntimeSafety.mode.title} · 可在日志与诊断中退出",
                android.widget.Toast.LENGTH_LONG).show()
        }
        CodaLogger.event(LogModule.UI, "activity.create")
        volumeControlStream = AudioManager.STREAM_MUSIC
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            acceptMediaSearch(intent)
            acceptDownloadsDeepLink(intent)
        } else {
            pendingDestination = savedInstanceState.getString("pending-media-destination")
            pendingSearch = savedInstanceState.getString(PENDING_SEARCH_KEY)
            pendingOpenDownloads = savedInstanceState.getBoolean(PENDING_DOWNLOADS_KEY, false)
            pendingOpenDownloadTasks = savedInstanceState.getBoolean(DownloadNotificationManager.EXTRA_OPEN_DOWNLOAD_TASKS, false)
            notificationPermissionPrompted = savedInstanceState.getBoolean(NOTIFICATION_PROMPTED_KEY, false)
        }
        // Before Android 8, attaching the decor drops OnDrawListeners from its floating observer.
        window.decorView.doOnAttach { scheduleDeferredComponents(it) }
        setContent {
            CodaTheme {
                ProvideGlassController {
                    ProvideFluidBackgroundSettings {
                        ProvideTvEnvironment {
                            CompositionLocalProvider(
                                LocalRequestDownloadNotificationPermission provides ::requestDownloadNotificationPermissionIfNeeded,
                                LocalGlassScene provides rememberGlassScene(),
                            ) {
                                val onboardingPending = model.onboarding.nextStep != null
                                val vehicle = (application as CodaApplication).vehicle
                                LifecycleResumeEffect(vehicle, onboardingPending) {
                                    vehicle.foreground(!onboardingPending)
                                    onPauseOrDispose { vehicle.foreground(false) }
                                }
                                val activeTv = LocalTvEnvironment.current.active
                                val connectEnabled = LocalTvPreferences.current?.connectEnabled ?: true
                                androidx.compose.runtime.SideEffect {
                                    tvActive = activeTv
                                    (application as CodaApplication).tvConnect.updateTvPolicy(activeTv, connectEnabled)
                                }
                                if (activeTv) {
                                    TvRootScreen(
                                        model = model,
                                        pendingSearch = pendingSearch.takeUnless { onboardingPending },
                                        consumeSearch = { pendingSearch = null },
                                        mediaDestination = pendingDestination.takeIf { deferredComponentsStarted && !onboardingPending },
                                        consumeDestination = { pendingDestination = null },
                                        pendingOpenDownloads = pendingOpenDownloads && deferredComponentsStarted && !onboardingPending,
                                        pendingOpenDownloadTasks = pendingOpenDownloadTasks && deferredComponentsStarted,
                                        consumeOpenDownloads = { pendingOpenDownloads = false; pendingOpenDownloadTasks = false },
                                    )
                                } else {
                                    CodaScreen(
                                        model = model,
                                        pendingSearch = pendingSearch.takeUnless { onboardingPending },
                                        consumeSearch = { pendingSearch = null },
                                        mediaDestination = pendingDestination.takeIf { deferredComponentsStarted && !onboardingPending },
                                        consumeDestination = { pendingDestination = null },
                                        pendingOpenDownloads = pendingOpenDownloads && deferredComponentsStarted && !onboardingPending,
                                        pendingOpenDownloadTasks = pendingOpenDownloadTasks && deferredComponentsStarted,
                                        consumeOpenDownloads = { pendingOpenDownloads = false; pendingOpenDownloadTasks = false },
                                    )
                                }
                                if (onboardingPending) FirstLaunchOnboarding(model, onDecline = ::finish)
                                RuntimeAccessDialog()
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (uiReady && tvActive && handleTvMediaKey(event, model)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (uiReady && tvActive && handleTvMediaKey(event, model)) return true
        return super.onKeyUp(keyCode, event)
    }

    private fun scheduleDeferredComponents(decor: View) {
        if (startupDrawListener != null || deferredComponentsStarted || isDestroyed || isFinishing) return
        val observer = decor.viewTreeObserver
        var scheduled = false
        val listener = object : ViewTreeObserver.OnDrawListener {
            override fun onDraw() {
                if (scheduled) return
                scheduled = true
                // Listener removal is illegal inside the drawing callback. Finish the pass first.
                decor.post {
                    removeStartupDrawListener()
                    if (!isDestroyed && !isFinishing) startDeferredComponents()
                }
            }
        }
        startupDrawObserver = observer
        startupDrawListener = listener
        observer.addOnDrawListener(listener)
    }

    private fun removeStartupDrawListener() {
        val listener = startupDrawListener ?: return
        startupDrawListener = null
        startupDrawObserver?.takeIf(ViewTreeObserver::isAlive)?.removeOnDrawListener(listener)
        startupDrawObserver = null
    }

    private fun startDeferredComponents() {
        if (deferredComponentsStarted) return
        deferredComponentsStarted = true
        lifecycle.observePlaybackVisibility { started ->
            model.setHostForeground(startupHostForeground(started, isDestroyed, isFinishing))
        }
        model.onFirstFrame()
        RuntimeSafety.firstFrame()
    }

    override fun onStop() {
        if (uiReady && !isChangingConfigurations) RuntimeSafety.finishStartup()
        super.onStop()
    }

    override fun onDestroy() {
        removeStartupDrawListener()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        if (uiReady) model.loginForeground.setActive(true)
    }

    override fun onPause() {
        if (uiReady) model.loginForeground.setActive(false)
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("pending-media-destination", pendingDestination)
        outState.putString(PENDING_SEARCH_KEY, pendingSearch)
        outState.putBoolean(PENDING_DOWNLOADS_KEY, pendingOpenDownloads)
        outState.putBoolean(DownloadNotificationManager.EXTRA_OPEN_DOWNLOAD_TASKS, pendingOpenDownloadTasks)
        outState.putBoolean(NOTIFICATION_PROMPTED_KEY, notificationPermissionPrompted)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!uiReady) { setIntent(intent); return }
        acceptMediaSearch(intent)
        acceptDownloadsDeepLink(intent)
    }

    private fun requestDownloadNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < 33) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        if (notificationPermissionPrompted) return
        notificationPermissionPrompted = true
        runCatching {
            downloadNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun acceptMediaSearch(intent: Intent) {
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        mediaDestination(intent)?.let {
            voice?.cancel()
            pendingSearch = null
            pendingDestination = it
            return
        }
        if (intent.action != android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) return
        val query = MediaQuery.parse(null, intent.extras) ?: run {
            CodaLogger.event(LogModule.MEDIA, "assistant.invalid", LogLevel.WARN)
            return
        }
        voice?.cancel()
        // Only Android's permission-protected activity alias may request immediate playback.
        // Explicit intents sent to the public launcher can prefill search but never start audio.
        if (intent.component?.className != "$packageName.PlayFromSearch" || model.onboarding.nextStep != null) {
            CodaLogger.event(LogModule.MEDIA, "assistant.search_only")
            pendingSearch = query.keyword.takeIf(String::isNotBlank)
            return
        }
        pendingSearch = null
        voice = lifecycleScope.launch(CodaLogger.context()) {
            CodaLogger.event(LogModule.MEDIA, "assistant.intent")
            if (model.mediaController()?.desktopCommand("voice", query) == true) pendingDestination = PLAYER_LINK
            else if (!query.resume) pendingSearch = query.keyword
        }
    }

    private fun acceptDownloadsDeepLink(intent: Intent) {
        if (intent.getBooleanExtra(DownloadNotificationManager.EXTRA_OPEN_DOWNLOADS, false)) {
            pendingOpenDownloads = true
            pendingOpenDownloadTasks = intent.getBooleanExtra(DownloadNotificationManager.EXTRA_OPEN_DOWNLOAD_TASKS, false)
            intent.removeExtra(DownloadNotificationManager.EXTRA_OPEN_DOWNLOADS)
            intent.removeExtra(DownloadNotificationManager.EXTRA_OPEN_DOWNLOAD_TASKS)
        }
    }

    private companion object {
        const val PENDING_SEARCH_KEY = "pending-media-search"
        const val PENDING_DOWNLOADS_KEY = "pending-open-downloads"
        const val NOTIFICATION_PROMPTED_KEY = "download-notification-prompted"
    }
}

internal enum class LocalLibraryPageState { Loading, Failed, Empty, Content }

internal fun localLibraryPageState(loaded: Boolean, failed: Boolean, itemCount: Int): LocalLibraryPageState = when {
    !loaded -> LocalLibraryPageState.Loading
    failed -> LocalLibraryPageState.Failed
    itemCount > 0 -> LocalLibraryPageState.Content
    else -> LocalLibraryPageState.Empty
}

data class DiscoveryState(
    val entries: List<CatalogEntry> = emptyList(), val tracks: List<Track> = emptyList(),
    val loading: Boolean = false, val error: String? = null,
    internal val ranks: Map<String, ChartRank> = emptyMap(),
    internal val next: Int? = null,
    internal val seed: Track? = null,
    internal val awaitingLogin: Boolean = false,
    internal val failureCode: String? = null,
)

internal enum class DiscoveryFeed(val title: String) {
    Playlists("推荐歌单"), Daily("每日推荐"), Radio("私人漫游"), Trending("近期热播"),
    Regional("分地区热门"), RegionalSelection("分地区热门"), NewSongs("新歌速递"), Radios("电台"),
    LikedSuggestions("根据你喜爱的歌曲推荐"), SongSuggestions("根据歌曲为你推荐"),
}

internal enum class HomeAccountState { Restoring, Guest, SignedIn, Expired }

internal data class CollectionState(
    val details: CollectionDetails = CollectionDetails(), val loading: Boolean = false, val error: String? = null,
) {
    val tracks: List<Track> get() = details.tracks
    val similarArtists by lazy { SimilarArtistState() }
}

internal data class CatalogPageState(
    val entries: List<CatalogEntry> = emptyList(),
    val next: String? = null,
    val loaded: Set<String?> = emptySet(),
    val loading: Boolean = false,
    val error: Boolean = false,
    val continuing: Boolean = false,
    val awaitingLogin: Boolean = false,
    val failureCode: String? = null,
) {
    val canLoadMore: Boolean get() = !loading && (error || next != null)

    fun append(page: CatalogPage): CatalogPageState {
        val visited = loaded + next
        val merged = (entries + page.entries).distinctBy { it.remoteKey ?: it.id.toString() }
        val nextPage = page.next?.takeIf { it !in visited && (merged.size > entries.size || page.entries.isEmpty()) }
        return CatalogPageState(entries = merged, next = nextPage, loaded = visited)
    }
}

internal data class ListeningState(
    val entries: List<ListeningEntry> = emptyList(),
    val loading: Boolean = true,
    val error: Boolean = false,
    val loadedAt: Long = 0,
    val rank: Int? = null,
)

internal enum class QrLoginPhase { Idle, Loading, Waiting, Confirming, Saving, Expired, Failed }

internal data class ProviderAccountState(
    val nickname: String? = null, val playlists: List<CatalogEntry> = emptyList(),
    val status: String? = null, val avatar: String? = null,
)

@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class CodaModel(private val app: android.app.Application) : AndroidViewModel(app) {
    private val library = Library(app)
    internal val musicAccounts = MusicAccounts(library.preferences, viewModelScope)
    private val collectionMetadata = CollectionMetadata { musicAccounts.requestContext(it).accountID }
    internal val catalogSearch = AggregateSearch(viewModelScope, metadata = collectionMetadata, order = { musicAccounts.searchProviders }, playable = { track ->
        val provider = track.playbackProvider
        val account = musicAccounts.enabledAccounts.firstOrNull { it.provider == provider }
        val member = account?.let { musicAccounts.statuses[it.provider to it.id]?.membership } in SearchMemberships
        track.fee == 0 || member
    })
    internal val aggregateCollections = AggregateCollectionsStore(
        metadata = collectionMetadata,
        scope = viewModelScope,
        providers = { musicAccounts.providers },
        order = { musicAccounts.directory.order },
        accountId = { musicAccounts.requestContext(it).accountID },
        generation = musicAccounts::generation,
        fetch = { provider, kind ->
            provider.requirePlatform().library(kind)
        },
    )
    internal val aggregateExplore = AggregateExploreStore(
        scope = viewModelScope,
        browsingProviders = { musicAccounts.browsingProviders },
        accountId = { musicAccounts.requestContext(it).accountID },
        generation = musicAccounts::generation,
        fetchCategoryPage = { provider, key, cursor ->
            ScriptDiscovery(provider.requirePlatform()).page(key, cursor)
        },
    )
    internal val aggregateHome = AggregateHomeStore(
        scope = viewModelScope,
        browsingProviders = { musicAccounts.browsingProviders },
        accountId = { musicAccounts.requestContext(it).accountID },
        generation = musicAccounts::generation,
        currentTrack = { current },
        likedLibrary = { provider -> scriptLibrary.likedLibrary(provider) },
        ready = { musicAccounts.initialized },
        sceneCache = HomeSceneCache(java.io.File(app.cacheDir, "home-scenes")),
    )
    internal val loginForeground = AccountLoginForeground()
    internal val downloadManager by lazy(LazyThreadSafetyMode.NONE) { DownloadManager.obtain(app) }
    private val localLyrics = LocalLyrics(app)
    private val lyricConnectivity = LyricConnectivity(app)
    private val lyricCache = LyricCache.obtain(app)
    internal val lyricsStore = LyricsStore(viewModelScope,
        LyricRepository(
            ProviderLyricGateway(AmllLyrics(AmllStorage.forCache(app.cacheDir))),
            lyricCache,
            localLyrics::available,
            connected = lyricConnectivity::connected,
            offlineLyrics = { OfflineMetadataStore.obtain(app).readLyrics(it) },
            onResolved = { track, selection ->
                val scope = downloadManager.downloadScope(track)
                val record = scope?.let { downloadManager.store.record(it, track.id) }
                if (record != null && LyricRecording.offline(record).accepts(selection)) {
                    OfflineMetadataStore.obtain(app).saveLyrics(track.id, selection)
                }
            },
        ),
        AndroidLyricPreferences(
            library.preferences,
            app.getSharedPreferences("coda-lyric-runtime", Context.MODE_PRIVATE),
        ),
        app)
    internal val lyricFiles = LyricFileActions(viewModelScope, localLyrics, lyricCache, lyricsStore)
    internal val queueControls = PlaybackQueueControls(onSelection = { requests.cancel() }) { controller }
    internal val listeningQueue = PlayerQueue.listening
    internal val customSources by lazy(LazyThreadSafetyMode.NONE) { LxSource.obtain(app) }
    internal val playbackSources by lazy(LazyThreadSafetyMode.NONE) {
        PlaybackSourceControls(app, library.preferences, viewModelScope, { customSources }) { controller }
    }
    private val connection: PlaybackConnection = PlaybackConnection(app, viewModelScope,
        attached = { if (hostForeground) attachPlayerListener(it) },
        detached = ::onPlaybackDisconnected,
        failed = { clock.connectionChanged(); playbackError = "无法连接播放器" },
    )
    private val startupScheduler = StartupTaskScheduler(viewModelScope)
    private val accountStateReady = CompletableDeferred<Unit>()
    private var startupFramePresented = false
    private var hostForeground = false
    private var startupAccountsRestored = false
    private var accountRefreshLoop: Job? = null
    private val startupRefreshJobs = mutableSetOf<Job>()
    private var downloadedCollectorJob: Job? = null
    private var playerQualityCollectorJob: Job? = null
    private var playbackOutputCollectorJob: Job? = null
    private var connectNoticeCollectorJob: Job? = null
    private var playbackPreferencesCollectorJob: Job? = null
    private var playerListener: Player.Listener? = null
    private val requests = PlaybackRequests(viewModelScope, connection::connect,
        ::cancelPendingSelections, ::retirePlaybackContinuation, onError = { playbackError = it })

    private var songComments: SongCommentThreads? = null
    private var chartJob: Job? = null
    private val listeningJobs = mutableMapOf<Pair<MusicProvider, ListeningPeriod>, Job>()
    private val listeningPages = mutableStateMapOf<Pair<MusicProvider, ListeningPeriod>, ListeningState>()
    private var listeningStatisticsJob: Job? = null
    internal var listeningStatistics by mutableStateOf<ListeningStatistics?>(null)
        private set
    internal var subscriptionSessionVersion by mutableIntStateOf(0)
        private set
    private var chartProvider by mutableStateOf<MusicProvider?>(null)
    private var previewJob: Job? = null
    private var playlistPlaybackJob: Job? = null
    private var featuredPlaybackJob: Job? = null
    private var playlistPlaybackProvider: MusicProvider? = null
    private var pendingRadioProvider: MusicProvider? = null
    private var previewEntry: CatalogEntry? = null
    private val homePreviewJobs = mutableMapOf<CatalogEntry, Job>()
    private val homePreviews = mutableStateMapOf<CatalogEntry, DiscoveryState>()
    private var heartbeatJob: Job? = null
    private val providerJobs = mutableMapOf<MusicProvider, Job>()
    private val collectionJobs = mutableMapOf<CatalogEntry, Job>()
    private val collections = mutableStateMapOf<CatalogEntry, CollectionState>()
    private val artistAlbumJobs = mutableMapOf<CatalogEntry, Job>()
    private val artistAlbums = mutableStateMapOf<CatalogEntry, CatalogPageState>()
    private val explorePlaylists = mutableStateMapOf<String, CatalogPageState>()
    private val explorePlaylistJobs = mutableMapOf<String, Job>()
    internal var personalFmPlaying by mutableStateOf(false)
        private set
    private var fmSource: MusicProvider? = null
    private var guessRadio = false
    private var radioStartJob: Job? = null

    private val controller: MediaController? get() = connection.controller
    internal val downloadRows = TrackDownloadRows()
    internal var providerAccounts by mutableStateOf<Map<MusicProvider, ProviderAccountState>>(emptyMap())
        private set
    internal val signIns = AccountLoginWork()
    var charts by mutableStateOf<List<CatalogEntry>>(emptyList())
        private set
    var chartError by mutableStateOf(false)
        private set
    var loadingCharts by mutableStateOf(false)
        private set
    var chartPreview by mutableStateOf(DiscoveryState())
        private set
    internal var onboarding by mutableStateOf(OnboardingProgress(
        acceptedDisclaimerVersion = library.preferences.getInt(Disclaimer.ACCEPTED_VERSION_KEY, 0),
        signInStepCompleted = library.preferences.getBoolean(OnboardingProgress.SIGN_IN_COMPLETED_KEY, false),
    ))
        private set
    internal val appUpdates = AppUpdates(app, library.preferences, viewModelScope)
    private var libraryMessage by mutableStateOf<String?>(null)
    val cloudLibraryStatus get() = libraryMessage
    internal fun dismissCloudLibraryStatus() { libraryMessage = null }
    internal val scriptLibrary = ScriptLibrary(viewModelScope, musicAccounts, aggregateCollections, metadata = collectionMetadata,
        publish = { p, state -> updateProviderAccount(p) { state } },
        reload = { entry -> collections.keys.filter { it.matches(entry) }.forEach { loadCollection(it, refresh = true) } },
        notify = { libraryMessage = it })
    val cloudLibraryUpdating get() = scriptLibrary.busy
    internal val references = LibraryReferences(viewModelScope, library, app.localMusic)
    val favorites get() = references.favorites
    val history get() = references.history
    internal val localLibraryLoaded get() = references.loaded
    internal val localLibraryLoadFailed get() = references.failed
    private val initialPlaybackPreferences = PlaybackPreferenceStore.read(library.preferences, app)
    var audioQuality by mutableStateOf(initialPlaybackPreferences.active.quality)
        private set
    internal var alwaysHighestQuality by mutableStateOf(initialPlaybackPreferences.active.highest)
        private set
    internal var playbackQuality by mutableStateOf(PlaybackQualityState())
        private set
    internal var playbackOutput by mutableStateOf(PlaybackOutput.current)
        private set
    internal var playbackNotice by mutableStateOf<String?>(null)
        private set
    var stayAwake by mutableStateOf(library.preferences.getBoolean("stay-awake", false))
        private set
    var hidePlayerSystemBars by mutableStateOf(library.preferences.getBoolean(HIDE_PLAYER_SYSTEM_BARS, false))
        private set
    var mixAudio by mutableStateOf(library.preferences.getBoolean(MIX_AUDIO, false))
        private set
    var current by mutableStateOf<Track?>(null)
        private set
    private val playbackQueue get() = queueControls.state.value
    internal val clock: PlaybackClock = PlaybackClock(viewModelScope,
        controller = { controller?.takeIf { it.isConnected } }, onMediaChanged = ::updatePlayer)
    private val transport get() = if (requests.pending) PlaybackTransport.Initializing else clock.transport
    val playing get() = transport == PlaybackTransport.Playing
    internal val playbackRequested get() = transport.requested
    val buffering get() = transport.loading
    var playingPreview by mutableStateOf(false)
        private set
    internal val lyricPlaybackClock get() = clock.lyrics
    var repeatMode by mutableIntStateOf(Player.REPEAT_MODE_OFF)
        private set
    var shuffle by mutableStateOf(false)
        private set
    var lyricOffset by mutableLongStateOf(0L)
        private set
    var showPlayerLyrics by mutableStateOf(library.preferences.getBoolean("player-lyrics-visible", true))
        private set
    var showTranslation by mutableStateOf(library.preferences.getBoolean("lyrics-translation", true))
        private set
    var showRomanization by mutableStateOf(library.preferences.showLyricRomanization)
        private set
    var playbackError by mutableStateOf<String?>(null)
        private set
    var libraryError by mutableStateOf<String?>(null)
        private set

    internal val sync = DeviceSync(app, viewModelScope, queueControls,
        canPublish = { !requests.pending && !CodaConnectRouter.state.value.isRemote && controller?.isConnected == true && current != null && !playingPreview },
        emptyQueue = { !requests.pending && controller?.let { it.isConnected && it.mediaItemCount == 0 } == true &&
            playbackQueue.slots.isEmpty() && withContext(Dispatchers.IO) { !hasPersistedPlaybackQueue(app) } },
        ensurePlayer = { connection.connect() },
        ready = { startupAccountsRestored && musicAccounts.initialized },
        applied = {
            showTranslation = library.preferences.getBoolean("lyrics-translation", true)
            showRomanization = library.preferences.showLyricRomanization
            playbackSources.refreshPreferences()
        }, resumed = { cancelPendingSelections(); retirePlaybackContinuation() })

    private val libraryObserver = SharedPreferences.OnSharedPreferenceChangeListener { preferences, key ->
        when (key) {
            "lyrics-translation", "lyrics-romanization", "playback-wifi-quality", "playback-wifi-highest",
            "playback-cellular-quality", "playback-cellular-highest", "playback-prefer-spatial-audio" ->
                sync.changed(SyncDomain.Preferences)
            Library.FAVORITES -> references.favoritesChanged()
            Library.HISTORY -> references.historyChanged()
            MIX_AUDIO -> mixAudio = preferences.getBoolean(MIX_AUDIO, false)
        }
    }

    init {
        library.preferences.registerOnSharedPreferenceChangeListener(libraryObserver)
        library.listPreferences.registerOnSharedPreferenceChangeListener(libraryObserver)
        enqueueStartupTasks()
        viewModelScope.launch {
            accountStateReady.await()
            musicAccounts.observePlatforms(serviceChanged = { provider, revision ->
                runRequest {
                    if (provider == listeningQueue.provider) listeningQueue.reset()
                    aggregateHome.serviceChanged(provider, revision)
                    scriptLibrary.invalidate(provider)
                    refreshProviderAccount(provider)
                    aggregateExplore.serviceChanged(provider, revision)
                    if (revision.affected) catalogSearch.serviceChanged(provider)
                    sync.changed(SyncDomain.Plugins)
                }.onFailure { libraryError = "插件服务刷新失败" }
            }) { changed ->
                runRequest { refreshPluginPlatforms(changed) }.onFailure { libraryError = "插件平台刷新失败" }
            }
        }
        viewModelScope.launch {
            try {
                readSavedAccounts()
                val active = musicAccounts.saved.filter(SavedMusicAccount::active)
                if (!onboarding.signInStepCompleted && active.isNotEmpty()) {
                    saveOnboarding(onboarding.copy(signInStepCompleted = true))
                }
                // Re-run the visible home effect after the local account directory becomes ready.
                subscriptionSessionVersion++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                CodaLogger.event(LogModule.ACCOUNT, "restore.failed", LogLevel.ERROR, error = error)
                subscriptionSessionVersion++
            } finally {
                accountStateReady.complete(Unit)
            }
        }
    }

    private suspend fun refreshPluginPlatforms(changed: Set<MusicProvider>) {
        catalogSearch.clear()
        musicAccounts.refreshPlatforms(changed)
        sync.changed(SyncDomain.Plugins)
        for (p in changed) {
            signIns.cancel(p)
            providerJobs.remove(p)?.cancel()
            providerAccounts = providerAccounts - p
            resetProviderViews(p)
            if (p in musicAccounts.providers) refreshProviderAccount(p)
        }
        subscriptionSessionVersion++
        refreshDownloadSnapshot()
    }

    private fun enqueueStartupTasks() {
        // In full recovery a broken service or saved queue cannot prevent opening diagnostics.
        // Explicit play requests and media deep links still bind through PlaybackConnection.
        if (RuntimeSafety.mode.extensions) startupScheduler.enqueue("playback-session", StartupTaskScheduler.Priority.PLAYBACK_SESSION) {
            if (playbackQueue.slots.isNotEmpty() || withContext(Dispatchers.IO) { hasPersistedPlaybackQueue(app) }) {
                connection.connect()
            }
        }
        if (RuntimeSafety.mode.extensions) startupScheduler.enqueue("account-restoration", StartupTaskScheduler.Priority.ACCOUNT_RESTORATION) {
            accountStateReady.await()
            refreshActiveAccounts()
            startupAccountsRestored = true
            sync.changed()
            startAccountRefreshLoopIfNeeded()
        }
        if (RuntimeSafety.mode.extensions) startupScheduler.enqueue("download-recovery", StartupTaskScheduler.Priority.DOWNLOAD_RECOVERY) {
            val manager = withContext(Dispatchers.IO) { DownloadManager.obtain(app) }
            manager.setAppInForeground(hostForeground)
            manager.refreshAccountScopes()
            manager.awaitInitialized()
            startDownloadedCollector(manager)
        }
        startupScheduler.enqueue("playback-preferences", StartupTaskScheduler.Priority.PLAYBACK_PREFERENCES) {
            startPlaybackPreferencesCollector()
        }
        if (!RuntimeSafety.mode.simpleGraphics) startupScheduler.enqueue("visual-prewarm", StartupTaskScheduler.Priority.OPTIONAL_PREWARM) {
            withContext(Dispatchers.IO) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) AgslFluidRenderer.prewarm(app)
                prewarmGlassCapabilities(app)
            }
        }
    }

    /** Called only after the first drawing pass; queued work still waits for foreground visibility. */
    fun onFirstFrame() {
        if (startupFramePresented) return
        startupFramePresented = true
        startupScheduler.markFirstFramePresented()
        sync.start()
    }

    fun setHostForeground(foreground: Boolean) {
        if (hostForeground == foreground) return
        hostForeground = foreground
        sync.visibility(foreground)
        clock.setForeground(foreground)
        connection.setForeground(foreground)
        startupScheduler.setForeground(foreground)
        DownloadManager.obtainOrNull()?.setAppInForeground(foreground)
        if (foreground) {
            controller?.let(::attachPlayerListener)
            lyricConnectivity.observe(viewModelScope, lyricsStore)
            startDownloadedCollector(DownloadManager.obtainOrNull())
            startPlaybackStateCollectors()
            if (startupScheduler.isCompleted("playback-preferences")) startPlaybackPreferencesCollector()
            startAccountRefreshLoopIfNeeded()
        } else {
            accountRefreshLoop?.cancel()
            accountRefreshLoop = null
            startupRefreshJobs.toList().forEach(Job::cancel)
            downloadedCollectorJob?.cancel()
            downloadedCollectorJob = null
            playerQualityCollectorJob?.cancel()
            playerQualityCollectorJob = null
            playbackOutputCollectorJob?.cancel()
            playbackOutputCollectorJob = null
            connectNoticeCollectorJob?.cancel()
            connectNoticeCollectorJob = null
            playbackPreferencesCollectorJob?.cancel()
            playbackPreferencesCollectorJob = null
            lyricConnectivity.close()
        }
    }

    private suspend fun refreshActiveAccounts() = coroutineScope {
        val active = musicAccounts.saved.filter { it.active && it.provider !in musicAccounts.directory.disabled }
            .mapTo(mutableSetOf()) { it.provider }
        active.retainAll(MusicProvider.entries)
        // Each provider restores its own session. Slow playlist or likes requests
        // must not prevent the next provider from publishing its account to Home.
        for (provider in active) launch {
            refreshProviderAccount(provider)?.let { awaitStartupRefresh(it) }
        }
    }

    private suspend fun awaitStartupRefresh(job: Job?) {
        job ?: return
        startupRefreshJobs += job
        try {
            job.join()
        } catch (cancelled: CancellationException) {
            job.cancel()
            throw cancelled
        } finally {
            startupRefreshJobs -= job
        }
    }

    private fun startAccountRefreshLoopIfNeeded() {
        if (!RuntimeSafety.mode.extensions) return
        if (!hostForeground || !startupAccountsRestored || accountRefreshLoop?.isActive == true) return
        accountRefreshLoop = viewModelScope.launch {
            while (isActive && hostForeground) {
                delay(60 * 60 * 1000L)
                if (!hostForeground) break
                refreshActiveAccounts()
            }
        }
    }

    private fun startDownloadedCollector(manager: DownloadManager?) {
        if (manager == null || downloadedCollectorJob?.isActive == true) return
        downloadedCollectorJob = viewModelScope.launch { downloadRows.observe(manager) }
    }

    private fun startPlaybackStateCollectors() {
        if (playerQualityCollectorJob?.isActive != true) {
            playerQualityCollectorJob = viewModelScope.launch {
                PlayerQuality.updates.collect { quality ->
                    playbackQuality = quality
                    val player = PlaybackDeck.current.value?.player ?: controller ?: return@collect
                    if (bindLyrics(player)) clock.refresh(discontinuity = true)
                }
            }
        }
        if (playbackOutputCollectorJob?.isActive != true) {
            playbackOutputCollectorJob = viewModelScope.launch {
                PlaybackOutput.updates.collect { playbackOutput = it }
            }
        }
        if (connectNoticeCollectorJob?.isActive != true) {
            connectNoticeCollectorJob = viewModelScope.launch {
                CodaConnectRouter.notices.collect { notice ->
                    playbackNotice = notice
                }
            }
        }
    }

    private fun startPlaybackPreferencesCollector() {
        if (!hostForeground || playbackPreferencesCollectorJob?.isActive == true) return
        playbackPreferencesCollectorJob = viewModelScope.launch {
            playbackSources.preferenceSettings.collect { settings ->
                val activeTarget = settings.active
                audioQuality = activeTarget.quality
                alwaysHighestQuality = activeTarget.highest
            }
        }
    }

    internal suspend fun mediaController() = connection.connect()

    private fun onPlaybackDisconnected() {
        detachPlayerListener()
        clock.connectionChanged()
    }

    private fun attachPlayerListener(player: MediaController) {
        if (!player.isConnected) return
        if (playerListener != null) {
            clock.connectionChanged()
            return
        }
        val attached = player
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (controller === attached && playerListener === this && attached.isConnected)
                    clock.refresh(discontinuity = PlaybackDeck.current.value == null &&
                        events.contains(Player.EVENT_POSITION_DISCONTINUITY), media = PlaybackDeck.current.value == null)
            }

            override fun onPlayerError(error: PlaybackException) {
                viewModelScope.launch {
                    delay(500)
                    if (controller !== player || player.playerError !== error) return@launch
                    val cause = player.currentMediaItem?.playbackResourceId()?.let(PlaybackFailures::get)
                    val unavailable = generateSequence<Throwable>(error) { it.cause }.any { it is TrackUnavailable }
                    playbackError = cause ?: if (unavailable) "找不到可用的完整音频"
                    else "播放失败，请检查网络或本地文件后重试"
                }
            }
        }
        playerListener = listener
        player.addListener(listener)
        clock.connectionChanged()
    }

    private fun detachPlayerListener() {
        val listener = playerListener ?: return
        controller?.removeListener(listener)
        playerListener = null
    }

    private fun updatePlayer(player: Player, discontinuity: Boolean = false) {
        val track = player.currentMediaItem?.track()
        val trackChanged = track?.id != current?.id
        if (trackChanged) {
            songComments?.close()
            songComments = null
        }
        if (track != current) current = track
        bindLyrics(player)
        playingPreview = player.currentMediaItem?.mediaMetadata?.extras?.getBoolean(PREVIEW_KEY) == true
        repeatMode = player.repeatMode
        shuffle = player.shuffleModeEnabled
        sync.playback(player.isPlaying, trackChanged || discontinuity)
        if (player.playerError == null) playbackError = null
        val radio = player.currentMediaItem?.mediaMetadata?.extras?.getString(RADIO_MODE_KEY)
        val mode = RadioMode.decode(radio)
        personalFmPlaying = mode != null
        fmSource = mode?.provider
        guessRadio = mode?.guess == true
    }

    private fun bindLyrics(player: Player): Boolean {
        val item = player.currentMediaItem
        if (item?.track() != current) return false
        val pausedRestore = player.playbackState == Player.STATE_IDLE && !player.playWhenReady && player.playerError == null
        if (!lyricsStore.bind(current, item?.playbackResourceId(), PlayerQuality.state.value,
                slot = item?.queueSlotId(), pausedRestore = pausedRestore)) return false
        lyricOffset = lyricsStore.storageId?.let { library.preferences.getLong("lyric-offset:$it", 0L) } ?: 0L
        return true
    }

    internal fun acceptFirstLaunchDisclaimer() = saveOnboarding(onboarding.acceptDisclaimer())

    internal fun completeFirstLaunch(provider: MusicProvider? = null) {
        val completed = onboarding.finishSignIn()
        if (completed == onboarding) return
        if (provider != null) {
            if (profileNickname(provider) == null) return
            musicAccounts.enable(provider)
        }
        saveOnboarding(completed)
    }

    private fun saveOnboarding(progress: OnboardingProgress) {
        if (onboarding == progress) return
        library.preferences.edit()
            .putInt(Disclaimer.ACCEPTED_VERSION_KEY, progress.acceptedDisclaimerVersion)
            .putBoolean(OnboardingProgress.SIGN_IN_COMPLETED_KEY, progress.signInStepCompleted)
            .apply()
        onboarding = progress
    }

    fun refreshProviderAccount(provider: MusicProvider): Job? {
        val saved = musicAccounts.enabledAccounts.find { it.provider == provider } ?: return null
        updateProviderAccount(provider) { it.copy(nickname = saved.nickname, avatar = saved.avatar) }
        return scriptLibrary.refresh(provider)
    }

    internal fun signInSaving(provider: MusicProvider) = signIns.saving(provider)

    internal fun cancelAccountSignIn(provider: MusicProvider, @Suppress("UNUSED_PARAMETER") adding: Boolean = false) =
        signIns.cancel(provider)

    internal suspend fun saveApprovedRemoteLogin(provider: MusicProvider, login: ScriptLogin) {
        var saved = false
        signIns.run(provider, signIns.revision(provider)) {
            completePluginLogin(provider, login, addOnly = false)
            saved = true
        }
        check(saved) { "该平台正在保存账号" }
    }

    internal suspend fun completePluginLogin(provider: MusicProvider, login: ScriptLogin, addOnly: Boolean) {
        loginForeground.awaitActive()
        signIns.save(provider) {
            if (musicAccounts.saveScriptLogin(provider, login, addOnly)) {
                resetProviderViews(provider)
                refreshProviderAccount(provider)
            }
        }
    }

    fun signOutProvider(provider: MusicProvider) {
        signIns.cancel(provider)
        providerJobs[provider]?.cancel()
        providerJobs[provider] = viewModelScope.launch {
            try {
                if (!musicAccounts.clearActive(provider)) return@launch
                providerAccounts = providerAccounts - provider
                resetProviderViews(provider)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                updateProviderAccount(provider) { it.copy(status = "清除登录数据失败") }
            }
        }
    }

    private fun updateProviderAccount(provider: MusicProvider, update: (ProviderAccountState) -> ProviderAccountState) {
        providerAccounts = providerAccounts + (provider to update(providerAccounts[provider] ?: ProviderAccountState()))
    }

    private suspend fun readSavedAccounts() = musicAccounts.reload()

    internal fun switchMusicAccount(provider: MusicProvider, id: String?, toggle: Boolean = false) {
        signIns.cancel(provider)
        musicAccounts.switch(
            provider = provider,
            id = id,
            toggle = toggle,
            apply = {
                resetProviderViews(provider)
                providerAccounts = providerAccounts - provider
                if (id != null) refreshProviderAccount(provider)
            },
            onDisabled = disabledProviderHandler(
                resetProviderViews = { disabled ->
                    providerJobs[disabled]?.cancel()
                    signIns.cancel(disabled)
                    resetProviderViews(disabled)
                },
                refreshDownloadScopes = ::refreshDownloadSnapshot,
            ),
            failed = { libraryError = "无法切换账号" },
        )
    }

    internal fun removeSavedMusicAccount(item: SavedMusicAccount) {
        if (!item.active) {
            musicAccounts.removeSaved(item)
        } else signOutProvider(item.provider)
    }

    private fun resetProviderViews(provider: MusicProvider) {
        requests.invalidate(provider)
        scriptLibrary.invalidate(provider)
        catalogSearch.clear()
        artistAlbums.keys.filter { it.provider == provider }.forEach {
            artistAlbumJobs.remove(it)?.cancel()
            artistAlbums.remove(it)
        }
        homePreviews.keys.filter { it.provider == provider }.forEach {
            homePreviewJobs.remove(it)?.cancel()
            homePreviews.remove(it)
        }
        if (previewEntry?.provider == provider) {
            previewJob?.cancel()
            previewEntry = null
            chartPreview = DiscoveryState()
        }
        libraryMessage = null
        aggregateCollections.invalidate(provider)
        aggregateHome.invalidate(provider)
        aggregateExplore.invalidate(provider)
        // Only the service knows the authority of the actual (possibly alternate) stream.
        // Queue slots are not credentials. Keep the timeline, including duplicate occurrences.
        if (playbackQuality.origin?.let { it.scriptId == null && it.track.playbackProvider == provider } == true) {
            playbackSources.cancelQualitySwitch()
        }
        if (fmSource == provider) {
            fmSource = null
            personalFmPlaying = false
        }
        if (pendingRadioProvider == provider) {
            radioStartJob?.cancel()
            pendingRadioProvider = null
        }
        heartbeatJob?.cancel()
        if (provider == listeningQueue.provider) listeningQueue.reset()
        if (playlistPlaybackProvider == provider) cancelPlaylistPlayback()
        collections.keys.filter { it.provider == provider }.forEach {
            collectionJobs.remove(it)?.cancel()
            collections.remove(it)
        }
        clearHomeCatalog(provider)
        listeningStatisticsJob?.cancel()
        listeningStatistics = null
        sync.accountsChanged()
        subscriptionSessionVersion++
        resetListeningPages(provider)
    }

    private fun refreshDownloadSnapshot() {
        // Do not construct WorkManager or restore its index from an account-state callback.
        DownloadManager.obtainOrNull()?.refreshAccountScopes()
    }

    fun canDownload(track: Track) = RuntimeSafety.mode.extensions && downloadManager.canDownload(track)

    fun download(track: Track) { downloadManager.enqueue(track) }

    fun downloadAll(tracks: List<Track>) { downloadManager.enqueueBatch(tracks) }

    fun cancelDownload(track: Track) = downloadManager.cancelForTrack(track)

    fun removeDownload(track: Track) = downloadManager.removeDownload(track)

    internal fun homeAccountState(provider: MusicProvider): HomeAccountState = if (!musicAccounts.initialized) {
        HomeAccountState.Restoring
    } else when {
        expiredMusicAccounts[provider] != null -> HomeAccountState.Expired
        profileNickname(provider) != null && musicAccounts.requestContext(provider).accountID != null -> HomeAccountState.SignedIn
        else -> HomeAccountState.Guest
    }

    internal fun explorePlaylistContent(category: String, provider: MusicProvider = musicAccounts.baseProvider): CatalogPageState =
        explorePlaylists[explorePageKey(provider, category)] ?: CatalogPageState(loading = true)

    internal fun loadExplorePlaylists(
        category: String,
        provider: MusicProvider = musicAccounts.baseProvider,
        more: Boolean = false,
        refresh: Boolean = false,
        albumPageSize: Int = 30,
    ) {
        val key = explorePageKey(provider, category)
        val cached = explorePlaylists[key]
        val account = musicAccounts.requestContext(provider).accountID
        if (cached?.loading == true || cached?.awaitingLogin == true && account == null) return
        if (!refresh && cached != null && !cached.awaitingLogin && (if (more) !cached.canLoadMore else !cached.error)) return
        val restart = refresh || cached?.error == true && !cached.continuing
        val state = cached?.takeUnless { restart } ?: CatalogPageState()
        val continuing = more && state.next != null
        explorePlaylists[key] = (cached ?: state).copy(loading = true, error = false,
            continuing = continuing)
        explorePlaylistJobs[key] = viewModelScope.launch {
            try {
                val page = withContext(Dispatchers.IO) {
                ScriptDiscovery(provider.requirePlatform()).page(category, state.next, albumPageSize)
                }
                if (isActive) explorePlaylists[key] = state.append(page)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val awaitingLogin = failure.guestLoginRequired(account)
                if (isActive) explorePlaylists[key] = (cached ?: state)
                    .copy(loading = false, error = !awaitingLogin, awaitingLogin = awaitingLogin, continuing = continuing)
            } finally {
                if (isActive) explorePlaylistJobs.remove(key)
            }
        }
    }

    private fun explorePageKey(provider: MusicProvider, category: String) = "${provider.name}/$category"

    private fun clearHomeCatalog(provider: MusicProvider) {
        for (key in explorePlaylists.keys.filter { it.startsWith("${provider.name}/") }) {
            explorePlaylistJobs.remove(key)?.cancel()
            explorePlaylists.remove(key)
        }
    }

    internal fun dislikeDaily(track: Track) {
        track.playbackProvider?.scriptPlatform()?.let { return aggregateHome.dislikeDaily(it.provider, track) }
    }

    internal fun startRadio(provider: MusicProvider, guess: Boolean = false) {
        if (controller == null) return
        heartbeatJob?.cancel()
        if (personalFmPlaying && fmSource == provider && guessRadio == guess) {
            togglePlay()
            return
        }
        val adapter = provider.scriptPlatform() ?: return
        requests.beginSelection()
        pendingRadioProvider = provider
        radioStartJob = viewModelScope.launch {
            try {
                val tracks = withContext(Dispatchers.IO) { ScriptDiscovery(adapter).radio(guess) }
                if (PluginHub.revision(provider) != adapter.revision) return@launch
                if (tracks.isEmpty()) playbackError = "暂时没有推荐歌曲"
                else {
                    radioStartJob = null
                    playRadio(tracks, 0, provider, guess)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                playbackError = error.localizedMessage ?: "私人漫游启动失败"
            } finally {
                if (isActive && pendingRadioProvider == provider) pendingRadioProvider = null
            }
        }
    }

    internal fun playRadio(
        tracks: List<Track>,
        index: Int,
        provider: MusicProvider = musicAccounts.baseProvider,
        guess: Boolean = false,
    ) {
        if (index !in tracks.indices || controller == null) return
        val mode = RadioMode.entries.firstOrNull { it.provider == provider && !it.scenes && it.guess == guess }
        val owner = PlaybackStreams.accountScope(provider)
        if (mode == null || owner == null) return play(tracks, index)
        val radio = RadioState(mode, carDigest(owner))
        requests.play(tracks, index, provider) { it.mediaItemFrom(0, radio = radio) }
    }

    internal fun trashRadioSong() {
        val song = current
        if (song != null && personalFmPlaying && fmSource?.scriptPlatform() != null && fmSource == song.playbackProvider) {
            val script = ScriptDiscovery(requireNotNull(fmSource?.scriptPlatform()))
            viewModelScope.launch {
                runRequest { withContext(Dispatchers.IO) { script.dislike(song, false) } }
                    .onSuccess { if (song.id == current?.id) next() }
                    .onFailure { playbackError = "私人漫游反馈失败" }
            }
            return
        }
    }

    internal fun startHomeHeartbeat(provider: MusicProvider) {
        provider.scriptPlatform()?.let { adapter ->
            val playlist = profilePlaylists(provider).firstOrNull { it.likedList }
            requests.beginSelection()
            heartbeatJob = viewModelScope.launch {
                runRequest { withContext(Dispatchers.IO) {
                    val liked = if (adapter.has("library@1", "getLikedSongs"))
                        adapter.call("library@1", "getLikedSongs").scriptTracks(provider) else emptyList()
                    val songs = liked.ifEmpty { playlist?.let { adapter.details(it).tracks }.orEmpty() }
                    val seed = songs.randomOrNull() ?: throw IllegalStateException("喜欢列表为空")
                    ScriptDiscovery(adapter).intelligence(seed, playlist)
                } }.onSuccess { play(it, 0) }.onFailure { playbackError = "心动模式启动失败" }
            }
            return
        }
    }

    internal fun playHeartbeat(entry: CatalogEntry, track: Track) {
        entry.provider.scriptPlatform()?.let { adapter ->
            if (entry.provider != track.playbackProvider) return
            requests.beginSelection()
            heartbeatJob = viewModelScope.launch {
                runRequest { withContext(Dispatchers.IO) { ScriptDiscovery(adapter).intelligence(track, entry) } }
                    .onSuccess { play(it, 0) }.onFailure { playbackError = "心动模式启动失败" }
            }
            return
        }
    }

    internal fun subscriptionContent(kind: CatalogKind, provider: MusicProvider): DiscoveryState =
        scriptLibrary.content(provider, kind)

    private fun resetListeningPages(provider: MusicProvider) {
        ListeningPeriod.entries.forEach { period ->
            val key = provider to period
            listeningJobs.remove(key)?.cancel()
            listeningPages.remove(key)
        }
    }

    internal fun listeningContent(period: ListeningPeriod, provider: MusicProvider = musicAccounts.baseProvider): ListeningState =
        listeningPages[provider to period] ?: ListeningState()

    internal fun loadListening(period: ListeningPeriod, provider: MusicProvider = musicAccounts.baseProvider, refresh: Boolean = false, rank: Int? = null) {
        val script = provider.scriptPlatform() ?: return
        val generation = musicAccounts.generation(provider)
        val key = provider to period
        val existing = listeningPages[key]?.takeIf { it.rank == rank }
        val now = android.os.SystemClock.elapsedRealtime()
        if (!refresh && existing != null && (existing.loading || !existing.error && now - existing.loadedAt < 60_000)) return
        listeningJobs.remove(key)?.cancel()
        val entries = existing?.entries.orEmpty()
        listeningPages[key] = ListeningState(entries, rank = rank)
        fun isCurrent() = generation == musicAccounts.generation(provider) && script.revision == PluginHub.revision(provider)
        listeningJobs[key] = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    script.listening(period, rank)
                }
                if (isCurrent()) {
                    listeningPages[key] = ListeningState(result, loading = false, rank = rank,
                        loadedAt = android.os.SystemClock.elapsedRealtime())
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (isCurrent()) listeningPages[key] = ListeningState(entries, loading = false, error = true, rank = rank)
            }
        }
    }

    internal fun loadListeningStatistics(provider: MusicProvider, refresh: Boolean = false) {
        val script = provider.scriptPlatform() ?: return
        val uid = musicAccounts.requestContext(provider).accountID ?: return
        if (listeningStatisticsJob?.isActive == true || (!refresh && listeningStatistics != null)) return
        listeningStatisticsJob = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    script.statistics(uid)
                }
                if (script.revision == PluginHub.revision(provider)) listeningStatistics = result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Some accounts hide profile statistics while still allowing their listening ranking.
            }
        }
    }

    internal fun loadSubscriptions(kind: CatalogKind, provider: MusicProvider = musicAccounts.baseProvider, refresh: Boolean = false) {
        scriptLibrary.refresh(provider, kind, refresh)
    }

    internal fun toggleSubscription(entry: CatalogEntry) {
        scriptLibrary.subscribe(entry)
    }

    /** The star belongs to the catalog recording. A replacement stream never changes its owner. */
    internal fun favoriteState(track: Track): Boolean? {
        if (track.libraryProvider != null) return scriptLibrary.liked(track)
        val local = references.favoriteIds
        return if (references.loaded && !references.failed && !references.favoriteReadFailed) track.id in local else null
    }

    internal fun canSubscribePlaylist(entry: CatalogEntry): Boolean =
        (entry.provider.scriptPlatform()?.let { !entry.isRadio && it.has("mutations@1", "subscribePlaylist") } == true) && entry.kind == CatalogKind.Playlists && !entry.isChart &&
            !catalogCard(entry).owned && !entry.likedList && accountPlaylists(entry.provider).none { it.matches(entry) && (it.owned || it.likedList) }

    internal fun isPlaylistSubscribed(entry: CatalogEntry): Boolean =
        accountPlaylists(entry.provider).any { it.sameSubscription(entry, byName = false) && !it.owned }

    internal fun togglePlaylistSubscription(entry: CatalogEntry) {
        if (canSubscribePlaylist(entry)) scriptLibrary.playlist(entry, "subscribePlaylist", !isPlaylistSubscribed(entry))
    }

    fun createCloudPlaylist(name: String, isPrivate: Boolean, provider: MusicProvider = musicAccounts.baseProvider) {
        val title = name.trim()
        if (title.isEmpty() || title.length > 100) return
        scriptLibrary.create(provider, title, isPrivate)
    }

    fun deleteCloudPlaylist(entry: CatalogEntry, onDeleted: (CatalogEntry) -> Unit) {
        if (!canEditPlaylist(entry)) return
        scriptLibrary.playlist(entry, "deletePlaylist") { onDeleted(entry) }
    }

    fun changeCloudPlaylist(entry: CatalogEntry, track: Track, add: Boolean) {
        if (!canEditPlaylist(entry)) return
        scriptLibrary.change(entry, track, add)
    }

    internal fun accountPlaylists(provider: MusicProvider): List<CatalogEntry> =
        scriptLibrary.content(provider).entries

    internal fun canEditPlaylist(entry: CatalogEntry) =
        (entry.provider.scriptPlatform()?.let { listOf("updatePlaylistTracks", "deletePlaylist", "renamePlaylist").any { m -> it.has("mutations@1", m) } } == true) && profileNickname(entry.provider) != null &&
            !entry.likedList && accountPlaylists(entry.provider).any { it.matches(entry) && it.editablePlaylist }

    internal fun renameCloudPlaylist(entry: CatalogEntry, name: String) {
        if (!canEditPlaylist(entry)) return
        scriptLibrary.playlist(entry, "renamePlaylist", name)
    }

    internal fun homeChartsLoading(provider: MusicProvider = musicAccounts.baseProvider): Boolean = chartProvider != provider || loadingCharts

    fun loadCharts(provider: MusicProvider, force: Boolean = false) {
        if (!MusicPlatformCapabilities.supports(provider, PlatformCapability.Charts)) {
            chartJob?.cancel()
            charts = emptyList()
            loadingCharts = false
            chartError = false
            chartProvider = null
            return
        }
        val sameProvider = chartProvider == provider
        if (sameProvider && (chartJob?.isActive == true || !force && charts.isNotEmpty())) return
        chartJob?.cancel()
        previewJob?.cancel()
        previewEntry = null
        chartPreview = DiscoveryState()
        chartProvider = provider
        if (!sameProvider) charts = emptyList()
        chartError = false
        loadingCharts = true
        chartJob = viewModelScope.launch {
            try {
                charts = withContext(Dispatchers.IO) {
                    fetchProviderCharts(provider)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                chartError = true
            } finally {
                if (isActive) loadingCharts = false
            }
        }
    }

    internal fun homeChartPreview(entry: CatalogEntry): DiscoveryState =
        homePreviews[entry] ?: DiscoveryState(loading = true)

    internal fun loadHomeChartPreview(entry: CatalogEntry, force: Boolean = false) {
        if (homePreviewJobs[entry]?.isActive == true) return
        val cached = homePreviews[entry]
        if (!force && cached != null) return
        homePreviews[entry] = (cached ?: DiscoveryState()).copy(loading = true, error = null)
        homePreviewJobs[entry] = viewModelScope.launch {
            try {
                val details = withContext(Dispatchers.IO) {
                    entry.provider.requirePlatform().chartPreview(entry)
                }
                homePreviews[entry] = DiscoveryState(tracks = details.tracks, ranks = details.ranks)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                homePreviews[entry] = (cached ?: DiscoveryState()).copy(loading = false, error = "榜单歌曲加载失败")
            } finally {
                if (isActive) homePreviewJobs.remove(entry)
            }
        }
    }

    fun loadChartPreview(entry: CatalogEntry) {
        if (entry == previewEntry && chartPreview.error == null) return
        previewJob?.cancel()
        previewEntry = entry
        chartPreview = DiscoveryState(loading = true)
        previewJob = viewModelScope.launch {
            try {
                val details = withContext(Dispatchers.IO) { entry.provider.scriptPlatform()?.chartPreview(entry) ?: detailsFor(entry) }
                chartPreview = DiscoveryState(tracks = details.tracks, ranks = details.ranks)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                chartPreview = DiscoveryState(error = "曲目加载失败")
            }
        }
    }

    internal fun catalogCard(entry: CatalogEntry) = collectionMetadata.resolve(entry)

    private fun collectionKey(entry: CatalogEntry) = collections.keys.firstOrNull { it.matches(entry) } ?: entry

    internal fun collectionContent(entry: CatalogEntry): CollectionState =
        collections[collectionKey(entry)] ?: CollectionState(loading = true)

    internal fun retainCollections(entries: Set<CatalogEntry>) {
        collections.keys.filter { old -> entries.none { it.matches(old) } }.forEach { old ->
            collectionJobs.remove(old)?.cancel()
            collections.remove(old)
        }
        val albumArtists = entries.mapNotNull { collections[it]?.details?.albumArtist }.toSet()
        (artistAlbums.keys - entries - albumArtists).forEach { old ->
            artistAlbumJobs.remove(old)?.cancel()
            artistAlbums.remove(old)
        }
        entries.forEach { entry ->
            loadCollection(entry)
            if (entry.hasArtistDiscography) loadArtistAlbums(entry)
        }
    }

    internal fun artistAlbumContent(entry: CatalogEntry): CatalogPageState {
        val state = artistAlbums[entry] ?: return CatalogPageState(loading = true)
        return state.copy(entries = collectionMetadata.resolveAll(state.entries))
    }

    internal fun loadArtistAlbums(entry: CatalogEntry, more: Boolean = false) {
        if (!entry.hasArtistDiscography) return
        val cached = artistAlbums[entry]
        if (cached != null && (!more || !cached.canLoadMore)) return
        val state = cached ?: CatalogPageState()
        val next = state.next
        artistAlbums[entry] = state.copy(loading = true, error = false)
        artistAlbumJobs[entry] = viewModelScope.launch {
            try {
                val page = withContext(Dispatchers.IO) {
                    entry.provider.requirePlatform().artistAlbums(entry, next?.toIntOrNull() ?: 0)
                }
                artistAlbums[entry] = state.append(page)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                artistAlbums[entry] = state.copy(error = true)
            } finally {
                if (isActive) artistAlbumJobs.remove(entry)
            }
        }
    }

    private suspend fun readCollection(entry: CatalogEntry): CollectionDetails {
        val token = collectionMetadata.begin(entry)
        val details = try {
            detailsFor(entry)
        } catch (error: Throwable) {
            collectionMetadata.finish(entry, token, null)
            throw error
        }
        if (collectionMetadata.finish(entry, token, details)) {
            scriptLibrary.detailsChanged(entry)
            aggregateCollections.detailsChanged(entry)
        }
        return details
    }

    internal fun loadCollection(entry: CatalogEntry, refresh: Boolean = false) {
        val key = collectionKey(entry)
        if (!refresh && key in collections) return
        collectionJobs.remove(key)?.cancel()
        val cached = collections[key] ?: CollectionState()
        collections[key] = cached.copy(loading = true, error = null)
        collectionJobs[key] = viewModelScope.launch {
            try {
                collections[key] = CollectionState(details = readCollection(entry))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                collections[key] = cached.copy(loading = false, error = error.localizedMessage ?: "曲目加载失败")
            } finally {
                if (isActive) collectionJobs.remove(key)
            }
        }
    }

    internal fun playFeaturedCollection(entry: CatalogEntry) {
        val cached = collections[collectionKey(entry)]?.tracks.orEmpty()
        if (cached.isNotEmpty()) {
            play(cached, 0)
            return
        }
        requests.beginSelection()
        val queueRevision = playbackQueue.generation
        val playingSlot = playbackQueue.currentId
        featuredPlaybackJob = viewModelScope.launch {
            try {
                val tracks = readCollection(entry).tracks
                if (playbackQueue.generation != queueRevision || playbackQueue.currentId != playingSlot) return@launch
                featuredPlaybackJob = null
                if (tracks.isNotEmpty()) play(tracks, 0) else playbackError = "歌单暂无歌曲"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                playbackError = "歌单加载失败"
            }
        }
    }

    internal fun playLibraryPlaylist(entry: CatalogEntry) {
        if (profilePlaylists(entry.provider).none { it.matches(entry) }) return
        val cached = collections[collectionKey(entry)]?.tracks.orEmpty()
        if (cached.isNotEmpty()) {
            play(cached, 0)
            return
        }
        requests.beginSelection()
        playlistPlaybackProvider = entry.provider
        val queueRevision = playbackQueue.generation
        val playingSlot = playbackQueue.currentId
        playlistPlaybackJob = viewModelScope.launch {
            try {
                val tracks = readCollection(entry).tracks
                if (profilePlaylists(entry.provider).none { it.matches(entry) } ||
                    playbackQueue.generation != queueRevision || playbackQueue.currentId != playingSlot) return@launch
                playlistPlaybackJob = null
                if (tracks.isNotEmpty()) play(tracks, 0) else playbackError = "歌单暂无歌曲"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                playbackError = "歌单加载失败"
            } finally {
                if (isActive) {
                    playlistPlaybackJob = null
                    if (playlistPlaybackProvider == entry.provider) playlistPlaybackProvider = null
                }
            }
        }
    }

    internal fun startListeningFeed(feed: ListeningFeed, provider: MusicProvider) {
        val adapter = provider.scriptPlatform() ?: return
        requests.cancel()
        // start() deduplicates taps on the same pending scene itself.
        cancelPendingCatalogPlayback()
        listeningQueue.start(viewModelScope, feed, ListeningFeedSession(adapter),
            ready = { connection.connect() != null }) { tracks ->
            val items = tracks.map { it.mediaItemFrom(0) }
            requests.playPrepared(items, 0, provider)
            items.mapNotNullTo(hashSetOf()) { it.queueSlotId() }
        }
    }

    internal val localPlaybackSelections get() = requests.localSelections

    internal fun play(
        tracks: List<Track>, index: Int, source: Long = 0, intent: PlaybackIntent = PlaybackIntent.Normal,
        fromRemote: Boolean = false,
    ) {
        requests.play(tracks, index, tracks.getOrNull(index)?.playbackProvider, fromRemote) { it.mediaItemFrom(source, intent) }
    }

    internal fun playDownloads(records: List<OfflineAudioRecord>, index: Int) {
        requests.play(records, index, records.getOrNull(index)?.downloadPlatform) {
            it.track.mediaItemFrom(0, PlaybackIntent.Download, it.scope)
        }
    }

    private fun cancelPendingSelections() {
        listeningQueue.cancelSelection()
        cancelPendingCatalogPlayback()
    }

    private fun cancelPendingCatalogPlayback() {
        heartbeatJob?.cancel()
        radioStartJob?.cancel()
        pendingRadioProvider = null
        cancelPlaylistPlayback()
    }

    private fun retirePlaybackContinuation() {
        listeningQueue.reset()
        personalFmPlaying = false
        fmSource = null
    }

    private fun cancelPlaylistPlayback() {
        playlistPlaybackJob?.cancel()
        playlistPlaybackJob = null
        playlistPlaybackProvider = null
        featuredPlaybackJob?.cancel()
        featuredPlaybackJob = null
    }

    internal fun stopPlayback() = requests.stop(controller)

    fun togglePlay() {
        if (requests.pending) {
            requests.cancel()
            clock.refresh()
            return
        }
        val player = controller
        if (player == null || !player.isConnected) {
            viewModelScope.launch {
                val connected = connection.connect() ?: return@launch
                if (!PlaybackTransport.read(connected).requested && connected.currentMediaItem != null) togglePlay()
            }
            return
        }
        if (playbackRequested) {
            RuntimeAccess.selected(null)
            player.pause()
        } else {
            RuntimeAccess.selected(player.currentMediaItem?.queueSlotId())
            if (player.playerError != null) {
                player.currentMediaItem?.playbackResourceId()?.let(queueControls::retry)
                return
            }
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            if (player.playbackState == Player.STATE_ENDED) player.seekToDefaultPosition()
            player.play()
        }
    }

    fun previous() {
        if (personalFmPlaying) return
        requests.cancel()
        controller?.seekToPrevious()
    }

    fun next() {
        requests.cancel()
        controller?.seekToNextMediaItem()
    }
    fun seek(value: Long, expectedEpoch: Long): Boolean =
        !requests.pending && clock.seek(value, expectedEpoch)

    fun changeLyricOffset(milliseconds: Long) {
        val id = lyricsStore.storageId ?: return
        lyricOffset = milliseconds.coerceIn(-15_000L, 15_000L)
        val editor = library.preferences.edit()
        if (lyricOffset == 0L) editor.remove("lyric-offset:$id") else editor.putLong("lyric-offset:$id", lyricOffset)
        editor.apply()
    }

    fun changePlayerLyrics(value: Boolean) {
        if (showPlayerLyrics == value) return
        showPlayerLyrics = value
        library.preferences.edit().putBoolean("player-lyrics-visible", value).apply()
    }

    fun changeLyricTranslation(value: Boolean) {
        showTranslation = value
        library.preferences.edit().putBoolean("lyrics-translation", value).putBoolean("sync-translation-dirty", true).apply()
    }

    fun changeLyricRomanization(value: Boolean) {
        showRomanization = value
        library.preferences.edit().putBoolean("lyrics-romanization", value).remove("sync-lyrics-annotation-furigana").apply()
    }

    fun cycleRepeat() {
        val player = controller ?: return
        player.repeatMode = nextRepeatMode(player.repeatMode)
    }

    fun toggleShuffle() { controller?.let { it.shuffleModeEnabled = !it.shuffleModeEnabled } }

    internal val connectRoute: kotlinx.coroutines.flow.StateFlow<CodaConnectRouteState> get() = CodaConnectRouter.state

    internal fun switchPlaybackToTv(tv: SavedTvEndpoint, followExisting: Boolean = false) {
        viewModelScope.launch {
            val player = connection.connect()
            if (player == null || !player.isConnected) {
                playbackNotice = "播放器正在连接，请稍后重试"
                return@launch
            }
            player.sendCustomCommand(
                SessionCommand(CODA_CONNECT_SWITCH_TV, Bundle.EMPTY),
                Bundle().apply { putString("deviceId", tv.deviceId); putBoolean("followExisting", followExisting) },
            )
        }
    }

    internal fun switchPlaybackToLocal(sourceDeviceId: String? = null) {
        viewModelScope.launch {
            val player = connection.connect()
            if (player == null || !player.isConnected) {
                playbackNotice = "播放器正在连接，请稍后重试"
                return@launch
            }
            val args = Bundle().apply { sourceDeviceId?.let { putString("deviceId", it) } }
            player.sendCustomCommand(SessionCommand(CODA_CONNECT_SWITCH_LOCAL, Bundle.EMPTY), args)
        }
    }

    internal fun disconnectConnectTv() {
        viewModelScope.launch {
            val player = connection.connect() ?: return@launch
            if (player.isConnected) {
                player.sendCustomCommand(SessionCommand(CODA_CONNECT_DISCONNECT, Bundle.EMPTY), Bundle.EMPTY)
            }
        }
    }

    internal fun setConnectVolume(fraction: Float) {
        val player = controller?.takeIf { it.isConnected } ?: return
        player.sendCustomCommand(
            SessionCommand(CODA_CONNECT_VOLUME, Bundle.EMPTY),
            Bundle().apply { putFloat("level", fraction.coerceIn(0f, 1f)) },
        )
    }

    internal fun commentsStore(track: Track): SongCommentsStore {
        val threads = songComments
        if (threads != null && threads.matches(track)) return threads.store()
        threads?.close()
        return SongCommentThreads(track, viewModelScope, musicAccounts) { current?.id == track.id }
            .also { songComments = it }.store()
    }

    fun changeAudioQuality(quality: AudioQuality) {
        if (playbackQuality.switching || playbackSources.changingPreference) return
        val settings = PlaybackPreferenceStore.read(library.preferences, app)
        if (settings.active.quality == quality && !settings.active.highest) return
        audioQuality = quality
        alwaysHighestQuality = false
        PlaybackPreferenceStore.writeTarget(library.preferences, settings.activeNetwork.preferenceTarget,
            PlaybackQualityTarget(quality))
        playbackSources.refreshPreferences()
        switchAudioResource()
    }

    internal fun changeAlwaysHighestQuality() {
        if (playbackQuality.switching || playbackSources.changingPreference) return
        val settings = PlaybackPreferenceStore.read(library.preferences, app)
        val target = settings.active.copy(highest = !settings.active.highest)
        audioQuality = target.quality
        alwaysHighestQuality = target.highest
        PlaybackPreferenceStore.writeTarget(library.preferences, settings.activeNetwork.preferenceTarget, target)
        playbackSources.refreshPreferences()
        switchAudioResource()
    }

    private fun switchAudioResource() = playbackSources.applyQualityPreference { playbackNotice = it }

    internal fun dismissPlaybackNotice() { playbackNotice = null }

    fun changeStayAwake(enabled: Boolean) {
        stayAwake = enabled
        library.preferences.edit().putBoolean("stay-awake", enabled).apply()
    }

    fun changeHidePlayerSystemBars(enabled: Boolean) {
        hidePlayerSystemBars = enabled
        library.preferences.edit().putBoolean(HIDE_PLAYER_SYSTEM_BARS, enabled).apply()
    }

    fun changeMixAudio(enabled: Boolean) {
        val player = controller ?: return
        player.sendCustomCommand(SessionCommand(MIX_AUDIO, Bundle.EMPTY), Bundle().apply { putBoolean("enabled", enabled) })
    }

    internal fun setSleepTimer(request: Bundle) {
        val player = controller ?: return
        player.sendCustomCommand(SessionCommand(SLEEP_TIMER, Bundle.EMPTY), request)
    }

    internal fun retryLibrary() = references.retry()
    fun clearHistory() = references.clearHistory()

    override fun onCleared() {
        lyricConnectivity.close()
        clock.setForeground(false)
        connection.close()
        library.preferences.unregisterOnSharedPreferenceChangeListener(libraryObserver)
        library.listPreferences.unregisterOnSharedPreferenceChangeListener(libraryObserver)
    }
}
