// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Coda v0.1.7 Player/PlayerBar.swift and Player/Panels.swift.
package org.feoearth.coda

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.toSize
import androidx.media3.common.Player

internal enum class TabletPanel(val title: String) { Lyrics("歌词"), Queue("播放列表") }

@Stable
internal class TabletPanels {
    var current by mutableStateOf<TabletPanel?>(null)
        private set
    fun toggle(panel: TabletPanel) { current = panel.takeUnless { it == current } }
    fun close() { current = null }
}

@Composable
internal fun TabletPlaybackPanel(model: CodaModel, panels: TabletPanels, modifier: Modifier) {
    val page = panels.current
    if (page == TabletPanel.Queue && model.personalFmPlaying) SideEffect { panels.close() }
    BackHandler(enabled = page != null, onBack = panels::close)
    val reduced = LocalReducedMotion.current
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
    AnimatedContent(page, modifier, contentAlignment = Alignment.CenterEnd, transitionSpec = {
        when {
            reduced -> EnterTransition.None togetherWith ExitTransition.None
            initialState == null -> (fadeIn(tween(165)) + slideInHorizontally(tween(235)) { it * direction }) togetherWith ExitTransition.None
            targetState == null -> EnterTransition.None togetherWith (fadeOut(tween(125)) + slideOutHorizontally(tween(185)) { it * direction })
            else -> fadeIn(tween(150)) togetherWith fadeOut(tween(110))
        }.using(null)
    }, label = "Tablet playback panel") { destination ->
        if (destination != null) Box(if (destination == page) Modifier else Modifier.inactivePage()) {
            PlaybackPanelContent(model, panels, destination)
        }
    }
}

@Composable
private fun PlaybackPanelContent(model: CodaModel, panels: TabletPanels, page: TabletPanel) {
    val lyrics = page == TabletPanel.Lyrics
    val shape = ContinuousGlassShape(22.dp)
    FloatingGlassSurface(Modifier.padding(top = 12.dp, end = 16.dp,
        bottom = LandscapeChromeMetrics.barHeight + 10.dp)
        .width(if (lyrics) 320.dp else 340.dp).fillMaxHeight(), shape = shape) {
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
            Row(Modifier.height(48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(page.title, Modifier.weight(1f), fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                IconButton(onClick = panels::close) { Icon(Icons.Default.Close, "关闭", Modifier.size(16.dp)) }
            }
            HorizontalDivider()
            if (lyrics) {
                CompositionLocalProvider(LocalLyricsPresentation provides LyricsPresentation(true, false, false, null)) {
                    key(model.current?.id) { LyricsPanel(model, model.current, rememberLazyListState(), LyricControlsInsets(), sidebar = true) }
                }
            } else {
                val queue by model.queueControls.state.collectAsState()
                QueuePanel(queue, model.queueControls, model.sync)
            }
        }
    }
}

/** The sidebar follows whole lines. Keep the row height stable as the focus changes. */
@Composable
internal fun TabletLyricRow(
    line: LyricLine, active: Boolean, translation: Boolean, romanization: Boolean,
    scrollOffset: () -> Float, seek: () -> Unit,
) {
    val emphasis = animateFloatAsState(if (active) 1f else 0f,
        if (LocalReducedMotion.current) snap() else spring(dampingRatio = .8f, stiffness = 245f),
        label = "Sidebar lyric focus")
    val start = if (LocalLayoutDirection.current == LayoutDirection.Rtl) 1f else 0f
    val ink = if (active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().graphicsLayer {
        translationY = scrollOffset()
        alpha = .72f + .28f * emphasis.value.coerceIn(0f, 1f)
    }.clickable(onClick = seek).padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        if (romanization && !line.romanization.isNullOrBlank()) {
            Text(line.romanization, fontSize = 12.sp, lineHeight = 16.sp, color = ink.copy(alpha = .76f))
        }
        Text(line.text, Modifier.graphicsLayer {
            transformOrigin = TransformOrigin(start, .5f)
            scaleX = .875f + .125f * emphasis.value
            scaleY = scaleX
        }, fontSize = 16.sp, lineHeight = 21.sp, color = ink,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium)
        if (translation && !line.translation.isNullOrBlank()) {
            Text(line.translation, fontSize = 13.sp, lineHeight = 17.sp, color = ink.copy(alpha = .8f))
        }
    }
}

@Composable
internal fun TabletPlayerCapsule(
    model: CodaModel, shared: PlayerSharedLayout, panels: TabletPanels?, openPlayer: () -> Unit,
) {
    val track = model.current
    val enabled = track != null
    val height = LandscapeChromeMetrics.barHeight
    PlayerMiniSurface(shared, height, enabled || LocalRemoteTarget.current != null, openPlayer, seekModel = model) {
        BoxWithConstraints(Modifier.fillMaxWidth().height(44.dp)) {
            val metrics = remember(maxWidth) { TabletPlayerMetrics(maxWidth) }
            val split = metrics.split
            Row(Modifier.fillMaxSize().padding(horizontal = if (split) 14.dp else 12.dp),
                horizontalArrangement = Arrangement.spacedBy(if (split) 4.dp else 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (split) TabletTransport(model, metrics, enabled)
                Row(Modifier.weight(1f).fillMaxHeight(), horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    TabletTrackSummary(model, track, shared.motion, openPlayer, Modifier.weight(1f))
                    if (split) TabletTrackMenu(model, track, metrics, panels)
                }
                if (split) {
                    TabletUtilities(model, metrics, panels)
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TabletTransport(model, metrics, enabled)
                        if (metrics.more) TabletTrackMenu(model, track, metrics, panels)
                    }
                }
            }
        }
    }
}

@Composable
private fun TabletTransport(model: CodaModel, metrics: TabletPlayerMetrics, enabled: Boolean) {
    val fm = model.personalFmPlaying
    val trash = fm && model.current?.supportsDislike() == true
    val tint = LocalContentColor.current
    Row(Modifier.padding(end = if (metrics.split) 8.dp else 0.dp),
        horizontalArrangement = Arrangement.spacedBy(if (metrics.split) 2.dp else 0.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (metrics.fullTransport) {
            PlayerButton(if (trash) SettingsIcons.Remove else PlayerIcons.Shuffle,
                if (trash) "不喜欢" else "随机播放", Modifier.size(32.dp, 36.dp),
                selected = model.shuffle && !fm, tint = tint, enabled = enabled && (!fm || trash),
                glyph = 13.5.dp, onClick = if (trash) model::trashRadioSong else model::toggleShuffle)
        }
        DockTransport(model, enabled, 32.dp, 17.dp, playSize = if (metrics.split) 21.dp else 19.dp)
        if (metrics.fullTransport) {
            RepeatButton(model, Modifier.size(32.dp, 36.dp), enabled && !fm, 13.5.dp, compact = true)
        }
    }
}

@Composable
private fun TabletUtilities(model: CodaModel, metrics: TabletPlayerMetrics, panels: TabletPanels?) {
    val ink = LocalContentColor.current
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (metrics.panelButtons) {
            for (page in TabletPanel.entries) {
                val lyrics = page == TabletPanel.Lyrics
                PlayerButton(if (lyrics) PlayerIcons.Lyrics else PlayerIcons.TrackList, page.title, Modifier.size(32.dp, 36.dp),
                    selected = panels?.current == page, tint = ink, enabled = panels != null && (lyrics || !model.personalFmPlaying),
                    glyph = 16.5.dp, onClick = { panels?.toggle(page) })
            }
        }
        AudioOutputButton(iconOnly = true, model = model)
    }
}

@Composable
private fun TabletTrackMenu(model: CodaModel, track: Track?, metrics: TabletPlayerMetrics, panels: TabletPanels?) {
    val ink = LocalContentColor.current
    if (track == null) {
        Box(Modifier.size(32.dp, 36.dp), contentAlignment = Alignment.Center) {
            Icon(PlayerIcons.More, null, Modifier.size(17.dp), tint = ink.copy(alpha = .4f))
        }
        return
    }
    PlayerTrackMenu(model, track, tint = ink, openDestination = LocalTrackDestination.current,
        hasQualityBadge = false, modifier = Modifier.size(32.dp, 36.dp)) { dismiss ->
        if (!metrics.fullTransport && !model.personalFmPlaying) {
            CodaMenuItem("随机播放", PlayerIcons.Shuffle, selected = model.shuffle) {
                dismiss()
                model.toggleShuffle()
            }
            CodaMenuItem("循环模式", PlayerIcons.Repeat, selected = model.repeatMode != Player.REPEAT_MODE_OFF) {
                dismiss()
                model.cycleRepeat()
            }
        }
        if (!metrics.panelButtons && panels != null) {
            CodaMenuItem(TabletPanel.Lyrics.title, PlayerIcons.Lyrics, selected = panels.current == TabletPanel.Lyrics) {
                dismiss()
                panels.toggle(TabletPanel.Lyrics)
            }
            CodaMenuItem(TabletPanel.Queue.title, PlayerIcons.TrackList, selected = panels.current == TabletPanel.Queue,
                enabled = !model.personalFmPlaying) {
                dismiss()
                panels.toggle(TabletPanel.Queue)
            }
        }
    }
}

@Composable
private fun TabletTrackSummary(
    model: CodaModel, track: Track?, motion: PlayerSharedMotion, open: () -> Unit, modifier: Modifier,
) {
    val ink = LocalContentColor.current
    val artwork = Modifier.size(32.dp)
    val route by CodaConnectRouter.state.collectAsState()
    val baseSubtitle = remember(track) {
        listOfNotNull(track?.artist, track?.album?.trim()).filter(String::isNotBlank).joinToString(" — ").ifBlank { "Coda" }
    }
    val remote = LocalRemoteTarget.current
    val activeTv = route.activeTv
    val titleText = when {
        track != null -> track.title
        remote != null -> remote.tvName
        route.isRemote && activeTv != null -> activeTv.tvName
        else -> stringResource(R.string.nav_not_playing)
    }
    val subtitleText = when {
        model.playingPreview && track != null && route.phase == CodaConnectPhase.Local -> stringResource(R.string.nav_preview)
        route.isSwitching -> route.switchingLabel
        route.isReconnecting -> "${activeTv?.tvName ?: "电视"} · 重连中…"
        route.isRemote -> {
            val tvName = activeTv?.tvName ?: "电视"
            if (track != null) "$tvName · $baseSubtitle" else "已连接 · 暂无播放"
        }
        remote != null && track == null -> "电视遥控器"
        else -> baseSubtitle
    }
    Row(modifier.onGloballyPositioned {
        if (!motion.moving) motion.dockSummary = if (track == null) null else Rect(it.positionInRoot(), it.size.toSize())
    }.clickable(enabled = track != null || remote != null, onClickLabel = stringResource(R.string.nav_open_player), onClick = open),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        if (track != null) PlayerCoverImage(track, artwork, 7.dp, 128, continuous = true, shadow = 3.dp)
        else Box(artwork.background(ink.copy(alpha = .08f), ContinuousArtworkShape(7.dp)), contentAlignment = Alignment.Center) {
            Icon(if (remote != null) TvIcons.Remote else PlayerIcons.Note, null, Modifier.size(18.dp), tint = ink.copy(alpha = .45f))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(titleText,
                    Modifier.weight(1f, fill = false).playerElement(PlayerElement.Title),
                    fontSize = 13.5.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (track != null) {
                    var showFavorite by rememberSaveable(track.id) { mutableStateOf(false) }
                    val liked = model.favoriteState(track)
                    Box(Modifier.size(18.dp).semantics {
                        contentDescription = "收藏"
                        stateDescription = favoriteDescription(liked, track.libraryProvider == null)
                    }.clickable(null, pressIndication(PressFeedback.Action)) { showFavorite = true }, contentAlignment = Alignment.Center) {
                        key(track.id) {
                            FavoriteGlyph(liked, if (liked == true) Color(0xFFF5BF24) else ink.copy(alpha = .6f), Modifier.size(13.dp))
                        }
                    }
                    if (showFavorite) FavoriteSheet(model, track) { showFavorite = false }
                }
            }
            Text(subtitleText,
                Modifier.playerElement(PlayerElement.Artist), fontSize = 11.5.sp, lineHeight = 14.sp, color = ink.copy(alpha = .62f),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
