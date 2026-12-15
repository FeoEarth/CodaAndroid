package org.feoearth.coda

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class AggregateSearchTest {
    private val providers = MusicProvider.legacyIds

    private fun song(id: String = "a", title: String = "晴天", artist: String = "周杰倫",
        album: String = "葉惠美", duration: Long = 240_000, fee: Int = 0) =
        Track(id, title, artist, album, duration = duration, fee = fee)

    private fun same(left: Track, right: Track) = SearchIdentity.song(left)?.let { identity ->
        SearchIdentity.song(right)?.matches(identity)
    } == true

    @Test fun recordingIdentityRequiresAlbumMainCreditAndDuration() {
        val original = song()
        assertTrue(same(original, song(title = "晴天 (专辑版)", artist = "周杰伦", album = "叶惠美 (Deluxe)")))
        assertTrue(same(original, song(duration = 243_000)))
        assertFalse(same(original, song(duration = 243_001)))
        assertFalse(same(original, song(album = "")))
        assertFalse(same(original, song(album = "合辑")))
        assertFalse(same(original, song(artist = "仿唱者 / 周杰伦")))
        assertFalse(same(original, song(title = "晴天 (Live)")))
        assertFalse(same(original, song(title = "晴天 (Remix)")))
        assertFalse(same(song(title = "晴天 (Live)"), song(title = "晴天 (Live)", duration = 241_001)))
    }

    @Test fun artistAliasesAndAlbumSizesKeepTheirOwnSemantics() {
        fun artist(name: String) = SearchIdentity.collection(CatalogEntry(1, name, "", null, CatalogKind.Artists))
        assertTrue(artist("Taylor Swift (泰勒·斯威夫特)")!!.matches(artist("泰勒·斯威夫特")!!))
        assertTrue(artist("周杰倫")!!.matches(artist("周杰伦")!!))
        assertNull(artist("周杰伦."))
        assertNull(artist("周杰伦♚"))
        fun album(size: Int, title: String = "葉惠美") = SearchIdentity.collection(
            CatalogEntry(1, title, "周杰倫", null, CatalogKind.Albums, trackCount = size))!!
        assertTrue(album(10).matches(album(8, "叶惠美")))
        assertFalse(album(10).matches(album(1)))
        assertFalse(album(10).matches(album(10, "叶惠美 (Deluxe)")))
    }

    @Test fun stableRowsPreferPlaybackAtPublicationAndRetainVersions() {
        val groups = SearchGroups(providers, SearchIdentity::song, { it.fee == 0 }, true)
        groups.append(listOf(
            SearchGroups.Hit(MusicProvider.Netease, song(id = "paid", fee = 1), 0),
            SearchGroups.Hit(MusicProvider.QQ, song(id = "qq:free"), 3),
            SearchGroups.Hit(MusicProvider.Netease, song(id = "other", title = "其他"), 1),
        ))
        assertEquals(listOf("qq:free", "other"), groups.results.map { it.first.id })
        groups.append(listOf(SearchGroups.Hit(MusicProvider.Kugou, song(id = "kugou:late"), 0)))
        assertEquals("qq:free", groups.results.first().first.id)
        assertEquals(listOf("qq:free", "paid", "kugou:late"), groups.results.first().second.map { it.id })
    }

    @Test fun groupedSearchPreservesAllMatchedOccurrencesFromEveryPlatform() {
        val groups = SearchGroups(providers, SearchIdentity::song, { it.fee == 0 }, true)
        groups.append(listOf(
            SearchGroups.Hit(MusicProvider.Netease, song("123", fee = 1), 0),
            SearchGroups.Hit(MusicProvider.Netease, song("789"), 1),
            SearchGroups.Hit(MusicProvider.QQ, song("qq:456"), 2),
        ))
        assertEquals("789", groups.results.single().first.id)
        assertEquals(listOf("789", "123", "qq:456"), groups.results.single().second.map(Track::id))
    }

    @Test fun pushedSearchResultsReadTheirCapturedScopeWithoutChangingTheRootPicker() = runBlocking {
        val search = AggregateSearch(this, { providers }, fetch = { provider, _, _, _ ->
            CatalogResults(listOf(song(provider.name)))
        })
        search.select(MusicProvider.QQ)
        search.search("晴天", CatalogKind.Songs)
        search.search("晴天", CatalogKind.Songs, source = MusicProvider.Bodian)
        withTimeout(1_000) { while (search.result("晴天", CatalogKind.Songs, MusicProvider.Bodian).loading) delay(1) }
        assertEquals(MusicProvider.QQ, search.provider)
        assertEquals("Bodian", search.result("晴天", CatalogKind.Songs, MusicProvider.Bodian).data?.tracks?.single()?.id)
        assertEquals("QQ", search.result("晴天", CatalogKind.Songs).data?.tracks?.single()?.id)
        search.clear()
    }

    @Test fun changingServiceRetriesOnlySignerFailuresForThatSource() = runBlocking {
        val attempts = mutableMapOf<MusicProvider, Int>()
        val search = AggregateSearch(this, { listOf(MusicProvider.QQ, MusicProvider.Netease, MusicProvider.Kugou) },
            fetch = { provider, _, _, _ ->
                attempts[provider] = attempts.getOrDefault(provider, 0) + 1
                if (provider == MusicProvider.QQ && attempts[provider] == 1) throw PluginFailure("signer-config", "")
                if (provider == MusicProvider.Kugou) throw PluginFailure("network", "")
                CatalogResults(listOf(song(provider.name)))
            })
        try {
            search.search("晴天", CatalogKind.Songs)
            withTimeout(2_000) { while (search.result("晴天", CatalogKind.Songs).loading) delay(1) }
            search.serviceChanged(MusicProvider.Kugou)
            search.serviceChanged(MusicProvider.QQ)
            withTimeout(2_000) { while (attempts[MusicProvider.QQ] != 2) delay(1) }
            assertEquals(1, attempts[MusicProvider.Kugou])
            assertEquals(1, attempts[MusicProvider.Netease])
            assertEquals(setOf(MusicProvider.Kugou), search.result("晴天", CatalogKind.Songs).failed)
        } finally { search.clear() }
    }

    @Test fun identicalPlaylistNamesAndProviderIDsStaySeparate() {
        val groups = SearchGroups(providers, SearchIdentity::collection, { true })
        val list = CatalogEntry(1, "华语金曲", "", null, CatalogKind.Playlists)
        groups.append(listOf(SearchGroups.Hit(MusicProvider.Netease, list, 0),
            SearchGroups.Hit(MusicProvider.QQ, list.copy(provider = MusicProvider.QQ), 0)))
        assertEquals(2, groups.results.map { it.first.searchKey() }.distinct().size)
    }

    @Test fun slowAndFailedSourcesDoNotMoveRowsAndCanPageOrRetryIndependently() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var qqAttempts = 0
        val cursors = mutableListOf<Int?>()
        val search = AggregateSearch(this, { providers }, fetch = { platform, _, _, offset ->
            when (platform) {
                MusicProvider.Netease -> {
                    cursors += offset
                    if (offset == null) CatalogResults(listOf(song()), nextOffset = 30)
                    else CatalogResults(listOf(song(id = "next", title = "稻香")))
                }
                MusicProvider.QQ -> {
                    if (++qqAttempts == 1) error("offline")
                    CatalogResults(listOf(song(id = "qq:again")))
                }
                MusicProvider.Qishui -> {
                    gate.await()
                    CatalogResults(listOf(song(id = "qishui:late")))
                }
                else -> CatalogResults()
            }
        }, grace = 50)
        try {
            search.search("晴天", CatalogKind.Songs)
            eventually { search.result("晴天", CatalogKind.Songs).data != null }
            assertTrue(MusicProvider.QQ in search.result("晴天", CatalogKind.Songs).failed)
            search.more("晴天", CatalogKind.Songs)
            gate.complete(Unit)
            eventually { search.result("晴天", CatalogKind.Songs).data?.tracks?.size == 2 }
            search.more("晴天", CatalogKind.Songs, retry = true)
            eventually { search.result("晴天", CatalogKind.Songs).songVersions["a"]?.size == 3 }
            assertEquals(listOf(null, 30), cursors)
            assertEquals(listOf("a", "next"), search.result("晴天", CatalogKind.Songs).data?.tracks?.map { it.id })
        } finally { search.clear() }
    }

    @Test fun onlyAnExplicitSearchCanAskAndItLeavesOtherFailuresAlone() = runBlocking {
        val requests = mutableListOf<Pair<MusicProvider, Boolean>>()
        val platforms = listOf(MusicProvider.QQ, MusicProvider.Netease, MusicProvider.Qishui)
        val search = AggregateSearch(this, { platforms }, fetch = { provider, _, _, _ ->
            val interactive = RuntimeAccess.operation.get() != null
            requests += provider to interactive
            when {
                provider == MusicProvider.QQ && !interactive -> denyPlugin("blocked")
                provider == MusicProvider.Netease -> throw PluginFailure("network", "offline")
                else -> CatalogResults()
            }
        })
        try {
            search.search("sample", CatalogKind.Songs, submitted = false)
            eventually { search.result("sample", CatalogKind.Songs).failed.size == 2 }
            assertTrue(requests.none { it.second })
            search.search("sample", CatalogKind.Songs)
            eventually { requests.size == 4 }
            assertEquals(MusicProvider.QQ to true, requests.last())
        } finally { search.clear() }
    }

    @Test fun changingQueryCancelsOldRequestsWithoutPublishingTheirRows() = runBlocking {
        val oldStarted = CompletableDeferred<Unit>()
        val oldCancelled = CompletableDeferred<Unit>()
        val never = CompletableDeferred<Unit>()
        val search = AggregateSearch(this, { listOf(MusicProvider.Netease) }, fetch = { _, query, _, _ ->
            if (query == "old") {
                oldStarted.complete(Unit)
                try { never.await() } finally { oldCancelled.complete(Unit) }
            }
            CatalogResults(listOf(song(title = query)))
        })
        try {
            search.search("old", CatalogKind.Songs)
            withTimeout(1000) { oldStarted.await() }
            search.invalidate("new")
            search.search("new", CatalogKind.Songs)
            withTimeout(1000) { oldCancelled.await() }
            eventually { search.result("new", CatalogKind.Songs).data?.tracks?.single()?.title == "new" }
            assertNull(search.result("old", CatalogKind.Songs).data)
        } finally { search.clear() }
    }

    @Test fun selectedPlatformPreservesExactRowsAndCursorsAcrossScopeChanges() = runBlocking {
        val calls = mutableListOf<Pair<MusicProvider, Int?>>()
        val a = song("123")
        val b = a.copy(id = "124")
        val c = a.copy(id = "125")
        val search = AggregateSearch(this, { listOf(MusicProvider.Netease, MusicProvider.QQ) }, fetch = { platform, _, _, offset ->
            calls += platform to offset
            when {
                platform == MusicProvider.QQ -> CatalogResults()
                offset == null -> CatalogResults(listOf(a, b), nextOffset = 20)
                offset == 20 -> CatalogResults(listOf(a), nextOffset = 40)
                else -> CatalogResults(listOf(c))
            }
        })
        try {
            search.select(MusicProvider.Netease)
            search.search("晴天", CatalogKind.Songs)
            eventually { search.result("晴天", CatalogKind.Songs).data?.tracks == listOf(a, b) }
            search.select(null)
            search.search("晴天", CatalogKind.Songs)
            eventually { search.result("晴天", CatalogKind.Songs).data?.tracks == listOf(a) }
            search.select(MusicProvider.Netease)
            assertEquals(listOf(a, b), search.result("晴天", CatalogKind.Songs).data?.tracks)
            search.more("晴天", CatalogKind.Songs)
            eventually { (MusicProvider.Netease to 20) in calls && !search.result("晴天", CatalogKind.Songs).loadingMore }
            search.more("晴天", CatalogKind.Songs)
            eventually { search.result("晴天", CatalogKind.Songs).data?.tracks == listOf(a, b, c) }
            assertEquals(2, calls.count { it == (MusicProvider.Netease to null) })
        } finally {
            search.clear()
        }
    }

    @Test fun signedOutSourcesFinishWithoutRetryAndDoNotHideRealFailures() = runBlocking {
        val locked = MusicProvider.QQ
        val available = MusicProvider.Netease
        var attempts = 0
        var guestCalls = 0
        val search = AggregateSearch(this, { listOf(locked, available) }, fetch = { source, _, _, _ ->
            if (source == locked) {
                guestCalls++
                throw PluginFailure("auth-required", "login")
            }
            if (++attempts == 1) throw PluginFailure("network", "offline")
            CatalogResults(listOf(song()))
        })
        try {
            fun result() = search.result("query", CatalogKind.Songs)
            search.search("query", CatalogKind.Songs)
            eventually { !result().loading }
            assertEquals(setOf(locked), result().awaitingLogin)
            assertEquals(setOf(available), result().failed)
            assertNotNull(result().error)
            search.more("query", CatalogKind.Songs, retry = true)
            eventually { result().data?.tracks?.size == 1 }
            assertEquals(1, guestCalls)
            assertTrue(result().failed.isEmpty())
            assertNull(result().data?.nextOffset)
            search.select(locked)
            search.search("query", CatalogKind.Songs)
            eventually { !result().loading }
            assertNull(result().error)
            assertTrue(result().failed.isEmpty())
            assertEquals(setOf(locked), result().awaitingLogin)
            search.search("query", CatalogKind.Songs)
            search.more("query", CatalogKind.Songs, retry = true)
            delay(10)
            assertEquals(2, guestCalls)
        } finally { search.clear() }
    }

    private suspend fun eventually(check: () -> Boolean) = withTimeout(2000) {
        while (!check()) delay(1)
    }
}
