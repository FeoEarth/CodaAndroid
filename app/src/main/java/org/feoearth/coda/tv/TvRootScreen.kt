// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.view.KeyEvent as AndroidKeyEvent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Coordinates TV navigation, the player, and the phone remote. */
@Composable
internal fun TvRootScreen(
    model: CodaModel,
    pendingSearch: String?,
    consumeSearch: () -> Unit,
    mediaDestination: String? = null,
    consumeDestination: () -> Unit = {},
    pendingOpenDownloads: Boolean = false,
    pendingOpenDownloadTasks: Boolean = false,
    consumeOpenDownloads: () -> Unit = {},
) {
    val tv = LocalTvEnvironment.current
    val tvPrefs = LocalTvPreferences.current
    val activity = LocalActivity.current
    val layoutDirection = LocalLayoutDirection.current
    val safe = WindowInsets.codaSystemArea.asPaddingValues()
    val focus = LocalFocusManager.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val browserUnavailable = stringResource(R.string.tv_browser_unavailable)

    val coordinator = remember { CodaApplication.currentOrNull()?.tvConnect }
    val connectRuntime = coordinator?.state?.collectAsState()?.value ?: TvConnectRuntimeState()
    val pendingApprovals = coordinator?.store?.pendingApprovals?.collectAsState()?.value.orEmpty()
    val inputBridge = remember { TvRemoteInputBridge() }
    val arbiter = remember { TvInputArbiter() }
    val rootView = LocalView.current
    val focusMotion = remember(rootView) { TvFocusMotionState(hostView = rootView) }
    LaunchedEffect(focusMotion) {
        TvRemoteTouchTilt.state.collectLatest { focusMotion.updateTilt(it) }
    }
    DisposableEffect(focusMotion) {
        onDispose {
            focusMotion.clear()
            TvRemoteTouchTilt.clear()
        }
    }

    var navigation by rememberSaveable { mutableStateOf(PhoneNavigation()) }
    val route = navigation.current
    val routeTransition = rememberTvRouteTransition(model, navigation)
    val songListFocus = remember(route) { TvSongListFocus() }
    val tab = route.tab
    val searchEditor = rememberSaveable(saver = SearchEditor.saver) { SearchEditor() }
    val query = searchEditor.committed
    var requestSearchFocus by remember { mutableStateOf(false) }

    val hasTrack by remember(model) { derivedStateOf { model.current != null } }
    var playerRequested by rememberSaveable { mutableStateOf(false) }
    var playerTab by rememberSaveable { mutableStateOf(TvPlayerInitialTab.Lyrics) }
    var pureLyrics by rememberSaveable { mutableStateOf(false) }
    val expanded = hasTrack && playerRequested

    var settingsRoot by rememberSaveable { mutableStateOf<SettingsPage?>(null) }
    val showSettings = settingsRoot != null
    val entryPage = settingsRoot ?: SettingsPage.Overview
    val settingsPage = rememberSaveable(settingsRoot) { mutableStateOf(entryPage) }
    val settingsStates = if (showSettings) rememberSaveableStateHolder() else null
    val pluginWorkspace = if (showSettings) rememberPluginWorkspace(model, settingsPage) else null
    var pluginRequest by remember { mutableStateOf<Pair<String, SettingsPage>?>(null) }
    var pendingPluginFiles by remember { mutableStateOf<List<Pair<java.io.File, String>>?>(null) }
    var pendingPluginUrl by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(pluginWorkspace, pluginRequest) {
        if (pluginWorkspace != null) pluginRequest?.let { (id, target) ->
            pluginWorkspace.open(id, target)
            pluginRequest = null
        }
    }
    LaunchedEffect(pluginWorkspace, pendingPluginFiles) {
        if (pluginWorkspace != null) pendingPluginFiles?.let { files ->
            pendingPluginFiles = null
            pluginWorkspace.intake.fromLocalFiles(files)
        }
    }
    LaunchedEffect(pluginWorkspace, pendingPluginUrl) {
        if (pluginWorkspace != null) pendingPluginUrl?.let { url ->
            pendingPluginUrl = null
            pluginWorkspace.intake.fromUrl(url)
        }
    }

    var showConnectDialog by rememberSaveable { mutableStateOf(false) }
    var accountProvider by rememberSaveable { mutableStateOf<MusicProvider?>(null) }
    var manageAccounts by rememberSaveable { mutableStateOf(false) }
    var creatingPlaylistFor by rememberSaveable { mutableStateOf<MusicProvider?>(null) }
    var deletingPlaylist by remember { mutableStateOf<CatalogEntry?>(null) }
    var ambientArtworkUrl by remember(route) { mutableStateOf<String?>(null) }
    var retainedPlatforms by remember { mutableStateOf(model.musicAccounts.browsingProviders.toSet()) }
    LaunchedEffect(model.musicAccounts.browsingProviders) {
        val enabled = model.musicAccounts.browsingProviders.toSet()
        val removed = retainedPlatforms - enabled
        retainedPlatforms = enabled
        if (removed.isNotEmpty()) {
            navigation = removed.fold(navigation) { current, provider -> current.withoutPlatform(provider) }
        }
    }

    val pageStates = rememberSaveableStateHolder()
    val detailSchemes = remember { mutableStateMapOf<String, Boolean>() }
    var savedCollectionKeys by rememberSaveable(
        stateSaver = listSaver(save = { ArrayList(it) }, restore = { it }),
    ) { mutableStateOf(emptyList<String>()) }
    val collectionKeys = remember(navigation.destinations) { navigation.destinations.values.flatMap { it.collectionStateKeys } }
    LaunchedEffect(collectionKeys) {
        (savedCollectionKeys - collectionKeys.toSet()).forEach {
            pageStates.removeState(it)
            detailSchemes.remove(it)
        }
        savedCollectionKeys = collectionKeys.distinct()
    }

    val mainPresentationsEnabled = model.onboarding.nextStep == null
    if (!hasTrack && playerRequested) SideEffect { playerRequested = false; pureLyrics = false }

    val collections = rememberCollectionsSelection()
    val coverFlowFocus = rememberSaveable(saver = CoverFlowFocusStore.Saver) { CoverFlowFocusStore() }
    val coverFlowControls = remember { PhoneCoverFlowControls() }
    val coverFlowTransition = remember(scope) { CoverFlowWindowTransition(scope) }
    val allowCoverFlow = tvPrefs?.coverFlowEnabled == true && !RuntimeSafety.mode.simpleGraphics
    // A new library has no covers to flip. Leave the shortcuts to local music and downloads visible.
    val hasPlaylists by remember(model) {
        derivedStateOf { model.musicAccounts.providers.any { model.profilePlaylists(it).isNotEmpty() } }
    }
    fun flowPageFor(destination: PhoneDestination) = tvCoverFlowPageFor(destination, collections.kind)
        ?.takeUnless { it == CoverFlowPage.Playlists && !hasPlaylists }
    val availableFlowPage = flowPageFor(route)
    val coverFlowPage = if (allowCoverFlow && !showSettings && mainPresentationsEnabled) availableFlowPage else null
    val previousFlowPage = if (coverFlowPage != null && route.depth > 0) flowPageFor(route.parent()) else null
    val playerExpanded = expanded && mainPresentationsEnabled
    val isCoverFlowMounted = coverFlowPage != null
    val isCoverFlowUp = isCoverFlowMounted && !playerExpanded
    val canToggleCoverFlow = availableFlowPage != null && !RuntimeSafety.mode.simpleGraphics &&
        mainPresentationsEnabled && !playerExpanded && !showSettings

    val topBarFocusRequester = remember { FocusRequester() }
    var topBarFocused by remember(isCoverFlowMounted) { mutableStateOf(false) }
    val coverFlowFocusRequester = remember { FocusRequester() }
    val nowPlayingFocus = remember { FocusRequester() }
    var returnToNowPlaying by remember { mutableStateOf(false) }
    val playerFocusRequester = remember { FocusRequester() }
    val openSettings: (SettingsPage) -> Unit = { destination ->
        focus.clearFocus()
        requestSearchFocus = false
        if (settingsRoot == destination) settingsPage.value = destination
        settingsRoot = destination
    }
    val closeSettings = { settingsRoot = null }
    val settingsMotion = if (showSettings && mainPresentationsEnabled) rememberPanelMotion(closeSettings) else null
    val openSettingsDownloads = {
        closeSettings()
        focus.clearFocus()
        val downloads = PhoneDestination(PhoneTab.Library, PhonePage.Downloads)
        navigation = navigation.replace(downloads).copy(tab = downloads.tab)
    }
    val openCollection: (CatalogEntry) -> Unit = { entry ->
        focus.clearFocus()
        navigation = navigation.replace(navigation.current.copy(collection = entry, ancestors = null, artistSection = null))
    }
    val openAccount: (MusicProvider) -> Unit = { accountProvider = it }
    val resetNavigation: (MusicProvider) -> Unit = { navigation = navigation.withoutPlatform(it) }
    val openPlayer: (TvPlayerInitialTab) -> Unit = { initial ->
        if (model.current != null) {
            playerTab = initial
            pureLyrics = false
            playerRequested = true
        }
    }
    val pageTitle = route.collection?.title ?: route.pageTitle ?: route.tab.title
    val chooseTab: (PhoneTab) -> Unit = { target ->
        requestSearchFocus = target == PhoneTab.Explore
        navigation = navigation.openTvTab(target)
    }

    // Attach TV Connect coordinator to this Activity + live state + input bridge.
    LifecycleResumeEffect(coordinator) {
        coordinator?.setHostForeground(true)
        onPauseOrDispose { coordinator?.setHostForeground(false) }
    }
    val currentCoverFlow by rememberUpdatedState(isCoverFlowUp)
    val currentCanToggleCoverFlow by rememberUpdatedState(canToggleCoverFlow)
    val currentPlayerExpanded by rememberUpdatedState(playerExpanded)
    val currentPageTitle by rememberUpdatedState(pageTitle)
    val settingsGlass = LocalGlassController.current
    DisposableEffect(coordinator, activity, model, settingsGlass) {
        if (coordinator != null && activity != null) {
            coordinator.attachHost(
                activity = activity,
                model = model,
                inputBridge = inputBridge,
                hooks = TvConnectUiHooks(
                    glassController = settingsGlass,
                    openPlayer = openPlayer,
                    closePlayer = { playerRequested = false },
                    setPureLyrics = { next ->
                        if (model.current != null) {
                            if (next) playerRequested = true
                            pureLyrics = next
                        }
                    },
                    toggleCoverFlow = { tvPrefs?.toggleCoverFlow() },
                    navigateTab = { target ->
                        settingsRoot = null
                        playerRequested = false
                        chooseTab(target)
                    },
                    submitSearch = { keyword ->
                        settingsRoot = null
                        playerRequested = false
                        navigation = navigation.openTvTab(PhoneTab.Explore)
                        searchEditor.replace(keyword)
                        if (keyword.isNotBlank()) model.catalogSearch.search(keyword, null)
                    },
                    openQrLogin = { provider ->
                        settingsRoot = null
                        playerRequested = false
                        accountProvider = provider
                    },
                    importPluginFiles = { files ->
                        pendingPluginFiles = files
                        openSettings(SettingsPage.Plugins)
                    },
                    importPluginUrl = { url ->
                        pendingPluginUrl = url
                        openSettings(SettingsPage.Plugins)
                    },
                    showToast = { msg -> scope.launch { snackbar.showSnackbar(msg) } },
                    readPureLyrics = { pureLyrics },
                    readCoverFlow = { currentCoverFlow },
                    readCoverFlowAvailable = { currentCanToggleCoverFlow },
                    readPlayerExpanded = { currentPlayerExpanded },
                    readRouteTitle = { currentPageTitle },
                ),
            )
        }
        onDispose {
            if (coordinator != null && activity != null) coordinator.detachHost(activity)
        }
    }
    LaunchedEffect(inputBridge.activeTarget) {
        coordinator?.notifyInputFocusChanged()
    }
    LaunchedEffect(model.current?.id, model.playing, playerExpanded, pureLyrics, isCoverFlowUp, canToggleCoverFlow, pageTitle) {
        coordinator?.notifyStateChanged()
    }

    // Open once for a local selection confirmed by both the queue and the controller.
    // Advancing a playlist, restoring a session and remote commands leave browsing intact.
    val canOpenSelection = mainPresentationsEnabled && !playerExpanded && !showSettings &&
        !showConnectDialog && pendingApprovals.isEmpty() && !manageAccounts && accountProvider == null
    LaunchedEffect(model, route, canOpenSelection) {
        if (canOpenSelection) model.localPlaybackSelections.collectLatest { occurrence ->
            val queue = model.queueControls.state
            val ready = withTimeoutOrNull(5_000) {
                val selected = queue.first { it.currentId == occurrence }.slot(occurrence)
                    ?: return@withTimeoutOrNull false
                snapshotFlow { model.current?.id }.first { it == selected.track.id }
                queue.value.currentId == occurrence
            }
            if (ready == true) openPlayer(TvPlayerInitialTab.Lyrics)
        }
    }

    // Media intents, deep links, search, and downloads.
    LaunchedEffect(mediaDestination) {
        if (mediaDestination != null) {
            focus.clearFocus()
            settingsRoot = null
            when (mediaDestination) {
                PLAYER_LINK -> {
                    val ready = withTimeoutOrNull(5_000) {
                        if (model.mediaController() == null) return@withTimeoutOrNull false
                        snapshotFlow { model.current != null }.first { it }
                    }
                    if (ready == true && model.current != null) playerRequested = true
                    else scope.launch { snackbar.showSnackbar("当前没有可播放的歌曲") }
                }
                FAVORITES_LINK -> {
                    playerRequested = false
                    navigation = navigation.replace(PhoneDestination(PhoneTab.Library, PhonePage.Favorites)).copy(tab = PhoneTab.Library)
                }
                SEARCH_LINK -> {
                    playerRequested = false
                    searchEditor.replace("")
                    navigation = navigation.openTvTab(PhoneTab.Explore)
                    requestSearchFocus = true
                }
            }
            consumeDestination()
        }
    }
    LaunchedEffect(pendingSearch) {
        if (pendingSearch != null) {
            playerRequested = false
            settingsRoot = null
            navigation = navigation.openTvTab(PhoneTab.Explore)
            searchEditor.replace(pendingSearch)
            consumeSearch()
        }
    }
    LaunchedEffect(pendingOpenDownloads, pendingOpenDownloadTasks) {
        if (pendingOpenDownloads) {
            playerRequested = false
            settingsRoot = null
            val downloads = PhoneDestination(
                PhoneTab.Library,
                PhonePage.Downloads,
                downloadRoute = DownloadLibraryRoute.Tasks.takeIf { pendingOpenDownloadTasks },
            )
            navigation = navigation.replace(downloads).copy(tab = downloads.tab)
            consumeOpenDownloads()
        }
    }

    val exploreRoot = tab == PhoneTab.Explore && route.depth == 0
    val focusingSearch = exploreRoot && requestSearchFocus
    // The active tab and the first shelf are composed during measurement.
    var browsePlaced by remember(isCoverFlowMounted) { mutableStateOf(false) }
    var coverFlowPlaced by remember(isCoverFlowMounted) { mutableStateOf(false) }
    val hasPendingApprovals = pendingApprovals.isNotEmpty()
    LaunchedEffect(
        browsePlaced, route, playerExpanded, isCoverFlowUp, showSettings,
        showConnectDialog, hasPendingApprovals, mainPresentationsEnabled,
    ) {
        if (browsePlaced && mainPresentationsEnabled && !playerExpanded && !isCoverFlowUp && !showSettings &&
            !showConnectDialog && !hasPendingApprovals && !focusingSearch
        ) {
            withFrameNanos { }
            val target = if (returnToNowPlaying && hasTrack) nowPlayingFocus else topBarFocusRequester
            returnToNowPlaying = false
            runCatching { target.requestFocus() }
        }
    }
    LaunchedEffect(
        coverFlowPlaced, isCoverFlowUp, showSettings, showConnectDialog, hasPendingApprovals, mainPresentationsEnabled,
    ) {
        if (coverFlowPlaced && isCoverFlowUp && mainPresentationsEnabled && !showSettings && !showConnectDialog && !hasPendingApprovals) {
            withFrameNanos { }
            coverFlowFocusRequester.tryTvFocus()
        }
    }
    val searchScope = model.catalogSearch.provider
    val searchOrder = model.musicAccounts.searchProviders
    LaunchedEffect(searchScope, searchOrder) {
        if (searchScope != null && searchScope !in searchOrder) model.catalogSearch.select(null)
    }
    val searchReady = exploreRoot && !searchEditor.composing
    val searchKeywords = rememberSearchKeywords(searchReady, query.trim(), searchOrder, searchScope, model.subscriptionSessionVersion)
    LaunchedEffect(searchReady, query, searchScope, searchOrder, model.subscriptionSessionVersion) {
        if (searchReady) {
            model.catalogSearch.invalidate(query)
            if (query.isNotBlank()) {
                delay(400)
                model.catalogSearch.search(query, null, submitted = false)
            }
        }
    }
    LaunchedEffect(model.cloudLibraryStatus) {
        model.cloudLibraryStatus?.let {
            try { snackbar.showSnackbar(it) } finally { model.dismissCloudLibraryStatus() }
        }
    }
    LaunchedEffect(model.playbackNotice) {
        model.playbackNotice?.let {
            scope.launch { snackbar.showSnackbar(it) }
            model.dismissPlaybackNotice()
        }
    }
    LaunchedEffect(mainPresentationsEnabled) {
        if (mainPresentationsEnabled) model.appUpdates.checkAtStartup()
    }
    val startupUpdate = model.appUpdates.startupUpdate
    LaunchedEffect(startupUpdate) {
        if (startupUpdate != null) {
            if (snackbar.showSnackbar("Coda ${startupUpdate.label} 已发布", actionLabel = "查看",
                    duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed
            ) {
                runCatching { uriHandler.openUri(startupUpdate.url) }.onFailure {
                    snackbar.showSnackbar(browserUnavailable)
                }
            }
            model.appUpdates.dismiss(startupUpdate)
        }
    }
    val remoteNeedsProgress = hasTrack && connectRuntime.onlineDeviceIds.isNotEmpty()
    DisposableEffect(model, playerExpanded, remoteNeedsProgress) {
        model.clock.setDemand(playerExpanded, remoteNeedsProgress && !playerExpanded)
        onDispose { model.clock.setDemand(false, false) }
    }

    val currentOpenSettings by rememberUpdatedState(openSettings)
    val currentOpenRelated by rememberUpdatedState<(CatalogEntry) -> Unit>({ entry ->
        focus.clearFocus()
        playerRequested = false
        navigation = navigation.replace(navigation.current.openRelated(entry))
    })

    val backToTabs = !topBarFocused && !isCoverFlowUp && route.depth == 0 && mainPresentationsEnabled
    // A completed flip commits one pop. Never dispatch Back again from its completion callback.
    val popRoute: () -> Unit = {
        if (navigation.current == route && route.depth > 0) {
            focus.clearFocus()
            navigation = navigation.replace(route.parent())
        }
    }
    val navigateBack: () -> Unit = {
        when {
            expanded -> playerRequested = false
            showSettings -> settingsMotion?.close?.invoke() ?: closeSettings()
            isCoverFlowUp && previousFlowPage != null -> (coverFlowControls.onBack ?: popRoute)()
            route.depth > 0 -> popRoute()
            isCoverFlowUp -> {
                focus.clearFocus()
                tvPrefs?.setCoverFlowEnabled(false)
            }
            tab == PhoneTab.Explore && (query.isNotEmpty() || searchEditor.composing) -> {
                searchEditor.replace("")
                focus.clearFocus()
            }
            backToTabs -> topBarFocusRequester.requestFocus()
            tab != PhoneTab.Home -> navigation = navigation.openTvTab(PhoneTab.Home)
            else -> Unit
        }
    }
    val backEnabled = expanded || showSettings || isCoverFlowUp ||
        backToTabs || route.depth > 0 || tab != PhoneTab.Home ||
        (tab == PhoneTab.Explore && (query.isNotEmpty() || searchEditor.composing))
    BackHandler(enabled = backEnabled, onBack = navigateBack)

    val dark = MaterialTheme.colorScheme.isDarkAppearance()
    val displayedDark = resolvedDisplayedDark(
        systemDark = dark,
        showSettings = showSettings,
        coverFlowVisible = isCoverFlowUp,
        detailDark = (route.collectionStateKey ?: route.pageStateKey.takeIf {
            route.page?.isSongRecommendation == true
        })?.let(detailSchemes::get),
    )
    val sceneColors = if (displayedDark) CodaNight else CodaDay
    val playerGlass = rememberGlassScene(enabled = playerExpanded)
    val reduced = LocalReducedMotion.current
    val playerDepthScale by animateFloatAsState(
        targetValue = if (playerExpanded && !reduced && !tv.lowEndTv) 0.945f else 1f,
        animationSpec = if (reduced) snap() else spring(dampingRatio = 0.86f, stiffness = 360f),
        label = "TV browse player depth scale",
    )

    val horizontalInset = maxOf(
        safe.calculateLeftPadding(layoutDirection), safe.calculateRightPadding(layoutDirection), tv.horizontalOverscan,
    )
    val padTop = maxOf(safe.calculateTopPadding(), tv.verticalOverscan)
    val padBottom = maxOf(safe.calculateBottomPadding(), tv.verticalOverscan)

    val hasExternalModal = showSettings || showConnectDialog || hasPendingApprovals || manageAccounts ||
        accountProvider != null || creatingPlaylistFor != null || deletingPlaylist != null

    CompositionLocalProvider(
        LocalTvInputArbiter provides arbiter,
        LocalTvFocusMotion provides focusMotion,
        LocalInputModeManager provides rememberTvInputMode(),
        LocalTvRemoteInputBridge provides inputBridge,
        LocalWideBrowse provides true,
        LocalCoverFlowPresented provides isCoverFlowUp,
        LocalCoverFlowFocusStore provides coverFlowFocus,
        LocalCodaToasts provides snackbar,
        LocalPlaybackLoading provides rememberLoadingMotion { model.buffering },
        LocalPluginAction provides remember {
            { id: String?, target: SettingsPage ->
                playerRequested = false
                manageAccounts = false
                accountProvider = null
                pluginRequest = id?.let { it to target }
                currentOpenSettings(if (id != null) SettingsPage.Plugins else target)
            }
        },
        LocalTrackDestination provides remember { { entry: CatalogEntry -> currentOpenRelated(entry) } },
    ) {
        MaterialTheme(colorScheme = sceneColors) {
            TvPlaybackExitHandler(
                enabled = mainPresentationsEnabled && !backEnabled && !hasExternalModal,
                model = model,
            )
            // Surface provides LocalContentColor = sceneColors.onSurface so dark mode text/icons are never black-on-black!
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = sceneColors.background,
                contentColor = sceneColors.onSurface,
            ) {
                CompositionLocalProvider(LocalContentColor provides sceneColors.onSurface) {
                    CodaMenuHost(
                        modifier = Modifier
                            .fillMaxSize()
                            .observeTvInput(arbiter)
                            .tvRecoverFocus(mainPresentationsEnabled && !hasExternalModal && !playerExpanded) {
                                if (isCoverFlowUp) coverFlowFocusRequester.tryTvFocus() else topBarFocusRequester.tryTvFocus()
                            }
                            .onPreviewKeyEvent { keyEvent ->
                                handleTvMediaKey(keyEvent, model, allowPlayPause = !isCoverFlowUp)
                            }
                            .onKeyEvent { keyEvent ->
                                if (keyEvent.type != KeyEventType.KeyDown) return@onKeyEvent false
                                val keyCode = keyEvent.key.nativeKeyCode
                                if (keyCode == AndroidKeyEvent.KEYCODE_MENU &&
                                    mainPresentationsEnabled && !showSettings &&
                                    !manageAccounts && accountProvider == null && creatingPlaylistFor == null &&
                                    !showConnectDialog && !isCoverFlowUp && !playerExpanded
                                ) {
                                    return@onKeyEvent topBarFocusRequester.requestFocus()
                                }
                                false
                            },
                        captureContents = false,
                    ) {
                        PlaybackErrorNotice(model, snackbar)
                        val underlyingBlocked = playerExpanded || showSettings || showConnectDialog || pendingApprovals.isNotEmpty()

                        if (!isCoverFlowMounted && !playerExpanded && route.depth == 0) {
                            TvBrowseBackdrop { ambientArtworkUrl }
                        }

                        @Composable
                        fun BrowseBar(flow: Boolean, modifier: Modifier = Modifier) {
                            // The outgoing bar remains composed during the crossfade.
                            val active = flow == isCoverFlowMounted
                            TvTopBar(
                                title = pageTitle,
                                tab = tab,
                                canGoBack = route.depth > 0,
                                coverFlowAvailable = availableFlowPage != null && !RuntimeSafety.mode.simpleGraphics,
                                showingCoverFlow = flow,
                                connectEnabled = connectRuntime.enabled,
                                connectOnlineCount = connectRuntime.onlineDeviceIds.size,
                                topBarFocusRequester = topBarFocusRequester.takeIf { active },
                                onBack = navigateBack,
                                onToggleCoverFlow = { tvPrefs?.toggleCoverFlow() },
                                onTab = chooseTab,
                                playing = model.playing,
                                nowPlayingFocus = nowPlayingFocus.takeIf { active },
                                onNowPlaying = if (hasTrack) ({
                                    returnToNowPlaying = !flow
                                    openPlayer(TvPlayerInitialTab.Lyrics)
                                }) else null,
                                onQueue = if (hasTrack && !model.personalFmPlaying) ({
                                    returnToNowPlaying = !flow
                                    openPlayer(TvPlayerInitialTab.Queue)
                                }) else null,
                                onAccounts = { manageAccounts = true },
                                onOpenConnect = { showConnectDialog = true },
                                onSettings = openSettings,
                                modifier = modifier.onFocusChanged { if (active) topBarFocused = it.hasFocus }
                                    .onPreviewKeyEvent {
                                        !flow && it.type == KeyEventType.KeyDown &&
                                            it.key.nativeKeyCode == AndroidKeyEvent.KEYCODE_DPAD_DOWN && songListFocus.enter()
                                    },
                            )
                        }

                        // Primary browse + Cover Flow stage with smooth depth scale when Fullscreen Player opens.
                        Box(
                            Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    scaleX = playerDepthScale
                                    scaleY = playerDepthScale
                                }
                                .tvFocusBlocked(underlyingBlocked)
                                .glassSource(!playerExpanded && mainPresentationsEnabled),
                        ) {
                            AnimatedContent(
                                // Retain the exiting stage's page until the fade finishes. Substituting
                                // Browse here would mount two SaveableStateProviders with the same key.
                                targetState = coverFlowPage,
                                contentKey = { it != null },
                                modifier = Modifier.fillMaxSize(),
                                transitionSpec = {
                                    if (reduced) (EnterTransition.None togetherWith ExitTransition.None).using(null)
                                    else (fadeIn(tween(240)) + scaleIn(tween(240), initialScale = 0.97f)) togetherWith
                                        (fadeOut(tween(180)) + scaleOut(tween(180), targetScale = 1.02f))
                                },
                                label = "TV CoverFlow vs Browse stage",
                            ) { activeCoverFlowPage ->
                                if (activeCoverFlowPage != null) {
                                    DisposableEffect(coverFlowControls) {
                                        onDispose {
                                            coverFlowControls.onBack = null
                                            coverFlowControls.onShortcut = null
                                        }
                                    }
                                    Box(Modifier.fillMaxSize().tvFocusBlocked(!isCoverFlowMounted)) {
                                        TvCoverFlowStage(
                                            coverFlowFocusRequester, topBarFocusRequester, dark,
                                            active = isCoverFlowUp && !hasExternalModal,
                                            horizontalInset = horizontalInset, topInset = padTop,
                                            navigation = { BrowseBar(flow = true) },
                                        ) {
                                            PhoneCoverFlowHost(
                                                model = model,
                                                destination = route,
                                                page = activeCoverFlowPage,
                                                albumProvider = collections.provider,
                                                previousPage = previousFlowPage,
                                                focusStore = coverFlowFocus,
                                                controls = coverFlowControls,
                                                windowTransition = coverFlowTransition,
                                                darkTheme = dark,
                                                bottomInset = padBottom + 12.dp,
                                                onOpenCollection = openCollection,
                                                onOpenPlayer = { openPlayer(TvPlayerInitialTab.Lyrics) },
                                                onNavigateBack = popRoute,
                                                onSelectShortcut = { shortcut ->
                                                    val next = destinationForLandscapeShortcut(shortcut, navigation)
                                                    navigation = navigation.replace(next).copy(tab = next.tab)
                                                },
                                                pageAfterShortcut = { shortcut ->
                                                    flowPageFor(destinationForLandscapeShortcut(shortcut, navigation))
                                                },
                                                modifier = Modifier.fillMaxSize()
                                                    .onGloballyPositioned { coverFlowPlaced = true }
                                                    .focusRequester(coverFlowFocusRequester).focusGroup(),
                                            )
                                        }
                                    }
                                } else {
                                    Column(
                                        Modifier.fillMaxSize().tvFocusBlocked(isCoverFlowMounted)
                                            .padding(start = horizontalInset, end = horizontalInset, top = padTop, bottom = padBottom),
                                    ) {
                                        BrowseBar(flow = false)
                                        TvBrowseViewport(
                                            Modifier.weight(1f).fillMaxWidth()
                                                .onGloballyPositioned { browsePlaced = true },
                                        ) {
                                            val bottomPadding = 0.dp
                                            val dir = if (layoutDirection == LayoutDirection.Ltr) 1 else -1
                                            routeTransition.AnimatedContent(
                                                modifier = Modifier.fillMaxSize(),
                                                transitionSpec = {
                                                    if (reduced) {
                                                        (EnterTransition.None togetherWith ExitTransition.None).using(null)
                                                    } else if (targetState.depth > initialState.depth) {
                                                        (slideInHorizontally(tween(240, easing = CodaEaseOut)) { (it * 0.08f).toInt() * dir } +
                                                            fadeIn(tween(200))) togetherWith
                                                            fadeOut(tween(140))
                                                    } else if (targetState.depth < initialState.depth) {
                                                        (slideInHorizontally(tween(220, easing = CodaEaseOut)) { -(it * 0.06f).toInt() * dir } +
                                                            fadeIn(tween(190))) togetherWith
                                                            fadeOut(tween(140))
                                                    } else {
                                                        (fadeIn(tween(190)) togetherWith fadeOut(tween(130))).using(null)
                                                    }
                                                },
                                                contentKey = { it.collectionStateKey ?: it.pageStateKey },
                                            ) { destination ->
                                                val entry = destination.collection
                                                val current = destination == route
                                                val semantics = if (current) Modifier else Modifier.inactivePage().tvFocusBlocked(true)
                                                fun openPage(page: PhonePage, provider: MusicProvider?, slot: String? = null) {
                                                    focus.clearFocus()
                                                    navigation = navigation.replace(destination.copy(
                                                        page = page, songSlot = slot, platform = provider, collection = null,
                                                        ancestors = null, artistSection = null, exploreCategory = null,
                                                        searchResults = null, downloadRoute = null,
                                                    ))
                                                }
                                                fun openCategory(category: String, platform: MusicProvider?) {
                                                    focus.clearFocus()
                                                    navigation = navigation.replace(destination.copy(
                                                        page = PhonePage.ExploreCategory,
                                                        exploreCategory = category,
                                                        platform = platform,
                                                        collection = null,
                                                        ancestors = null,
                                                        artistSection = null,
                                                    ))
                                                }

                                                if (entry != null) {
                                                    val section = destination.visibleArtistSection
                                                    val origin = section?.let { entry.title }
                                                        ?: destination.ancestors?.lastOrNull()?.title
                                                        ?: destination.pageTitle
                                                        ?: destination.tab.title
                                                    val stateKey = requireNotNull(destination.collectionStateKey)
                                                    pageStates.SaveableStateProvider(stateKey) {
                                                        CompositionLocalProvider(
                                                            LocalTvSongListFocus provides songListFocus.takeIf { current },
                                                            LocalPhoneTabVisible provides current,
                                                        ) {
                                                            CollectionScreen(
                                                                model = model,
                                                                entry = entry,
                                                                section = section,
                                                                modifier = semantics.fillMaxSize(),
                                                                bottom = bottomPadding,
                                                                wide = true,
                                                                origin = origin,
                                                                back = navigateBack,
                                                                onColorScheme = { detailSchemes[stateKey] = it },
                                                                current = current,
                                                                tabVisible = true,
                                                                onAccount = { openAccount(entry.provider) },
                                                                onDeleted = { navigation = navigation.remove(it) },
                                                                openRelated = { related ->
                                                                    focus.clearFocus()
                                                                    navigation = navigation.replace(destination.openRelated(related))
                                                                },
                                                                openSection = {
                                                                    focus.clearFocus()
                                                                    navigation = navigation.replace(destination.copy(artistSection = ArtistSectionDestination(entry, it)))
                                                                },
                                                                showBack = false,
                                                                replacePlatform = { replacement ->
                                                                    focus.clearFocus()
                                                                    navigation = navigation.replace(destination.replaceCollection(replacement))
                                                                },
                                                            )
                                                        }
                                                    }
                                                } else if (destination.page?.isSongRecommendation == true && destination.platform != null) {
                                                    val stateKey = destination.pageStateKey
                                                    pageStates.SaveableStateProvider(stateKey) {
                                                        RecommendationPage(model, destination, bottomPadding, semantics.fillMaxSize(), navigateBack, openAccount) {
                                                            detailSchemes[stateKey] = it
                                                        }
                                                    }
                                                } else if (destination.depth == 0) {
                                                    CompositionLocalProvider(
                                                        LocalPhoneTabVisible provides current,
                                                        LocalTvSongListFocus provides songListFocus.takeIf { current },
                                                    ) {
                                                        Box(semantics.fillMaxSize().tvBrowsePane(
                                                            current && mainPresentationsEnabled && !underlyingBlocked && !hasExternalModal && !isCoverFlowMounted,
                                                            topBarFocusRequester, topBarFocused,
                                                        )) {
                                                            when (destination.tab) {
                                                                PhoneTab.Home -> TvHomePage(
                                                                    model = model,
                                                                    bottomPadding = bottomPadding,
                                                                    onOpenPage = { p, prov -> openPage(p, prov) },
                                                                    onOpenCategory = ::openCategory,
                                                                    onOpenCollection = openCollection,
                                                                    onOpenSongs = { prov, slot -> openPage(PhonePage.PluginSongs, prov, slot) },
                                                                    onManageAccounts = { manageAccounts = true },
                                                                    onOpenConnect = { showConnectDialog = true },
                                                                    onAmbientArtwork = { ambientArtworkUrl = it },
                                                                )
                                                                PhoneTab.Explore -> TvExplorePage(
                                                                    model = model,
                                                                    searchEditor = searchEditor,
                                                                    searchKeywords = searchKeywords,
                                                                    bottomPadding = bottomPadding,
                                                                    connectOnlineCount = connectRuntime.onlineDeviceIds.size,
                                                                    requestSearchFocus = current && requestSearchFocus,
                                                                    consumeSearchFocus = { requestSearchFocus = false },
                                                                    onSubmit = { kw ->
                                                                        searchEditor.replace(kw)
                                                                        if (kw.isNotBlank()) model.catalogSearch.search(kw, null)
                                                                    },
                                                                    onOpenResults = { res ->
                                                                        focus.clearFocus()
                                                                        navigation = navigation.replace(destination.copy(searchResults = res))
                                                                    },
                                                                    onOpenCollection = openCollection,
                                                                    onOpenCategory = { cat -> openCategory(cat, null) },
                                                                    onOpenCharts = { openPage(PhonePage.Charts, null) },
                                                                    onOpenConnect = { showConnectDialog = true },
                                                                    onManageAccounts = { manageAccounts = true },
                                                                    onAmbientArtwork = { ambientArtworkUrl = it },
                                                                )
                                                                PhoneTab.Library -> TvLibraryPage(
                                                                    model = model,
                                                                    bottomPadding = bottomPadding,
                                                                    coverFlowAvailable = availableFlowPage != null && !RuntimeSafety.mode.simpleGraphics,
                                                                    onOpenPage = { p, prov -> openPage(p, prov) },
                                                                    onOpenCollection = openCollection,
                                                                    onOpenCoverFlow = { tvPrefs?.setCoverFlowEnabled(true) },
                                                                    onCreatePlaylist = { creatingPlaylistFor = it },
                                                                    onDeletePlaylist = { deletingPlaylist = it },
                                                                    onAmbientArtwork = { ambientArtworkUrl = it },
                                                                )
                                                            }
                                                        }
                                                    }
                                                } else {
                                                    CompositionLocalProvider(
                                                        LocalTvSongListFocus provides songListFocus.takeIf { current },
                                                        LocalPhoneTabVisible provides current,
                                                    ) {
                                                        PhonePages(
                                                            model = model,
                                                            pageStates = pageStates,
                                                            destination = destination,
                                                            searchEditor = searchEditor,
                                                            bottom = bottomPadding,
                                                            wide = true,
                                                            collections = collections,
                                                            searchKeywords = searchKeywords,
                                                            onSongs = { prov, slot -> openPage(PhonePage.PluginSongs, prov, slot) },
                                                            onPage = { p, prov -> openPage(p, prov) },
                                                            onExploreCategory = ::openCategory,
                                                            onCollection = openCollection,
                                                            onBack = navigateBack,
                                                            onDownloads = {
                                                                focus.clearFocus()
                                                                navigation = navigation.replace(destination.copy(downloadRoute = it))
                                                            },
                                                            onSearchResults = { res ->
                                                                focus.clearFocus()
                                                                navigation = navigation.replace(destination.copy(searchResults = res))
                                                            },
                                                            onSubmit = { kw ->
                                                                focus.clearFocus()
                                                                searchEditor.replace(kw)
                                                                if (kw.isNotBlank()) model.catalogSearch.search(kw, null)
                                                            },
                                                            onAccount = openAccount,
                                                            onManageAccounts = { manageAccounts = true },
                                                            onSettings = openSettings,
                                                            searchFocus = null,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Fullscreen TV player layer with smooth spring scale + fade entrance/exit.
                        androidx.compose.animation.AnimatedVisibility(
                            visible = playerExpanded,
                            enter = if (reduced) fadeIn(snap()) else fadeIn(tween(240)) + scaleIn(tween(280, easing = CodaEaseOut), initialScale = 0.94f),
                            exit = if (reduced) fadeOut(snap()) else fadeOut(tween(190)) + scaleOut(tween(220, easing = CodaEaseInOut), targetScale = 0.95f),
                        ) {
                            CompositionLocalProvider(LocalGlassScene provides playerGlass) {
                                TvNowPlayingScreen(
                                    model = model,
                                    selectedTab = playerTab,
                                    onTabChange = { playerTab = it },
                                    pureLyrics = pureLyrics,
                                    onPureLyricsChange = { pureLyrics = it },
                                    playerFocusRequester = playerFocusRequester,
                                    onClose = { playerRequested = false },
                                    onOpenCollection = { entry ->
                                        playerRequested = false
                                        openCollection(entry)
                                    },
                                    controlsBlocked = showSettings ||
                                        showConnectDialog || pendingApprovals.isNotEmpty(),
                                )
                            }
                        }

                        // Two-pane TV settings overlay with Coda PanelMotion spring animation + safe insets.
                        if (showSettings && mainPresentationsEnabled && settingsMotion != null) {
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .graphicsLayer {
                                        val p = settingsMotion.progress.value
                                        alpha = p
                                        scaleX = 0.96f + 0.04f * p
                                        scaleY = scaleX
                                    }
                                    .background(MaterialTheme.colorScheme.background)
                                    .padding(start = horizontalInset, end = horizontalInset, top = padTop, bottom = padBottom),
                            ) {
                                TvWindowFocus {
                                    AppSettings(
                                        model = model,
                                        wide = true,
                                        navigation = settingsPage,
                                        root = entryPage,
                                        pageStates = requireNotNull(settingsStates),
                                        plugins = requireNotNull(pluginWorkspace),
                                        openDownloads = openSettingsDownloads,
                                        dismiss = settingsMotion.close,
                                        bottom = 16.dp,
                                        backEnabled = !showConnectDialog && pendingApprovals.isEmpty(),
                                    )
                                }
                            }
                        }

                        // Toast & handoff overlay.
                        if (mainPresentationsEnabled) {
                            Column(
                                Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(
                                        start = horizontalInset,
                                        end = horizontalInset,
                                        bottom = 24.dp + padBottom,
                                    ),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (!playerExpanded && !showSettings) {
                                    PlaybackHandoffOverlay(
                                        model = model,
                                        eligible = true,
                                        menuVisible = { showConnectDialog || pendingApprovals.isNotEmpty() },
                                        snackbar = snackbar,
                                    )
                                }
                                GlassToastHost(snackbar)
                            }
                        }

                        // Persistent TV Connect pairing & paired-devices modal.
                        if (showConnectDialog && coordinator != null) {
                            TvConnectPairingDialog(
                                coordinator = coordinator,
                                onDismiss = { showConnectDialog = false },
                            )
                        }

                        // Mandatory TV-side confirmation modal for incoming sensitive changes.
                        pendingApprovals.firstOrNull()?.let { approval ->
                            TvConnectApprovalDialog(
                                approval = approval,
                                onApprove = { coordinator?.approveRequest(approval.id) },
                                onReject = { coordinator?.rejectRequest(approval.id) },
                            )
                        }

                        if (manageAccounts) {
                            MusicAccountSwitcher(
                                model = model,
                                onSettings = {
                                    manageAccounts = false
                                    openSettings(it)
                                },
                            ) { manageAccounts = false }
                        }
                        coordinator?.remoteQr?.collectAsState()?.value?.let { progress ->
                            val close = { coordinator.dismissRemoteQr() }
                            LiquidGlassAlertDialog(
                                onDismissRequest = close,
                                title = "扫码登录",
                                message = progress.message.ifBlank { "请使用对应平台的手机应用扫码" },
                                actions = listOf(LiquidDialogAction("取消", LiquidDialogActionRole.Cancel, onClick = close)),
                            ) {
                                val image = rememberLoginQr(progress.url, progress.image)
                                LoginQrFrame(image?.getOrNull(), progress.phase, "登录二维码", 208.dp)
                            }
                        }
                        accountProvider?.let { provider ->
                            AccountDialog(
                                model = model,
                                provider = provider,
                                openCollection = {
                                    accountProvider = null
                                    openCollection(it)
                                },
                                onSignOut = { resetNavigation(provider) },
                                onSettings = {
                                    accountProvider = null
                                    openSettings(it)
                                },
                                dismiss = { accountProvider = null },
                            )
                        }
                        creatingPlaylistFor?.let { provider ->
                            CreateCloudPlaylistDialog(model, provider) { creatingPlaylistFor = null }
                        }
                        deletingPlaylist?.takeIf(model::canEditPlaylist)?.let { entry ->
                            DeleteCloudPlaylistDialog(
                                model = model,
                                entry = entry,
                                onDeleted = { deleted -> navigation = navigation.remove(deleted) },
                                dismiss = { deletingPlaylist = null },
                            )
                        }

                        if (!hasExternalModal) TvGlidingFocusOverlay(state = focusMotion)
                    }
                }
            }
        }
    }
}
