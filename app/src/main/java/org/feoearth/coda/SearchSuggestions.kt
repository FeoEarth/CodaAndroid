// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.SystemClock
import androidx.compose.runtime.*
import kotlinx.coroutines.*

internal data class SearchSuggestions(val words: List<SearchKeyword>, val loading: Boolean)

private data class KeywordPage(val query: String, val words: List<SearchKeyword>, val loadedAt: Long)

/** Retain a disabled row during typing, never across scopes or account changes. */
@Composable
internal fun rememberSearchKeywords(
    visible: Boolean, query: String, order: List<MusicProvider>, scope: MusicProvider?, session: Int,
): SearchSuggestions? {
    val sources = SearchKeywords.sources(order, scope)
    if (sources.isEmpty()) {
        // Keep the picker in place when just the selected platform lacks suggestions.
        return if (scope != null && SearchKeywords.sources(order, null).isNotEmpty())
            SearchSuggestions(emptyList(), loading = false) else null
    }
    var page by remember(sources, scope, session, query.isEmpty()) { mutableStateOf<KeywordPage?>(null) }
    LaunchedEffect(visible, sources, scope, query, session) {
        if (!visible) return@LaunchedEffect
        val cached = page
        if (cached?.query == query && SystemClock.elapsedRealtime() - cached.loadedAt < 60_000L) return@LaunchedEffect
        if (query.isNotEmpty()) delay(240)
        val groups = sources.map { provider ->
            async(Dispatchers.IO) {
                try {
                    SearchKeywords.load(provider, query)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
            }
        }.awaitAll()
        ensureActive()
        val words = if (groups.all { it == null } && cached?.query == query) cached.words
            else SearchKeywords.merge(groups.filterNotNull())
        page = KeywordPage(query, words, SystemClock.elapsedRealtime())
    }
    return SearchSuggestions(page?.words.orEmpty(), loading = page?.query != query)
}
