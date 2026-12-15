// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CollectionMetadataTest {
    private val provider = MusicProvider.of("demo")
    private val card = CatalogEntry(1, "列表", "", null, CatalogKind.Playlists, provider, remoteKey = "001")
    private val store = CollectionMetadata { "me" }

    @Test fun loadingPartialFailureAndRealEmptyHaveDistinctLabels() {
        assertNull(card.songCountLabel)
        assertEquals("", collectionMetadata(card, CollectionState(loading = true)))
        assertEquals("", collectionMetadata(card, CollectionState(error = "offline")))
        val partial = CollectionDetails(tracks = listOf(Track("1", "曲目", "歌手")))
        assertEquals("", collectionMetadata(card, CollectionState(partial)))
        assertEquals("99 首歌曲", collectionMetadata(card.copy(trackCount = 99), CollectionState(partial)))
        assertEquals("123 首歌曲", collectionMetadata(card, CollectionState(partial.copy(trackCount = 123))))
        assertEquals("0 首歌曲", collectionMetadata(card, CollectionState(CollectionDetails(tracksComplete = true))))
        assertEquals("0 首歌曲", card.copy(trackCount = 0).songCountLabel)
        assertEquals("1 首歌曲", collectionMetadata(card.copy(kind = CatalogKind.Albums), CollectionState(partial.copy(tracksComplete = true))))
    }

    @Test fun detailBeatsInFlightListButANewerRefreshCanChangeCountAndOwner() {
        val old = store.revision
        val detail = CollectionDetails(title = "更新", subtitle = "小明", avatar = "cover", ownerId = "me", trackCount = 210)
        store.finish(card, store.begin(card), detail)
        val fromList = store.refreshed(listOf(card.copy(trackCount = 50)), old).single()
        assertEquals(210, fromList.trackCount)
        assertTrue(fromList.owned)
        assertEquals("小明", fromList.creatorName)
        assertEquals("cover", fromList.creatorAvatarUrl)
        assertEquals(0, store.refreshed(listOf(card.copy(trackCount = 0)), store.revision).single().trackCount)
        val changed = store.refreshed(listOf(card.copy(ownerId = "other")), store.revision).single()
        assertFalse(changed.owned)
        assertNull(changed.creatorName)
        assertNull(changed.knownTrackCount)
    }

    @Test fun accountAndMutationInvalidateOutstandingReadsAndCannotCrossHandlesOrKinds() {
        val old = store.begin(card)
        store.invalidate(provider)
        assertFalse(store.finish(card, old, CollectionDetails(trackCount = 300)))
        val late = store.begin(card)
        store.forget(card)
        assertFalse(store.finish(card, late, CollectionDetails(trackCount = 30)))
        store.finish(card, store.begin(card), CollectionDetails(trackCount = 100))
        assertNull(store.resolve(card.copy(kind = CatalogKind.Albums)).knownTrackCount)
        assertNull(store.resolve(card.copy(remoteKey = "1")).knownTrackCount)
        assertNull(store.resolve(card.copy(provider = MusicProvider.of("foreign"))).knownTrackCount)
        assertEquals(100, store.resolve(card).trackCount)
    }

    @Test fun nestedOwnerDoesNotOverrideSubscriptionOrExplicitDenial() {
        val raw = JSONObject("""{"id":"opaque","owner":{"id":"me","display_name":"昵称"}}""")
        fun parse() = raw.scriptEntry(provider, CatalogKind.Playlists).forLibraryAccount("me")
        assertTrue(parse().owned)
        raw.put("isOwned", false)
        assertFalse(parse().owned)
        raw.put("isOwned", true).put("isSubscribed", true)
        assertFalse(parse().owned)
        raw.remove("isSubscribed")
        raw.getJSONObject("owner").put("id", "another")
        assertFalse(parse().owned)
        assertThrows(PluginFailure::class.java) { createdPlaylist(raw, provider, "me") }
    }

    @Test fun searchAndItsVersionsObserveDetailsWithoutAnExtraFetch() = runBlocking {
        var requests = 0
        val search = AggregateSearch(this, { listOf(provider) }, metadata = store, fetch = { _, _, _, _ ->
            requests++
            CatalogResults(entries = listOf(card))
        })
        try {
            fun result() = search.result("音乐", card.kind)
            search.search("音乐", card.kind)
            withTimeout(2000) { while (result().data == null) delay(1) }
            assertNull(result().data!!.entries.single().knownTrackCount)
            store.finish(card, store.begin(card), CollectionDetails(trackCount = 212, title = "完整歌单"))
            assertEquals("完整歌单", result().data!!.entries.single().title)
            assertEquals(212, result().collectionVersions.getValue(card.searchKey()).single().trackCount)
            assertEquals(1, requests)
        } finally {
            search.clear()
        }
    }
}
