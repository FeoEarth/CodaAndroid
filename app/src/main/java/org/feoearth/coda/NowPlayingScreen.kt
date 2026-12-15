package org.feoearth.coda

import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.runtime.SideEffect
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.Player
import kotlinx.coroutines.delay

private enum class NowPlayingPage { Cover, Lyrics, Comments, Queue, Favorite }
private enum class PlayerMenu(val title: String) {
    Actions("更多播放操作"), Artists("查看歌手"), LyricSource("歌词来源"), SleepTimer("睡眠定时"),
}

@Composable
internal fun PlayerScreen(
    model: CodaModel, expanded: Boolean, transitioning: Boolean, close: () -> Unit, openCollection: (CatalogEntry) -> Unit,
    modifier: Modifier, shared: PlayerSharedLayout, renderer: FluidRenderer?,
) {
    val cover = shared.cover
    val globalCover = shared.movesCoverFromDock
    val track = model.current
    var panel by rememberSaveable { mutableStateOf<NowPlayingPage?>(null) }
    // The panel follows playback. Save visibility only, never a stale copy of the song or its plugin data.
    var showFavorite by rememberSaveable { mutableStateOf(false) }
    var collapsed by rememberSaveable { mutableStateOf(false) }
    var controlActivity by remember { mutableIntStateOf(0) }
    var touchingControls by remember { mutableStateOf(false) }
    val lyricList = key(track?.id) { rememberLazyListState() }
    LaunchedEffect(track == null) { if (track == null) showFavorite = false }
    MaterialTheme(colorScheme = CodaNight.copy(primary = Color.White, onPrimary = Color.Black,
        onSurfaceVariant = Color(0xFFBFBFC5))) {
        Box(modifier = modifier.fillMaxSize()) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val layoutInsets = WindowInsets.codaSystemArea
                val insets = layoutInsets.asPaddingValues()
                val direction = LocalLayoutDirection.current
                val safeWidth = (maxWidth - insets.calculateLeftPadding(direction) - insets.calculateRightPadding(direction)).coerceAtLeast(0.dp)
                val tablet = LocalConfiguration.current.smallestScreenWidthDp >= 600
                val window = LocalWindowInfo.current.containerSize
                val height = if (tablet || window.height <= 0) maxHeight else with(LocalDensity.current) { window.height.toDp() }
                val safeHeight = (height - insets.calculateTopPadding() - insets.calculateBottomPadding()).coerceAtLeast(0.dp)
                val layout = NowPlayingLayout.forWindow(safeWidth, safeHeight, tablet)
                val tabletPortrait = layout == NowPlayingLayout.TabletPortrait
                val landscape = layout == NowPlayingLayout.Landscape
                val main = if (model.showPlayerLyrics || layout.showsSidePanel) NowPlayingPage.Lyrics else NowPlayingPage.Cover
                val page = if (showFavorite) NowPlayingPage.Favorite else panel ?: main
                PlayerBackdrop(shared, renderer, track, model.playing, expanded && !transitioning,
                    page == NowPlayingPage.Cover, layout,
                    safeWidth, safeHeight, insets.calculateBottomPadding())
                val focus = LocalFocusManager.current
                var qualityMenu by remember(track?.id) { mutableStateOf(false) }
                val selectPage: (NowPlayingPage?) -> Unit = { requested ->
                    focus.clearFocus()
                    qualityMenu = false
                    when (requested) {
                        null -> showFavorite = false // A late save during the exit animation must never reopen the panel.
                        NowPlayingPage.Lyrics -> {
                            if (!layout.showsSidePanel) model.changePlayerLyrics(page != NowPlayingPage.Lyrics)
                            panel = null
                            showFavorite = false
                        }
                        NowPlayingPage.Favorite -> {
                            showFavorite = !showFavorite && track != null
                        }
                        else -> {
                            panel = requested.takeUnless { it == page }
                            showFavorite = false
                        }
                    }
                }
                BackHandler(expanded && (panel != null || showFavorite)) {
                    focus.clearFocus()
                    if (showFavorite) showFavorite = false else panel = null
                }
                val touchExploration = rememberTouchExplorationEnabled()
                val usesLyricsOverlay = layout != NowPlayingLayout.TabletLandscape && page == NowPlayingPage.Lyrics
                val lyricState = model.lyricsStore.forTrack(track)
                val hasLyrics = lyricState.document?.lines?.isNotEmpty() == true
                val lyricsResolved = lyricState.resolved
                val canCollapse = expanded && !transitioning && usesLyricsOverlay && hasLyrics && !touchExploration
                val playing = model.playing
                val controlsCollapsed = collapsed && usesLyricsOverlay && !touchExploration && (hasLyrics || !lyricsResolved)
                val reveal = {
                    controlActivity++
                    collapsed = false
                }
                val controlTouch: (Boolean) -> Unit = { pressed ->
                    touchingControls = pressed
                    reveal()
                }
                val accessibility = LocalAccessibilityManager.current
                val overlayOpen = codaOverlayIsOpen() || qualityMenu
                LaunchedEffect(page, playing, touchExploration) { reveal() }
                LaunchedEffect(track?.id, hasLyrics, lyricsResolved) {
                    if (lyricsResolved && !hasLyrics) reveal() else controlActivity++
                }
                LaunchedEffect(canCollapse, playing, collapsed, touchingControls, overlayOpen, controlActivity, layout) {
                    if (!canCollapse || !playing || collapsed || touchingControls || overlayOpen) return@LaunchedEffect
                    delay(accessibility?.calculateRecommendedTimeoutMillis(3_000, containsControls = true) ?: 3_000)
                    collapsed = true
                }
                val toggleControls by rememberUpdatedState {
                    if (canCollapse && !collapsed && !touchingControls && !overlayOpen) {
                        controlActivity++
                        collapsed = true
                    } else reveal()
                }
                val onScrollControlsState by rememberUpdatedState<(Boolean) -> Unit> { visible ->
                    if (visible) reveal()
                    else if (playing && !touchingControls && !overlayOpen) collapsed = true
                }
                val scrollControlsCallback = remember(canCollapse) {
                    if (canCollapse) ({ visible: Boolean -> onScrollControlsState(visible) }) else null
                }
                val lyricsPresentation = remember(page == NowPlayingPage.Lyrics, transitioning, !controlsCollapsed, scrollControlsCallback) {
                    LyricsPresentation(
                        visible = page == NowPlayingPage.Lyrics,
                        transitioning = transitioning,
                        controlsVisible = !controlsCollapsed,
                        onScrollControls = scrollControlsCallback,
                    )
                }
                val blankTaps = Modifier.pointerInput(canCollapse, controlsCollapsed) {
                    if (canCollapse || controlsCollapsed) detectTapGestures { toggleControls() }
                }
                CompositionLocalProvider(LocalContentColor provides Color.White, LocalLyricsPresentation provides lyricsPresentation) {
                    Box(Modifier.matchParentSize().then(shared.foregroundLayer)
                        .onGloballyPositioned { cover.fullViewport = it }) {
                        if (landscape) {
                            PhoneLandscapePlayer(model, track, page, lyricList, selectPage,
                                expanded, close, controlsCollapsed, qualityMenu, { qualityMenu = it }, controlTouch,
                                Modifier.fillMaxSize().then(blankTaps).windowInsetsPadding(layoutInsets), openCollection)
                        } else if (layout == NowPlayingLayout.TabletLandscape) {
                            Column(Modifier.fillMaxSize().windowInsetsPadding(layoutInsets).padding(bottom = 8.dp)) {
                                PlayerHandle(expanded, close, 44.dp)
                                Spacer(Modifier.height(11.dp))
                                TabletLandscapePlayer(model, track, page, lyricList, selectPage,
                                    qualityMenu, { qualityMenu = it }, Modifier.weight(1f), openCollection)
                            }
                        } else {
                            SideEffect { cover.panel = page != NowPlayingPage.Cover }
                            CompositionLocalProvider(LocalCoverEndpoint provides if (RuntimeSafety.mode.simpleGraphics) null else CoverEndpoint(cover, CoverSlot.Large)) {
                                PortraitPlayerWithControls(model, track, page, lyricList, selectPage,
                                    controlsCollapsed, qualityMenu, { qualityMenu = it }, tabletPortrait, expanded, close,
                                    controlTouch, Modifier.fillMaxSize().then(blankTaps).windowInsetsPadding(layoutInsets), openCollection)
                            }
                            if (!globalCover && !RuntimeSafety.mode.simpleGraphics && track != null) PlayerCoverOverlay(track, cover)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Modifier.observeControlTouches(enabled: Boolean, onPressed: (Boolean) -> Unit): Modifier {
    val callback by rememberUpdatedState(onPressed)
    return if (!enabled) this else pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            callback(true)
            try {
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                } while (event.changes.any { it.pressed })
            } finally {
                callback(false)
            }
        }
    }.pointerInput(Unit) { detectTapGestures {} }
}

@Composable
private fun PhoneLandscapePlayer(
    model: CodaModel, track: Track?, page: NowPlayingPage, lyricList: LazyListState,
    selectPage: (NowPlayingPage?) -> Unit, expanded: Boolean, close: () -> Unit,
    collapsed: Boolean, qualityMenu: Boolean, onQualityMenuChange: (Boolean) -> Unit,
    onControlPress: (Boolean) -> Unit, modifier: Modifier, openCollection: (CatalogEntry) -> Unit,
) {
    BoxWithConstraints(modifier.testTag("landscapeNowPlaying")) {
        val text = playerMetadataText(split = true)
        val plan = PhoneLandscapePlayerPlan(maxWidth, maxHeight, text.height)
        val metadata = PlayerMetadataPlan(plan.maxMetadataWidth, text.height, text.titleEm, track.actionCount)
        val metadataWidth = plan.metadataWidth(metadata.preferredWidth)
        Row(Modifier.fillMaxWidth().padding(top = PhoneLandscapePlayerPlan.ContentTop, end = plan.trailingInset).height(plan.contentHeight)) {
            Box(Modifier.width(plan.leftWidth).fillMaxHeight()) {
                if (plan.coverSize > 0.dp) {
                    Box(Modifier.align(Alignment.TopCenter).size(plan.coverSize).testTag("landscapePlayerArtwork"),
                        contentAlignment = Alignment.Center) {
                        PlayerArtwork(model, track, plan.coverSize, pausedScale = .95f, continuous = true, openCollection = openCollection)
                    }
                }
                PlayerTrackInfo(model, track, Modifier.align(Alignment.BottomCenter).offset(y = -plan.metadataBottom)
                    .width(metadataWidth), PlayerMetadataPlan(metadataWidth, text.height, text.titleEm, track.actionCount),
                    favoriteSelected = page == NowPlayingPage.Favorite, toggleFavoritePanel = { selectPage(NowPlayingPage.Favorite) },
                    split = true, openCollection = openCollection)
            }
            Box(Modifier.width(plan.panelWidth).fillMaxHeight()) {
                val lyrics = page == NowPlayingPage.Lyrics
                val hasLyrics = lyrics && model.lyricsStore.forTrack(track).document?.lines?.isNotEmpty() == true
                val controls = if (hasLyrics) plan.lyricInsets(collapsed) else LyricControlsInsets()
                PlayerContent(model, track, page, lyricList,
                    { selectPage(null) },
                    Modifier.fillMaxSize().padding(bottom = when {
                        hasLyrics -> 0.dp
                        lyrics -> plan.metrics.overlayHeight
                        else -> plan.metrics.utilityHeight
                    }), controls)
                FloatingPlaybackControls(model, page, selectPage, plan.controlsWidth, plan.metrics, allowsCover = false,
                    collapsed, qualityMenu, onQualityMenuChange, onControlPress, Modifier.fillMaxSize())
            }
        }
        Box(Modifier.align(Alignment.TopCenter).width(PhoneLandscapePlayerPlan.HandleTouchWidth).height(PhoneLandscapePlayerPlan.ContentTop)
            .clickable(enabled = expanded, role = Role.Button, onClickLabel = "收起播放器", onClick = close),
            contentAlignment = Alignment.TopCenter) {
            Spacer(Modifier.padding(top = PhoneLandscapePlayerPlan.VerticalInset)
                .size(PhoneLandscapePlayerPlan.HandleWidth, PhoneLandscapePlayerPlan.HandleHeight)
                .background(Color.White.copy(alpha = .55f), CircleShape))
        }
    }
}

@Composable
private fun FloatingPlaybackControls(
    model: CodaModel, page: NowPlayingPage, selectPage: (NowPlayingPage) -> Unit, width: Dp,
    metrics: PlayerControlMetrics, allowsCover: Boolean, collapsed: Boolean, qualityMenu: Boolean,
    onQualityMenuChange: (Boolean) -> Unit, onControlPress: (Boolean) -> Unit, modifier: Modifier,
) {
    val lyrics = page == NowPlayingPage.Lyrics
    val full = lyrics || page == NowPlayingPage.Cover
    val transition = updateTransition(!collapsed, label = "Floating lyric controls")
    val reduced = LocalReducedMotion.current
    Box(modifier) {
        if (lyrics) {
            val annotation = transition.animateFloat(transitionSpec = {
                if (reduced) snap() else tween(240, if (targetState) 0 else 100, FastOutSlowInEasing)
            }, label = "Lyric annotations") { if (it) 1f else 0f }
            LyricAnnotationButtons(model, visible = true, modifier = Modifier.align(Alignment.BottomEnd)
                .height(44.dp)
                .then(if (collapsed) Modifier.clearAndSetSemantics {} else Modifier)
                .graphicsLayer {
                    val progress = annotation.value
                    alpha = progress
                    if (!reduced) {
                        translationY = (-metrics.overlayHeight * progress + 64.dp * (1 - progress)).toPx()
                        scaleX = .82f + .18f * progress
                        scaleY = scaleX
                    } else translationY = -metrics.overlayHeight.toPx()
                }, enabled = !collapsed)
        }
        if (!full) {
            PlayerUtilityBar(model, page, selectPage, allowsCover, Modifier.align(Alignment.BottomCenter)
                .width(width).height(metrics.utilityHeight))
        } else {
            Column(Modifier.align(Alignment.BottomCenter).width(width).observeControlTouches(!collapsed, onControlPress)
                .then(if (collapsed) Modifier.clearAndSetSemantics {} else Modifier)) {
                PlayerControlLayer(transition, metrics.progressHeight, 180.dp, 25, 75) {
                    PlayerScrubber(model, qualityMenu, onQualityMenuChange, metrics, enabled = !collapsed)
                }
                Spacer(Modifier.height(metrics.progressGap))
                PlayerControlLayer(transition, metrics.transportHeight, 165.dp, 50, 50) {
                    PlayerTransport(model, compact = false, metrics = metrics, enabled = !collapsed)
                }
                Spacer(Modifier.height(metrics.transportGap))
                PlayerControlLayer(transition, metrics.volumeHeight, 148.dp, 75, 25) {
                    PlayerVolume(thickness = metrics.sliderHeight, sliderHeight = metrics.volumeHeight, enabled = !collapsed)
                }
                Spacer(Modifier.height(metrics.utilityGap))
                PlayerControlLayer(transition, metrics.utilityHeight, 128.dp, 100, 0) {
                    PlayerUtilityBar(model, page, selectPage, allowsCover, Modifier.fillMaxHeight(), enabled = !collapsed)
                }
            }
        }
    }
}

@Composable
private fun PlayerControlLayer(
    transition: Transition<Boolean>, height: Dp, offset: Dp, showDelay: Int, hideDelay: Int, content: @Composable () -> Unit,
) {
    val reduced = LocalReducedMotion.current
    val fraction = transition.animateFloat(transitionSpec = {
        if (reduced) snap() else tween(240, if (targetState) showDelay else hideDelay, FastOutSlowInEasing)
    }, label = "Player control row") { if (it) 1f else 0f }
    Box(Modifier.fillMaxWidth().height(height).graphicsLayer {
        alpha = fraction.value
        if (!reduced) translationY = offset.toPx() * (1f - fraction.value)
    }, contentAlignment = Alignment.Center) { content() }
}

@Composable
private fun rememberTouchExplorationEnabled(): Boolean {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(AccessibilityManager::class.java) }
    var enabled by remember(manager) { mutableStateOf(manager?.isTouchExplorationEnabled == true) }
    DisposableEffect(manager) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { enabled = it }
        manager?.addTouchExplorationStateChangeListener(listener)
        onDispose { manager?.removeTouchExplorationStateChangeListener(listener) }
    }
    return enabled
}

@Composable
private fun PlayerHandle(expanded: Boolean, close: () -> Unit, width: Dp) {
    Box(Modifier.fillMaxWidth().height(34.dp)
        .clickable(enabled = expanded, role = Role.Button, onClickLabel = "收起播放器", onClick = close)
        .semantics { contentDescription = "收起播放器" }, contentAlignment = Alignment.TopCenter) {
        Spacer(Modifier.padding(top = 8.dp).size(width, 5.dp).background(Color.White.copy(alpha = .55f), CircleShape))
    }
}

@Composable
private fun TabletLandscapePlayer(
    model: CodaModel, track: Track?, page: NowPlayingPage, lyricList: LazyListState,
    selectPage: (NowPlayingPage?) -> Unit, qualityMenu: Boolean,
    onQualityMenuChange: (Boolean) -> Unit, modifier: Modifier, openCollection: (CatalogEntry) -> Unit,
) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val columns = tabletPlayerColumns(maxWidth)
        val compact = maxHeight < 740.dp
        val text = playerMetadataText(split = true)
        val metadata = PlayerMetadataPlan(columns.controlsWidth, text.height, text.titleEm, track.actionCount)
        Row(Modifier.fillMaxSize()) {
            Column(Modifier.width(columns.playbackWidth).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Column(Modifier.width(columns.controlsWidth), horizontalAlignment = Alignment.CenterHorizontally) {
                        BoxWithConstraints(Modifier.weight(1f, fill = false).fillMaxWidth()
                            .padding(bottom = if (compact) 24.dp else 32.dp), contentAlignment = Alignment.Center) {
                            val cover = minOf(maxWidth, maxHeight)
                            if (cover > 0.dp) Box(Modifier.size(cover), contentAlignment = Alignment.Center) {
                                PlayerArtwork(model, track, cover, pausedScale = .95f, openCollection = openCollection)
                            }
                        }
                        PlayerTrackInfo(model, track, Modifier.fillMaxWidth(), metadata,
                            favoriteSelected = page == NowPlayingPage.Favorite, toggleFavoritePanel = { selectPage(NowPlayingPage.Favorite) },
                            split = true, openCollection = openCollection)
                        Spacer(Modifier.height(8.dp))
                        PlayerPlaybackControls(model, qualityMenu, onQualityMenuChange, compact, showVolume = true)
                    }
                }
                Spacer(Modifier.height(16.dp))
                PlayerUtilityBar(model, page, selectPage, allowsCover = false, modifier = Modifier.width(columns.controlsWidth))
            }
            Column(Modifier.weight(1f).fillMaxHeight().padding(end = columns.trailingInset)) {
                PlayerContent(model, track, page, lyricList,
                    { selectPage(null) }, Modifier.weight(1f))
                Spacer(Modifier.height(8.dp))
                LyricAnnotationButtons(model, page == NowPlayingPage.Lyrics, Modifier.height(44.dp))
            }
        }
    }
}

private val Track?.actionCount: Int get() = if (this == null) 0 else PlayerMetadataPlan.TrackActionCount

internal data class PlayerMetadataText(val height: Dp, val titleEm: Dp)

@Composable
internal fun playerMetadataText(split: Boolean = false) = with(LocalDensity.current) {
    val title = if (split) 17.sp else 20.sp
    val lines = if (split) 22.sp.toDp() + 20.sp.toDp() + 4.dp else 25.sp.toDp() * 2 + 2.dp
    PlayerMetadataText(maxOf(56.dp, lines + 4.dp), title.toDp())
}

@Composable
private fun PortraitPlayerWithControls(
    model: CodaModel, track: Track?, page: NowPlayingPage, lyricList: LazyListState,
    selectPage: (NowPlayingPage?) -> Unit, collapsed: Boolean, qualityMenu: Boolean,
    onQualityMenuChange: (Boolean) -> Unit, tablet: Boolean, expanded: Boolean, close: () -> Unit,
    onControlPress: (Boolean) -> Unit, modifier: Modifier, openCollection: (CatalogEntry) -> Unit,
) {
    BoxWithConstraints(modifier.testTag("portraitNowPlaying"), contentAlignment = Alignment.TopCenter) {
        val text = playerMetadataText()
        val columns = PortraitPlayerPlan(maxWidth, maxHeight, tablet, text.height)
        val coverHeader = PlayerMetadataPlan(columns.controlsWidth, text.height, text.titleEm, track.actionCount)
        val panelHeader = PlayerMetadataPlan(columns.controlsWidth, text.height, text.titleEm, track.actionCount, hasArtwork = track != null)
        val plan = PortraitPlayerPlan(maxWidth, maxHeight, tablet, coverHeader.height)
        val lyrics = page == NowPlayingPage.Lyrics && model.lyricsStore.forTrack(track).document?.lines?.isNotEmpty() == true
        Box(Modifier.padding(top = plan.top, bottom = plan.bottom).width(plan.artworkWidth).fillMaxHeight()) {
            PortraitPlayerContent(model, track, page, lyricList, selectPage,
                plan, coverHeader, panelHeader, if (lyrics) plan.lyricInsets(collapsed) else LyricControlsInsets(),
                lyrics, openCollection)
            FloatingPlaybackControls(model, page, selectPage, plan.controlsWidth, plan.metrics, allowsCover = true,
                collapsed, qualityMenu, onQualityMenuChange, onControlPress,
                Modifier.align(Alignment.BottomCenter).width(plan.controlsWidth).fillMaxHeight())
        }
        PlayerHandle(expanded, close, if (tablet) 44.dp else PhoneLandscapePlayerPlan.HandleWidth)
    }
}

@Composable
private fun PortraitPlayerContent(
    model: CodaModel, track: Track?, page: NowPlayingPage, lyricList: LazyListState,
    selectPage: (NowPlayingPage?) -> Unit, plan: PortraitPlayerPlan,
    coverHeader: PlayerMetadataPlan, panelHeader: PlayerMetadataPlan,
    controls: LyricControlsInsets, hasLyrics: Boolean, openCollection: (CatalogEntry) -> Unit,
) {
    val fade = CodaMotion.fade<Float>()
    AnimatedContent(
        targetState = page, modifier = Modifier.fillMaxSize(), contentKey = { it == NowPlayingPage.Cover },
        transitionSpec = { (fadeIn(fade) togetherWith fadeOut(fade)).using(null) },
        label = "Player cover and panels",
    ) { displayed ->
        val showingCover = displayed == NowPlayingPage.Cover
        val semantics = if (displayed == page) Modifier else Modifier.clearAndSetSemantics {}
        CompositionLocalProvider(
            LocalPlayerEndpoint provides LocalPlayerEndpoint.current.takeIf { displayed == page },
            LocalCoverEndpoint provides LocalCoverEndpoint.current?.copy(
                slot = if (showingCover) CoverSlot.Large else CoverSlot.Panel)) {
            Column(semantics.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                if (showingCover) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        PlayerArtwork(model, track, plan.coverSize,
                            openCollection = openCollection, tag = "portraitLargeArtwork")
                    }
                    Spacer(Modifier.height(20.dp))
                    PlayerTrackInfo(model, track, Modifier.width(plan.controlsWidth), coverHeader,
                        favoriteSelected = false, toggleFavoritePanel = { selectPage(NowPlayingPage.Favorite) },
                        openCollection = openCollection)
                    Spacer(Modifier.height(12.dp))
                    Spacer(Modifier.height(plan.metrics.overlayHeight))
                } else {
                    PlayerTrackInfo(model, track, Modifier.width(plan.controlsWidth), panelHeader,
                        favoriteSelected = displayed == NowPlayingPage.Favorite,
                        toggleFavoritePanel = { selectPage(NowPlayingPage.Favorite) },
                        openCollection = openCollection)
                    Spacer(Modifier.height(if (plan.narrow) 8.dp else 16.dp))
                    val reserved = when {
                        displayed == NowPlayingPage.Lyrics && hasLyrics -> 0.dp
                        displayed == NowPlayingPage.Lyrics -> plan.metrics.overlayHeight
                        else -> plan.metrics.utilityHeight
                    }
                    PlayerContent(model, track, displayed, lyricList,
                        { selectPage(null) },
                        Modifier.width(plan.controlsWidth).weight(1f).padding(bottom = reserved), controls)
                }
            }
        }
    }
}

@Composable
private fun PlayerContent(
    model: CodaModel, track: Track?, page: NowPlayingPage, lyricList: LazyListState,
    onCloseFavorite: () -> Unit, modifier: Modifier,
    controls: LyricControlsInsets = LyricControlsInsets(),
) {
    val fade = CodaMotion.fade<Float>()
    val queueState = rememberSaveableStateHolder()
    AnimatedContent(page, modifier.fillMaxWidth().clipToBounds(), transitionSpec = {
        (fadeIn(fade) togetherWith fadeOut(fade)).using(null)
    }, label = "Player panel") { visible ->
        when (visible) {
            NowPlayingPage.Lyrics -> LyricsPanel(model, track, lyricList, controls)
            NowPlayingPage.Comments -> SongCommentsColumn(model, track, active = visible == page)
            NowPlayingPage.Queue -> queueState.SaveableStateProvider("queue") {
                Column(Modifier.fillMaxSize()) {
                    val queue by model.queueControls.state.collectAsState()
                    if (LocalConfiguration.current.smallestScreenWidthDp < 600) {
                        PhoneQueue(queue, model.queueControls, model.playing, model.sync)
                    } else {
                        Text("待播队列", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                        Text("${queue.slots.size} 首歌曲", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                        Box(Modifier.weight(1f)) { QueuePanel(queue, model.queueControls, model.sync) }
                    }
                }
            }
            NowPlayingPage.Favorite -> if (track != null) {
                key(track.id) { FavoritePanel(model, track, onCloseFavorite) }
            }
            NowPlayingPage.Cover -> Unit
        }
    }
}

internal fun Track.albumDestination(): CatalogEntry? {
    val provider = playbackProvider ?: return null
    if (album.isBlank()) return null
    if (!PluginHub.supports(provider, "catalog@1", "getAlbumDetail")) return null
    val remote = albumMid?.takeIf { it.isNotBlank() && it != "0" }
    val key = remote?.hashCode()?.toLong() ?: albumId?.takeIf { it > 0 }
        ?: providerToken?.toLongOrNull()?.takeIf { provider == MusicProvider.Kugou && it > 0 } ?: return null
    return CatalogEntry(key, album, artist, artwork, CatalogKind.Albums, provider, remoteKey = remote)
}

@Composable
private fun PlayerTrackInfo(
    model: CodaModel, track: Track?, modifier: Modifier, plan: PlayerMetadataPlan, favoriteSelected: Boolean,
    toggleFavoritePanel: () -> Unit, split: Boolean = false,
    openCollection: ((CatalogEntry) -> Unit)? = null,
) {
    Row(modifier.heightIn(min = plan.height), verticalAlignment = Alignment.CenterVertically) {
        if (track != null && plan.artworkSize > 0.dp) {
            val album = track.albumDestination()
            val open = if (album == null || openCollection == null) Modifier else Modifier.clip(ContinuousArtworkShape(12.dp))
                .clickable(role = Role.Button, onClickLabel = "打开专辑：${album.title}") { openCollection(album) }
            PlayerCoverImage(track, Modifier.size(plan.artworkSize).testTag("portraitSmallArtwork").then(open),
                12.dp, 768, continuous = true)
            Spacer(Modifier.width(plan.artworkGap))
        }
        Column(Modifier.weight(1f).clipToBounds().testTag("immersiveTrackMetadata"),
            verticalArrangement = Arrangement.spacedBy(if (split) 4.dp else 2.dp)) {
            PlayerTrackText(model, track, split, openCollection)
        }
        if (track != null) {
            Spacer(Modifier.width(plan.actionGap))
            Row(horizontalArrangement = Arrangement.spacedBy(plan.actionGap)) {
                PlayerFavoriteButton(model, track, Color.White, favoriteSelected, toggleFavoritePanel)
                PlayerTrackMenu(model, track, tint = Color.White.copy(alpha = .88f), openDestination = openCollection)
            }
        }
    }
}

@Composable
private fun PlayerTrackText(model: CodaModel, track: Track?, split: Boolean, openCollection: ((CatalogEntry) -> Unit)?) {
    Text(track?.title ?: "未在播放", Modifier.playerElement(PlayerElement.Title), fontSize = if (split) 17.sp else 20.sp,
        lineHeight = if (split) 22.sp else 25.sp, fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    if (track != null) {
        val artistLinks = rememberTrackDestinations(track).artists
        val subtitle = remember(track, model.playingPreview, openCollection, artistLinks) {
            buildAnnotatedString {
                if (track.artists.isEmpty()) append(track.artist)
                else track.artists.forEachIndexed { index, artist ->
                    if (index > 0) append(" / ")
                    val entry = artistLinks.firstOrNull {
                        if (it.remoteKey != null) it.remoteKey == artist.mid else artist.id > 0 && it.id == artist.id
                    }
                    if (entry != null && openCollection != null) {
                        withLink(LinkAnnotation.Clickable(
                            "artist/${entry.playlistHandle}",
                            styles = TextLinkStyles(style = SpanStyle(textDecoration = TextDecoration.None)),
                            linkInteractionListener = { openCollection(entry) },
                        )) {
                            append(artist.name)
                        }
                    } else append(artist.name)
                }
                if (model.playingPreview) {
                    if (length > 0) append(" · ")
                    append("试听片段")
                }
            }
        }
        if (subtitle.isNotEmpty()) Text(subtitle, Modifier.playerElement(PlayerElement.Artist), fontSize = if (split) 15.sp else 20.sp, lineHeight = if (split) 20.sp else 25.sp,
            color = Color.White.copy(alpha = .62f), letterSpacing = 0.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

internal fun Track.artistDestinations(): List<CatalogEntry> {
    val provider = playbackProvider ?: return emptyList()
    return LyricMatching.artists(this).mapNotNull { artist ->
        val mid = artist.mid?.takeIf { it.isNotBlank() && it != "0" }
        val key = artist.id.takeIf { it > 0 } ?: mid?.hashCode()?.toLong() ?: return@mapNotNull null
        CatalogEntry(key, artist.name, "", null, CatalogKind.Artists, provider, remoteKey = mid)
    }.distinctBy(CatalogEntry::searchKey)
}

@Composable
internal fun PlayerTrackMenu(model: CodaModel, track: Track, tint: Color = Color.White,
    openDestination: ((CatalogEntry) -> Unit)? = null, hasQualityBadge: Boolean = true,
) {
    var menu by remember(track.id) { mutableStateOf(false) }
    var similar by remember(track.id) { mutableStateOf(false) }
    var manualLyrics by remember(track.id) { mutableStateOf(false) }
    if (similar) SimilarSongsDialog(track, model) { similar = false }
    if (manualLyrics) ManualLyricsDialog(model, track) { manualLyrics = false }
    var sourcePicker by remember(track.id) { mutableStateOf(false) }
    if (sourcePicker) PlaybackSourcePicker(model, track) { sourcePicker = false }
    var downloadPrompt by remember(track.id) { mutableStateOf<SongDownloadPrompt?>(null) }
    downloadPrompt?.let { SongDownloadDialog(model, track, it) { downloadPrompt = null } }
    val report = rememberCodaToast()
    val importLyrics = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        model.lyricFiles.import(track, uri, report)
    }
    var section by remember(track.id) { mutableStateOf(PlayerMenu.Actions) }
    Box {
        PlayerButton(PlayerIcons.More, PlayerMenu.Actions.title, selected = menu, tint = tint) {
            section = PlayerMenu.Actions
            menu = true
        }
        CodaMenu(menu, { menu = false }, section.title, preferAbove = true, width = 236.dp,
            contentKey = section, playerMenu = true) {
            val destinations = rememberTrackDestinations(track)
            val artists = destinations.artists
            // Observe the same live document as LyricsPanel, including progressive results during fusion.
            val lyricState = model.lyricsStore.forTrack(track)
            val lyricLines = lyricState.document?.lines.orEmpty()
            if (section != PlayerMenu.Actions) {
                Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(RoundedCornerShape(10.dp))
                    .clickable(enabled = menu, role = Role.Button, onClickLabel = "返回更多播放操作") {
                        section = PlayerMenu.Actions
                    }.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, null, Modifier.size(18.dp))
                    Text(section.title, fontSize = 16.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold)
                }
                CodaMenuDivider()
            }
            when (section) {
                PlayerMenu.Actions -> {
                    // The tablet dock has no quality badge of its own.
                    if (!hasQualityBadge && track.localUri == null && track.playbackProvider != null) {
                        CodaMenuItem("音源优选", icon = PlayerIcons.SourceSliders) {
                            menu = false
                            sourcePicker = true
                        }
                        CodaMenuDivider()
                    }
                    CodaMenuItem(if (lyricState.status == LyricStatus.Loading) "歌词来源（加载中…）" else PlayerMenu.LyricSource.title,
                        icon = PlayerIcons.Lyrics) { section = PlayerMenu.LyricSource }
                    val recording = lyricState.recordingId
                    key(recording) {
                        val active = menu && recording != null && model.current?.id == track.id
                        LyricTimingControls(lyricState.document, active, { model.lyricOffset }) { value ->
                            if (menu && model.current?.id == track.id && recording != null &&
                                model.lyricsStore.storageId == recording) model.changeLyricOffset(value)
                        }
                    }
                    if (remember(lyricLines) { lyricLines.any { !it.translation.isNullOrBlank() } }) {
                        CodaMenuItem(if (model.showTranslation) "隐藏歌词翻译" else "显示歌词翻译", icon = PlayerIcons.Translation) {
                            model.changeLyricTranslation(!model.showTranslation)
                            menu = false
                        }
                    }
                    if (remember(lyricLines) { lyricLines.any { !it.romanization.isNullOrBlank() } }) {
                        CodaMenuItem(if (model.showRomanization) "隐藏罗马音" else "显示罗马音", icon = PlayerIcons.Romanization) {
                            model.changeLyricRomanization(!model.showRomanization)
                            menu = false
                        }
                    }
                    CodaMenuDivider()
                    SleepTimerMenuItem(model) { section = PlayerMenu.SleepTimer }
                    val album = destinations.album.takeIf { openDestination != null }
                    val hasArtists = openDestination != null && artists.isNotEmpty()
                    val similarAvailable = destinations.similar
                    if (album != null || hasArtists || similarAvailable) CodaMenuDivider()
                    if (album != null && openDestination != null) {
                        CodaMenuItem("查看专辑", icon = PlayerIcons.AlbumList, subtitle = album.title) {
                            menu = false
                            openDestination(album)
                        }
                    }
                    if (hasArtists) CodaMenuItem(PlayerMenu.Artists.title, icon = PlayerIcons.Artist,
                        subtitle = artists.singleOrNull()?.title) {
                        if (artists.size == 1) {
                            menu = false
                            openDestination?.invoke(artists.single())
                        } else section = PlayerMenu.Artists
                    }
                    if (similarAvailable) CodaMenuItem("相似歌曲", icon = PlayerIcons.Note) { menu = false; similar = true }

                    val share = remember(track) { SongShare.from(track) }
                    if (share != null || hasDownloadActions(model, track)) CodaMenuDivider()
                    if (share != null) SongShareActions(share) { menu = false }
                    TrackDownloadActions(model, track, { menu = false }) { downloadPrompt = it }
                    if (model.personalFmPlaying && track.supportsDislike()) {
                        CodaMenuDivider()
                        CodaMenuItem("不喜欢这首歌", destructive = true) { menu = false; model.trashRadioSong() }
                    }
                }
                PlayerMenu.Artists -> artists.forEach { artist ->
                    CodaMenuItem(artist.title, icon = PlayerIcons.Artist) { menu = false; openDestination?.invoke(artist) }
                }
                PlayerMenu.LyricSource -> {
                    val localSources = if (track.localUri == null) emptyList() else listOf(LyricSource.Embedded, LyricSource.Sidecar)
                    val imported by produceState(false, track.id, lyricState.recordingId) { value = model.lyricFiles.hasImport(track) }
                    val installed by PluginHub.installed.collectAsState()
                    val online = remember(installed) { LyricSource.online }
                    val sources = (listOf(LyricSource.Automatic) + localSources + online +
                        listOf(LyricSource.Imported).filter { imported } +
                        listOfNotNull(lyricState.choice.source, lyricState.selection?.source)).distinct()
                    Column(Modifier.selectableGroup()) {
                        for (provider in sources) {
                            val selected = provider == lyricState.choice.source
                            CodaMenuItem(provider.label, selected = selected,
                                mark = if (selected) null else provider.provider?.let { PlatformMarks[it] },
                                enabled = lyricState.sourceEnabled(provider)) {
                                menu = false
                                model.lyricsStore.select(track, provider)
                            }
                        }
                    }
                    CodaMenuDivider()
                    val status = lyricState.sourceStatus
                    if (status != null) Text(status, Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        fontSize = 13.sp, lineHeight = 17.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    CodaMenuItem(if (lyricState.choice.source == LyricSource.Automatic) "重新优选" else "刷新所选歌词",
                        icon = Icons.Default.Refresh) {
                        menu = false
                        model.lyricsStore.refresh(track)
                    }
                    CodaMenuItem("手动匹配", icon = Icons.Default.Search) { menu = false; manualLyrics = true }
                    CodaMenuItem("导入歌词", icon = PlayerIcons.Folder) { menu = false; importLyrics.launch(arrayOf("*/*")) }
                }
                PlayerMenu.SleepTimer -> SleepTimerOptions(model) { menu = false }
            }
        }
    }
}

@Composable
private fun PlayerPlaybackControls(
    model: CodaModel, qualityMenu: Boolean, onQualityMenuChange: (Boolean) -> Unit, compact: Boolean, showVolume: Boolean,
) {
    Column(Modifier.fillMaxWidth()) {
        PlayerScrubber(model, qualityMenu, onQualityMenuChange)
        Spacer(Modifier.height(if (compact) 4.dp else 14.dp))
        PlayerTransport(model, compact)
        if (showVolume) {
            Spacer(Modifier.height(if (compact) 0.dp else 16.dp))
            PlayerVolume()
        }
    }
}

@Composable
private fun PlayerUtilityBar(
    model: CodaModel, page: NowPlayingPage, select: (NowPlayingPage) -> Unit, allowsCover: Boolean,
    modifier: Modifier = Modifier, enabled: Boolean = true,
) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) { AudioOutputButton(enabled = enabled) }
        Spacer(Modifier.width(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            PlayerButton(PlayerIcons.Comments, "歌曲评论", selected = page == NowPlayingPage.Comments,
                enabled = enabled && model.current != null, glyph = 20.dp) { select(NowPlayingPage.Comments) }
            PlayerButton(Icons.AutoMirrored.Filled.List, "待播队列", selected = page == NowPlayingPage.Queue,
                enabled = enabled, glyph = 20.dp) { select(NowPlayingPage.Queue) }
            PlayerButton(PlayerIcons.Lyrics, if (page == NowPlayingPage.Lyrics && allowsCover) "显示封面" else "显示歌词",
                selected = page == NowPlayingPage.Lyrics, enabled = enabled, glyph = 20.dp) { select(NowPlayingPage.Lyrics) }
        }
    }
}

@Composable
private fun LyricAnnotationButtons(model: CodaModel, visible: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
        if (visible) {
            val lines = model.lyricsStore.forTrack(model.current).document?.lines.orEmpty()
            val hasRomanization = remember(lines) { lines.any { !it.romanization.isNullOrBlank() } }
            val hasTranslation = remember(lines) { lines.any { !it.translation.isNullOrBlank() } }
            if (hasRomanization) PlayerButton(PlayerIcons.Romanization, "罗马音", selected = model.showRomanization, enabled = enabled) {
                model.changeLyricRomanization(!model.showRomanization)
            }
            if (hasTranslation) PlayerButton(PlayerIcons.Translation, "歌词翻译", selected = model.showTranslation, enabled = enabled) {
                model.changeLyricTranslation(!model.showTranslation)
            }
        }
    }
}

@Composable
private fun PlayerScrubber(
    model: CodaModel, qualityMenu: Boolean, onQualityMenuChange: (Boolean) -> Unit,
    metrics: PlayerControlMetrics? = null, enabled: Boolean = true,
) {
    PlaybackProgress(model, rowHeight = metrics?.progressHeight ?: 44.dp, enabled = enabled) {
        NowPlayingQualityControl(model, qualityMenu, onQualityMenuChange, Modifier.align(Alignment.BottomCenter).widthIn(max = 148.dp), enabled)
    }
}

@Composable
internal fun PlaybackProgress(
    model: CodaModel, modifier: Modifier = Modifier, tint: Color = Color.White,
    rowHeight: Dp = 44.dp, docked: Boolean = false, enabled: Boolean = true,
    center: @Composable BoxScope.() -> Unit = {},
) {
    val track = model.current
    val trackId = track?.id
    val fallbackDuration = track?.duration ?: 0L
    Box(modifier.fillMaxWidth().height(rowHeight)
        .then(if (docked && track == null) Modifier.graphicsLayer { alpha = .4f } else Modifier)) {
        // Give the rail priority over the badge's expanded accessibility target.
        if (!docked) center()
        PlaybackProgressTrackAndLabels(model, trackId, fallbackDuration, tint, docked, enabled)
    }
}

@Composable
private fun BoxScope.PlaybackProgressTrackAndLabels(
    model: CodaModel, trackId: String?, fallbackDuration: Long, tint: Color, docked: Boolean, enabled: Boolean,
) {
    val queue by model.queueControls.state.collectAsState()
    val slotId = queue.currentId
    val epoch = model.clock.epoch
    val state = remember(trackId, slotId, epoch, enabled) { PlayerSliderState(holdOnRelease = false) }
    val currentDuration = model.clock.duration.takeIf { it > 0 } ?: fallbackDuration
    var dragDuration by remember(state) { mutableLongStateOf(0L) }
    val duration = if (state.previewing) dragDuration else currentDuration
    val position = model.clock.position.coerceIn(0L, duration.coerceAtLeast(0))
    val fraction = if (duration > 0L) position.toFloat() / duration else 0f
    val slider: @Composable (Modifier) -> Unit = { rail ->
        key(state) {
            PlayerSlider(state, fraction, "播放进度", 5.dp, enabled = enabled && trackId != null && duration > 0L,
                tint = tint, height = 24.dp, modifier = rail, begin = { dragDuration = currentDuration }) { value ->
                if (model.current?.id == trackId && model.queueControls.state.value.currentId == slotId) {
                    model.seek(sliderTime(value, dragDuration), epoch)
                }
            }
        }
    }
    val labels: @Composable (Modifier) -> Unit = { labelModifier ->
        val elapsed = state.elapsed(position, duration)
        val secondary = tint.copy(alpha = .55f)
        val digits = LocalTextStyle.current.copy(fontFeatureSettings = "tnum")
        Row(labelModifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(timeText(elapsed), fontSize = 13.sp, lineHeight = 15.sp, color = secondary, style = digits, maxLines = 1)
            Text("−" + timeText((duration - elapsed).coerceAtLeast(0)), fontSize = 13.sp, lineHeight = 15.sp,
                color = secondary, style = digits, maxLines = 1)
        }
    }
    if (docked) {
        // Align the rail and the clock with the centers of the dock title and artist lines.
        slider(Modifier.align(Alignment.Center).offset(y = (-9.5).dp))
        labels(Modifier.align(Alignment.Center).offset(y = 10.5.dp))
    } else {
        Column(Modifier.align(Alignment.Center).wrapContentHeight(unbounded = true).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            slider(Modifier)
            labels(Modifier)
        }
    }
}

@Composable
private fun PlayerTransport(
    model: CodaModel, compact: Boolean, metrics: PlayerControlMetrics? = null, enabled: Boolean = true,
) = BoxWithConstraints(Modifier.fillMaxWidth()) {
    val height = metrics?.transportHeight ?: if (compact) 54.dp else 76.dp
    val glyphScale = if (metrics == null) 1f else minOf(1f, maxWidth / 280.dp)
    Row(Modifier.fillMaxWidth().heightIn(min = height),
        horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        val cell = if (metrics == null) Modifier else Modifier.weight(1f).height(height)
        val fm = model.personalFmPlaying
        val trash = fm && model.current?.supportsDislike() == true
        PlayerButton(if (trash) SettingsIcons.Remove else PlayerIcons.Shuffle,
            if (trash) "不喜欢" else "随机播放",
            selected = model.shuffle && !fm, enabled = enabled && (!fm || trash),
            modifier = cell, glyph = if (metrics == null) 21.dp else 17.dp * glyphScale,
            onClick = if (trash) model::trashRadioSong else model::toggleShuffle)
        val skipGlyph = if (metrics == null) 32.dp else 28.dp * glyphScale
        IconButton(onClick = model::previous, enabled = enabled && !fm, modifier = cell.playerElement(PlayerElement.Previous)) {
            Icon(PlayerIcons.Previous, "上一首", Modifier.size(skipGlyph))
        }
        IconButton(onClick = model::togglePlay, enabled = enabled,
            modifier = (if (metrics == null) Modifier.size(if (compact) 54.dp else 64.dp) else cell).playerElement(PlayerElement.Playback)) {
            if (model.buffering) CircularProgressIndicator(Modifier.size(28.dp).semantics { contentDescription = "暂停" }, color = Color.White, strokeWidth = 2.5.dp)
            else PlaybackGlyph(model.playbackRequested,
                if (metrics != null) 40.dp * glyphScale else if (compact) 38.dp else 46.dp, LocalContentColor.current)
        }
        IconButton(onClick = model::next, enabled = enabled, modifier = cell.playerElement(PlayerElement.Next)) { Icon(PlayerIcons.Next, "下一首", Modifier.size(skipGlyph)) }
        Box(cell, contentAlignment = Alignment.Center) {
            PlayerButton(PlayerIcons.Repeat, when (model.repeatMode) {
                Player.REPEAT_MODE_ONE -> "单曲循环"
                Player.REPEAT_MODE_ALL -> "列表循环"
                else -> "顺序播放"
            }, selected = model.repeatMode != Player.REPEAT_MODE_OFF && !fm, enabled = enabled && !fm,
                glyph = if (metrics == null) 21.dp else 17.dp * glyphScale, onClick = model::cycleRepeat)
            if (model.repeatMode == Player.REPEAT_MODE_ONE) Text("1", fontSize = 9.sp)
        }
    }
}

private fun Track.supportsDislike() = playbackProvider?.let { PluginHub.supports(it, "recommendations@1", "dislikeSong") } == true
