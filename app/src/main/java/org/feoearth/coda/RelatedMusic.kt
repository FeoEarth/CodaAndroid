package org.feoearth.coda

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class SimilarArtistState {
    private val request = Mutex()
    var content by mutableStateOf(DiscoveryState(loading = true))
        private set

    suspend fun load(fetch: suspend () -> List<CatalogEntry>) = request.withLock {
        if (!content.loading) return@withLock
        content = runRequest { fetch() }.fold(
            onSuccess = { DiscoveryState(entries = it) },
            onFailure = { DiscoveryState(error = it.message ?: "相似歌手加载失败") },
        )
    }

    fun retry() { content = DiscoveryState(loading = true) }
}

@Composable
private fun SimilarArtistState.observe(entry: CatalogEntry): DiscoveryState {
    if (content.loading && LocalPhoneTabVisible.current) LaunchedEffect(this, entry) {
        load {
            runInterruptible(Dispatchers.IO) {
                entry.provider.requirePlatform().call("catalog@1", "getSimilarArtists", entry.scriptItem())
                    .checkedScriptRows().scriptEntries(entry.provider, CatalogKind.Artists)
            }
        }
    }
    return content
}

@Composable
internal fun SimilarArtistShelf(
    entry: CatalogEntry, related: SimilarArtistState, wide: Boolean, open: (CatalogEntry) -> Unit, more: () -> Unit,
) {
    val state = related.observe(entry)
    if (state.entries.isEmpty() && !state.loading && state.error == null) return
    val inset = catalogInset(wide)
    Column(Modifier.padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        CatalogSectionHeader(ArtistSection.Similar.title, Modifier.padding(start = inset), more)
        if (state.entries.isEmpty()) FeedStatus(state.loading, state.error != null, "", related::retry)
        else LazyRow(contentPadding = PaddingValues(horizontal = inset), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            items(state.entries, key = CatalogEntry::searchKey) { CatalogCoverCard(it, Modifier.width(96.dp), open) }
        }
    }
}

@Composable
internal fun SimilarArtistsPage(
    entry: CatalogEntry, related: SimilarArtistState, bottom: Dp, wide: Boolean, open: (CatalogEntry) -> Unit,
) {
    val state = related.observe(entry)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val width = maxWidth
        LazyColumn(contentPadding = PaddingValues(top = 16.dp, bottom = bottom + 16.dp)) {
            if (state.entries.isEmpty()) item {
                FeedStatus(state.loading, state.error != null, "暂无相似歌手", related::retry)
            }
            else catalogGrid(state.entries, width, catalogInset(wide), open)
        }
    }
}

@Composable
internal fun SimilarSongsDialog(track: Track, model: CodaModel, dismiss: () -> Unit) {
    val open = LocalTrackDestination.current
    val navigate: ((CatalogEntry) -> Unit)? = open?.let { destination ->
        { entry -> dismiss(); destination(entry) }
    }
    androidx.compose.runtime.CompositionLocalProvider(LocalTrackDestination provides navigate) {
        SimilarSongsContent(track, model, dismiss)
    }
}

@Composable
private fun SimilarSongsContent(track: Track, model: CodaModel, dismiss: () -> Unit) {
    var revision by remember(track.id) { mutableIntStateOf(0) }
    val state by produceState<DiscoveryState>(DiscoveryState(loading = true), track.id, revision) {
        value = DiscoveryState(loading = true)
        value = try {
            val tracks = withContext(Dispatchers.IO) {
                track.playbackProvider?.scriptPlatform()?.let {
                    it.optional("catalog@1", "getSimilarSongs", track.scriptSong(), 20).scriptTracks(it.provider)
                } ?: unsupportedPlatform()
            }
            DiscoveryState(tracks = tracks)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            DiscoveryState(error = error.localizedMessage ?: "相似歌曲加载失败")
        }
    }
    val window = LocalWindowInfo.current.containerSize
    val tablet = with(LocalDensity.current) { TabletBrowseLayout.forWindow(window.width.toDp(), window.height.toDp()) }
    val provider = track.playbackProvider
    if (tablet == null && provider != null) {
        TrackCodaOverlayVisibility()
        CodaThemedDialog(dismiss, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            CodaMenuHost(Modifier.fillMaxSize(), isolateScene = true) {
                RecommendedSongs(model, provider, "相似歌曲", "返回", state, 0.dp,
                    Modifier.fillMaxSize().navigationBarsPadding(), "similar:${track.id}", dismiss, { revision++ })
            }
        }
        return
    }
    LiquidGlassAlertDialog(
        onDismissRequest = dismiss,
        title = "相似歌曲",
        maxWidth = 420.dp,
        actions = listOf(
            LiquidDialogAction("关闭", LiquidDialogActionRole.Cancel, onClick = dismiss),
        ),
    ) {
        if (state.tracks.isEmpty()) FeedStatus(state.loading, state.error != null, "暂无相似歌曲") { revision++ }
        else LazyColumn(Modifier.heightIn(max = 380.dp)) {
            itemsIndexed(state.tracks, key = { _, item -> item.id }) { index, item ->
                TrackRow(item, model, play = { model.play(state.tracks, index); dismiss() })
            }
        }
    }
}
