// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.ui.res.stringResource
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.StartOffset
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

// Coda's shared cover and track layout metrics from DesignSystem/Theme.swift.
internal val CatalogCoverSize = 178.dp
internal val CatalogCoverRadius = 22.dp

internal fun catalogInset(wide: Boolean) = if (wide) 24.dp else 20.dp

internal fun dateOf(timestamp: Long): LocalDate? =
    timestamp.takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).atOffset(ZoneOffset.UTC).toLocalDate() }

internal val CatalogEntry.isEPOrSingle: Boolean
    get() {
        val type = releaseType.orEmpty().lowercase(Locale.ROOT)
        return when {
            "ep" in type || "single" in type || "单曲" in type -> true
            "album" in type || "专辑" in type -> false
            else -> trackCount == 1
        }
    }

internal fun playCountText(count: Long): String = when {
    count >= 1_000_000 -> String.format(Locale.ROOT, "%.1fM", count / 1_000_000.0)
    count >= 1_000 -> String.format(Locale.ROOT, "%.1fK", count / 1_000.0)
    else -> count.toString()
}

private fun homePlayCount(count: Long): String = if (Locale.getDefault().language == "zh") when {
    count >= 100_000_000 -> String.format(Locale.ROOT, "%.1f亿", count / 100_000_000.0)
    count >= 10_000 -> String.format(Locale.ROOT, "%.1f万", count / 10_000.0)
    else -> count.toString()
} else when {
    count >= 1_000_000_000 -> String.format(Locale.ROOT, "%.1fB", count / 1_000_000_000.0)
    count >= 10_000 -> playCountText(count)
    else -> count.toString()
}

@Composable
internal fun CatalogSectionHeader(title: String, modifier: Modifier = Modifier, open: (() -> Unit)? = null) {
    Row(
        modifier.then(if (open == null) Modifier else Modifier.tvControlOutline().clickable(null, pressIndication(PressFeedback.Header),
            role = Role.Button, onClick = open)).heightIn(min = 44.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.semantics { heading() }, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        if (open != null) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(17.dp),
            tint = MaterialTheme.colorScheme.primary)
    }
}

@Composable
internal fun CatalogBackBar(origin: String, title: String? = null, back: () -> Unit) {
    if (LocalWideBrowse.current) {
        if (title != null) Text(title, Modifier.fillMaxWidth().padding(horizontal = TabletSideInset, vertical = 8.dp),
            fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        return
    }
    if (title == null) {
        Box(Modifier.fillMaxWidth().heightIn(min = 44.dp)) {
            catalogBackButton(origin, back, Modifier.align(Alignment.CenterStart))
        }
    } else BoxWithConstraints(Modifier.fillMaxWidth()) {
        val showOrigin = maxWidth >= 360.dp
        CenteredActionToolbar(
            title = title,
            modifier = Modifier.fillMaxWidth(),
            minHeight = 44.dp,
            fontSize = 17.sp,
            fontWeight = FontWeight.SemiBold,
            start = { catalogBackButton(origin, back, showOrigin = showOrigin) },
            end = {},
        )
    }
}

@Composable
internal fun catalogBackButton(
    origin: String, back: () -> Unit, modifier: Modifier = Modifier, showOrigin: Boolean = true,
) {
    CompatibleGlassSurface(modifier.padding(horizontal = 4.dp), scene = inlineGlassScene, interactive = true) {
        Row(Modifier.clip(CircleShape).tvControlOutline(CircleShape).clickable(role = Role.Button, onClick = back)
            .heightIn(min = 40.dp).widthIn(min = 40.dp, max = 132.dp).padding(horizontal = 7.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, stringResource(R.string.nav_back), Modifier.size(26.dp), tint = MaterialTheme.colorScheme.primary)
            if (showOrigin && origin.isNotBlank()) Text(origin, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
internal fun CatalogCoverCard(
    entry: CatalogEntry,
    modifier: Modifier,
    open: (CatalogEntry) -> Unit,
    subtitle: String? = null,
    reserveTitleSpace: Boolean = false,
    homeStyle: Boolean = false,
    reserveSubtitleSpace: Boolean = false,
    versions: (@Composable () -> Unit)? = null,
    showVersions: (() -> Unit)? = null,
    coverRadius: Dp = CatalogCoverRadius,
) {
    val artist = entry.kind == CatalogKind.Artists
    val visibleEntry = remember(entry) {
        entry.copy(title = entry.title.safeDisplayText().orEmpty(), subtitle = entry.subtitle.safeDisplayText().orEmpty())
    }
    val coverTrack = remember(visibleEntry) { visibleEntry.displayTrack() }
    val visibleSubtitle = remember(subtitle) { subtitle.safeDisplayText().orEmpty() }
    val card = pressIndication(PressFeedback.Card)
    val bounds = (if (homeStyle) modifier else modifier.clip(RoundedCornerShape(8.dp))).tvControlOutline()
    Column(
        if (showVersions == null || homeStyle) bounds.clickable(null, card, role = Role.Button) { open(entry) }
        else bounds.combinedClickable(null, card, onClick = { open(entry) }, role = Role.Button,
            onLongClickLabel = "跨平台版本", onLongClick = showVersions),
        horizontalAlignment = if (artist) Alignment.CenterHorizontally else Alignment.Start,
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
            Artwork(coverTrack, Modifier.fillMaxSize(), coverRadius, circular = artist, continuous = homeStyle)
            versions?.invoke()
            if (homeStyle) Box(Modifier.matchParentSize().border(
                .5.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = .08f), if (artist) CircleShape else ContinuousArtworkShape(coverRadius),
            ))
            if (entry.kind == CatalogKind.Playlists && entry.playCount > 0) {
                Row(
                    Modifier.align(Alignment.TopEnd).padding(8.dp).clip(CircleShape)
                        .background(Color.Black.copy(alpha = .45f)).padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(PlayerIcons.Play, null, Modifier.size(8.dp), tint = Color.White)
                    Text(if (homeStyle) homePlayCount(entry.playCount) else playCountText(entry.playCount),
                        color = Color.White, fontSize = if (homeStyle) 11.sp else 10.sp,
                        lineHeight = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        val titleLines = if (artist) 1 else 2
        Text(visibleEntry.title, Modifier.padding(top = 8.dp), fontSize = 17.sp, lineHeight = 22.sp,
            fontWeight = if (artist) FontWeight.SemiBold else FontWeight.Medium,
            minLines = if (reserveTitleSpace) titleLines else 1,
            maxLines = titleLines, overflow = TextOverflow.Ellipsis)
        if (reserveSubtitleSpace || visibleSubtitle.isNotBlank()) Text(
            visibleSubtitle, Modifier.padding(top = 8.dp), fontSize = 13.sp, lineHeight = 17.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

internal fun catalogColumnCount(width: Dp, inset: Dp, minimumCardWidth: Dp): Int =
    ((width - inset * 2 + 16.dp) / (minimumCardWidth + 16.dp)).toInt().coerceAtLeast(2)

internal fun LazyListScope.catalogGrid(
    entries: List<CatalogEntry>,
    width: Dp,
    inset: Dp,
    open: (CatalogEntry) -> Unit,
    artistSize: Dp? = null,
    reserveTitleSpace: Boolean = false,
    card: (@Composable (CatalogEntry, Modifier) -> Unit)? = null,
    minimumCardWidth: Dp = CatalogCoverSize,
    animateChanges: Boolean = false,
    subtitle: (CatalogEntry) -> String? = { null },
) {
    val columns = catalogColumnCount(width, inset, minimumCardWidth)
    val rowCount = (entries.size + columns - 1) / columns
    val rowKeys = stableCatalogRowKeys(entries, columns)
    items(rowCount, key = { row -> rowKeys[row] }) { row ->
        val motion = if (animateChanges && !LocalReducedMotion.current) Modifier.animateItem(
            fadeInSpec = tween(170), fadeOutSpec = tween(110), placementSpec = tween(200),
        ) else Modifier
        Row(motion.fillMaxWidth().padding(horizontal = inset).padding(bottom = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            repeat(columns) { column ->
                val entry = entries.getOrNull(row * columns + column)
                when {
                    entry == null -> Spacer(Modifier.weight(1f))
                    card != null -> card(entry, Modifier.weight(1f))
                    entry.kind == CatalogKind.Artists && artistSize != null ->
                        Box(Modifier.weight(1f), contentAlignment = Alignment.TopCenter) {
                            CatalogCoverCard(entry, Modifier.width(artistSize), open)
                        }
                    else -> CatalogCoverCard(entry, Modifier.weight(1f), open, subtitle(entry), reserveTitleSpace)
                }
            }
        }
    }
}

internal fun stableCatalogRowKeys(entries: List<CatalogEntry>, columns: Int): List<String> {
    require(columns > 0)
    val identities = entries.chunked(columns).map { row ->
        buildString {
            append("catalog-row:")
            row.forEach { entry ->
                val identity = entry.searchKey()
                append(identity.length).append(':').append(identity)
            }
        }
    }
    return stableLazyKeys(identities)
}

internal fun stableTrackColumnKeys(tracks: List<Track>, rowsPerColumn: Int): List<String> {
    require(rowsPerColumn > 0)
    val identities = tracks.chunked(rowsPerColumn).map { column ->
        buildString {
            append("song-column:")
            column.forEach { track ->
                append(track.id.length).append(':').append(track.id)
            }
        }
    }
    return stableLazyKeys(identities)
}

@Composable
internal fun CatalogTrackShelf(
    tracks: List<Track>, model: CodaModel, wide: Boolean, rowsPerColumn: Int = 7, fixedColumnWidth: Dp? = null,
    searchVersions: Map<String, List<Track>>? = null, showDividers: Boolean = true, aggregateSearch: Boolean = false,
    footer: (@Composable () -> Unit)? = null,
) {
    val inset = catalogInset(wide) - 12.dp
    val playbackIntent = if (aggregateSearch) PlaybackIntent.Aggregate else PlaybackIntent.Normal
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val available = maxWidth - inset * 2
        val columnWidth = when {
            fixedColumnWidth != null -> minOf(available, fixedColumnWidth)
            wide && maxWidth >= 700.dp -> (available - 24.dp) / 2
            wide -> available
            else -> available - 20.dp
        }
        LazyRow(
            contentPadding = PaddingValues(horizontal = inset),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            val columnKeys = stableTrackColumnKeys(tracks, rowsPerColumn)
            items(columnKeys.size, key = { column -> columnKeys[column] }) { column ->
                val first = column * rowsPerColumn
                val end = (first + rowsPerColumn).coerceAtMost(tracks.size)
                Column(Modifier.width(columnWidth.coerceAtLeast(1.dp))) {
                    for (index in first until end) {
                        TrackRow(tracks[index], model, { model.play(tracks, index, intent = playbackIntent) }, libraryStyle = true,
                            playbackIntent = playbackIntent, searchVersions = searchVersions?.get(tracks[index].id).orEmpty().takeIf { searchVersions != null })
                        if (showDividers && index + 1 < end) CatalogTrackDivider()
                    }
                }
            }
            if (footer != null) item(key = "song-shelf-footer") { footer() }
        }
    }
}

internal fun LazyListScope.catalogTrackList(
    tracks: List<Track>, model: CodaModel, width: Dp, wide: Boolean, remove: ((Track) -> Unit)? = null,
    ranks: Map<String, ChartRank> = emptyMap(),
    source: Long = 0,
    searchVersions: Map<String, List<Track>>? = null, aggregateSearch: Boolean = false,
    removeLabel: String = "从歌单移除", showProvider: Boolean = false,
) {
    val playbackIntent = if (aggregateSearch) PlaybackIntent.Aggregate else PlaybackIntent.Normal
    val columns = if (wide && width >= 700.dp) 2 else 1
    val rows = (tracks.size + columns - 1) / columns
    val inset = catalogInset(wide) - 12.dp
    items(rows, key = { "track:$it:${tracks[it].id}" }, contentType = { "track" }) { row ->
        Row(Modifier.fillMaxWidth().padding(horizontal = inset), horizontalArrangement = Arrangement.spacedBy(32.dp)) {
            repeat(columns) { column ->
                val index = row + rows * column
                val track = tracks.getOrNull(index)
                if (track == null) Spacer(Modifier.weight(1f))
                else Column(Modifier.weight(1f)) {
                    TrackRow(track, model, { model.play(tracks, index, source, playbackIntent) },
                        playbackIntent = playbackIntent, remove = remove?.let { action -> { action(track) } }, removeLabel = removeLabel, libraryStyle = true,
                        showProvider = showProvider, rank = ranks[track.id], searchVersions = searchVersions?.get(track.id).orEmpty().takeIf { searchVersions != null })
                    if (row + 1 < rows && index + 1 < tracks.size) CatalogTrackDivider()
                }
            }
        }
    }
}

@Composable
internal fun TrackChartRank(rank: ChartRank, homeStyle: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val change = rank.previous?.minus(rank.position)
    val direction = rank.growth ?: change?.toDouble() ?: 0.0
    val note = when {
        rank.growth != null -> java.text.NumberFormat.getNumberInstance().apply { maximumFractionDigits = 1 }
            .format(kotlin.math.abs(rank.growth)) + "%"
        rank.previous == 0 -> "NEW"
        change == null || change == 0 -> "—"
        else -> kotlin.math.abs(change).toString()
    }
    val marker = if (rank.previous == 0) "" else when {
        direction > 0 -> "▴"
        direction < 0 -> "▾"
        else -> ""
    }
    val tint = when {
        rank.previous == 0 -> colors.primary
        direction > 0 -> CodaRed
        direction < 0 -> if (homeStyle) Color(0xFF34C759) else Color(0xFF278555)
        else -> colors.onSurfaceVariant
    }
    if (homeStyle) {
        Column(Modifier.width(HomeChartRankWidth), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(rank.position.toString(), fontSize = 13.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium,
                color = if (rank.position <= 3) Color.Red else colors.onSurfaceVariant,
                style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"))
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                if (marker.isNotEmpty()) Text(marker, fontSize = 7.sp, lineHeight = 10.sp, color = tint)
                val isNew = rank.previous == 0 && rank.growth == null
                Text(note, fontSize = if (isNew) 9.sp else 10.sp, lineHeight = 12.sp,
                    fontWeight = if (isNew) FontWeight.SemiBold else FontWeight.Normal, color = tint,
                    style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"), maxLines = 1)
            }
        }
    } else {
        Column(Modifier.widthIn(min = 30.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(rank.position.toString(), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(marker + note, fontSize = 10.sp, color = tint)
        }
    }
}

@Composable
internal fun CatalogTrackDivider() {
    HorizontalDivider(Modifier.padding(start = 72.dp, end = 12.dp),
        thickness = Dp.Hairline, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .09f))
}

@Composable
internal fun PlayingIndicator(playing: Boolean, modifier: Modifier = Modifier, tint: Color = MaterialTheme.colorScheme.primary) {
    val motion = if (playing && LocalPhoneTabVisible.current && !LocalPlayerCoversHome.current && !LocalReducedMotion.current) {
        rememberInfiniteTransition(label = "Playing indicator")
    } else null
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.Bottom) {
        repeat(4) { index ->
            val scale = motion?.animateFloat(.25f, 1f, infiniteRepeatable(
                tween(320 + index * 53), repeatMode = RepeatMode.Reverse, initialStartOffset = StartOffset(index * 87),
            ), label = "Playback bar")
            Spacer(Modifier.size(2.dp, 12.dp).graphicsLayer {
                scaleY = scale?.value ?: (.38f + (index % 3) * .21f)
                transformOrigin = TransformOrigin(.5f, 1f)
            }.background(tint, RoundedCornerShape(1.dp)))
        }
    }
}
