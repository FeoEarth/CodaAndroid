// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Preserve provider order for ties and undated rows. The newest occurrence owns the metadata. */
internal fun recentSongs(states: List<ListeningState>): List<Track> {
    val entries = states.flatMap { it.entries }
    return entries.sortedByDescending { it.playedAtMillis }
        .distinctBy { it.track.id }.map(ListeningEntry::track)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibraryRecents(
    model: CodaModel, online: Boolean, platform: MusicProvider?, bottom: Dp, showBack: Boolean,
    back: () -> Unit, onPage: (PhonePage, MusicProvider?) -> Unit,
) {
    val providers = model.musicAccounts.providers.filter { it.hasOnlineHistory }
    val sources = if (online) providers.filter { platform == null || platform == it } else emptyList()
    val local = sources.isEmpty()
    val visible = LocalPhoneTabVisible.current
    val session = model.subscriptionSessionVersion
    fun request(refresh: Boolean) {
        sources.forEach { model.loadListening(ListeningPeriod.Recent, it, refresh = refresh) }
    }
    LaunchedEffect(visible, sources, session) { if (visible && !local) request(false) }
    val states = sources.map { model.listeningContent(ListeningPeriod.Recent, it) }
    val tracks = if (local) model.history else remember(states) { recentSongs(states) }
    val loading = if (local) !model.localLibraryLoaded else states.any { it.loading }
    val failed = if (local) model.localLibraryLoadFailed else states.all { it.error }
    val title = stringResource(R.string.nav_recents)
    val origin = stringResource(R.string.nav_library)
    val label = if (local) stringResource(R.string.nav_local) else platform?.label ?: stringResource(R.string.nav_all_online)
    val owner = if (local) "library:History" else "library:OnlineHistory/" + (platform?.sourceId ?: "all")
    var confirming by remember(local) { mutableStateOf(false) }
    if (confirming && visible && local) {
        LiquidGlassAlertDialog({ confirming = false }, stringResource(R.string.nav_clear_recents),
            stringResource(R.string.nav_clear_prompt), listOf(
                LiquidDialogAction(stringResource(R.string.nav_cancel), LiquidDialogActionRole.Cancel) { confirming = false },
                LiquidDialogAction(stringResource(R.string.nav_clear), LiquidDialogActionRole.Destructive) {
                    confirming = false
                    model.clearHistory()
                },
            ))
    }
    Column(Modifier.widthIn(max = 700.dp).fillMaxSize()) {
        if (showBack) CatalogBackBar(origin, title, back)
        else Box(Modifier.padding(horizontal = catalogInset(false))) { PageTitle(title) }
        if (providers.isNotEmpty()) {
            CollectionPlatformFilterRow(providers, if (local) null else platform ?: providers.singleOrNull(), catalogInset(false),
                allTitle = if (providers.size > 1) stringResource(R.string.nav_all_online) else null,
                allSelected = !local && platform == null,
                leading = {
                    CodaFilter(local, { if (!local) onPage(PhonePage.History, null) }) {
                        Text(stringResource(R.string.nav_local))
                    }
                }) { selected ->
                if (local || platform != selected) onPage(PhonePage.OnlineHistory, selected)
            }
        }
        val content: @Composable () -> Unit = {
            SongCollectionPanel(model, tracks, null, label + " · " + stringResource(R.string.nav_song_count, tracks.size),
                stringResource(R.string.nav_recent_search), bottom, loading, failed && local, model::retryLibrary,
                showProvider = local || sources.size > 1,
                emptyContent = {
                    if (!failed) {
                        Column(Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Icon(PlayerIcons.Clock, null, Modifier.size(36.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(stringResource(R.string.nav_recent_empty), style = MaterialTheme.typography.titleMedium)
                            if (local) MutedText(label)
                            else TextButton({ request(true) }) { Text(stringResource(R.string.nav_refresh)) }
                        }
                    }
                },
                filters = {
                    states.forEachIndexed { i, state ->
                        if (state.error) Row(Modifier.fillMaxWidth().padding(horizontal = catalogInset(false)),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.nav_recent_failed, sources[i].label), Modifier.weight(1f))
                            TextButton({ model.loadListening(ListeningPeriod.Recent, sources[i], refresh = true) }) {
                                Text(stringResource(R.string.nav_retry))
                            }
                        }
                    }
                }) { displayed, order, change ->
                SongGroupActions(model, title, owner, tracks, displayed, order, change) { menu ->
                    if (local && tracks.isNotEmpty()) {
                        CodaMenuItem(stringResource(R.string.nav_clear_recents), destructive = true) {
                            menu.dismiss()
                            confirming = true
                        }
                    } else if (!local) {
                        CodaMenuItem(stringResource(R.string.nav_refresh), enabled = !loading) {
                            menu.dismiss()
                            request(true)
                        }
                    }
                }
            }
        }
        if (local) content()
        else PullToRefreshBox(isRefreshing = loading && tracks.isNotEmpty(), onRefresh = { request(true) },
            modifier = Modifier.weight(1f)) { content() }
    }
}
