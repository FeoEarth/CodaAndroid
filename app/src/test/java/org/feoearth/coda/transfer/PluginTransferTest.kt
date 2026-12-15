// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda.transfer

import org.feoearth.coda.*
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class PluginTransferTest {
    @Test fun transferRequiresOnlyTheActualMembersForEachDirection() {
        val read = setOf("auth@1" to "validate", "library@1" to "getUserPlaylists", "catalog@1" to "getPlaylistDetail")
        val full = read + setOf("search@1" to "searchSongs", "mutations@1" to "createPlaylist", "mutations@1" to "updatePlaylistTracks")
        assertTrue(canTransfer(false) { c, m -> c to m in read })
        assertFalse(canTransfer(true) { c, m -> c to m in read })
        assertTrue(canTransfer(true) { c, m -> c to m in full })
        full.forEach { missing ->
            assertFalse(canTransfer(true) { c, m -> c to m != missing })
        }
    }

    @Test fun dynamicRemoteIdSurvivesJournalWithoutExposingPluginData() {
        val provider = MusicProvider.of("catalog.live")
        val song = Track(
            "catalog.live:x:01", "Title", "Artist", duration = 14_000,
            sourceId = provider.sourceId, remoteId = "x:01", opaqueData = """{"sensitive":"do-not-store"}""",
            providerToken = "private",
        )
        val encoded = song.catalogCopy().toJson()
        val restored = Track.fromJson(encoded)
        assertFalse(encoded.has("dataJson"))
        assertFalse(encoded.has("providerToken"))
        assertTrue(restored.matchesScriptIdentity(provider))
        assertEquals("x:01", restored.scriptSong().getString("id"))
        assertFalse(restored.matchesScriptIdentity(MusicProvider.QQ))
        assertFalse(restored.copy(id = "qq:x:01").matchesScriptIdentity(provider))
        assertFalse(restored.copy(remoteId = "").matchesScriptIdentity(provider))
    }

    @Test fun nativeJournalNameIsStableAndScriptMatchesAreBoundToTheirRevision() {
        val from = MusicRequestContext(MusicProvider.QQ, "A")
        val to = MusicRequestContext(MusicProvider.Netease, "B")
        val revisions = listOf(from.provider, to.provider).associateWith { "native:${it.sourceId}" }
        val oldKey = transferJournalKey(from, to, revisions)
        assertEquals(Hashing.sha256Hex(JSONArray(listOf("QQ", "A", "Netease", "B")).toString()), oldKey)
        val script = revisions + (from.provider to "installation:revision-1")
        val replaced = script + (from.provider to "installation:revision-2")
        assertNotEquals(oldKey, transferJournalKey(from, to, script))
        assertNotEquals(transferJournalKey(from, to, script), transferJournalKey(from, to, replaced))
    }
}
