// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class LibraryPlaylistOrderTest {
    private val a = MusicProvider.of("alpha")
    private val b = MusicProvider.of("beta")
    private val accounts = linkedMapOf(a to "first", b to "second")
    private fun card(provider: MusicProvider, id: Long, own: Boolean = false, likes: Boolean = false) =
        CatalogEntry(id, "$provider $id", "", null, CatalogKind.Playlists, provider, owned = own, likedList = likes)
    private val saved = card(a, 1)
    private val mine = card(a, 2, own = true)
    private val liked = card(b, 1, own = true, likes = true)
    private val other = card(b, 2, own = true)
    private val lists = mapOf(a to listOf(saved, mine, saved, liked), b to listOf(other, liked))

    @Test fun mergedRanksAcrossProvidersAndFiltersForeignAndDuplicateRecords() {
        val rows = libraryPlaylistOrder(accounts, lists, emptyList())
        assertEquals(listOf(liked, mine, other, saved), rows.map { it.entry })
        assertEquals(4, rows.map { it.key }.distinct().size)
        assertTrue(libraryPlaylistOrder(emptyMap(), lists, emptyList()).isEmpty())
    }

    @Test fun unseenPlaylistsLeadAndPlatformGridUsesGlobalOrder() {
        val placed = listOf(LibraryPlaylist("first", saved).key, LibraryPlaylist("first", mine).key,
            LibraryPlaylist("first", saved).key)
        val rows = libraryPlaylistOrder(accounts, lists, placed)
        assertEquals(listOf(liked, other, saved, mine), rows.map { it.entry })
        assertEquals(listOf(saved, mine), libraryPlaylistOrder(mapOf(a to "first"), lists, placed).map { it.entry })
        assertEquals(listOf(mine, saved), libraryPlaylistOrder(mapOf(a to "new"), lists, placed).map { it.entry })
    }

    @Test fun reorderAndResetPreserveHiddenAccounts() {
        val old = listOf("first", "offline", "second")
        val current = listOf("new", "first", "second").movePlaylist(2, 0)
        assertEquals(listOf("second", "new", "first"), current)
        val merged = replacePlaylistOrder(old, current, false)
        assertEquals(current, merged.filterNot { it == "offline" })
        assertEquals(listOf("offline"), replacePlaylistOrder(merged, current, true))
        assertEquals(old, old.movePlaylist(0, -1))
        assertEquals(listOf("offline", "second", "first"), old.movePlaylist(0, 2))
    }

    @Test fun scopedIdentifiersRoundTripSeparatorsAndCorruptStorageFallsBack() {
        val id = LibraryPlaylist("one:two", saved.copy(remoteId = "foo\nbar")).key
        val second = LibraryPlaylist("one", saved.copy(remoteId = "two:foo\nbar")).key
        assertNotEquals(id, second)
        assertEquals(listOf(id, second), decodePlaylistOrder(JSONArray(listOf(id, second, id)).toString()))
        assertEquals(emptyList<String>(), decodePlaylistOrder("["))
    }

    @Test fun actionsRequireExactCapabilityAndActiveAccount() {
        fun changes(entry: CatalogEntry, active: String? = "first", editable: Boolean = true, subscribed: Boolean = true,
            method: String? = null) = LibraryPlaylist("first", entry)
            .allowedChanges(active, editable, subscribed) { method == null || it == method }
        assertEquals(listOf(PlaylistChange.Rename), changes(mine, method = "renamePlaylist"))
        assertEquals(listOf(PlaylistChange.Delete), changes(mine, method = "deletePlaylist"))
        assertEquals(listOf(PlaylistChange.Unsubscribe), changes(saved))
        assertTrue(changes(saved, subscribed = false).isEmpty())
        assertTrue(changes(mine, editable = false).isEmpty())
        assertTrue(changes(mine, active = null).isEmpty())
        assertTrue(changes(mine, active = "second").isEmpty())
        assertTrue(changes(mine.copy(ownerId = "foreign")).isEmpty())
        assertTrue(changes(mine.copy(likedList = true)).isEmpty())
        assertTrue(changes(saved.copy(remoteId = "@liked")).isEmpty())
        assertTrue(changes(saved.copy(isChart = true)).isEmpty())
    }
}
