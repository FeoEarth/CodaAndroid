// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.view.KeyEvent as AndroidKey
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.onStart

/** A delayed or missing lyric response must never overwrite the user's view choice. */
internal class TvLyricOptions(document: LyricDocument?, status: LyricStatus) {
    val available = document != null && !document.instrumental && document.hasContent
    val translation = document?.lines?.any { !it.translation.isNullOrBlank() } == true
    val romanization = document?.lines?.any { !it.romanization.isNullOrBlank() } == true
    val retry = status == LyricStatus.Failed || status == LyricStatus.NoLyrics
}

@Composable
internal fun TvNowPlayingScreen(
    model: CodaModel,
    selectedTab: TvPlayerInitialTab,
    pureLyrics: Boolean,
    onPureLyricsChange: (Boolean) -> Unit,
    playerFocusRequester: FocusRequester,
    onClose: () -> Unit,
    onOpenCollection: (CatalogEntry) -> Unit,
    onTabChange: (TvPlayerInitialTab) -> Unit,
    modifier: Modifier = Modifier,
    controlsBlocked: Boolean = false,
) {
    val track = model.current ?: return
    val tv = LocalTvEnvironment.current
    val view = LocalView.current
    val direction = LocalLayoutDirection.current
    val safe = WindowInsets.codaSystemArea.asPaddingValues()
    val reduced = LocalReducedMotion.current
    val tab = when {
        selectedTab == TvPlayerInitialTab.Favorite -> TvPlayerInitialTab.Lyrics
        model.personalFmPlaying && selectedTab == TvPlayerInitialTab.Queue -> TvPlayerInitialTab.Lyrics
        else -> selectedTab
    }
    val state = model.lyricsStore.forTrack(track)
    val document = state.document
    val options = remember(document, state.status) { TvLyricOptions(document, state.status) }
    val fullscreen = pureLyrics && options.available
    val displayTab = if (!options.available && tab == TvPlayerInitialTab.Lyrics) TvPlayerInitialTab.Artwork else tab
    val lyrics = displayTab == TvPlayerInitialTab.Lyrics || fullscreen
    val immersive = lyrics || displayTab == TvPlayerInitialTab.Artwork
    var returnTab by remember { mutableStateOf(TvPlayerInitialTab.Lyrics) }
    val epoch = model.clock.epoch
    val navigation = remember(track.id, document, epoch) { TvLyricNavigation(document, epoch) }
    val remote = remember { TvPlayerRemote(initiallyVisible = !model.playing || !immersive) }
    val visible = remote.visible || !immersive
    val more = remember(track.id) { mutableStateOf(false) }
    var favoriteSheet by remember(track.id) { mutableStateOf(false) }
    val modal = controlsBlocked || favoriteSheet || more.value || codaOverlayIsOpen()
    var touching by remember { mutableStateOf(false) }
    val canHide = immersive && model.playing && !modal && !touching
    val idleFocus = remember { FocusRequester() }
    val queueFocus = remember { FocusRequester() }
    val showQueue = !fullscreen && tab == TvPlayerInitialTab.Queue

    LaunchedEffect(selectedTab, tab) {
        if (selectedTab == TvPlayerInitialTab.Favorite) favoriteSheet = true
        if (selectedTab != tab) onTabChange(tab)
        if (immersive) returnTab = tab else remote.wake()
    }
    LaunchedEffect(visible, canHide, tab, pureLyrics) {
        if (visible) navigation.cancel()
        if (visible && canHide) {
            remote.interactions.onStart { emit(Unit) }.collectLatest {
                delay(3_800)
                remote.visible = false
            }
        }
    }
    DisposableEffect(view, model.stayAwake, model.playing) {
        view.keepScreenOn = model.stayAwake && model.playing
        onDispose { view.keepScreenOn = false }
    }
    var placed by remember { mutableStateOf(false) }
    LaunchedEffect(placed, visible, modal) {
        if (placed && !visible && !modal) {
            withFrameNanos { }
            idleFocus.requestFocus()
        }
    }
    BackHandler(enabled = !modal) {
        when {
            navigation.selection != null -> navigation.cancel()
            !immersive -> onTabChange(returnTab)
            visible -> remote.visible = false
            fullscreen -> onPureLyricsChange(false)
            else -> onClose()
        }
    }

    val renderer = rememberPlayerRenderer(hasArtwork = track.artwork != null) { true }
    val presentation = remember(lyrics, visible) {
        LyricsPresentation(lyrics, transitioning = false, controlsVisible = visible, onScrollControls = null)
    }
    val scheme = remember {
        CodaNight.copy(primary = Color.White, onPrimary = Color.Black, onSurfaceVariant = Color(0xFFD0D0D8))
    }
    MaterialTheme(colorScheme = scheme) {
        CompositionLocalProvider(
            LocalContentColor provides Color.White, LocalLyricsPresentation provides presentation,
            LocalTvLyricNavigation provides navigation,
        ) {
            BoxWithConstraints(
                modifier.tvFocusBlocked(controlsBlocked)
                    .tvRecoverFocus(!modal) {
                        if (!visible) idleFocus.tryTvFocus()
                        else (showQueue && queueFocus.tryTvFocus()) || playerFocusRequester.tryTvFocus()
                    }
                    .fillMaxSize().background(Color.Black)
                    .onGloballyPositioned { placed = true }
                    .pointerInput(modal, navigation) {
                        if (!modal) try {
                            awaitPointerEventScope {
                                var waking = false
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    touching = event.changes.any { it.pressed }
                                    if (!remote.visible && touching) waking = true
                                    if (waking) event.changes.forEach { it.consume() }
                                    if (!touching) {
                                        waking = false
                                        remote.wake()
                                    }
                                }
                            }
                        } finally {
                            touching = false
                        }
                    }
                    .onPreviewKeyEvent { event ->
                        if (modal || showQueue && event.key.nativeKeyCode == AndroidKey.KEYCODE_MENU) false
                        else remote.handle(event, model, navigation, lyrics, immersive, more)
                    }
                    .focusRequester(idleFocus).focusable(!visible),
            ) {
                FluidArtwork(track.id, track.artwork, animate = !reduced, playing = model.playing, shader = renderer)
                val scrim = remember(fullscreen) {
                    val edge = if (fullscreen) .38f else .14f
                    Brush.verticalGradient(
                        0f to Color.Black.copy(edge), .42f to Color.Black.copy(.06f),
                        .72f to Color.Black.copy(.08f), 1f to Color.Black.copy(edge + .06f),
                    )
                }
                Spacer(Modifier.fillMaxSize().background(scrim))
                // A phone in TV mode can have a navigation bar on only one short edge.
                // Mirror the larger safe inset instead of stacking it on top of overscan.
                val horizontal = maxOf(
                    maxOf(safe.calculateStartPadding(direction), safe.calculateEndPadding(direction)),
                    tv.horizontalOverscan, maxWidth * .042f,
                )
                val vertical = maxOf(tv.verticalOverscan, maxHeight * .032f)
                val insets = PaddingValues(
                    start = horizontal, end = horizontal, top = maxOf(vertical, safe.calculateTopPadding()),
                    bottom = maxOf(vertical, safe.calculateBottomPadding()),
                )
                TvSplitPlayer(
                    model, track, displayTab, fullscreen, visible, options,
                    selectTab = {
                        remote.wake()
                        if (pureLyrics) onPureLyricsChange(false)
                        onTabChange(if (it == tab && !immersive) returnTab else it)
                    },
                    toggleFullscreen = {
                        remote.wake()
                        onTabChange(TvPlayerInitialTab.Lyrics)
                        onPureLyricsChange(!pureLyrics)
                    },
                    timelineFocus = playerFocusRequester, queueFocus = queueFocus, modal = modal,
                    more = more, favoriteSheet = favoriteSheet, onFavorite = { favoriteSheet = true },
                    onClose = onClose, onOpenCollection = onOpenCollection,
                    modifier = Modifier.fillMaxSize().padding(insets),
                )
            }
        }
        if (favoriteSheet) FavoriteSheet(model, track) { favoriteSheet = false }
    }
}
