package org.feoearth.coda

import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.snapshotFlow
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

internal val LocalPhoneTabVisible = compositionLocalOf { true }
internal val LocalPlayerCoversHome = compositionLocalOf { false }

@Composable
fun CodaScreen(
    model: CodaModel,
    pendingSearch: String?,
    consumeSearch: () -> Unit,
    mediaDestination: String? = null,
    consumeDestination: () -> Unit = {},
    pendingOpenDownloads: Boolean = false,
    pendingOpenDownloadTasks: Boolean = false,
    consumeOpenDownloads: () -> Unit = {},
) {
    var navigation by rememberSaveable { mutableStateOf(PhoneNavigation()) }
    val route = navigation.current
    val tab = route.tab
    val page = route.page
    var query by rememberSaveable { mutableStateOf("") }
    var focusSidebarSearch by remember { mutableStateOf(false) }
    // The dock has permanent geometry. Only a current MediaItem can own a presentation.
    // A saved expansion must not follow a cleared queue into an unrelated future song.
    val hasTrack by remember(model) { derivedStateOf { model.current != null } }
    var playerRequested by rememberSaveable { mutableStateOf(false) }
    val expanded = hasTrack && playerRequested
    var settingsRoot by rememberSaveable { mutableStateOf<SettingsPage?>(null) }
    val showSettings = settingsRoot != null
    val entryPage = settingsRoot ?: SettingsPage.Overview
    // Keep one settings stack across sheet / detail-column changes on foldables.
    val settingsPage = rememberSaveable(settingsRoot) { mutableStateOf(entryPage) }
    val settingsStates = if (showSettings) rememberSaveableStateHolder() else null
    val pluginWorkspace = if (showSettings) rememberPluginWorkspace(model, settingsPage) else null
    var accountProvider by rememberSaveable { mutableStateOf<MusicProvider?>(null) }
    var manageAccounts by rememberSaveable { mutableStateOf(false) }
    var retainedPlatforms by remember { mutableStateOf(model.musicAccounts.browsingProviders.toSet()) }
    LaunchedEffect(model.musicAccounts.browsingProviders) {
        val enabled = model.musicAccounts.browsingProviders.toSet()
        val removed = retainedPlatforms - enabled
        retainedPlatforms = enabled
        if (removed.isNotEmpty()) {
            navigation = removed.fold(navigation) { current, provider -> current.withoutPlatform(provider) }
        }
    }
    val focus = LocalFocusManager.current
    val snackbar = remember { SnackbarHostState() }
    val toastScope = rememberCoroutineScope()
    val pageStates = rememberSaveableStateHolder()
    val detailSchemes = remember { mutableStateMapOf<String, Boolean>() }
    var savedCollectionKeys by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    val collectionKeys = remember(navigation.destinations) { navigation.destinations.values.flatMap { it.collectionStateKeys } }
    LaunchedEffect(collectionKeys) {
        (savedCollectionKeys - collectionKeys.toSet()).forEach {
            pageStates.removeState(it)
            detailSchemes.remove(it)
        }
        savedCollectionKeys = ArrayList(collectionKeys)
    }
    val mainPresentationsEnabled = model.onboarding.nextStep == null
    ShakeToRotate(mainPresentationsEnabled)
    val playerScope = rememberCoroutineScope()
    val playerMotion = remember(playerScope) { PlayerSharedMotion(playerScope, expanded && mainPresentationsEnabled) }
    if (!hasTrack && (playerRequested || playerMotion.showPlayer)) SideEffect {
        playerRequested = false
        playerMotion.request(false, reduceMotion = true)
    }
    val reducedPlayerMotion = LocalReducedMotion.current
    val view = LocalView.current
    val activity = androidx.activity.compose.LocalActivity.current
    val dark = MaterialTheme.colorScheme.isDarkAppearance()
    val immersive = expanded || route.collection != null
    DisposableEffect(view, expanded, model.stayAwake) {
        view.keepScreenOn = expanded && model.stayAwake
        onDispose { view.keepScreenOn = false }
    }
    LaunchedEffect(mediaDestination) {
        if (mediaDestination != null) {
            focus.clearFocus()
            settingsRoot = null
            focusSidebarSearch = false
            when (mediaDestination) {
                PLAYER_LINK -> {
                    val ready = withTimeoutOrNull(5_000) {
                        if (model.mediaController() == null) return@withTimeoutOrNull false
                        snapshotFlow { model.current != null }.first { it }
                    }
                    if (ready == true && model.current != null) playerRequested = true
                    else toastScope.launch { snackbar.showSnackbar("当前没有可播放的歌曲") }
                }
                FAVORITES_LINK -> {
                    playerRequested = false
                    val target = PhoneDestination(PhoneTab.Library, PhonePage.Favorites)
                    navigation = navigation.replace(target).copy(tab = target.tab)
                }
                SEARCH_LINK -> {
                    playerRequested = false
                    query = ""
                    navigation = navigation.replace(PhoneDestination(PhoneTab.Explore)).copy(tab = PhoneTab.Explore)
                    focusSidebarSearch = true
                }
            }
            consumeDestination()
        }
    }
    LaunchedEffect(pendingSearch) {
        if (pendingSearch != null) {
            playerRequested = false
            settingsRoot = null
            focusSidebarSearch = false
            navigation = navigation.replace(PhoneDestination(PhoneTab.Explore)).copy(tab = PhoneTab.Explore)
            query = pendingSearch
            consumeSearch()
        }
    }
    LaunchedEffect(pendingOpenDownloads, pendingOpenDownloadTasks) {
        if (pendingOpenDownloads) {
            playerRequested = false
            settingsRoot = null
            focusSidebarSearch = false
            focus.clearFocus()
            val downloads = PhoneDestination(PhoneTab.Library, PhonePage.Downloads,
                downloadRoute = DownloadLibraryRoute.Tasks.takeIf { pendingOpenDownloadTasks })
            navigation = navigation.replace(downloads).copy(tab = downloads.tab)
            consumeOpenDownloads()
        }
    }
    val exploreRoot = tab == PhoneTab.Explore && route.depth == 0
    val searchScope = model.catalogSearch.provider
    val searchOrder = model.musicAccounts.searchProviders
    LaunchedEffect(searchScope, searchOrder) {
        if (searchScope != null && searchScope !in searchOrder) model.catalogSearch.select(null)
    }
    val searchKeywords = rememberSearchKeywords(exploreRoot, query.trim(), searchOrder, searchScope,
        model.subscriptionSessionVersion)
    LaunchedEffect(exploreRoot, query, searchScope, searchOrder, model.subscriptionSessionVersion) {
        if (exploreRoot) {
            model.catalogSearch.invalidate(query)
            if (query.isNotBlank()) {
                delay(400)
                model.catalogSearch.search(query, null, submitted = false)
            }
        }
    }
    LaunchedEffect(model.cloudLibraryStatus) { model.cloudLibraryStatus?.let { snackbar.showSnackbar(it) } }
    LaunchedEffect(model.playbackNotice) {
        model.playbackNotice?.let {
            toastScope.launch { snackbar.showSnackbar(it) }
            model.dismissPlaybackNotice()
        }
    }
    LaunchedEffect(mainPresentationsEnabled) {
        if (mainPresentationsEnabled) model.checkForUpdatesAtStartup()
    }
    val uriHandler = LocalUriHandler.current
    val startupUpdate = model.startupUpdate
    LaunchedEffect(startupUpdate) {
        if (startupUpdate != null) {
            if (snackbar.showSnackbar("Coda ${startupUpdate.tag} 已发布", actionLabel = "查看",
                    duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed) {
                try {
                    uriHandler.openUri(startupUpdate.url)
                } catch (_: IllegalArgumentException) {
                    snackbar.showSnackbar("无法打开链接")
                }
            }
            model.dismissStartupUpdate(startupUpdate)
        }
    }

    val coverFlowFocus = rememberSaveable(saver = CoverFlowFocusStore.Saver) { CoverFlowFocusStore() }
    val coverFlowControls = remember { PhoneCoverFlowControls() }
    val back = {
        when {
            expanded -> playerRequested = false
            playerMotion.moving -> playerMotion.request(false, reducedPlayerMotion)
            showSettings -> settingsRoot = null
            route.isSidebarRoot -> {
                focus.clearFocus()
                focusSidebarSearch = false
                navigation = navigation.openSidebar(PhoneDestination(PhoneTab.Home), sidebarTabKey(PhoneTab.Home))
            }
            route.depth > 0 -> {
                focus.clearFocus()
                navigation = navigation.replace(route.parent())
            }
            tab == PhoneTab.Explore && query.isNotEmpty() -> { query = ""; focus.clearFocus() }
            else -> navigation = navigation.select(PhoneTab.Home)
        }
    }
    BackHandler(immersive || playerMotion.moving || showSettings || route.depth > 0 || tab != PhoneTab.Home) {
        val coverFlowBack = coverFlowControls.onBack
        if (!expanded && !playerMotion.moving && !showSettings && route.depth > 0 && coverFlowBack != null) {
            coverFlowBack()
        } else {
            back()
        }
    }
    val openAccount: (MusicProvider) -> Unit = { accountProvider = it }
    val resetNavigation: (MusicProvider) -> Unit = { navigation = navigation.withoutPlatform(it) }
    val openCollection: (CatalogEntry) -> Unit = { entry ->
        focus.clearFocus()
        navigation = navigation.replace(navigation.current.copy(collection = entry, ancestors = null, artistSection = null))
    }
    val dockInsets = WindowInsets.navigationBars.union(WindowInsets.displayCutout)
        .only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)
    val selectTab: (PhoneTab) -> Unit = {
        focus.clearFocus()
        settingsRoot = null
        focusSidebarSearch = false
        navigation = navigation.select(it)
    }
    val dragToTab: (PhoneTab) -> Unit = {
        val next = navigation.select(it, popToRootOnReselect = false)
        if (navigation != next) {
            focus.clearFocus()
            settingsRoot = null
            focusSidebarSearch = false
            navigation = next
        }
    }
    val openSettings: (SettingsPage) -> Unit = { destination ->
        focus.clearFocus()
        focusSidebarSearch = false
        if (settingsRoot == destination) settingsPage.value = destination
        settingsRoot = destination
    }
    var pluginRequest by remember { mutableStateOf<Pair<String, SettingsPage>?>(null) }
    LaunchedEffect(pluginWorkspace, pluginRequest) {
        if (pluginWorkspace != null) pluginRequest?.let { (id, target) ->
            pluginWorkspace.open(id, target)
            pluginRequest = null
        }
    }
    val closeSettings = { settingsRoot = null }
    val openSettingsDownloads = {
        closeSettings()
        focus.clearFocus()
        val downloads = PhoneDestination(PhoneTab.Library, PhonePage.Downloads)
        navigation = navigation.replace(downloads).copy(tab = downloads.tab)
    }
    val glass = LocalGlassController.current
    LaunchedEffect(route, expanded, showSettings, mainPresentationsEnabled) { glass?.pauseAssessment() }
    CompositionLocalProvider(
        LocalPluginAction provides remember {
            { id: String?, target: SettingsPage ->
                playerRequested = false
                manageAccounts = false
                accountProvider = null
                pluginRequest = id?.let { it to target }
                openSettings(if (id != null) SettingsPage.Plugins else target)
            }
        },
        LocalTrackDestination provides { entry ->
            focus.clearFocus()
            playerRequested = false
            navigation = navigation.replace(navigation.current.openRelated(entry))
        },
        LocalCodaToasts provides snackbar,
        LocalCoverFlowFocusStore provides coverFlowFocus,
    ) {
        CodaMenuHost(Modifier.fillMaxSize(), captureContents = false) {
            PlaybackErrorNotice(model, snackbar)
            val layoutDirection = LocalLayoutDirection.current
            val safeInsets = dockInsets.asPaddingValues()
            val safeWidth = maxWidth - safeInsets.calculateLeftPadding(layoutDirection) - safeInsets.calculateRightPadding(layoutDirection)
            val window = LocalWindowInfo.current.containerSize
            val playerDensity = LocalDensity.current
            val windowHeight = with(playerDensity) { window.height.toDp() }.takeIf { it > 0.dp } ?: maxHeight
            val tablet = TabletBrowseLayout.forWindow(safeWidth, windowHeight)
            val sidebar = tablet != null
            val isPhoneLandscape = tablet == null && maxWidth > windowHeight
            val coverFlowScope = rememberCoroutineScope()
            val coverFlowTransition = remember(coverFlowScope) { CoverFlowWindowTransition(coverFlowScope) }
            val allowCoverFlow = isPhoneLandscape && !RuntimeSafety.mode.simpleGraphics
            val coverFlowPage = if (allowCoverFlow && !showSettings && mainPresentationsEnabled) coverFlowPageFor(route) else null
            val coverFlowTracks = if (coverFlowPage != null && route.collection != null) remember(coverFlowPage) {
                mutableStateOf<List<Track>?>(null, referentialEqualityPolicy())
            } else null
            val isCoverFlowUp = coverFlowPage != null && !expanded
            val coverFlowVisible = (coverFlowPage != null || coverFlowTransition.isExiting) && !expanded
            val displayedDark = resolvedDisplayedDark(
                systemDark = dark,
                showSettings = showSettings,
                coverFlowVisible = coverFlowVisible,
                detailDark = (route.collectionStateKey ?: route.pageStateKey.takeIf {
                    !sidebar && route.page?.isSongRecommendation == true
                })?.let(detailSchemes::get),
            )
            val dockColors = if (displayedDark) CodaNight else CodaDay
            LaunchedEffect(isPhoneLandscape, expanded, showSettings) {
                if (!isPhoneLandscape || expanded || showSettings) {
                    coverFlowTransition.cancel()
                }
            }
            SideEffect {
                if (!isCoverFlowUp) {
                    coverFlowControls.onBack = null
                    coverFlowControls.onShortcut = null
                }
            }
            LaunchedEffect(activity, view, displayedDark, expanded, isCoverFlowUp) {
                activity?.window?.let { window ->
                    val bars = androidx.core.view.WindowCompat.getInsetsController(window, view)
                    bars.isAppearanceLightStatusBars = !displayedDark && !expanded
                    bars.isAppearanceLightNavigationBars = !displayedDark && !expanded
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        window.isNavigationBarContrastEnforced = false
                    } else {
                        @Suppress("DEPRECATION")
                        window.navigationBarColor = android.graphics.Color.TRANSPARENT
                    }
                    bars.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    if (isCoverFlowUp) {
                        bars.hide(androidx.core.view.WindowInsetsCompat.Type.statusBars())
                    } else {
                        bars.show(androidx.core.view.WindowInsetsCompat.Type.statusBars())
                    }
                }
            }
            val applyLandscapeShortcut: (LandscapeShortcut) -> Unit = { shortcut ->
                focus.clearFocus()
                settingsRoot = null
                focusSidebarSearch = false
                if (shortcut == LandscapeShortcut.Cloud && !model.musicAccounts.hasCloud) {
                    val target = model.musicAccounts.directory.order.firstOrNull {
                        MusicPlatformCapabilities.supports(it, PlatformCapability.Cloud)
                    }
                    if (target != null) openAccount(target) else openSettings(SettingsPage.Plugins)
                } else {
                    val currentShortcut = landscapeShortcutFor(route)
                    val nextDest = destinationForLandscapeShortcut(shortcut, navigation, model.musicAccounts.hasRecents)
                    val enteringCoverFlow = allowCoverFlow && coverFlowPage == null && coverFlowPageFor(nextDest) != null
                    if (enteringCoverFlow) {
                        val fromIdx = currentShortcut?.let { LandscapeShortcut.ordered.indexOf(it) } ?: 0
                        val toIdx = LandscapeShortcut.ordered.indexOf(shortcut)
                        coverFlowTransition.beginEnter(
                            forward = toIdx >= fromIdx,
                            reduceMotion = reducedPlayerMotion,
                        )
                    }
                    navigation = navigation.replace(nextDest).copy(tab = nextDest.tab)
                }
            }
            val playerInsets = WindowInsets.codaSystemArea.asPaddingValues()
            val playerWidth = (maxWidth - playerInsets.calculateLeftPadding(layoutDirection) -
                playerInsets.calculateRightPadding(layoutDirection)).coerceAtLeast(0.dp)
            val playerHeight = (windowHeight - playerInsets.calculateTopPadding() - playerInsets.calculateBottomPadding()).coerceAtLeast(0.dp)
            val configuration = LocalConfiguration.current
            val playerLayout = NowPlayingLayout.forWindow(playerWidth, playerHeight, configuration.smallestScreenWidthDp >= 600)
            val pc = remember(activity) { activity?.packageManager?.hasSystemFeature(PackageManager.FEATURE_PC) == true }
            val desktopWindow = pc || (configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_DESK ||
                (activity?.isInMultiWindowMode == true && playerWidth >= 960.dp && playerWidth > playerHeight)
            val style = PlayerMotionStyle.forWindow(playerLayout, playerWidth, playerHeight, desktopWindow)
            SideEffect { playerMotion.style = style }
            val inlineSettings = sidebar && showSettings && mainPresentationsEnabled
            val openPlayer = { if (model.current != null) playerRequested = true }
            val playerExpanded = expanded && mainPresentationsEnabled
            val browseGlass = LocalGlassScene.current
            val playerGlass = rememberGlassScene(enabled = playerExpanded || playerMotion.moving)
            val chromeAvailable = mainPresentationsEnabled && (!showSettings || sidebar)
            val showOnboarding = !mainPresentationsEnabled
            if (hasTrack) LaunchedEffect(playerExpanded, reducedPlayerMotion) {
                playerMotion.request(playerExpanded, reducedPlayerMotion)
            }
            val fullProgress = playerExpanded || playerMotion.moving
            val dockProgress = tablet?.showsDockProgress == true && chromeAvailable
            DisposableEffect(model, fullProgress, dockProgress) {
                model.clock.setDemand(fullProgress, dockProgress)
                onDispose { model.clock.setDemand(false, false) }
            }
            val chromeCanSample = showOnboarding || chromeAvailable
            val menuVisible = rememberOverlayVisibility()
            val overlayCanSample = remember(menuVisible, snackbar) {
                { menuVisible() || snackbar.currentSnackbarData != null }
            }
            val captureChrome = remember(playerMotion, playerExpanded, chromeCanSample, overlayCanSample) {
                { chromeCanSample && (!playerExpanded || playerMotion.moving || !playerMotion.settledOpen || overlayCanSample()) }
            }
            val suppressUnderlyingSlide = shouldSuppressUnderlyingPageTransition(
                sidebar = sidebar,
                reducedMotion = reducedPlayerMotion,
                coverFlowOwnsTransition = coverFlowPage != null || coverFlowTransition.isActive,
            )
            Box(Modifier.fillMaxSize()) {
                val shared = remember(playerMotion, sidebar, chromeAvailable, style, window, playerDensity) {
                    PlayerSharedLayout(playerMotion, sidebar, chromeAvailable, style, window)
                }
                CompositionLocalProvider(
                    LocalGlassSampling provides { !playerExpanded || playerMotion.moving },
                    LocalGlassMetricsVisible provides (chromeAvailable && !playerExpanded && !playerMotion.moving),
                ) {
                    Scaffold(
                        modifier = Modifier.drawWithContent {
                            if (!playerMotion.settledOpen || playerMotion.moving || overlayCanSample()) drawContent()
                        }.then(if (expanded) Modifier.clearAndSetSemantics {} else Modifier),
                        containerColor = dockColors.background,
                        contentWindowInsets = WindowInsets(0, 0, 0, 0),
                        bottomBar = {
                            MaterialTheme(colorScheme = dockColors) {
                                when {
                                    tablet != null -> TabletPlayerDock(model, dockInsets, tablet, openPlayer, shared)
                                    isPhoneLandscape -> LandscapeChromeBar(
                                        model = model,
                                        insets = dockInsets,
                                        current = landscapeShortcutFor(route),
                                        compact = safeWidth < 660.dp,
                                        shared = shared,
                                        openPlayer = openPlayer,
                                        onSelect = { shortcut ->
                                            val handled = coverFlowControls.onShortcut
                                            if (isCoverFlowUp && handled != null) handled(shortcut)
                                            else applyLandscapeShortcut(shortcut)
                                        },
                                    )
                                    else -> PhoneDock(model, dockInsets, tab, onTab = selectTab, onDragTab = dragToTab,
                                        openPlayer = openPlayer, shared = shared)
                                }
                            }
                        },
                    ) { padding ->
                        val direction = if (layoutDirection == LayoutDirection.Ltr) 1 else -1
                        // The dock's measured height includes the system inset. Reserve it once in the content area.
                        val bottom = (padding.calculateBottomPadding() - safeInsets.calculateBottomPadding())
                            .coerceAtLeast(0.dp)
                        val coverFlowBottomInset = LandscapeChromeMetrics.clearance + safeInsets.calculateBottomPadding()
                        Box(Modifier.fillMaxSize().graphicsLayer {
                            val progress = if (!reducedPlayerMotion && style.artworkMoves) playerMotion.frame.open else 0f
                            scaleX = 1f - .055f * progress
                            scaleY = scaleX
                            translationY = 9.dp.toPx() * progress
                        }) {
                            Box(Modifier.fillMaxSize().glassSource(showOnboarding || chromeAvailable, sampling = captureChrome).background(dockColors.background)) {
                            Row(Modifier.fillMaxSize().windowInsetsPadding(dockInsets)) {
                                if (tablet != null) Spacer(Modifier.width(tablet.detailStart))
                                val settings: (@Composable () -> Unit)? = if (inlineSettings) {
                                    {
                                        AppSettings(model, wide = true, navigation = settingsPage, root = entryPage, pageStates = requireNotNull(settingsStates), plugins = requireNotNull(pluginWorkspace),
                                            openDownloads = openSettingsDownloads, dismiss = closeSettings, bottom = bottom, backEnabled = !expanded)
                                    }
                                } else null
                                CompositionLocalProvider(LocalPlayerCoversHome provides playerExpanded) {
                                RetainedPhoneTabs(tab, Modifier.weight(1f).fillMaxHeight(), settings, slide = !suppressUnderlyingSlide) { mountedTab, tabVisible ->
                                    val destination = navigation.destination(mountedTab)
                                    val selected = mountedTab == tab && !inlineSettings
                                    val routeTransition = updateTransition(destination, label = "Page navigation")
                                    if (selected) {
                                        val outgoing = routeTransition.currentState
                                        val keepCollections = remember(navigation.destinations, outgoing) {
                                            navigation.destinations.values.flatMap { it.collections }.toSet() + outgoing.collections
                                        }
                                        LaunchedEffect(keepCollections) { model.retainCollections(keepCollections) }
                                    }
                                    routeTransition.AnimatedContent(Modifier.fillMaxSize(), transitionSpec = {
                                        if (!selected || suppressUnderlyingSlide || reducedPlayerMotion) {
                                            EnterTransition.None togetherWith ExitTransition.None
                                        } else if (targetState.depth > initialState.depth) {
                                            slideInHorizontally(tween(285)) { it * direction } togetherWith
                                                slideOutHorizontally(tween(285)) { -it * direction / 4 }
                                        } else {
                                            (slideInHorizontally(tween(265)) { -it * direction / 4 } togetherWith
                                                slideOutHorizontally(tween(265)) { it * direction }).apply { targetContentZIndex = -1f }
                                        }
                                    }, contentKey = { it.collectionStateKey ?: it.pageStateKey }) { destination ->
                                        val entry = destination.collection
                                        val current = selected && destination == route && !coverFlowVisible
                                        val semanticVisibility = if (current) Modifier else Modifier.clearAndSetSemantics {}
                                        if (entry != null) {
                                            val section = destination.visibleArtistSection
                                            val origin = when {
                                                section != null -> entry.title
                                                destination.artistSection != null && destination.ancestors?.lastOrNull()
                                                    ?.matches(destination.artistSection.artist) == true -> destination.artistSection.section.title
                                                else -> destination.ancestors?.lastOrNull()?.title ?: destination.pageTitle ?: destination.tab.title
                                            }
                                            val stateKey = requireNotNull(destination.collectionStateKey)
                                            pageStates.SaveableStateProvider(stateKey) {
                                                CollectionScreen(model, entry, section, semanticVisibility.fillMaxSize(), bottom, sidebar, origin, back,
                                                    onColorScheme = { detailSchemes[stateKey] = it }, current = current, tabVisible = tabVisible,
                                                    coverFlowTracks = coverFlowTracks.takeIf { destination == route },
                                                    onAccount = { openAccount(entry.provider) }, onDeleted = { navigation = navigation.remove(it) },
                                                    openRelated = { related ->
                                                        focus.clearFocus()
                                                        navigation = navigation.replace(destination.openRelated(related))
                                                    }, openSection = {
                                                        focus.clearFocus()
                                                        navigation = navigation.replace(destination.copy(artistSection = ArtistSectionDestination(entry, it)))
                                                    }, showBack = !sidebar || !destination.isSidebarRoot, replacePlatform = { replacement ->
                                                        focus.clearFocus()
                                                        navigation = navigation.replace(destination.replaceCollection(replacement))
                                                    })
                                            }
                                        } else if (!sidebar && destination.page?.isSongRecommendation == true && destination.platform != null) {
                                            val stateKey = destination.pageStateKey
                                            pageStates.SaveableStateProvider(stateKey) {
                                                RecommendationPage(model, destination, bottom, semanticVisibility.fillMaxSize(), back,
                                                    openAccount) { detailSchemes[stateKey] = it }
                                            }
                                        } else GlassPage(semanticVisibility.fillMaxSize(), MaterialTheme.colorScheme.background, tabVisible) {
                                            val body = Modifier.fillMaxSize().windowInsetsPadding(
                                                WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top)
                                            )
                                            Box(body, contentAlignment = Alignment.TopCenter) {
                                                fun openPage(page: PhonePage, provider: MusicProvider?, slot: String? = null) {
                                                    focus.clearFocus()
                                                    val next = destination.copy(
                                                        page = page, songSlot = slot, platform = provider, collection = null,
                                                        ancestors = null, artistSection = null, exploreCategory = null,
                                                        searchResults = null, downloadRoute = null,
                                                    )
                                                    if (allowCoverFlow && coverFlowPage == null && coverFlowPageFor(next) != null) {
                                                        coverFlowTransition.beginEnter(forward = true, reduceMotion = reducedPlayerMotion)
                                                    }
                                                    navigation = navigation.replace(next)
                                                }
                                                PhonePages(model, pageStates, destination, query, bottom, sidebar, searchKeywords,
                                                    onSongs = { provider, slot -> openPage(PhonePage.PluginSongs, provider, slot) },
                                                    onPage = { page, provider -> openPage(page, provider) },
                                                    onExploreCategory = { category, platform ->
                                                        focus.clearFocus()
                                                        navigation = navigation.replace(destination.copy(
                                                            page = PhonePage.ExploreCategory,
                                                            exploreCategory = category,
                                                            platform = platform,
                                                            collection = null,
                                                            ancestors = null,
                                                            artistSection = null,
                                                        ))
                                                    }, onCollection = { entry ->
                                                        if (allowCoverFlow && coverFlowPage == null && coverFlowPageFor(route.copy(collection = entry)) != null) {
                                                            coverFlowTransition.beginEnter(forward = true, reduceMotion = reducedPlayerMotion)
                                                        }
                                                        openCollection(entry)
                                                    }, onBack = back, onDownloads = {
                                                        focus.clearFocus()
                                                        navigation = navigation.replace(destination.copy(downloadRoute = it))
                                                    },
                                                    onQuery = { query = it }, onSearchResults = { results ->
                                                        focus.clearFocus()
                                                        navigation = navigation.replace(destination.copy(searchResults = results))
                                                    }, onSubmit = { keyword ->
                                                        focus.clearFocus()
                                                        query = keyword
                                                        if (keyword.isNotBlank()) {
                                                            model.catalogSearch.search(keyword, null)
                                                        }
                                                    }, onAccount = openAccount, onManageAccounts = { manageAccounts = true },
                                                    onSettings = openSettings,
                                                    searchFocus = if (current && focusSidebarSearch) ({ focusSidebarSearch = false }) else null)
                                            }
                                        }
                                    }
                                }
                                }
                            }
                            if (coverFlowPage != null) {
                                val previousPage = if (route.depth > 0) coverFlowPageFor(route.parent()) else null
                                PhoneCoverFlowHost(
                                    model = model,
                                    destination = route,
                                    page = coverFlowPage,
                                    collectionTracks = coverFlowTracks?.value,
                                    previousPage = previousPage,
                                    focusStore = coverFlowFocus,
                                    controls = coverFlowControls,
                                    windowTransition = coverFlowTransition,
                                    darkTheme = dark,
                                    bottomInset = coverFlowBottomInset,
                                    onOpenCollection = openCollection,
                                    onOpenPlayer = openPlayer,
                                    onNavigateBack = back,
                                    onSelectShortcut = applyLandscapeShortcut,
                                    pageAfterShortcut = { shortcut ->
                                        coverFlowPageFor(destinationForLandscapeShortcut(shortcut, navigation, model.musicAccounts.hasRecents))
                                    },
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                            coverFlowTransition.exitSnapshot?.let { snapshot ->
                                CoverFlowExitOverlay(
                                    row = snapshot.row,
                                    centerIndex = snapshot.index,
                                    progress = { coverFlowTransition.exitProgress.value },
                                    forward = snapshot.forward,
                                    bottomInset = coverFlowBottomInset,
                                    darkTheme = dark,
                                )
                            }
                            }
                            if (isCoverFlowUp) {
                                LandscapeBackButton(
                                    visible = route.depth > 0,
                                    insets = dockInsets.only(WindowInsetsSides.Horizontal),
                                    onBack = {
                                        val handled = coverFlowControls.onBack
                                        if (handled != null) handled() else back()
                                    },
                                    modifier = Modifier.align(Alignment.TopStart),
                                )
                            }
                            if (tablet != null) {
                                TabletNavigation(model, route, settingsSelected = inlineSettings,
                                    onDestination = { destination, key ->
                                        focus.clearFocus()
                                        settingsRoot = null
                                        focusSidebarSearch = destination.tab == PhoneTab.Explore
                                        navigation = navigation.openSidebar(destination, key)
                                    },
                                    onSettings = openSettings, onDeleted = { navigation = navigation.remove(it) },
                                    modifier = Modifier.windowInsetsPadding(dockInsets).width(tablet.detailStart).fillMaxHeight().statusBarsPadding()
                                        .padding(start = TabletSidebarInset, end = TabletSidebarGap, top = 8.dp, bottom = 8.dp))
                            }
                        }
                    }
                }
                // Popups over the player sample its own background, leaving the
                // browse recording ready for the dock throughout the transition.
                CompositionLocalProvider(LocalGlassScene provides playerGlass) {
                    if (hasTrack) PlayerPresentation(model, playerExpanded, shared, reducedPlayerMotion, reopen = openPlayer,
                        openCollection = { entry ->
                            playerRequested = false
                            openCollection(entry)
                        }) { playerRequested = false }
                }
                if (shared.movesCoverFromDock) {
                    model.current?.let { track ->
                        PlayerCoverOverlay(track, shared.cover,
                            open = { playerMotion.frame.open },
                            dockOrigin = { playerMotion.dock?.takeIf { it.fits(window) }?.bounds?.topLeft })
                    }
                }
                if (mainPresentationsEnabled) {
                    CompositionLocalProvider(LocalGlassScene provides if (playerExpanded) playerGlass else browseGlass) {
                        MaterialTheme(colorScheme = if (playerExpanded) CodaNight else dockColors) {
                            val layer = with(PlayerDrawLayer.Toast) { Modifier.playerLayer() }
                            Column(layer.align(Alignment.TopCenter)
                                .windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top))
                                .windowInsetsPadding(dockInsets.only(WindowInsetsSides.Horizontal)).padding(top = 8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                GlassToastHost(snackbar)
                                PlaybackHandoffBanner(model.sync, available = !hasTrack && !playerExpanded &&
                                    !showSettings && !manageAccounts && accountProvider == null && !coverFlowVisible &&
                                    !menuVisible() && snackbar.currentSnackbarData == null && route.depth == 0)
                            }
                        }
                    }
                }
                if (showSettings && mainPresentationsEnabled && !sidebar) AppSettings(
                    model, wide = false, navigation = settingsPage, root = entryPage, pageStates = requireNotNull(settingsStates), plugins = requireNotNull(pluginWorkspace),
                    openDownloads = openSettingsDownloads, dismiss = closeSettings,
                )
            }
            CompositionLocalProvider(LocalGlassScene provides if (playerExpanded) playerGlass else browseGlass) {
                if (manageAccounts && mainPresentationsEnabled) {
                    MusicAccountSwitcher(model, onSettings = {
                        manageAccounts = false
                        openSettings(it)
                    }) { manageAccounts = false }
                }
                accountProvider?.takeIf { mainPresentationsEnabled && !manageAccounts }?.let { account ->
                    AccountDialog(model, account, openCollection = {
                        settingsRoot = null
                        openCollection(it)
                    }, onSignOut = { resetNavigation(account) }, onSettings = {
                        accountProvider = null
                        openSettings(it)
                    }) {
                        accountProvider = null
                        model.cancelAccountSignIn(account, adding = model.homeAccountState(account) == HomeAccountState.Expired)
                    }
                }
            }
        }
    }
}

@Composable
internal fun RetainedPhoneTabs(
    selected: PhoneTab, modifier: Modifier, settings: (@Composable () -> Unit)?, slide: Boolean,
    content: @Composable (PhoneTab, Boolean) -> Unit,
) {
    val measureGlass = LocalGlassMetricsVisible.current
    val visited = remember { mutableSetOf<PhoneTab>() }
    val tabs = remember(selected) { (visited + selected).toList() }
    SideEffect { visited.add(selected) }
    val sliding = slide && settings == null
    var movement by remember(sliding) { mutableStateOf(PhoneTabSlide(selected)) }
    LaunchedEffect(selected, sliding) {
        if (sliding && movement.target != selected) {
            val move = movement.toward(selected)
            movement = move
            move.position.animateTo(move.destination, tween(380, easing = CubicBezierEasing(.32f, .72f, 0f, 1f)))
            movement = PhoneTabSlide(selected)
        }
    }
    val current = movement
    Layout(
        modifier = modifier.clipToBounds(),
        content = {
            tabs.forEach { tab ->
                key(tab) {
                    val visible = tab == selected && settings == null
                    CompositionLocalProvider(LocalPhoneTabVisible provides visible, LocalGlassMetricsVisible provides (visible && measureGlass)) {
                        Box(Modifier.fillMaxSize()) {
                            content(tab, visible || sliding && tab in current.pages)
                        }
                    }
                }
            }
            if (settings != null) Box(Modifier.fillMaxSize()) { settings() }
        },
    ) { measurables, constraints ->
        // Measure the selected sidebar destination immediately. An interrupted
        // phone slide retains its visible neighbours until it has settled.
        if (!sliding || current.pages.size == 1) {
            val index = if (settings != null) tabs.size else tabs.indexOf(if (sliding) current.target else selected)
            val next = measurables[index].measure(constraints)
            layout(next.width, next.height) { next.placeRelative(0, 0) }
        } else {
            val pages = current.pages.map { measurables[tabs.indexOf(it)].measure(constraints) }
            val width = pages.first().width
            layout(width, pages.first().height) {
                val start = current.startPixel(width)
                for (i in pages.indices) {
                    val left = start + i * width
                    if (left > -width && left < width) pages[i].placeRelative(left, 0)
                }
            }
        }
    }
}

@Composable
private fun AccountDialog(
    model: CodaModel, provider: MusicProvider, openCollection: (CatalogEntry) -> Unit,
    onSignOut: () -> Unit, onSettings: (SettingsPage) -> Unit, dismiss: () -> Unit,
) {
    var switching by remember { mutableStateOf(false) }
    if (switching) {
        MusicAccountSwitcher(model, onSettings) { switching = false }
        return
    }
    val profile = model.profileNickname(provider)
    if (profile == null || model.homeAccountState(provider) == HomeAccountState.Expired) {
        AccountSignInDialog(model, provider, dismiss = dismiss)
        return
    }
    val external = model.providerAccounts[provider]
    val status = external?.status
    val playlists = external?.playlists.orEmpty()
    var creating by remember { mutableStateOf(false) }
    if (creating) {
        CreateCloudPlaylistDialog(model, provider) { creating = false }
        return
    }
    LiquidGlassAlertDialog(
        onDismissRequest = dismiss,
        title = profile,
        maxWidth = 360.dp,
        actions = listOf(
            LiquidDialogAction("退出登录", LiquidDialogActionRole.Destructive) {
                model.signOutProvider(provider)
                onSignOut()
                dismiss()
            },
            LiquidDialogAction("刷新歌单", LiquidDialogActionRole.Primary) {
                model.refreshProviderAccount(provider)
            },
        ),
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            status?.let { Text(it) }
            TextButton(onClick = { switching = true }) { Text("切换账号和平台") }
            if (MusicPlatformCapabilities.supports(provider, PlatformCapability.PlaylistCreation)) {
                model.cloudLibraryStatus?.let { Text(it) }
                CodaAction(onClick = { creating = true }, enabled = !model.cloudLibraryUpdating) { Text("新建歌单") }
            }
            if (playlists.isNotEmpty()) {
                Text("我的歌单", style = MaterialTheme.typography.titleMedium)
                LazyColumn(Modifier.heightIn(max = 260.dp)) {
                    itemsIndexed(playlists, key = { _, entry -> entry.searchKey() }) { _, entry ->
                        Text(
                            entry.title,
                            Modifier.fillMaxWidth().clickable {
                                dismiss()
                                openCollection(entry)
                            }.padding(vertical = 10.dp),
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun CreateCloudPlaylistDialog(model: CodaModel, provider: MusicProvider, dismiss: () -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    var isPrivate by rememberSaveable { mutableStateOf(false) }
    val maxLength = 100
    LiquidGlassAlertDialog(
        onDismissRequest = dismiss,
        title = "新建歌单",
        actions = listOf(
            LiquidDialogAction("取消", LiquidDialogActionRole.Cancel, onClick = dismiss),
            LiquidDialogAction(
                label = "创建",
                role = LiquidDialogActionRole.Primary,
                enabled = name.isNotBlank() && !model.cloudLibraryUpdating,
            ) {
                model.createCloudPlaylist(name, isPrivate, provider)
                dismiss()
            },
        ),
    ) {
        LiquidDialogTextField(
            value = name,
            onValueChange = { if (it.length <= maxLength) name = it },
            label = "歌单名称",
            placeholder = "输入歌单名称",
            supportingText = "${name.length}/$maxLength",
        )
        Row(
            Modifier.fillMaxWidth().toggleable(isPrivate, role = Role.Checkbox) { isPrivate = it },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CodaCheck(checked = isPrivate)
            Text("设为私密歌单")
        }
    }
}

@Composable
internal fun CenterMessage(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally, content = content,
    )
}

@Composable
internal fun TrackRow(
    track: Track, model: CodaModel, play: () -> Unit, remove: (() -> Unit)? = null,
    removeLabel: String = "从本地列表移除", libraryStyle: Boolean = false, rank: ChartRank? = null,
    localOptions: (() -> Unit)? = null,
    homeStyle: Boolean = false, searchVersions: List<Track>? = null, playbackIntent: PlaybackIntent = PlaybackIntent.Normal,
) {
    val selected by remember(model, track.id) { derivedStateOf { model.current?.id == track.id } }
    val tabVisible = LocalPhoneTabVisible.current
    val actions = rememberCodaMenuState(track.id)
    val colors = MaterialTheme.colorScheme
    val rowStyle = if (homeStyle) {
        Modifier.combinedClickable(onClick = play, onLongClickLabel = "歌曲操作", onLongClick = { actions.open() })
            .height(homeTrackHeight()).padding(horizontal = 12.dp)
    } else if (libraryStyle) {
        Modifier.combinedClickable(onClick = play, onLongClickLabel = "歌曲操作", onLongClick = { actions.open() })
            .heightIn(min = 64.dp).padding(horizontal = 12.dp, vertical = 8.dp)
    } else {
        Modifier.clip(RoundedCornerShape(14.dp)).background(if (selected) colors.surfaceVariant else Color.Transparent)
            .combinedClickable(onClick = play, onLongClickLabel = "歌曲操作", onLongClick = { actions.open() })
            .padding(vertical = 7.dp)
    }
    val menu: @Composable () -> Unit = {
        TrackActionsMenu(actions, tabVisible, model, track, play, playbackIntent, searchVersions, localOptions, remove, removeLabel)
    }
    Row(Modifier.fillMaxWidth().then(rowStyle), verticalAlignment = Alignment.CenterVertically) {
        if (rank != null && !homeStyle) TrackChartRank(rank)
        val artworkSize = if (homeStyle) homeTrackArtworkSize() else if (libraryStyle) 48.dp else 44.dp
        Box(Modifier.size(artworkSize)) {
            Artwork(track, Modifier.matchParentSize(), pixels = 128, continuous = homeStyle)
            TrackDownloadBadge(model, track, Modifier.align(Alignment.BottomEnd))
        }
        SongText(track, Modifier.weight(1f).padding(start = 12.dp), libraryStyle, selected, homeStyle)
        if (!homeStyle) TrackFavoriteIndicator(model, track)
        if (homeStyle) {
            Box(Modifier.padding(start = 12.dp).width(if (rank == null) 36.dp else HomeChartRankWidth),
                contentAlignment = Alignment.Center) {
                when {
                    selected -> PlayingIndicator(model.playing, Modifier)
                    rank != null -> TrackChartRank(rank, homeStyle = true)
                    track.duration > 0 -> Text(timeText(track.duration), fontSize = 13.sp, lineHeight = 17.sp,
                        color = colors.onSurfaceVariant.copy(alpha = .74f), maxLines = 1,
                        style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"))
                }
            }
        } else if (libraryStyle && selected) PlayingIndicator(model.playing, Modifier.padding(start = 8.dp))
        else if (track.duration > 0) Text(timeText(track.duration), fontSize = if (libraryStyle) 13.sp else 12.sp,
            color = colors.onSurfaceVariant.copy(alpha = if (libraryStyle) .74f else 1f), modifier = Modifier.padding(start = 8.dp))
        if (libraryStyle) menu() else Box {
            IconButton(onClick = { actions.open() }, modifier = Modifier.size(36.dp)) {
                Icon(PlayerIcons.More, "歌曲操作", Modifier.size(20.dp))
            }
            menu()
        }
    }
}

@Composable
internal fun SongText(
    track: Track, modifier: Modifier = Modifier, libraryStyle: Boolean = false, selected: Boolean = false,
    homeStyle: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier, verticalArrangement = Arrangement.spacedBy(if (libraryStyle) 4.dp else 3.dp)) {
        Text(track.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = if (homeStyle) LocalTextStyle.current.copy(fontSize = 17.sp, lineHeight = 22.sp, letterSpacing = 0.sp)
                else LocalTextStyle.current,
            fontWeight = if (libraryStyle) FontWeight.Medium else FontWeight.SemiBold,
            color = if (libraryStyle && selected) colors.primary else LocalContentColor.current)
        val subtitle = remember(track.artist, track.album, libraryStyle) {
            val a = track.artist
            val b = track.album
            when {
                a.isNotBlank() && b.isNotBlank() -> if (libraryStyle) "$a - $b" else "$a · $b"
                a.isNotBlank() -> a
                b.isNotBlank() -> b
                else -> ""
            }
        }
        if (subtitle.isNotEmpty()) Text(
            subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = when {
                homeStyle -> MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 20.sp, letterSpacing = 0.sp)
                libraryStyle -> MaterialTheme.typography.bodyMedium
                else -> MaterialTheme.typography.bodySmall
            },
            color = colors.onSurfaceVariant,
        )
    }
}

@Composable
internal fun Artwork(
    track: Track, modifier: Modifier = Modifier, radius: androidx.compose.ui.unit.Dp = 6.dp, pixels: Int = 384,
    circular: Boolean = false,
    continuous: Boolean = false,
    imageRequest: ImageRequest? = null,
    placeholder: @Composable () -> Unit = {
        Icon(if (circular) Icons.Default.Person else PlayerIcons.Note, null, Modifier.fillMaxSize(.38f),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .38f))
    },
) {
    Box(
        modifier.drawWithCache {
            // Clip the pixels when recording the backdrop too. Android 9 can lose layer outlines on replay.
            val corner = if (circular) size.minDimension / 2 else radius.toPx()
            val corners = if (continuous && !circular) {
                ContinuousArtworkShape(radius).createOutline(size, layoutDirection, this).path
            } else Path().apply { addRoundRect(RoundRect(Rect(Offset.Zero, size), CornerRadius(corner))) }
            onDrawWithContent { clipPath(corners) { this@onDrawWithContent.drawContent() } }
        }.background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        placeholder()
        if (track.artwork != null) {
            val context = androidx.compose.ui.platform.LocalContext.current
            val offlineArt = remember(track.artwork) { OfflineMetadataStore.obtain(context).artworkFile(track.artwork) }
            AsyncImage(
                model = imageRequest ?: offlineArt ?: remember(track.artwork, pixels) { coverUrl(track.artwork, pixels) },
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        }
    }
}

private val coverUrlCache = FastLruCache<String, String>(512)

internal fun coverUrl(url: String, pixels: Int): String {
    if (!url.contains(".music.126.net", ignoreCase = true)) return url
    val cacheKey = "$pixels|$url"
    coverUrlCache[cacheKey]?.let { return it }
    val parsed = url.toHttpUrlOrNull() ?: return url
    if (!parsed.host.endsWith(".music.126.net")) return url
    return parsed.newBuilder().scheme("https").setQueryParameter("param", "${pixels}y${pixels}").build().toString()
        .also { coverUrlCache[cacheKey] = it }
}

private val shortTimeCache = Array(600) { s ->
    val min = s / 60
    val sec = s % 60
    val tens = ('0'.code + sec / 10).toChar()
    val ones = ('0'.code + sec % 10).toChar()
    "$min:$tens$ones"
}

internal fun timeText(milliseconds: Long): String {
    val seconds = milliseconds / 1_000
    if (seconds in 0 until 600) return shortTimeCache[seconds.toInt()]
    if (seconds < 0) return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
    val min = seconds / 60
    val sec = (seconds % 60).toInt()
    return buildString(8) {
        append(min)
        append(':')
        if (sec < 10) append('0')
        append(sec)
    }
}
