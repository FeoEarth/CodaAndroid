// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.animation.*
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Inside the symmetric safe area. An ultrawide display must not stretch the gutter or shrink the sleeve. */
internal class TvPlayerLayout(width: Dp, height: Dp, textHeight: Dp) {
    val tools = (height * .065f).coerceIn(32.dp, 48.dp)
    val progress = (height * .078f).coerceIn(35.dp, 52.dp)
    val bottomGap = minOf(height * .021f, (height - 400.dp).coerceAtLeast(0.dp) * .08f)
    val footer = tools + progress + 5.dp + bottomGap
    val actions = (height * .078f).coerceIn(34.dp, 46.dp)
    val metadata = textHeight + 6.dp
    val cover = minOf(width * .302f, height * .536f, height - footer - metadata - 8.dp).coerceAtLeast(0.dp)
    val wide = width > height * 1.95f
    val coverStart = width * (if (wide) .171f else .189f) - cover / 2
    val idleTop = ((height - metadata - cover) * .46f).coerceAtLeast(0.dp)
    val coverTop = minOf(idleTop - height * .038f, height - footer - metadata - cover - 6.dp).coerceAtLeast(0.dp)
    val stageStart = width * (if (wide) .398f else .433f)
    val stageBottom = footer + actions

    // Reserve the timeline while controls are visible. The two corner actions sit beside the sleeve.
    fun artworkScale(available: Dp) = ((available - 8.dp) / (cover + metadata)).coerceIn(1f, 1.22f)
}

@Composable
internal fun TvSplitPlayer(
    model: CodaModel,
    track: Track,
    tab: TvPlayerInitialTab,
    pureLyrics: Boolean,
    controlsVisible: Boolean,
    lyricOptions: TvLyricOptions,
    selectTab: (TvPlayerInitialTab) -> Unit,
    toggleFullscreen: () -> Unit,
    timelineFocus: FocusRequester,
    queueFocus: FocusRequester,
    modal: Boolean,
    more: MutableState<Boolean>,
    favoriteSheet: Boolean,
    onFavorite: () -> Unit,
    onClose: () -> Unit,
    onOpenCollection: (CatalogEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    val reduced = LocalReducedMotion.current
    val scale = LocalTvPreferences.current?.pureLyricsScale ?: TvPureLyricsScale.Large
    val activeTab = if (pureLyrics) TvPlayerInitialTab.Lyrics else tab
    BoxWithConstraints(modifier) {
        val title = (maxHeight.value * .03f).coerceIn(13f, 22f)
        val metadata = with(LocalDensity.current) { (title * 2.75f).sp.toDp() }
        val layout = remember(maxWidth, maxHeight, metadata) { TvPlayerLayout(maxWidth, maxHeight, metadata) }
        val reserved = if (controlsVisible) layout.stageBottom else 0.dp
        if (!pureLyrics && tab != TvPlayerInitialTab.Queue) {
            val centered = tab == TvPlayerInitialTab.Artwork
            val available = if (controlsVisible) maxHeight - layout.footer else maxHeight
            val targetScale = if (centered) layout.artworkScale(available) else 1f
            val top = when {
                centered -> ((available - (layout.cover + layout.metadata) * targetScale) / 2).coerceAtLeast(0.dp)
                controlsVisible -> layout.coverTop
                else -> layout.idleTop
            }
            val instant = reduced || LocalTvEnvironment.current.lowEndTv
            val motion = if (instant) snap<Dp>() else tween<Dp>(340, easing = CodaEaseInOut)
            val x = animateDpAsState(if (centered) (maxWidth - layout.cover) / 2 else layout.coverStart,
                motion, label = "TV album position")
            val y = animateDpAsState(top, motion, label = "TV album height")
            val zoom = animateFloatAsState(targetScale, if (instant) snap() else tween(340, easing = CodaEaseInOut),
                label = "TV album scale")
            // Keep the measured size stable so a view change never requests a new bitmap per frame.
            TvAlbum(model, track, layout.cover, title, onOpenCollection,
                Modifier.offset { IntOffset(x.value.roundToPx(), y.value.roundToPx()) }.width(layout.cover)
                    .graphicsLayer {
                        transformOrigin = TransformOrigin(.5f, 0f)
                        scaleX = zoom.value
                        scaleY = zoom.value
                    })
        }
        when (activeTab) {
            TvPlayerInitialTab.Lyrics, TvPlayerInitialTab.Favorite -> {
                val start = if (pureLyrics) maxWidth * .045f else layout.stageStart
                val end = maxWidth * if (pureLyrics) .045f else .018f
                val simple = RuntimeSafety.mode.simpleGraphics
                val controls = if (simple) LyricControlsInsets() else LyricControlsInsets(reserved, layout.stageBottom)
                val lyricDoc = model.lyricsStore.forTrack(track).document
                val plainOnly = lyricDoc != null && lyricDoc.lines.isEmpty() && !lyricDoc.plain.isNullOrBlank()
                CompositionLocalProvider(LocalTvPureLyricsStyle provides TvPureLyricsStyle(pureLyrics, scale.multiplier)) {
                    Box(Modifier.fillMaxSize().padding(start = start, end = end, bottom = if (simple) reserved else 0.dp)
                        .then(if (plainOnly) Modifier else Modifier.focusProperties { canFocus = false })) {
                        key(track.id) { LyricsPanel(model, track, rememberLazyListState(), controls) }
                    }
                }
                LocalTvLyricNavigation.current?.target(model.lyricOffset)?.let { time ->
                    // Place the preview beside the selected line when the gutter has room.
                    val beside = !pureLyrics && start - layout.coverStart - layout.cover >= 86.dp
                    val anchor = if (beside) Modifier.align(Alignment.CenterEnd).padding(end = maxWidth - start + 12.dp)
                        else Modifier.align(Alignment.BottomCenter)
                    Text(timeText(time), anchor.testTag("tvLyricPreview").background(Color.Black.copy(.42f), CircleShape)
                        .padding(horizontal = 10.dp, vertical = 5.dp), fontSize = 15.sp)
                }
            }
            TvPlayerInitialTab.Queue -> TvQueuePanel(
                model, queueFocus, timelineFocus,
                Modifier.fillMaxSize().padding(bottom = layout.stageBottom),
            )
            TvPlayerInitialTab.Comments, TvPlayerInitialTab.Info -> {
                Box(Modifier.fillMaxSize().padding(start = layout.stageStart, bottom = layout.stageBottom)) {
                    if (tab == TvPlayerInitialTab.Comments) SongCommentsColumn(model, track, active = true)
                    else TvTrackInfo(model, track, onOpenCollection)
                }
            }
            TvPlayerInitialTab.Artwork -> Unit
        }
        androidx.compose.animation.AnimatedVisibility(
            controlsVisible, Modifier.align(Alignment.BottomCenter),
            enter = if (reduced) EnterTransition.None else fadeIn(tween(160)),
            exit = if (reduced) ExitTransition.None else fadeOut(tween(320)),
        ) {
            // The footer enters in a subcomposition. The stage can already be placed while
            // the new focus targets are still waiting for their first layout.
            var placed by remember { mutableStateOf(false) }
            val inQueue = activeTab == TvPlayerInitialTab.Queue
            LaunchedEffect(placed, controlsVisible, modal, inQueue, pureLyrics) {
                if (placed && controlsVisible && !modal) {
                    withFrameNanos { }
                    if (!inQueue || !queueFocus.tryTvFocus()) timelineFocus.tryTvFocus()
                }
            }
            TvPlayerFooter(
                model, track, activeTab, pureLyrics, lyricOptions, layout, timelineFocus, more, favoriteSheet,
                selectTab, toggleFullscreen, onFavorite, onClose, onOpenCollection,
                Modifier.onGloballyPositioned { placed = true }.tvFocusBlocked(!controlsVisible),
            )
        }
    }
}

@Composable
private fun TvAlbum(
    model: CodaModel, track: Track, cover: Dp, title: Float,
    onOpenCollection: (CatalogEntry) -> Unit, modifier: Modifier,
) {
    var focused by remember(track.id) { mutableStateOf(false) }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(cover).testTag("tvPlayerCover").onFocusChanged { focused = it.hasFocus }
                .then(if (focused) Modifier.border(2.dp, Color.White, ContinuousArtworkShape(cover * .053f)) else Modifier),
        ) {
            PlayerArtwork(model, track, cover, pausedScale = 1f, continuous = true, openCollection = onOpenCollection)
        }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (model.playing) PlayingIndicator(true, tint = Color.White.copy(.88f))
            else Icon(PlayerIcons.Play, stringResource(R.string.media_play), Modifier.size(13.dp))
            Text(
                track.title, Modifier.weight(1f, fill = false), fontSize = title.sp, lineHeight = (title * 1.4f).sp,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            track.artist.ifBlank { track.album.ifBlank { track.libraryProvider?.label ?: "Coda" } },
            fontSize = (title * .95f).sp, lineHeight = (title * 1.35f).sp, color = Color.White.copy(.68f),
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun TvTrackInfo(model: CodaModel, track: Track, onOpenCollection: (CatalogEntry) -> Unit) {
    var quality by remember(track.id) { mutableStateOf(false) }
    val album = track.albumDestination()
    val provider = track.libraryProvider?.label ?: stringResource(R.string.nav_local_music)
    val duration = model.clock.duration.takeIf { it > 0 } ?: track.duration
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 6.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp, Alignment.CenterVertically),
    ) {
        Text(stringResource(R.string.tv_player_info), color = Color.White.copy(.65f), fontWeight = FontWeight.Medium)
        Text(track.title, fontSize = 27.sp, lineHeight = 33.sp, fontWeight = FontWeight.Bold)
        if (track.artist.isNotBlank()) Text(track.artist, fontSize = 19.sp)
        if (track.album.isNotBlank()) {
            if (album != null) {
                TvGlassPillButton({ onOpenCollection(album) }) {
                    Icon(PlayerIcons.AlbumList, null, Modifier.size(18.dp))
                    Text(track.album, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            } else Text(track.album, color = Color.White.copy(.8f))
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (duration > 0) provider + "   ·   " + timeText(duration) else provider,
                color = Color.White.copy(.72f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false))
            NowPlayingQualityControl(model, quality, { quality = it }, tvPlayerButtonFocus())
        }
        Box(Modifier.widthIn(max = 260.dp)) { PlayerVolume(thickness = 4.dp) }
    }
}
