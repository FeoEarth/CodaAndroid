// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ScriptCollectionTracksTest {
    private val provider = MusicProvider.of("independent")
    private val card = JSONObject("""{"id":"0007","title":"River","data":{"key":"retain"}}""")
    private fun entry(kind: CatalogKind = CatalogKind.Playlists) = card.scriptEntry(provider, kind)
    private fun songs(start: Int, count: Int) = JSONArray((start until start + count).map {
        JSONObject().put("id", it.toString()).put("title", "Song $it")
    })

    @Test fun additionTimesRequireCompleteEvidenceAcrossPagesAndBelongToOccurrences() {
        val first = JSONObject("""{"items":[{"id":"a","addedAt":1700000000}],"hasMore":true}""")
        val second = JSONObject("""{"items":[{"id":"a","addTime":1700000001000},{"id":"b","addedAt":1700000002}],"hasMore":false}""")
        val times = readCollectionTracks(entry(), first) { _, _ -> second }.addedTimes
        assertEquals(listOf(1700000000000L, 1700000001000L, 1700000002000L), times)
        assertTrue(readCollectionTracks(entry(CatalogKind.Albums), first) { _, _ -> second }.addedTimes.isEmpty())
        second.getJSONArray("items").getJSONObject(1).remove("addedAt")
        assertTrue(readCollectionTracks(entry(), first) { _, _ -> second }.addedTimes.isEmpty())
        assertTrue(readCollectionTracks(entry().copy(likedList = true), songs(1, 3)) { _, _ -> error("unexpected") }.addedTimes.isEmpty())
    }

    @Test fun unknownCountsNeverRoundTripAsZeroOrMinusOne() {
        for (kind in listOf(CatalogKind.Playlists, CatalogKind.Albums)) {
            for (raw in listOf(null, JSONObject.NULL, -1, "?", 1.25, true, 4_294_967_296L)) {
                card.put("trackCount", raw)
                val parsed = entry(kind)
                assertNull(parsed.knownTrackCount)
                assertFalse(parsed.scriptItem().has("trackCount"))
                assertEquals("retain", parsed.scriptItem().getJSONObject("data").getString("key"))
            }
            card.put("trackCount", 0)
            assertEquals(0, entry(kind).knownTrackCount)
            assertEquals(0, entry(kind).scriptItem().getInt("trackCount"))
            card.put("trackCount", JSONObject.NULL).put("songCount", "37")
            assertEquals(37, entry(kind).knownTrackCount)
            card.remove("songCount")
        }
    }

    @Test fun nestedCreatorAndOwnershipAreIndependentOfThePlatformLabel() {
        card.put("creatorName", "Independent").put("subtitle", "independent")
        assertNull(entry().creatorName)
        assertEquals("", entry().subtitle)
        card.put("owner", JSONObject("""{"id":"00045","display_name":"River","avatarUrl":"https://cdn.example.org/user.png"}"""))
            .put("isOwned", true)
        val parsed = entry()
        assertEquals("River", parsed.creatorName)
        assertEquals("River", parsed.subtitle)
        assertEquals("https://cdn.example.org/user.png", parsed.creatorAvatarUrl)
        assertEquals("00045", parsed.ownerId)
        assertTrue(parsed.owned)
        card.put("isSubscribed", true)
        assertFalse(entry().owned)
        card.put("owner", JSONObject("""{"avatar":"content://local/private"}"""))
        assertNull(entry().creatorAvatarUrl)
    }

    @Test fun wholeSdkArraysKeepRepeatedSongsAndDoNotTriggerMoreRequests() {
        val rows = songs(0, 119).put(JSONObject().put("id", "0"))
        val response = JSONObject().put("songs", rows)
        val result = readCollectionTracks(entry(), response) { _, _ -> error("SDK response is already complete") }
        assertEquals(120, result.total)
        assertTrue(result.complete)
        assertEquals(result.tracks.first().id, result.tracks.last().id)
        val empty = readCollectionTracks(entry(), JSONArray()) { _, _ -> error("empty") }
        assertTrue(empty.complete)
        assertEquals(0, empty.total)
    }

    @Test fun partialSdkResponsesNeverLowerTheKnownTotalOrRefetchWholeDetails() {
        val response = JSONObject().put("songs", songs(0, 50)).put("playlist", card.put("trackCount", 239))
        val result = readCollectionTracks(entry(), response) { _, _ -> error("no pagination contract") }
        assertFalse(result.complete)
        assertEquals(239, result.total)
        assertEquals(50, result.tracks.size)
    }

    @Test fun explicitPagesFollowTheActualBatchSizeForBothAlbumsAndPlaylists() {
        for (kind in listOf(CatalogKind.Playlists, CatalogKind.Albums)) {
            val offsets = mutableListOf<Int>()
            fun page(offset: Int) = JSONObject().put("songs", JSONObject().put("offset", offset)
                .put("totalCount", 123).put("items", songs(offset, minOf(50, 123 - offset))))
            val result = readCollectionTracks(entry(kind), page(0)) { limit, offset ->
                assertEquals(50, limit)
                offsets.add(offset)
                page(offset)
            }
            assertEquals(listOf(50, 100), offsets)
            assertTrue(result.complete)
            assertEquals(123, result.total)
            assertEquals((0 until 123).map { it.toString() }, result.tracks.map { it.remoteId })
        }
    }

    @Test fun anEchoedCardSizeIsNeverReinstatedAfterAPartialPage() {
        card.put("trackCount", 50)
        fun page(start: Int, more: Boolean) = JSONObject().put("playlist", card)
            .put("songs", songs(start, if (more) 50 else 8)).put("hasMore", more)
        val full = readCollectionTracks(entry(), page(0, true)) { _, offset -> page(offset, offset < 100) }
        assertTrue(full.complete)
        assertEquals(108, full.total)
        val stalled = readCollectionTracks(entry(), page(0, true)) { _, _ -> page(0, true) }
        assertFalse(stalled.complete)
        assertNull(stalled.total)
        val jumped = readCollectionTracks(entry(), page(0, true).put("nextOffset", 75)) { _, _ ->
            error("must not skip tracks")
        }
        assertFalse(jumped.complete)
        assertNull(jumped.total)
    }

    @Test fun ignoredOffsetsAndInvalidEnvelopesCannotProveAnEmptyOrCompleteCollection() {
        val page = JSONObject().put("songs", songs(0, 50)).put("hasMore", true)
        var requests = 0
        val result = readCollectionTracks(entry(), page) { _, _ -> requests++; page }
        assertEquals(1, requests)
        assertFalse(result.complete)
        assertNull(result.total)
        assertEquals(50, result.tracks.size)
        for (bad in listOf(JSONObject(), JSONObject("""{"error":"unavailable","songs":[]}"""))) {
            assertThrows(PluginFailure::class.java) {
                readCollectionTracks(entry(), bad) { _, _ -> error("unexpected continuation") }
            }
        }
    }
}
