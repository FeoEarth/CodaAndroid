// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

@Composable
internal fun TopSongs(report: ListeningReport, model: CodaModel) {
    val songs = report.songs.take(10)
    val tracks = songs.map { it.item }
    val accent = MaterialTheme.colorScheme.primary
    val play = stringResource(R.string.lr_play)
    ReportCard(stringResource(R.string.lr_top_songs), padding = 0.dp, action = {
        Row(Modifier.heightIn(min = 32.dp).clip(CircleShape).background(accent.copy(.14f))
            .tvControlOutline().clickable(role = Role.Button) { model.play(tracks, 0) }.padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Icon(PlayerIcons.Play, null, Modifier.size(16.dp), tint = accent)
            Text(play, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = accent)
        }
    }) {
        Column {
            songs.forEachIndexed { index, song ->
                ReportSongRow(index + 1, song) { model.play(tracks, index) }
                if (index < songs.lastIndex) HorizontalDivider(
                    Modifier.padding(start = if (index == 0) 116.dp else 96.dp),
                    color = MaterialTheme.colorScheme.onSurface.copy(.10f))
            }
        }
    }
}

@Composable
private fun ReportSongRow(rank: Int, song: ReportRank<Track>, play: () -> Unit) {
    val featured = rank == 1
    val accent = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth().tvControlOutline().clickable(role = Role.Button, onClickLabel = stringResource(R.string.lr_play), onClick = play)
        .padding(horizontal = 16.dp, vertical = if (featured) 14.dp else 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(rank.toString(), Modifier.width(28.dp), fontFamily = reportDigits, fontSize = if (featured) 22.sp else 16.sp,
            textAlign = TextAlign.Center, fontWeight = FontWeight.Bold, color = if (rank <= 3) accent else secondary)
        Artwork(song.item, Modifier.size(if (featured) 64.dp else 44.dp), radius = if (featured) 12.dp else 8.dp,
            pixels = if (featured) 240 else 128, continuous = true)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            if (featured) Text(stringResource(R.string.lr_favorite), fontSize = 11.sp, lineHeight = 14.sp,
                fontWeight = FontWeight.Bold, color = accent)
            Text(song.item.title, fontSize = 17.sp, lineHeight = 22.sp,
                fontWeight = if (featured) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(song.item.artist, fontSize = 13.sp, lineHeight = 17.sp, color = secondary,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Column(Modifier.widthIn(max = 94.dp), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(R.string.lr_count, song.plays), fontSize = 15.sp, lineHeight = 20.sp,
                fontWeight = FontWeight.SemiBold, textAlign = TextAlign.End)
            Text(song.ms.reportDuration(), fontSize = 12.sp, lineHeight = 16.sp, color = secondary, textAlign = TextAlign.End)
        }
    }
}

@Composable
private fun ReportGrid(count: Int, minimum: Dp, gap: Dp, cell: @Composable (Int) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = ((maxWidth + gap) / (minimum + gap)).toInt().coerceAtLeast(1)
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            for (start in 0 until count step columns) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    repeat(columns) { i ->
                        Box(Modifier.weight(1f)) { if (start + i < count) cell(start + i) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun TopArtists(report: ListeningReport, model: CodaModel) {
    ReportCard(stringResource(R.string.lr_top_artists)) {
        ReportGrid(report.artists.size.coerceAtMost(6), 92.dp, 16.dp) { index ->
            val artist = report.artists[index]
            val tracks = report.artistTracks.getValue(artist.item)
            val coverUrl = report.artistCover(artist.item)
            val cover = tracks.firstOrNull { it.artwork == coverUrl } ?: tracks.first()
            Column(Modifier.fillMaxWidth().tvControlOutline().clickable(role = Role.Button, onClickLabel = stringResource(R.string.lr_play)) {
                model.play(tracks, 0)
            }, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box {
                    Artwork(cover, Modifier.size(72.dp), radius = 12.dp, pixels = 240, continuous = true)
                    Box(Modifier.align(Alignment.BottomEnd).size(22.dp)
                        .background(if (index < 3) MaterialTheme.colorScheme.primary else Color.Gray, CircleShape)
                        .border(2.dp, MaterialTheme.colorScheme.background, CircleShape), contentAlignment = Alignment.Center) {
                        Text((index + 1).toString(), color = Color.White, fontSize = 11.sp, lineHeight = 14.sp,
                            fontWeight = FontWeight.Bold)
                    }
                }
                Text(artist.item, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 20.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(stringResource(R.string.lr_count, artist.plays) + " · " + artist.ms.reportDuration(),
                    fontSize = 12.sp, lineHeight = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun PlatformShares(report: ListeningReport) {
    val styles = LocalPlatformStyles.current
    val local = MaterialTheme.colorScheme.primary
    val colors = report.providers.mapIndexed { index, (provider, _) ->
        if (provider == null) local else {
            val style = styles[provider.sourceId]
            style?.palette?.firstOrNull() ?: style?.preset?.brand ?: PlatformPresets.resolve(provider.sourceId)?.brand
                ?: Color.hsv((210f + index * 137.5f) % 360f, .66f, .82f)
        }
    }
    val fractions = report.providers.map { it.value.toFloat() / report.totalMs }
    ReportCard(stringResource(R.string.lr_platforms)) {
        Canvas(Modifier.fillMaxWidth().height(14.dp).clip(CircleShape)) {
            val gap = minOf(3.dp.toPx(), size.width / (2 * fractions.size))
            var space = size.width - gap * (fractions.size - 1)
            val minimum = minOf(4.dp.toPx(), space / fractions.size)
            var x = 0f
            var remaining = 1f
            fractions.forEachIndexed { index, fraction ->
                val width = if (index == fractions.lastIndex) space else
                    (space * fraction / remaining.coerceAtLeast(fraction)).coerceIn(minimum,
                        (space - minimum * (fractions.lastIndex - index)).coerceAtLeast(minimum))
                drawRect(colors[index], Offset(x, 0f), Size(width, size.height))
                x += width + gap
                space -= width
                remaining -= fraction
            }
        }
        ReportGrid(report.providers.size, 150.dp, 8.dp) { index ->
            val provider = report.providers[index].key
            val label = provider?.let { LocalPlatformStyles.current[it.sourceId]?.shortName ?: it.label }
                ?: stringResource(R.string.lr_local)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Spacer(Modifier.size(10.dp).background(colors[index], CircleShape))
                Text(label, Modifier.weight(1f, fill = false), fontSize = 15.sp, fontWeight = FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(stringResource(R.string.lr_percent, (fractions[index] * 100).roundToInt()), fontSize = 15.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
