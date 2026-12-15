// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Coda 0.1.7 AggregateLibrarySections.swift.
package org.feoearth.coda

import androidx.core.content.edit
import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import org.json.JSONArray

internal enum class LibraryPlaylistLayout(val title: String) {
    Merged("合并显示"), ByPlatform("按平台分组")
}

internal data class LibraryPlaylist(val account: String, val entry: CatalogEntry) {
    // IDs from plugins and accounts can contain arbitrary separators.
    val key = "${entry.provider.sourceId}:${account.length}:$account:${entry.playlistHandle}"
}

internal fun libraryPlaylistOrder(
    accounts: Map<MusicProvider, String>,
    lists: Map<MusicProvider, List<CatalogEntry>>,
    saved: List<String>,
): List<LibraryPlaylist> {
    val all = accounts.flatMap { (provider, account) ->
        lists[provider].orEmpty().filter { it.provider == provider && it.kind == CatalogKind.Playlists }
            .map { LibraryPlaylist(account, it) }
    }.distinctBy { it.key }
    val ranks = saved.distinct().withIndex().associate { it.value to it.index }
    // Stable sort retains platform order within each unplaced group.
    return all.sortedBy { ranks[it.key] ?: when {
        it.entry.likedList -> -3
        it.entry.owned -> -2
        else -> -1
    } }
}

/** Leave slots belonging to inactive accounts and unavailable platforms alone. */
internal fun replacePlaylistOrder(saved: List<String>, visible: List<String>, reset: Boolean): List<String> {
    val keys = visible.toSet()
    val old = saved.distinct()
    if (reset) return old.filterNot { it in keys }
    val extra = keys.size - old.count { it in keys }
    val replacements = keys.iterator()
    return buildList {
        repeat(extra) { add(replacements.next()) }
        old.forEach { add(if (it in keys) replacements.next() else it) }
    }
}

private const val LayoutKey = "libraryPlaylistLayout"
private const val OrderKey = "libraryPlaylistOrder"

internal fun decodePlaylistOrder(value: String?): List<String> = runCatching {
    val ids = JSONArray(value ?: "[]")
    List(ids.length()) { ids.getString(it) }.distinct()
}.getOrDefault(emptyList())

internal class LibraryPlaylistPreferences(private val prefs: SharedPreferences) {
    var layout by mutableStateOf(LibraryPlaylistLayout.entries.find { it.name == prefs.getString(LayoutKey, null) }
        ?: LibraryPlaylistLayout.Merged)
        private set
    var order by mutableStateOf(decodePlaylistOrder(prefs.getString(OrderKey, null)))
        private set

    fun select(value: LibraryPlaylistLayout) {
        layout = value
        prefs.edit().putString(LayoutKey, layout.name).apply()
    }

    fun save(keys: List<String>, reset: Boolean) {
        order = replacePlaylistOrder(order, keys, reset)
        prefs.edit { putString(OrderKey, JSONArray(order).toString()) }
    }
}

@Composable
internal fun rememberPlaylistPreferences(): LibraryPlaylistPreferences {
    val app = LocalContext.current.applicationContext
    return remember(app) { LibraryPlaylistPreferences(Library(app).preferences) }
}

@Composable
internal fun rememberLibraryPlaylists(
    model: CodaModel, providers: List<MusicProvider>, order: List<String>,
): List<LibraryPlaylist> {
    val accounts = providers.mapNotNull { provider ->
        model.musicAccounts.requestContext(provider).accountID?.let { provider to it }
    }
    val lists = providers.associateWith { model.profilePlaylists(it) }
    return remember(accounts, lists, order) { libraryPlaylistOrder(accounts.toMap(), lists, order) }
}
