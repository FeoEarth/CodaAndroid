// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal fun detailPlatforms(
    entry: CatalogEntry, providers: List<MusicProvider>,
    supports: (MusicProvider, String, String) -> Boolean = PluginHub::supports,
): List<MusicProvider> {
    if (entry.kind != CatalogKind.Albums && entry.kind != CatalogKind.Artists) return emptyList()
    return (listOf(entry.provider) + providers.filter { provider ->
        provider != entry.provider && supports(provider, "search@1", "search${entry.kind.name}") &&
            if (entry.kind == CatalogKind.Albums) supports(provider, "catalog@1", "getAlbumDetail")
            else supports(provider, "catalog@1", "getArtistDetail") || supports(provider, "catalog@1", "getArtistTracks")
    }).distinct()
}

@Composable
internal fun CollectionPlatformOptions(
    providers: List<MusicProvider>, search: AggregateSearch, entry: CatalogEntry, details: CollectionDetails? = null,
    known: List<CatalogEntry> = emptyList(), replace: (CatalogEntry) -> Unit,
) {
    val album = entry.kind == CatalogKind.Albums
    val page by produceState<CatalogEntry?>(null, entry, details) {
        value = if (!album || details == null) entry else withContext(Dispatchers.Default) {
            val credit = details.subtitle.orEmpty().ifBlank { entry.subtitle }.ifBlank {
                details.tracks.mapNotNull { LyricMatching.artists(it).firstOrNull()?.name }
                    .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key.orEmpty()
            }
            entry.copy(subtitle = credit, trackCount = details.confirmedTrackCount ?: entry.trackCount)
        }
    }
    CurrentPlatformItem(entry.provider)
    val target = page ?: return
    val identity = remember(target) { SearchIdentity.collection(target) }
    providers.filterNot { it == entry.provider }.forEach { provider ->
        key(provider, target, PluginHub.revision(provider)) {
            val initial = remember(known, identity) {
                known.firstOrNull { candidate -> candidate.provider == provider && identity != null &&
                    SearchIdentity.collection(candidate)?.matches(identity) == true }
            }
            val cached = remember(search) { search.pageMatches.get(target, provider) }
            val missing = if (album) "暂无此专辑" else "暂无此歌手"
            val found = initial ?: cached?.page
            if (identity == null || cached != null && found == null) {
                CodaMenuItem(provider.label, mark = PlatformMarks[provider],
                    subtitle = if (identity == null) "缺少匹配信息" else missing, enabled = false) {}
            } else PlatformMatchItem(provider, found, missing, { it.title }, {
                search.pageMatches.find(target, provider) { search.versions(target, listOf(provider)).firstOrNull() }
            }, replace)
        }
    }
}

@Composable
internal fun CurrentPlatformItem(provider: MusicProvider) {
    CodaMenuItem(provider.label, selected = true, subtitle = "当前平台", enabled = false) {}
}

/** Only a selection may trigger a lookup. Closing the popup revokes the navigation request. */
@Composable
internal fun <T : Any> PlatformMatchItem(
    provider: MusicProvider, initial: T?, missing: String, title: (T) -> String,
    lookup: suspend () -> T?, select: (T) -> Unit,
) {
    val enabled = LocalMenuEnabled.current
    val currentEnabled by rememberUpdatedState(enabled)
    var attempt by remember { mutableIntStateOf(0) }
    var outcome by remember { mutableStateOf<Result<T?>?>(null) }
    val onFound by rememberUpdatedState(select)
    val pending = attempt != 0 && outcome == null
    val found = outcome?.getOrNull() ?: initial
    val failed = outcome?.isFailure == true
    LaunchedEffect(attempt, enabled) {
        if (pending && enabled) {
            val revision = PluginHub.revision(provider)
            val response = runRequest { lookup() }
            currentCoroutineContext().ensureActive()
            if (currentEnabled && revision == PluginHub.revision(provider)) {
                outcome = response
                response.getOrNull()?.let(onFound)
            } else attempt = 0
        }
    }
    val status = when {
        pending -> "匹配中…"
        found != null -> title(found)
        failed -> "匹配失败，点按重试"
        outcome != null -> missing
        else -> "点按匹配"
    }
    CodaMenuItem(provider.label, selected = false, mark = PlatformMarks[provider], subtitle = status,
        enabled = !pending && (outcome == null || found != null || failed)) {
        if (found != null) onFound(found)
        else {
            outcome = null
            attempt++
        }
    }
}
