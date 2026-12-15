// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Close
import androidx.compose.runtime.*

internal val LocalTrackDestination = compositionLocalOf<((CatalogEntry) -> Unit)?> { null }

internal data class TrackDestinations(
    val album: CatalogEntry?, val artists: List<CatalogEntry>, val similar: Boolean,
)

@Composable
internal fun rememberTrackDestinations(track: Track): TrackDestinations {
    val installed by PluginHub.installed.collectAsState()
    return remember(track, installed) {
        val provider = track.libraryProvider
        fun has(member: String) = provider != null && PluginHub.supports(provider, "catalog@1", member)
        TrackDestinations(track.albumDestination(),
            if (has("getArtistDetail") || has("getArtistTracks")) track.artistDestinations() else emptyList(),
            has("getSimilarSongs"))
    }
}

private enum class TrackSection { Actions, Artists, Platforms }

@Composable
internal fun TrackActionsMenu(
    actions: CodaMenuState, visible: Boolean, model: CodaModel, track: Track, play: () -> Unit,
    intent: PlaybackIntent, versions: List<Track>?, localOptions: (() -> Unit)?, remove: (() -> Unit)?, removeLabel: String,
) {
    var favorite by remember(track.id) { mutableStateOf(false) }
    var similar by remember(track.id) { mutableStateOf(false) }
    var download by remember(track.id) { mutableStateOf<SongDownloadPrompt?>(null) }
    if (visible) {
        if (favorite) FavoriteSheet(model, track) { favorite = false }
        if (similar) SimilarSongsDialog(track, model) { similar = false }
        download?.let { SongDownloadDialog(model, track, it) { download = null } }
    }
    CodaMenu(actions, "歌曲操作", anchorVisible = visible) {
        val open = LocalTrackDestination.current
        val targets = rememberTrackDestinations(track)
        val artists = if (open != null) targets.artists else emptyList()
        val album = targets.album.takeIf { open != null }
        val platforms = if (versions == null || !track.canMatchPlaybackSource()) emptyList() else
            model.musicAccounts.searchProviders.filter { it != track.libraryProvider && PluginHub.supports(it, "search@1", "searchSongs") }
        var section by remember(track.id) { mutableStateOf(TrackSection.Actions) }
        fun view(entry: CatalogEntry) {
            actions.dismiss()
            open?.invoke(entry)
        }
        CompositionLocalProvider(LocalBoundedMenuText provides true) {
            if (section != TrackSection.Actions) {
                CodaMenuItem(if (section == TrackSection.Artists) "查看歌手" else "跨平台版本",
                    icon = Icons.AutoMirrored.Filled.ArrowBack) { section = TrackSection.Actions }
                CodaMenuDivider()
                if (section == TrackSection.Artists) artists.forEach { artist ->
                    CodaMenuItem(artist.title, icon = PlayerIcons.Artist) { view(artist) }
                } else SongPlatformOptions(model.catalogSearch, track, platforms, versions.orEmpty()) { version ->
                    actions.dismiss()
                    model.play(listOf(version), 0, intent = PlaybackIntent.Version)
                }
                return@CompositionLocalProvider
            }
            CodaMenuItem("播放", icon = PlayerIcons.Play) { actions.dismiss(); play() }
            CodaMenuItem("下一首播放", icon = PlayerIcons.Next) {
                actions.dismiss()
                model.queueControls.insert(track, intent, next = true)
            }
            CodaMenuItem("加入待播", icon = Icons.AutoMirrored.Filled.List) {
                actions.dismiss()
                model.queueControls.insert(track, intent, next = false)
            }
            CodaMenuDivider()
            FavoriteMenuItem(model, track) { actions.dismiss(); favorite = true }
            TrackDownloadActions(model, track, actions::dismiss) { download = it }
            if (album != null || artists.isNotEmpty() || platforms.isNotEmpty() || targets.similar || localOptions != null)
                CodaMenuDivider()
            if (album != null) CodaMenuItem("查看专辑", icon = PlayerIcons.AlbumList, subtitle = album.title) { view(album) }
            if (artists.isNotEmpty()) CodaMenuItem("查看歌手", icon = PlayerIcons.Artist, subtitle = artists.singleOrNull()?.title) {
                if (artists.size == 1) view(artists.single()) else section = TrackSection.Artists
            }
            if (platforms.isNotEmpty()) CodaMenuItem("跨平台版本", icon = PlayerIcons.SourceSliders) {
                section = TrackSection.Platforms
            }
            if (targets.similar) CodaMenuItem("相似歌曲", icon = PlayerIcons.Note) { actions.dismiss(); similar = true }
            if (localOptions != null) CodaMenuItem("歌曲信息", icon = PlayerIcons.Note) { actions.dismiss(); localOptions() }
            val share = remember(track) { SongShare.from(track) }
            if (share != null) {
                CodaMenuDivider()
                SongShareActions(share, actions::dismiss)
            }
            if (remove != null) {
                CodaMenuDivider()
                CodaMenuItem(removeLabel, icon = Icons.Default.Close, destructive = true) { actions.dismiss(); remove() }
            }
        }
    }
}

@Composable
private fun SongPlatformOptions(
    search: AggregateSearch, track: Track, platforms: List<MusicProvider>, known: List<Track>, play: (Track) -> Unit,
) {
    val current = track.libraryProvider ?: return
    CurrentPlatformItem(current)
    platforms.forEach { provider ->
        key(track.id, provider, PluginHub.revision(provider)) {
            val initial = remember(track, known) {
                known.firstOrNull { it.libraryProvider == provider && PlaybackIdentity.matches(track, it) }
                    ?: playbackVersions.version(track, provider)
            }
            PlatformMatchItem(provider, initial, "暂无相同录音", { it.album.ifBlank { it.title } },
                { search.versions(track, listOf(provider)).firstOrNull() }, play)
        }
    }
}
