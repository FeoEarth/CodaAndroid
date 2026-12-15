package org.feoearth.coda

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = android.app.Application::class, sdk = [35])
class AggregateArchitectureTest {
    @get:org.junit.Rule
    val registry: org.junit.rules.TestRule = org.feoearth.coda.RegisteredPlatforms()

    private val netease = MusicProvider.Netease
    private val qq = MusicProvider.QQ

    @Test fun secondaryRoutesKeepTheirPlatformAndIgnoreUnrelatedAccounts() {
        val daily = PhoneDestination(PhoneTab.Home, PhonePage.Daily, platform = qq)
        val library = PhoneDestination(PhoneTab.Library, PhonePage.CreatedPlaylists, platform = netease)
        val explore = PhoneDestination(PhoneTab.Explore, collection = CatalogEntry(7, "探索歌单", "", null, CatalogKind.Playlists, qq))
        val navigation = PhoneNavigation()
            .replace(daily)
            .select(PhoneTab.Library)
            .replace(library)
            .select(PhoneTab.Explore)
            .replace(explore)

        assertEquals(qq, daily.platform)
        assertTrue(daily.pageStateKey.contains(qq.name))
        assertEquals("每日推荐", daily.pageTitle)
        val afterQQ = navigation.withoutPlatform(qq)
        assertEquals(PhoneDestination(PhoneTab.Explore), afterQQ.destination(PhoneTab.Explore))
        assertEquals(library, afterQQ.destination(PhoneTab.Library))
        assertEquals(PhoneDestination(PhoneTab.Home), afterQQ.destination(PhoneTab.Home))
        val withoutNetease = navigation.withoutPlatform(netease)
        assertEquals(explore, withoutNetease.destination(PhoneTab.Explore))
        assertEquals(daily, withoutNetease.destination(PhoneTab.Home))
        assertEquals(PhoneDestination(PhoneTab.Library), withoutNetease.destination(PhoneTab.Library))
    }

    @Test fun accountChangesFollowServingAuthorityEvenForAnAlternateRecording() {
        val original = Track("qq:123", "Song", "Artist")
        val alternate = original.copy(id = "456")
        fun authority(stream: ResolvedPlayback?) = playbackAuthority(original, stream, PlaybackIntent.Normal,
            null, PlaybackAttempt.Official, PlaybackSourceMode.Automatic)
        val neteaseStream = ResolvedPlayback(PlaybackOrigin(alternate),
            OfficialAudio(java.net.URI("https://example.org/audio"), null))
        assertEquals(qq, authority(null))
        assertEquals(netease, authority(neteaseStream))
        assertFalse(authority(neteaseStream) == qq)
        assertFalse(authority(neteaseStream) == MusicProvider.Kugou)
        assertEquals(null, authority(neteaseStream.copy(origin = neteaseStream.origin.copy(scriptId = "independent"))))
    }

    @Test fun restoredAccountWithoutRadioCapabilityDoesNotOfferRadioActions() {
        val home = ProviderHomeData(
            provider = qq,
            accountId = "123456",
            generation = 3,
            daily = DiscoveryState(loading = true),
        )
        val homes = mapOf(qq to home)
        val first = buildAggregateFeaturedSlots(listOf(qq), homes)
        val again = buildAggregateFeaturedSlots(listOf(qq), homes)
        val radios = first.filterIsInstance<AggregateFeaturedSlot.ContinuousRadio>()
        assertTrue(radios.isEmpty())
        assertEquals(first.map(AggregateFeaturedSlot::key), again.map(AggregateFeaturedSlot::key))
        assertEquals(first.size, first.map(AggregateFeaturedSlot::key).distinct().size)
    }

    @Test fun aggregatePagesUseUniqueKeysForEveryEnabledPlatform() {
        val order = listOf(netease, qq, MusicProvider.Qishui, MusicProvider.Kugou, MusicProvider.Bodian)
        val playlist = { provider: MusicProvider, id: Long ->
            CatalogEntry(id, "歌单$id", "副标题", null, CatalogKind.Playlists, provider)
        }
        val homes = order.associateWith { provider ->
            ProviderHomeData(
                provider = provider,
                accountId = "account-${provider.name}",
                generation = 1,
                daily = DiscoveryState(loading = true),
                feeds = mapOf(
                    DiscoveryFeed.Playlists to DiscoveryState(entries = listOf(playlist(provider, 1), playlist(provider, 1))),
                    DiscoveryFeed.Trending to DiscoveryState(tracks = listOf(Track("1", "歌", "人"))),
                    DiscoveryFeed.NewSongs to DiscoveryState(tracks = listOf(Track("qq:1", "歌", "人"))),
                    DiscoveryFeed.LikedSuggestions to DiscoveryState(tracks = listOf(Track("2", "喜欢", "人"))),
                    DiscoveryFeed.SongSuggestions to DiscoveryState(tracks = listOf(Track("3", "相似", "人"))),
                    DiscoveryFeed.Regional to DiscoveryState(tracks = listOf(Track("4", "地区", "人"))),
                    DiscoveryFeed.Radios to DiscoveryState(entries = listOf(playlist(provider, 8))),
                ),
                albums = CatalogPageState(entries = listOf(CatalogEntry(5, "专辑", "歌手", null, CatalogKind.Albums, provider))),
                artists = CatalogPageState(entries = listOf(CatalogEntry(6, "歌手", "", null, CatalogKind.Artists, provider))),
            )
        }
        val slots = buildAggregateFeaturedSlots(
            order,
            homes,
        )
        assertEquals(slots.size, slots.map(AggregateFeaturedSlot::key).distinct().size)
        assertTrue(slots.none { it is AggregateFeaturedSlot.ContinuousRadio })
        val sections = buildAggregateHomeSections(
            order,
            homes,
            featuredCoverKeys = slots.filterIsInstance<AggregateFeaturedSlot.Cover>().map { it.entry.searchKey() }.toSet(),
        )
        assertEquals(sections.size, sections.map(AggregateHomeSection::key).distinct().size)
        assertEquals(listOf("same", "same#1", "other"), stableLazyKeys(listOf("same", "same", "other")))
    }

    @Test fun catalogGridRowKeysFollowAllContentsAndRemainUnique() {
        val first = CatalogEntry(1, "歌单一", "", null, CatalogKind.Playlists, netease)
        val second = CatalogEntry(2, "歌单二", "", null, CatalogKind.Playlists, netease)
        val replacement = CatalogEntry(3, "歌单三", "", null, CatalogKind.Playlists, netease)
        val original = stableCatalogRowKeys(listOf(first, second), columns = 2)
        assertEquals(original, stableCatalogRowKeys(listOf(first, second), columns = 2))
        assertTrue(original.single() != stableCatalogRowKeys(listOf(first, replacement), columns = 2).single())

        val repeatedRows = stableCatalogRowKeys(listOf(first, second, first, second), columns = 2)
        assertEquals(2, repeatedRows.distinct().size)
    }

    @Test fun catalogTrackColumnKeysFollowAllTracksAndRemainUnique() {
        val first = Track("one", "歌曲一", "歌手")
        val second = Track("two", "歌曲二", "歌手")
        val replacement = Track("three", "歌曲三", "歌手")
        val original = stableTrackColumnKeys(listOf(first, second), rowsPerColumn = 2)
        assertEquals(original, stableTrackColumnKeys(listOf(first, second), rowsPerColumn = 2))
        assertTrue(original.single() != stableTrackColumnKeys(listOf(first, replacement), rowsPerColumn = 2).single())

        val repeatedColumns = stableTrackColumnKeys(listOf(first, second, first, second), rowsPerColumn = 2)
        assertEquals(2, repeatedColumns.size)
        assertEquals(2, repeatedColumns.distinct().size)
    }

    @Test fun selectedNeteaseRegionUsesItsOwnHomeFeed() {
        assertEquals(DiscoveryFeed.Regional, aggregateRegionFeed(HomeRegion.All))
        assertEquals(DiscoveryFeed.RegionalSelection, aggregateRegionFeed(HomeRegion.Chinese))
        assertEquals(DiscoveryFeed.RegionalSelection, aggregateRegionFeed(HomeRegion.Korean))
    }

    @Test fun savedAlbumReplacesTheAggregateLibraryAndRejectsTheOlderSnapshot() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val release = CompletableDeferred<Unit>()
        val started = java.util.concurrent.atomic.AtomicInteger()
        var refreshing = false
        val album = CatalogEntry(4, "已收藏", "歌手", null, CatalogKind.Albums, netease)
        val store = AggregateCollectionsStore(
            scope = scope,
            providers = { listOf(netease) },
            order = { listOf(netease) },
            accountId = { "user" },
            generation = { 1 },
            fetch = { _, kind ->
                if (!refreshing) listOf(CatalogEntry(1, "旧快照", "歌手", null, kind, netease))
                else {
                    started.incrementAndGet()
                    release.await()
                    listOf(CatalogEntry(9, "过期快照", "歌手", null, kind, netease))
                }
            },
            clock = { 0L },
            ttlMs = 300_000L,
        )
        store.refresh(force = true)
        withTimeout(5_000) { while (store.albums.singleOrNull()?.shown?.id != 1L) yield() }
        refreshing = true
        store.refresh(force = true)
        withTimeout(5_000) { while (started.get() < 2) yield() }
        store.replaceKind(netease, CatalogKind.Albums, listOf(album))
        release.complete(Unit)
        delay(40)
        assertEquals(4L, store.albums.single().shown.id)
        assertFalse(store.isLoading)
    }

    @Test fun searchKeywordsKeepEveryPlatformInTheMergedList() {
        val merged = SearchKeywords.merge(listOf(
            listOf(SearchKeyword("甲"), SearchKeyword("乙")),
            listOf(SearchKeyword("甲"), SearchKeyword("丙")),
            listOf(SearchKeyword("丁")),
        ))
        assertEquals(listOf("甲", "丁", "乙", "丙"), merged.map(SearchKeyword::text))
    }

    @Test fun staleCollectionTaskCannotReplaceOrClearTheNewerAccount() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var account = "a"
        var generation = 1
        val started = java.util.concurrent.atomic.AtomicInteger()
        val release = CompletableDeferred<Unit>()
        val store = AggregateCollectionsStore(
            scope = scope,
            providers = { listOf(netease) },
            order = { listOf(netease, qq) },
            accountId = { account },
            generation = { generation },
            fetch = { _, kind ->
                val stamp = generation
                if (stamp == 1) {
                    started.incrementAndGet()
                    release.await()
                    listOf(CatalogEntry(1, "旧收藏", "歌手", null, kind, netease))
                } else {
                    listOf(CatalogEntry(2, "新收藏", "歌手", null, kind, netease))
                }
            },
            clock = { 0L },
            ttlMs = 0L,
        )
        store.refresh(force = true)
        withTimeout(5_000) { while (started.get() < 2) yield() }
        account = "b"
        generation = 2
        store.refresh(force = true)
        release.complete(Unit)
        withTimeout(5_000) {
            while (store.albums.singleOrNull()?.shown?.id != 2L || store.artists.singleOrNull()?.shown?.id != 2L || store.isLoading) {
                yield()
                delay(10)
            }
        }
        assertEquals(2L, store.albums.single().shown.id)
        assertEquals(2L, store.artists.single().shown.id)
        assertFalse(store.isLoading)
    }

    @Test fun exploreCategoryDropsResultsAfterTheAccountGenerationMoves() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var generation = 1
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val store = AggregateExploreStore(
            scope = scope,
            browsingProviders = { listOf(netease) },
            fetchCategoryPage = { _, _, _ ->
                if (!entered.isCompleted) entered.complete(Unit)
                release.await()
                CatalogPage(listOf(CatalogEntry(9, "分类", "", null, CatalogKind.Playlists, netease)))
            },
            accountId = { "user" },
            generation = { generation },
            clock = { 0L },
        )
        val spec = ExploreCategorySpec("华语", listOf(ExploreCategorySource(netease, "华语")))
        store.loadCategory(spec, force = true)
        withTimeout(5_000) { entered.await() }
        generation = 2
        store.invalidate(netease)
        release.complete(Unit)
        delay(50)
        assertTrue(store.categoryState(spec).entries.isEmpty())
    }

    @Test fun failedExploreRefreshRetainsOnlyTheMatchingOwnersAndRetriesOnlyFailedSources() = runBlocking {
        var generation = 1
        var attempt = 1
        val spec = ExploreCategorySpec("热门歌单", listOf(
            ExploreCategorySource(netease, "category:全部"), ExploreCategorySource(qq, "6")))
        val calls = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val store = AggregateExploreStore(
            scope = this, browsingProviders = { listOf(netease, qq) },
            accountId = { "user" }, generation = { generation }, clock = { 42L },
            fetchCategoryPage = { provider, key, _ ->
                calls += key
                if (attempt == 2 && provider == netease) error("network")
                CatalogPage(listOf(CatalogEntry(attempt.toLong(), key, "", null, CatalogKind.Playlists, provider)),
                    next = if (provider == qq) "50" else null)
            },
        )
        suspend fun awaitResult() = withTimeout(5_000) { while (store.categoryState(spec).loading) yield() }
        store.loadCategory(spec)
        awaitResult()
        attempt = 2
        store.loadCategory(spec, force = true)
        assertEquals(2, store.categoryState(spec).entries.size)
        awaitResult()
        assertTrue(store.categoryState(spec).error)
        assertEquals(listOf(1L, 2L), store.categoryState(spec).entries.map { it.id })
        assertTrue(store.categoryState(spec.copy(sources = spec.sources.take(1))).entries.isEmpty())
        store.loadCategory(spec)
        assertFalse(store.categoryState(spec).loading)
        attempt = 3
        calls.clear()
        store.loadCategory(spec, more = true)
        awaitResult()
        assertEquals(listOf("category:全部"), calls.toList())
        assertEquals(setOf(2L, 3L), store.categoryState(spec).entries.map { it.id }.toSet())
        assertFalse(store.categoryState(spec).error)
        generation++
        assertTrue(store.categoryState(spec).entries.isEmpty())
        store.loadCategory(spec)
        assertTrue(store.categoryState(spec).entries.isEmpty())
        awaitResult()
    }

    @Test fun failedChartsKeepDataForTheirOwnerAndRecoverWithoutReplayingOnTabSwitch() = runBlocking {
        var user = "one"
        var attempt = 0
        val store = AggregateExploreStore(
            scope = this, browsingProviders = { listOf(netease) },
            accountId = { user }, clock = { 42L },
            fetchCategoryPage = { _, _, _ -> error("unexpected") },
            fetchCharts = {
                if (++attempt == 2) error("network")
                listOf(CatalogEntry(attempt.toLong(), "榜单", "", null, CatalogKind.Playlists, it))
            },
        )
        suspend fun awaitResult() = withTimeout(5_000) { while (store.chartsLoading) yield() }
        store.loadCharts()
        awaitResult()
        store.loadCharts(force = true)
        awaitResult()
        assertTrue(store.chartsFailed(netease))
        assertEquals(1L, store.interleavedCharts.single().id)
        store.loadCharts()
        assertFalse(store.chartsLoading)
        store.loadCharts(force = true)
        awaitResult()
        assertEquals(3L, store.interleavedCharts.single().id)
        assertFalse(store.chartsFailed(netease))
        user = "two"
        assertTrue(store.interleavedCharts.isEmpty())
    }

    @Test fun requiredScriptListsDistinguishAnEmptyLibraryFromInvalidResults() {
        assertTrue(JSONObject("""{"items":[]}""").checkedScriptRows().scriptEntries(netease).isEmpty())
        for (invalid in listOf(null, JSONObject(), JSONObject("""{"items":[{}]}"""), "error")) {
            assertTrue(runCatching { invalid.checkedScriptRows() }.exceptionOrNull() is PluginFailure)
        }
        val page = JSONObject("""{"items":[{"id":"hot-6","title":"热门"}],"hasMore":true}""")
        assertEquals("hot-6", page.checkedScriptRows().scriptEntries(qq).single().remoteKey)
    }

    @Test fun scriptHomeFillsOnlyMissingSongsAndRetainsCachedRegionsWhenOffline() = runBlocking {
        val old = Track("old", "上次结果", "歌手")
        val shell = ProviderHomeData(netease, null, 0, blocks = listOf(
            ScriptBlock("trending", "热播", DiscoveryState()),
            ScriptBlock("regional", "地区", DiscoveryState(tracks = listOf(old), error = "加载失败")),
        ))
        val requested = java.util.concurrent.ConcurrentLinkedQueue<Int>()
        val offline = fillScriptHomeSongs(shell, 0) { area ->
            requested.add(area)
            throw java.io.IOException()
        }
        assertTrue(offline.failed)
        assertEquals(listOf(old), offline.blocks.last().state.tracks)
        assertEquals(listOf(7, 8, 16, 96), requested.sorted())
        val recovered = fillScriptHomeSongs(offline, 0) { area ->
            if (area == 8) throw java.io.IOException()
            listOf(Track("$area", "新歌", "歌手"), old)
        }
        assertFalse(recovered.failed)
        assertEquals(listOf("7", "96", "16", "old"), recovered.feeds.getValue(DiscoveryFeed.Regional).tracks.map { it.id })
        assertEquals(recovered, fillScriptHomeSongs(recovered, 0) { throw AssertionError("重复请求") })
    }

    @Test fun partialHomeResponseKeepsMissingSlotsAndHonorsGuestAndEmptyResults() {
        val schema = JSONObject("""{"blocks":[
            {"slot":"playlists","layout":"playlists","optional":true},
            {"slot":"newSongs","layout":"songs","optional":true},
            {"slot":"radios","layout":"playlists","requiresLogin":true}
        ]}""")
        val guest = ProviderHomeData(qq, null, 2)
        val first = scriptHomeBlocks(schema, JSONObject("""{
            "playlists":[{"id":"personal","title":"歌单"}],
            "newSongs":[{"id":"first","title":"第一首"}],
            "radios":[{"id":"private","title":"电台"}]
        }"""), guest)
        assertEquals(listOf("playlists", "newSongs"), first.map { it.slot })
        val partial = scriptHomeBlocks(schema, JSONObject("""{"newSongs":[{"id":"second","title":"第二首"}]}"""),
            guest.copy(blocks = first))
        assertEquals(first.first().state.entries, partial.first().state.entries)
        assertTrue(partial.first().state.error != null)
        assertEquals("第二首", partial.last().state.tracks.single().title)
        val recovered = scriptHomeBlocks(schema, JSONObject("""{"playlists":[],"newSongs":[]}"""),
            guest.copy(blocks = partial))
        assertTrue(recovered.all { it.state.error == null && it.state.entries.isEmpty() && it.state.tracks.isEmpty() })
    }

    @Test fun retryOnlyTouchesFailedHomeAndKeepsSuccessfulSections() = runBlocking {
        val store = AggregateHomeStore(this, { listOf(qq, netease) }, { null }, { 1 },
            { error("retry must reuse the previous seed") }, { error("no liked recommendations") }, clock = { 123L })
        val daily = DiscoveryState(tracks = listOf(Track("1", "保留", "歌手")))
        val good = ProviderHomeData(qq, null, 1, daily = daily, scriptRevision = PluginHub.revision(qq))
        val bad = ProviderHomeData(netease, null, 1, daily = daily, scriptRevision = PluginHub.revision(netease),
            albums = CatalogPageState(error = true))
        assertEquals(PluginOutcome.OK, good.outcome)
        assertEquals(PluginOutcome.Partial, bad.outcome)
        assertEquals(PluginOutcome.Failed, bad.copy(daily = DiscoveryState()).outcome)
        store.homes[qq] = good
        store.homes[netease] = bad
        store.retryFailed()
        store.retryFailed()
        assertEquals(setOf(netease), store.loadingProviders)
        withTimeout(5_000) { while (store.isLoading) yield() }
        assertEquals(good, store.dataFor(qq))
        assertEquals(daily, store.dailyFor(netease))
        assertEquals(PluginOutcome.OK, store.dataFor(netease)?.outcome)
        store.retryFailed()
        assertFalse(store.isLoading)
    }

    @Test fun serviceGrantLoadsRealScenesOnceWithoutReloadingSuccessfulFeeds() = runBlocking {
        var calls = 0
        val fresh = List(7) { ListeningScene("真实场景$it", "remote-$it", it) }
        val store = AggregateHomeStore(this, { listOf(qq) }, { null }, { 1 },
            { error("stable recommendations should not reload") }, { error("no library refresh") },
            clock = { 321L }, fetchScenes = { adapter ->
                assertEquals(PluginHub.revision(qq), adapter.revision)
                calls++
                fresh
            })
        val current = PluginHub.revision(qq)
        val failed = HomeScenes(ListeningScene.preferences, issue = SceneIssue.Service, attemptedAt = 123L,
            failureCode = "signer-token-required")
        val daily = DiscoveryState(tracks = listOf(Track("1", "保留", "歌手")))
        store.homes[qq] = ProviderHomeData(qq, null, 1, daily = daily, sceneShelf = failed,
            loadedAt = 123L, scriptRevision = "old")
        store.retryScenes(qq)
        assertFalse(store.isLoading)
        store.serviceChanged(qq, ServiceRevision("old", "intermediate", true))
        assertFalse(store.isLoading)
        store.serviceChanged(qq, ServiceRevision("intermediate", current, true))
        store.loadAll()
        withTimeout(5_000) { while (store.isLoading) yield() }
        assertEquals(1, calls)
        assertEquals(HomeScenes(fresh, attemptedAt = 321L), store.dataFor(qq)?.sceneShelf)
        assertEquals(daily, store.dailyFor(qq))
    }

    @Test fun retryChartsCoalescesAndCancellationLeavesCacheRetryable() = runBlocking {
        val requests = java.util.concurrent.ConcurrentLinkedQueue<MusicProvider>()
        var attempt = 0
        val store = AggregateExploreStore(this, { listOf(qq, netease) },
            fetchCategoryPage = { _, _, _ -> error("unexpected") },
            fetchCharts = {
                requests.add(it)
                if (it == qq && attempt == 1) error("network")
                if (it == qq && attempt == 2) throw PluginFailure("cancelled", "cancelled")
                listOf(CatalogEntry(attempt.toLong(), "榜单", "", null, CatalogKind.Playlists, it))
            }, clock = { 42L })
        suspend fun awaitResult() = withTimeout(5_000) { while (store.chartsLoading) yield() }
        store.loadCharts()
        awaitResult()
        attempt++
        store.loadCharts(force = true)
        awaitResult()
        assertTrue(store.chartsFailed(qq))
        requests.clear()
        attempt++
        store.retryFailedCharts()
        store.retryFailedCharts()
        awaitResult()
        assertTrue(store.chartsFailed(qq))
        assertEquals(0L, store.chartsFor(qq).single().id)
        assertEquals(listOf(qq), requests.toList())
        attempt++
        store.retryFailedCharts()
        awaitResult()
        assertEquals(listOf(qq, qq), requests.toList())
        assertFalse(store.chartsFailed(qq))
        assertEquals(1L, store.chartsFor(netease).single().id)
    }

    @Test fun sceneFailuresKeepTheModuleAndRetryIndependentlyOfSuccessfulPlaylists() = runBlocking {
        val playlists = DiscoveryState(entries = listOf(CatalogEntry(1L, "歌单", "", null, CatalogKind.Playlists, qq)))
        var home = ProviderHomeData(qq, "user", 1, sceneShelf = HomeScenes(),
            feeds = mapOf(DiscoveryFeed.Playlists to playlists))
        val loads = HomeSceneRequests(this, { 123L }, 900_000L, null)
        fun request(force: Boolean = true, response: () -> Any?) {
            loads.load(home, force, { true }, { home = home.copy(sceneShelf = it) }) { parseListeningScenes(response()) }
        }
        suspend fun settled() = withTimeout(3000L) { while (home.sceneShelf!!.refreshing) yield() }
        request { JSONObject("""{"error":"unavailable"}""") }
        val section = buildAggregateHomeSections(listOf(qq), mapOf(qq to home), emptySet()).first()
        assertTrue((section as AggregateHomeSection.ListeningScenes).shelf.loading)
        settled()
        assertTrue(home.failed && !home.feedFailed)
        assertEquals(PluginOutcome.Partial, home.outcome)
        request { org.json.JSONArray("""[{"title":"跑步","mode":"run","sceneId":7}]""") }
        settled()
        val good = listOf(ListeningScene("跑步", "run", 7))
        assertEquals(good, home.sceneShelf!!.modes)
        assertFalse(home.failed)
        request(false) { throw AssertionError("重复请求") }
        request { org.json.JSONArray() }
        assertFalse(home.sceneShelf!!.loading)
        settled()
        assertTrue(home.failed)
        assertEquals(good, home.sceneShelf!!.modes)
        request { throw PluginFailure("signer-account", "授权") }
        settled()
        assertEquals(SceneIssue.Service, home.sceneShelf!!.issue)
        assertTrue(home.sceneShelf!!.blocked)
        assertEquals(good, home.sceneShelf!!.modes)
        assertEquals(playlists, home.feeds[DiscoveryFeed.Playlists])
    }

    @Test fun atomicHomeRetryOnlyMergesFailedSlots() {
        val schema = JSONObject("""{"blocks":[{"slot":"newSongs","layout":"songs"},{"slot":"trending","layout":"songs"}]}""")
        val good = ScriptBlock("newSongs", "新歌", DiscoveryState(tracks = listOf(Track("1", "保留", "歌手"))))
        val bad = ScriptBlock("trending", "热播", DiscoveryState(error = "失败"))
        val home = ProviderHomeData(qq, null, 1, blocks = listOf(good, bad))
        val result = scriptHomeBlocks(schema, JSONObject("""{"newSongs":[],"trending":[]}"""), home, setOf("trending"))
        assertEquals(good, result.first())
        assertEquals(PluginOutcome.OK, home.copy(blocks = result).outcome)
    }

    @Test(expected = kotlinx.coroutines.CancellationException::class)
    fun cancelledPluginRequestDoesNotProduceAHomeFailure() {
        homeRequest<Unit> { throw PluginFailure("cancelled", "cancelled") }
    }

    @Test fun guestAuthRequirementIsNotRetriedAsAHomeFailure() = runBlocking {
        val cached = Track("1", "保留", "歌手")
        val home = ProviderHomeData(qq, null, 1, blocks = listOf(
            ScriptBlock("trending", "热门", DiscoveryState(tracks = listOf(cached), error = "失败"))))
        val rejected = PluginFailure("auth-required", "login")
        val pending = fillScriptHomeSongs(home, 0) { throw rejected }
        assertTrue(pending.awaitingLogin)
        assertFalse(pending.failed)
        assertEquals(PluginOutcome.Pending, pending.outcome)
        assertEquals(listOf(cached), pending.feeds.getValue(DiscoveryFeed.Trending).tracks)
        assertEquals(pending, fillScriptHomeSongs(pending, 0) { throw AssertionError("重复请求") })
        assertFalse(rejected.guestLoginRequired("signed-in"))
        assertFalse(PluginFailure("network", "network").guestLoginRequired(null))
    }

    @Test fun guestExploreBlocksOnlyRejectedOperationsUntilLogin() = runBlocking {
        var user: String? = null
        val calls = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val providers = listOf(qq, netease)
        val spec = ExploreCategorySpec("推荐", providers.map { ExploreCategorySource(it, "mix") })
        fun entries(provider: MusicProvider, key: String): List<CatalogEntry> {
            calls.add(key)
            if (provider == qq && user == null && key != "public") throw PluginFailure("auth-required", "login")
            return listOf(CatalogEntry(1, "歌单", "", null, CatalogKind.Playlists, provider))
        }
        val store = AggregateExploreStore(this, { providers }, accountId = { user },
            fetchCharts = { entries(it, "charts") },
            fetchCategoryPage = { p, key, _ -> CatalogPage(entries(p, key)) }, clock = { 100L })
        suspend fun load(category: ExploreCategorySpec = spec) {
            store.loadCharts(force = true)
            store.loadCategory(category, force = true)
            withTimeout(5_000) { while (store.chartsLoading || store.categoryState(category).loading) yield() }
        }
        load()
        assertTrue(store.chartsAwaitingLogin(qq))
        assertFalse(store.chartsFailed(qq))
        assertEquals(setOf(qq), store.categoryState(spec).awaitingLogin)
        assertFalse(store.categoryState(spec).error)
        assertFalse(store.categoryState(spec).hasMore)
        assertEquals(netease, store.categoryState(spec).entries.single().provider)
        calls.clear()
        load()
        assertEquals(listOf("charts", "mix"), calls.sorted())
        val other = ExploreCategorySpec("公开", listOf(ExploreCategorySource(qq, "public")))
        load(other)
        assertEquals(qq, store.categoryState(other).entries.single().provider)
        user = "signed-in"
        load()
        assertFalse(store.chartsAwaitingLogin(qq))
        assertTrue(store.categoryState(spec).awaitingLogin.isEmpty())
        assertEquals(2, store.categoryState(spec).entries.size)
    }
}
