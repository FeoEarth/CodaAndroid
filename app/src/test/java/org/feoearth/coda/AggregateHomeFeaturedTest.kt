package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = android.app.Application::class, sdk = [35])
class AggregateHomeFeaturedTest {
    @get:org.junit.Rule
    val registry: org.junit.rules.TestRule = org.feoearth.coda.RegisteredPlatforms(radios = true)

    @Test fun dailyTitlesAndActionsFollowRegisteredMetadata() {
        assertEquals("潮趣日推", aggregateDailyTitle(MusicProvider.Bodian))
        assertEquals("每日 30 首", aggregateDailyTitle(MusicProvider.QQ))
        assertEquals("每日推荐", aggregateDailyTitle(MusicProvider.Netease))
        assertEquals("每日推荐", aggregateDailyTitle(MusicProvider.Kugou))
        assertTrue(MusicProvider.Bodian.supportsDailySongs())
        assertTrue(MusicProvider.Kugou.supportsDailySongs())
        assertFalse(MusicProvider.Qishui.supportsDailySongs())
        assertTrue(MusicProvider.Kugou.supportsPersonalFm())
        assertFalse(MusicProvider.Qishui.supportsPersonalFm())
        assertTrue(MusicProvider.Kugou.playsAggregateRadio())
        assertTrue(MusicProvider.Bodian.playsAggregateRadio())
    }

    @Test fun artistsAreSplitDedupedAndCappedAtSix() {
        val tracks = listOf(
            Track("1", "一", "周杰伦 / 林俊杰", artists = listOf(TrackArtist("周杰伦 / 林俊杰"))),
            Track("2", "二", "林俊杰 / 陈奕迅"),
            Track("3", "三", "  "),
            Track("4", "四", "A / B / C / D / E"),
        )
        assertEquals("周杰伦、林俊杰、陈奕迅、A、B、C以及其他", aggregateFeatureArtists(tracks))
        assertEquals("周杰伦、林俊杰", aggregateFeatureArtists(listOf(tracks[0]), limit = 6))
        assertEquals("", aggregateFeatureArtists(listOf(Track("0", "空", "   "))))
    }

    @Test fun signedInPlatformsAlternateMixAndCoverAndKeepAndroidRadios() {
        val netease = home(MusicProvider.Netease, daily = listOf(Track("n", "歌", "歌手")), radar = true, playlists = 1)
        val qq = home(MusicProvider.QQ, daily = listOf(Track("q", "歌", "歌手")), playlists = 1)
        val slots = buildAggregateFeaturedSlots(listOf(MusicProvider.Netease, MusicProvider.QQ), mapOf(
            MusicProvider.Netease to netease,
            MusicProvider.QQ to qq,
        ))
        assertEquals(
            listOf(
                "daily:Netease",
                "daily:QQ",
                "cover:Netease:0",
                "cover:QQ:0",
                "radio:Netease:PersonalFm",
                "radio:QQ:PersonalFm",
                "cover:Netease:1",
                "radio:QQ:GuessYouLike",
                "heartbeat:Netease",
            ),
            slots.map(AggregateFeaturedSlot::key),
        )
        val qqRadios = slots.filterIsInstance<AggregateFeaturedSlot.ContinuousRadio>().filter { it.provider == MusicProvider.QQ }
        assertEquals(listOf("私人漫游", "猜你喜欢"), qqRadios.map { it.title })
        assertTrue(slots.any { it is AggregateFeaturedSlot.Heartbeat })
    }

    @Test fun bodianDailyUsesItsOwnTitleAndDropsTheSamePlaylistFromCovers() {
        val daily = Track("b", "潮", "波点歌手")
        val home = home(
            MusicProvider.Bodian,
            daily = listOf(daily),
            playlists = 0,
            extraPlaylists = listOf(
                CatalogEntry(1, "潮趣日推", "重复", null, CatalogKind.Playlists, MusicProvider.Bodian),
                CatalogEntry(2, "其他歌单", "编辑", null, CatalogKind.Playlists, MusicProvider.Bodian),
            ),
        )
        val slots = buildAggregateFeaturedSlots(listOf(MusicProvider.Bodian), mapOf(MusicProvider.Bodian to home))
        val card = slots.filterIsInstance<AggregateFeaturedSlot.Daily>().single()
        assertEquals("潮趣日推", card.title)
        assertEquals("波点歌手", aggregateFeatureArtists(card.tracks))
        val covers = slots.filterIsInstance<AggregateFeaturedSlot.Cover>()
        assertEquals(listOf("其他歌单"), covers.map { it.entry.title })
        assertTrue(slots.any { it is AggregateFeaturedSlot.ContinuousRadio && it.title == "私人漫游" })
        assertTrue(slots.any { it is AggregateFeaturedSlot.Heartbeat && it.provider == MusicProvider.Netease }.not())
    }

    @Test fun loadingPlaceholdersKeepTheKeyOfTheCardThatReplacesThem() {
        val loading = ProviderHomeData(
            provider = MusicProvider.Netease,
            accountId = "1",
            generation = 1,
            daily = DiscoveryState(loading = true),
            radars = DiscoveryState(loading = true),
        )
        val waiting = buildAggregateFeaturedSlots(listOf(MusicProvider.Netease), mapOf(MusicProvider.Netease to loading))
        assertTrue(waiting.first() is AggregateFeaturedSlot.Daily)
        assertEquals(List(4) { "cover:Netease:$it" }, waiting.filterIsInstance<AggregateFeaturedSlot.Pending>().map { it.key })

        val ready = home(MusicProvider.Netease, daily = listOf(Track("n", "歌", "歌手A / 歌手B")), radar = true, playlists = 1)
        val loaded = buildAggregateFeaturedSlots(listOf(MusicProvider.Netease), mapOf(MusicProvider.Netease to ready))
        assertEquals("daily:Netease", loaded.first().key)
        assertEquals("歌手A、歌手B", aggregateFeatureArtists((loaded.first() as AggregateFeaturedSlot.Daily).tracks))
        assertEquals(
            waiting.filterIsInstance<AggregateFeaturedSlot.Pending>().map { it.key }.take(2),
            loaded.filterIsInstance<AggregateFeaturedSlot.Cover>().map { it.key },
        )
    }

    @Test fun guestAndSettledEmptyDailyDoNotLeaveACardBehind() {
        val guest = ProviderHomeData(MusicProvider.Netease, accountId = null, generation = 1, daily = DiscoveryState(loading = true))
        assertTrue(buildAggregateFeaturedSlots(listOf(MusicProvider.Netease), mapOf(MusicProvider.Netease to guest)).none { it is AggregateFeaturedSlot.Daily })
        val empty = ProviderHomeData(
            MusicProvider.Kugou, accountId = "k", generation = 1,
            daily = DiscoveryState(),
            feeds = mapOf(DiscoveryFeed.Playlists to DiscoveryState()),
        )
        val slots = buildAggregateFeaturedSlots(listOf(MusicProvider.Kugou), mapOf(MusicProvider.Kugou to empty))
        assertTrue(slots.none { it is AggregateFeaturedSlot.Daily })
        assertTrue(slots.single() is AggregateFeaturedSlot.ContinuousRadio)
    }

    @Test fun dailyAndMultipleRadioActionsBorrowDistinctAlbumsInTrackOrder() {
        val provider = MusicProvider.QQ
        val first = "https://p1.music.126.net/a.jpg?param=128y128"
        val urls = listOf(null, "  ", first, first.replace("128", "512"), "https://img.test/b", "https://img.test/c")
        val tracks = urls.mapIndexed { i, url -> Track(i.toString(), "歌曲", "歌手", artwork = url) }
        val data = home(provider, tracks, playlists = 0)
        val slots = buildAggregateFeaturedSlots(listOf(provider), mapOf(provider to data)) { error("Unneeded library lookup") }
        assertEquals(first, slots.filterIsInstance<AggregateFeaturedSlot.Daily>().single().artwork)
        assertEquals(listOf("https://img.test/b", "https://img.test/c"),
            slots.filterIsInstance<AggregateFeaturedSlot.ContinuousRadio>().map { it.artwork })
        assertEquals(tracks, (slots.first() as AggregateFeaturedSlot.Daily).tracks)
    }

    @Test fun continuousCoverPrefersAnUnshownPlaylistAndPreservesTheFourPlaylistCards() {
        val provider = MusicProvider.Kugou
        val daily = Track("a", "歌曲", "歌手", artwork = "https://img.test/album")
        val playlists = List(5) { CatalogEntry(it.toLong(), "歌单$it", "", "https://img.test/$it", CatalogKind.Playlists, provider) }
        val data = home(provider, listOf(daily), playlists = 0, extraPlaylists = playlists)
        val slots = buildAggregateFeaturedSlots(listOf(provider), mapOf(provider to data))
        assertEquals(playlists.take(4), slots.filterIsInstance<AggregateFeaturedSlot.Cover>().map { it.entry })
        assertEquals(playlists.last().artwork, slots.filterIsInstance<AggregateFeaturedSlot.ContinuousRadio>().single().artwork)
        val alone = home(provider, listOf(daily), playlists = 0)
        assertEquals(daily.artwork, FeaturedMixCovers(alone) { error("Unneeded library lookup") }.next())
    }

    @Test fun onlyUseAnAlreadyAvailableLibraryCoverFromTheSameProviderAsALastResort() {
        val provider = MusicProvider.Kugou
        val data = home(provider, emptyList(), playlists = 0)
        val own = CatalogEntry(1, "收藏", "", "https://img.test/own", CatalogKind.Playlists, provider)
        val foreign = own.copy(provider = MusicProvider.QQ, artwork = "https://img.test/other")
        fun radio(playlists: List<CatalogEntry>) = buildAggregateFeaturedSlots(listOf(provider), mapOf(provider to data)) {
            assertEquals(provider, it)
            playlists
        }.filterIsInstance<AggregateFeaturedSlot.ContinuousRadio>().single()
        val pending = radio(listOf(foreign))
        assertEquals(null, pending.artwork)
        val ready = radio(listOf(foreign, own))
        assertEquals(own.artwork, ready.artwork)
        assertEquals(pending.key, ready.key)
        val guest = data.copy(accountId = null)
        assertTrue(buildAggregateFeaturedSlots(listOf(provider), mapOf(provider to guest)) { error("Guest lookup") }.isEmpty())
    }

    private fun home(
        provider: MusicProvider,
        daily: List<Track>,
        radar: Boolean = false,
        playlists: Int,
        extraPlaylists: List<CatalogEntry> = emptyList(),
    ): ProviderHomeData {
        val covers = extraPlaylists.ifEmpty {
            List(playlists) { CatalogEntry(it + 1L, "歌单$it", "副标题", null, CatalogKind.Playlists, provider) }
        }
        val radars = if (radar) listOf(CatalogEntry(90, "雷达", "雷达说明", null, CatalogKind.Playlists, provider)) else emptyList()
        return ProviderHomeData(
            provider = provider,
            accountId = "account",
            generation = 1,
            daily = DiscoveryState(tracks = daily),
            radars = DiscoveryState(entries = radars),
            feeds = mapOf(DiscoveryFeed.Playlists to DiscoveryState(entries = covers)),
        )
    }
}
