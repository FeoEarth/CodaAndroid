// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun TvShelfTitle(
    title: String,
    modifier: Modifier = Modifier,
    provider: MusicProvider? = null,
    onClick: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val action = if (onClick == null) Modifier else Modifier.tvFocusableSurface(
        shape = ContinuousGlassShape(9.dp), scaleFocused = 1.025f, onClick = onClick,
    )
    Row(
        modifier.then(action).heightIn(min = 34.dp).semantics { heading() },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (provider != null) {
            Icon(PlatformMarks[provider], provider.label, Modifier.size(19.dp), tint = colors.onSurface)
            Spacer(Modifier.width(8.dp))
        }
        Text(
            title, Modifier.weight(1f, fill = false), fontSize = 21.sp, lineHeight = 26.sp,
            fontWeight = FontWeight.Bold, letterSpacing = (-.35).sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        if (onClick != null) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(22.dp), tint = colors.primary)
        }
    }
}

@Composable
internal fun TvFeaturedShelf(
    slots: List<AggregateFeaturedSlot>,
    model: CodaModel,
    onOpenDaily: (MusicProvider) -> Unit,
    onOpenCollection: (CatalogEntry) -> Unit,
    onAmbientArtwork: (String?) -> Unit,
) {
    val layout = LocalTvShelfLayout.current
    val scope = rememberCoroutineScope()
    val loader = remember(scope) { FeaturedArtworkLoader(scope) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        TvShelfTitle(stringResource(R.string.nav_featured), Modifier.padding(horizontal = TvShelfInset))
        LazyRow(
            contentPadding = PaddingValues(horizontal = TvShelfInset, vertical = 9.dp),
            horizontalArrangement = Arrangement.spacedBy(layout.gap),
            modifier = Modifier.tvBrowseShelf(),
        ) {
            items(slots, key = AggregateFeaturedSlot::key) { slot ->
                val cover = when (slot) {
                    is AggregateFeaturedSlot.Daily -> slot.artwork
                    is AggregateFeaturedSlot.ContinuousRadio -> slot.artwork
                    is AggregateFeaturedSlot.Heartbeat -> slot.artwork
                    is AggregateFeaturedSlot.Cover -> slot.entry.artwork
                    is AggregateFeaturedSlot.Pending -> null
                }
                Box(
                    Modifier.size(layout.featureWidth, layout.featureHeight)
                        .onFocusChanged { if (it.hasFocus) onAmbientArtwork(cover) },
                    propagateMinConstraints = true,
                ) {
                    AggregateFeaturedCard(slot, loader, model, { onOpenDaily(slot.provider) }, onOpenCollection)
                }
            }
        }
    }
}

@Composable
internal fun TvArtworkEntryShelf(
    entries: List<CatalogEntry>,
    showBadge: Boolean,
    decodePixels: Int,
    onOpen: (CatalogEntry) -> Unit,
    onFocused: (CatalogEntry) -> Unit,
) {
    val keys = remember(entries) { stableLazyKeys(entries.map(CatalogEntry::searchKey)) }
    LazyRow(
        contentPadding = PaddingValues(horizontal = TvShelfInset, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(LocalTvShelfLayout.current.gap),
        modifier = Modifier.tvBrowseShelf(),
    ) {
        itemsIndexed(entries, key = { index, _ -> keys[index] }) { _, entry ->
            TvArtworkCard(entry, showBadge, decodePixels, { onOpen(entry) }, { onFocused(entry) })
        }
    }
}

@Composable
internal fun TvArtworkCard(
    entry: CatalogEntry,
    showBadge: Boolean,
    decodePixels: Int,
    onClick: () -> Unit,
    onFocused: () -> Unit,
    onMenuAction: (() -> Unit)? = null,
) {
    val artist = entry.kind == CatalogKind.Artists
    val side = LocalTvShelfLayout.current.cover
    val shape = if (artist) CircleShape else ContinuousArtworkShape(13.dp)
    val interaction = remember { MutableInteractionSource() }
    Column(
        Modifier.width(side).tvFocusableSurface(
            shape = shape, interactionSource = interaction, artworkOnly = true, scaleFocused = 1.045f,
            onClick = onClick, onFocused = onFocused, onMenuAction = onMenuAction,
        ),
        horizontalAlignment = if (artist) Alignment.CenterHorizontally else Alignment.Start,
    ) {
        // Observe focus below the focus target. Rebuilding the clickable in response
        // to its own Focus interaction can detach the node the D-pad just entered.
        TvArtworkContent(entry, showBadge, decodePixels, interaction, shape, side, artist)
    }
}

@Composable
private fun TvArtworkContent(
    entry: CatalogEntry, showBadge: Boolean, decodePixels: Int, interaction: MutableInteractionSource,
    shape: androidx.compose.ui.graphics.Shape, side: androidx.compose.ui.unit.Dp, artist: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val focused by interaction.collectIsFocusedAsState()
    val motion = LocalTvFocusMotion.current
    val animated = !LocalReducedMotion.current && !LocalTvEnvironment.current.lowEndTv
    val showFocus = focused && !TvRemoteCursor.visible
    val localRing = showFocus && (!animated || motion == null || motion.hostView != null && motion.hostView !== LocalView.current)
    val elevated = showFocus && animated
    val outline = if (colors.isDarkAppearance()) Color.White else colors.primary

    Box(
        Modifier.size(side)
            .then(if (elevated) Modifier.shadow(5.dp, shape, clip = false) else Modifier)
            .clip(shape)
            .border(if (localRing) 2.dp else .5.dp, if (localRing) outline else colors.onSurface.copy(.09f), shape),
    ) {
        Artwork(
            entry.displayTrack(), Modifier.fillMaxSize(), radius = 13.dp, pixels = decodePixels,
            continuous = true, circular = artist,
        )
        if (entry.likedList) {
            Icon(
                Icons.Default.Favorite, null, Modifier.align(Alignment.Center).size(side * .42f),
                tint = Color.White.copy(alpha = .92f),
            )
        }
        if (showBadge) {
            CoverPlatformMarks(listOf(entry.provider), Modifier.align(Alignment.TopStart).padding(7.dp))
        }
    }
    Spacer(Modifier.height(9.dp))
    Text(
        entry.title, fontSize = 15.sp, lineHeight = 19.sp,
        fontWeight = if (showFocus) FontWeight.Bold else FontWeight.Medium,
        maxLines = if (artist) 1 else 2, overflow = TextOverflow.Ellipsis,
        textAlign = if (artist) TextAlign.Center else TextAlign.Start,
    )
    if (!artist) {
        val sub = entry.knownTrackCount?.let { stringResource(R.string.nav_song_count, it) }
            ?: entry.subtitle.safeDisplayText() ?: entry.creatorName.safeDisplayText()
        if (sub != null) {
            Text(
                sub, fontSize = 13.sp, lineHeight = 18.sp, color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun TvRecentShelf(model: CodaModel, onOpen: () -> Unit, onAmbientArtwork: (String?) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        TvShelfTitle(stringResource(R.string.nav_recents), Modifier.padding(horizontal = TvShelfInset), onClick = onOpen)
        TvSongCardShelf(model.history.take(18), model) { onAmbientArtwork(it.artwork) }
    }
}

@Composable
internal fun TvSongCardShelf(tracks: List<Track>, model: CodaModel, onFocused: (Track) -> Unit) {
    val layout = LocalTvShelfLayout.current
    val rows = layout.songRows
    val columns = remember(tracks, rows) { tracks.chunked(rows) }
    LazyRow(
        contentPadding = PaddingValues(horizontal = TvShelfInset, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(layout.gap),
        modifier = Modifier.tvBrowseShelf(),
    ) {
        itemsIndexed(columns, key = { index, col -> "song-col:$index:${col.first().id}" }) { col, group ->
            Column(Modifier.width(layout.songWidth)) {
                group.forEachIndexed { row, track ->
                    TvSongRow(track, model, { model.play(tracks, col * rows + row) }, { onFocused(track) })
                }
            }
        }
    }
}

@Composable
private fun TvSongRow(track: Track, model: CodaModel, onPlay: () -> Unit, onFocused: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val current by remember(model, track.id) { derivedStateOf { model.current?.id == track.id } }
    val actions = rememberCodaMenuState(track.id)
    Box {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 62.dp)
                .tvFocusableSurface(
                    shape = ContinuousGlassShape(11.dp), scaleFocused = 1.025f, selected = current,
                    onFocused = onFocused, onMenuAction = { actions.open() }, onClick = onPlay,
                )
                .padding(horizontal = 6.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(Modifier.size(46.dp)) {
                Artwork(track, Modifier.fillMaxSize(), radius = 7.dp, pixels = 160, continuous = true)
                if (current) {
                    Box(
                        Modifier.matchParentSize().background(Color.Black.copy(.46f), ContinuousArtworkShape(7.dp)),
                        contentAlignment = Alignment.Center,
                    ) { PlayingIndicator(model.playing, tint = Color.White) }
                }
            }
            Column(Modifier.weight(1f)) {
                Text(
                    track.title, fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold,
                    color = if (current) colors.primary else colors.onSurface,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    listOf(track.artist, track.album).filter(String::isNotBlank).joinToString(" · "),
                    fontSize = 13.sp, lineHeight = 18.sp, color = colors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            if (track.duration > 0L) {
                Text(timeText(track.duration), fontSize = 12.sp, color = colors.onSurfaceVariant)
            }
        }
        TrackActionsMenu(
            actions = actions, visible = true, model = model, track = track, play = onPlay,
            intent = PlaybackIntent.Normal, versions = null, localOptions = null, remove = null, removeLabel = "",
        )
    }
}

@Composable
internal fun TvLibraryShortcuts(
    hasLiked: Boolean, hasCollections: Boolean, hasCloud: Boolean, coverFlowAvailable: Boolean,
    onPage: (PhonePage) -> Unit, onOpenCoverFlow: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        TvShelfTitle(stringResource(R.string.nav_library_more), Modifier.padding(horizontal = TvShelfInset))
        LazyRow(
            contentPadding = PaddingValues(horizontal = TvShelfInset, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.tvBrowseShelf(),
        ) {
            if (hasLiked) item { LibraryShortcut(stringResource(R.string.nav_liked), Icons.Default.Favorite) { onPage(PhonePage.LikedSongs) } }
            item { LibraryShortcut(stringResource(R.string.nav_recents), PlayerIcons.Clock) { onPage(PhonePage.History) } }
            if (hasCollections) item { LibraryShortcut(stringResource(R.string.nav_all_saved), PlayerIcons.Star) { onPage(PhonePage.Collections) } }
            item { LibraryShortcut(stringResource(R.string.nav_my_downloads), PlayerIcons.Downloads) { onPage(PhonePage.Downloads) } }
            item { LibraryShortcut(stringResource(R.string.nav_local_music), PlayerIcons.Note) { onPage(PhonePage.Files) } }
            item { LibraryShortcut(stringResource(R.string.media_favorites), PlayerIcons.StarFilled) { onPage(PhonePage.Favorites) } }
            if (hasCloud) item { LibraryShortcut(stringResource(R.string.nav_cloud_title), PlayerIcons.Cloud) { onPage(PhonePage.Cloud) } }
            if (coverFlowAvailable) item { LibraryShortcut("Cover Flow", PlayerIcons.CoverFlow, onOpenCoverFlow) }
        }
    }
}

@Composable
private fun LibraryShortcut(title: String, icon: ImageVector, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = ContinuousGlassShape(15.dp)
    Column(
        Modifier.width(130.dp).tvFocusableSurface(shape = shape, onClick = onClick)
            .background(colors.onSurface.copy(.085f), shape)
            .padding(horizontal = 6.dp, vertical = 15.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(icon, null, Modifier.size(28.dp), tint = colors.primary)
        Text(
            title, fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, color = colors.onSurface,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}
