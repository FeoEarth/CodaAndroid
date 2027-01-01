// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

@Composable
internal fun ManualLyricsDialog(model: CodaModel, track: Track, close: () -> Unit) {
    val store = model.lyricsStore
    val lyrics = store.forTrack(track)
    val binding = lyrics.recordingId
    val installed by PluginHub.installed.collectAsState()
    val choices = remember(installed) { LyricSource.online }
    var source by remember(track.id, binding, choices) {
        // Prefer the current provider, but let an explicit keyword search override
        // a miss from automatic matching. Later checks must not restart this search.
        val available = choices.filter(lyrics::sourceEnabled)
        mutableStateOf(available.firstOrNull { it == lyrics.choice.source }
            ?: available.firstOrNull { it.provider != null && it.provider == track.playbackProvider }
            ?: available.firstOrNull() ?: choices.first())
    }
    var query by rememberSaveable(track.id) {
        mutableStateOf(LyricMatching.keywords(track).firstOrNull().orEmpty())
    }
    var submitted by remember(track.id) { mutableStateOf(query to 0) }
    var results by remember(track.id, binding) { mutableStateOf<List<LyricHit>>(emptyList()) }
    var error by remember { mutableStateOf(false) }
    var searching by remember { mutableStateOf(true) }
    val providers = rememberCodaMenuState()
    val focus = LocalFocusManager.current
    val tv = LocalTvEnvironment.current.active
    val search = {
        if (!tv) focus.clearFocus()
        if (query.isNotBlank()) submitted = query.trim() to (submitted.second + 1)
    }
    val searchable = remember(installed) {
        choices.filter { choice ->
            choice.provider?.let { PluginHub.supports(it, "search@1", "searchSongs") } ?: true
        }
    }
    val canSearch = source in searchable
    LaunchedEffect(track.id, binding, source, submitted, canSearch) {
        results = emptyList()
        if (binding == null || !canSearch) return@LaunchedEffect
        error = false
        searching = true
        try {
            val matches = withTimeoutOrNull(15_000) { store.search(track, source, submitted.first) }
            results = matches.orEmpty()
            error = matches == null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = true
        } finally {
            searching = false
        }
    }
    LiquidGlassAlertDialog(
        onDismissRequest = close,
        title = "手动匹配歌词",
        maxWidth = 420.dp,
        actions = listOf(
            LiquidDialogAction("关闭", LiquidDialogActionRole.Cancel, onClick = close),
        ),
    ) {
        SearchField(query, { query = it.takeSearchText(220) }, "歌曲名和歌手", search)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Box {
                TextButton(onClick = { providers.open() }) { Text(source.label) }
                CodaMenu(providers, "歌词来源") {
                    for (provider in choices) {
                        CodaMenuItem(provider.label, selected = source == provider,
                            mark = if (source == provider) null else provider.provider?.let { PlatformMarks[it] },
                            subtitle = when {
                                provider !in searchable -> "未启用手动搜索"
                                !lyrics.sourceEnabled(provider) -> "未自动匹配，可手动搜索"
                                else -> null
                            }) {
                            source = provider
                            providers.dismiss()
                            search()
                        }
                    }
                }
            }
            TextButton(onClick = search, enabled = canSearch && query.isNotBlank()) { Text("搜索") }
        }
        when {
            !canSearch -> Text("该来源无法手动搜索，请检查插件的「搜索」权限。歌词自动优选不受此开关影响。")
            searching -> CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally).size(22.dp))
            error -> Text("搜索失败，请重试")
            results.isEmpty() -> Text("未找到歌曲")
            else -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                items(results, key = { it.recording.id }) { hit ->
                    val found = hit.recording
                    Column(Modifier.fillMaxWidth().clickable(role = Role.Button) {
                        if (binding != null && binding == store.storageId) store.select(track, hit.source, found)
                        close()
                    }.heightIn(min = 55.dp).padding(vertical = 7.dp)) {
                        Text(found.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val details = listOfNotNull(found.artist.takeIf(String::isNotBlank), found.album.takeIf(String::isNotBlank),
                            found.duration.takeIf { it > 0 }?.let { String.format(Locale.ROOT, "%d:%02d", it / 60_000, it / 1_000 % 60) })
                        Text(details.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}
