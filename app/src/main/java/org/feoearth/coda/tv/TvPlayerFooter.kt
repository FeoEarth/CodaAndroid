// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// Touch hosts also receive D-pad events from Web. Compose clickable alone can skip
// these shared Coda controls when the host is still in touch input mode.
@Composable
internal fun tvPlayerButtonFocus(): Modifier {
    var focused by remember { mutableStateOf(false) }
    return Modifier.focusProperties { canFocus = true }.onFocusChanged { focused = it.hasFocus }
        .then(if (focused) Modifier.border(2.dp, Color.White, RoundedCornerShape(10.dp)) else Modifier)
}

private fun Modifier.moveToTimeline(key: Key, timeline: FocusRequester) = onPreviewKeyEvent { event ->
    event.type == KeyEventType.KeyDown && event.key == key && timeline.requestFocus()
}

/** The timeline is the neutral focus. Up reaches song actions, down reaches the active view. */
@Composable
internal fun TvPlayerFooter(
    model: CodaModel, track: Track, tab: TvPlayerInitialTab, pure: Boolean,
    lyrics: TvLyricOptions, layout: TvPlayerLayout,
    timelineFocus: FocusRequester, more: MutableState<Boolean>, favoriteSheet: Boolean,
    selectTab: (TvPlayerInitialTab) -> Unit, toggleFullscreen: () -> Unit, onFavorite: () -> Unit,
    onClose: () -> Unit, onOpenCollection: (CatalogEntry) -> Unit, modifier: Modifier = Modifier,
) {
    val top = remember { FocusRequester() }
    val bottom = remember { FocusRequester() }
    val seekable = model.clock.duration > 0 || track.duration > 0
    val size = layout.tools
    val fm = model.personalFmPlaying
    val prefs = LocalTvPreferences.current
    val selectedTab = when {
        tab != TvPlayerInitialTab.Artwork -> tab
        lyrics.available -> TvPlayerInitialTab.Lyrics
        fm -> TvPlayerInitialTab.Comments
        else -> TvPlayerInitialTab.Queue
    }
    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().height(layout.actions).moveToTimeline(Key.DirectionDown, timelineFocus).focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (tab == TvPlayerInitialTab.Queue && !fm) {
                TvGlassIconButton(
                    PlayerIcons.Shuffle, stringResource(R.string.media_shuffle), model::toggleShuffle,
                    size = layout.actions, iconSize = size * .56f, selected = model.shuffle,
                )
                RepeatButton(model, Modifier.size(layout.actions).focusProperties { canFocus = true }, enabled = true, size = size * .56f, compact = true)
                Spacer(Modifier.weight(1f))
            }
            val liked = model.favoriteState(track)
            val description = favoriteDescription(liked, track.libraryProvider == null)
            TvControl(
                onFavorite, Modifier.size(layout.actions).semantics { stateDescription = description },
                label = stringResource(R.string.tv_player_favorite), selected = favoriteSheet, focusRequester = top,
            ) { FavoriteGlyph(liked, LocalContentColor.current, Modifier.size(size * .54f)) }
            PlayerTrackMenu(model, track, Modifier.focusProperties { canFocus = true },
                tint = Color.White, openDestination = onOpenCollection,
                hasQualityBadge = false, menuVisibility = more) { dismiss ->
                // Touch and air-mouse users can also access the dedicated remote actions here.
                CodaMenuItem(stringResource(if (model.playing) R.string.media_pause else R.string.media_play)) {
                    dismiss()
                    model.togglePlay()
                }
                if (!fm) CodaMenuItem(stringResource(R.string.media_previous), PlayerIcons.Previous) {
                    dismiss()
                    model.previous()
                }
                CodaMenuItem(stringResource(R.string.media_next), PlayerIcons.Next) {
                    dismiss()
                    model.next()
                }
                if (lyrics.retry) CodaMenuItem(stringResource(R.string.tv_player_retry_lyrics), PlayerIcons.Lyrics) {
                    dismiss()
                    model.lyricsStore.refresh(track)
                }
                CodaMenuItem(stringResource(R.string.tv_player_collapse), TvIcons.FullscreenExit) {
                    dismiss()
                    onClose()
                }
                CodaMenuDivider()
            }
        }
        PlaybackProgress(
            model,
            Modifier.focusRequester(timelineFocus)
                .onPreviewKeyEvent { event ->
                    when {
                        event.type != KeyEventType.KeyDown -> false
                        event.key == Key.DirectionUp -> top.requestFocus()
                        event.key == Key.DirectionDown -> bottom.requestFocus()
                        TvInputArbiter.isSelectKeyCode(event.key.nativeKeyCode) -> {
                            if (event.nativeKeyEvent.repeatCount == 0) model.togglePlay()
                            true
                        }
                        else -> false
                    }
                },
            rowHeight = layout.progress, thickness = (size * .21f).coerceIn(5.dp, 10.dp), compactTimeline = true,
        )
        Spacer(Modifier.height(5.dp))
        Row(
            Modifier.fillMaxWidth().height(size)
                .then(if (seekable) Modifier.moveToTimeline(Key.DirectionUp, timelineFocus) else Modifier).focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val info = tab == TvPlayerInitialTab.Info
            val infoModifier = if (seekable) Modifier else Modifier.focusRequester(timelineFocus)
            TvControl(
                { selectTab(TvPlayerInitialTab.Info) },
                infoModifier.height(size), selected = info, focusRequester = bottom.takeIf { info },
            ) {
                Text(stringResource(R.string.tv_player_info), Modifier.padding(horizontal = 11.dp),
                    fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
            if (pure && prefs != null) {
                TvControl({ prefs.cyclePureLyricsScale() }, Modifier.height(size),
                    label = stringResource(R.string.tv_lyrics_scale_label)) {
                    Text("Aa  " + stringResource(prefs.pureLyricsScale.titleRes),
                        Modifier.padding(horizontal = 8.dp), fontSize = 14.sp, maxLines = 1)
                }
            }
            Spacer(Modifier.weight(1f))
            Box(tvPlayerButtonFocus()) { AudioOutputButton(iconOnly = true) }
            @Composable
            fun Tab(icon: ImageVector, label: Int, target: TvPlayerInitialTab) {
                val selected = target == tab
                TvControl(
                    {
                        selectTab(if (selected && target == TvPlayerInitialTab.Lyrics) TvPlayerInitialTab.Artwork else target)
                    },
                    Modifier.size(size), label = stringResource(label), selected = selected,
                    focusRequester = bottom.takeIf { selectedTab == target },
                    shape = RoundedCornerShape(size * .25f), tint = Color.White.copy(.83f),
                ) { Icon(icon, null, Modifier.size(size * .57f)) }
            }
            Tab(PlayerIcons.Comments, R.string.tv_player_comments_tab, TvPlayerInitialTab.Comments)
            if (lyrics.available) {
                if (tab == TvPlayerInitialTab.Lyrics && (lyrics.translation || lyrics.romanization)) {
                    key(track.id) { TvLyricLanguageButton(model, lyrics, size) }
                }
                Tab(PlayerIcons.Lyrics, R.string.tv_player_lyrics_tab, TvPlayerInitialTab.Lyrics)
            }
            if (!fm) Tab(PlayerIcons.TrackList, R.string.tv_player_queue_tab, TvPlayerInitialTab.Queue)
            if (lyrics.available) TvGlassIconButton(
                if (pure) TvIcons.FullscreenExit else TvIcons.Fullscreen,
                stringResource(if (pure) R.string.tv_player_split_view else R.string.tv_player_pure_lyrics),
                toggleFullscreen, size = size, iconSize = size * .55f, tint = Color.White.copy(.83f),
            )
        }
        Spacer(Modifier.height(layout.bottomGap))
    }
}

@Composable
private fun TvLyricLanguageButton(model: CodaModel, lyrics: TvLyricOptions, size: Dp) {
    val label = stringResource(R.string.tv_player_languages)
    var open by remember { mutableStateOf(false) }
    Box {
        TvGlassIconButton(
            if (lyrics.translation) PlayerIcons.Translation else PlayerIcons.Romanization,
            label, { open = true }, size = size, iconSize = size * .55f, tint = Color.White.copy(.83f),
            selected = lyrics.translation && model.showTranslation || lyrics.romanization && model.showRomanization,
        )
        CodaMenu(open, { open = false }, label, preferAbove = true) {
            if (lyrics.translation) CodaMenuItem(stringResource(R.string.tv_player_translation),
                PlayerIcons.Translation, selected = model.showTranslation) {
                model.changeLyricTranslation(!model.showTranslation)
                open = false
            }
            if (lyrics.romanization) CodaMenuItem(stringResource(R.string.tv_player_romanization),
                PlayerIcons.Romanization, selected = model.showRomanization) {
                model.changeLyricRomanization(!model.showRomanization)
                open = false
            }
        }
    }
}
