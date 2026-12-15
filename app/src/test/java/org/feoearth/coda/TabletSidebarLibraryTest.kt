package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = android.app.Application::class, sdk = [35])
class TabletSidebarLibraryTest {
    @get:org.junit.Rule
    val registry: org.junit.rules.TestRule = org.feoearth.coda.RegisteredPlatforms()

    private val netease = MusicProvider.Netease
    private val qq = MusicProvider.QQ
    private val qishui = MusicProvider.Qishui
    private val owned = CatalogEntry(10, "创建的", "", null, CatalogKind.Playlists, provider = netease, owned = true)
    private val liked = owned.copy(id = 11, title = "我喜欢", likedList = true)
    private val saved = owned.copy(id = 12, title = "收藏的", owned = false)

    @Test fun noEnabledAccountKeepsLocalShortcutsAndNoCloud() {
        val library = tabletSidebarAggregateLibrary(emptyList(), emptyMap())
        assertEquals(listOf(PhonePage.Downloads, PhonePage.History), library.shortcuts)
        assertNull(library.primaryLiked)
        assertTrue(library.platformSections.isEmpty())
    }

    @Test fun neteaseSectionKeepsLikedFirstAndDropsOtherPlatforms() {
        val stale = owned.copy(id = 13, provider = qq)
        val library = tabletSidebarAggregateLibrary(
            listOf(netease),
            mapOf(netease to listOf(saved, owned, liked, owned, stale)),
        )
        assertEquals(listOf(PhonePage.LikedSongs, PhonePage.OnlineHistory, PhonePage.Collections,
            PhonePage.Cloud, PhonePage.Downloads), library.shortcuts)
        assertEquals(liked, library.primaryLiked)
        val section = library.platformSections.single()
        assertEquals(listOf(liked, owned, saved), section.playlists)
        assertTrue(section.canCreate)
    }

    @Test fun qishuiSeparatesOwnedFromSavedAndDoesNotAdvertiseCloud() {
        val qishuiOwned = owned.copy(provider = qishui)
        val qishuiSaved = saved.copy(provider = qishui)
        val qishuiLiked = liked.copy(provider = qishui)
        val library = tabletSidebarAggregateLibrary(
            listOf(qishui),
            mapOf(qishui to listOf(qishuiSaved, qishuiOwned, qishuiLiked)),
        )
        assertEquals(listOf(PhonePage.LikedSongs, PhonePage.OnlineHistory, PhonePage.Collections, PhonePage.Downloads),
            library.shortcuts)
        assertFalse(PhonePage.Cloud in library.shortcuts)
        assertEquals(listOf(qishuiLiked, qishuiOwned, qishuiSaved), library.platformSections.single().playlists)
        assertTrue(library.platformSections.single().canCreate)
    }

    @Test fun likedSongsStayAggregatedWhileEachPlatformKeepsItsOwnList() {
        val qqLiked = liked.copy(id = 21, provider = qq, title = "我喜欢")
        val qqOwned = owned.copy(id = 22, provider = qq)
        val library = tabletSidebarAggregateLibrary(
            listOf(netease, qq),
            mapOf(netease to listOf(liked, owned), qq to listOf(qqOwned, qqLiked)),
        )
        assertEquals(1, library.shortcuts.count { it == PhonePage.LikedSongs })
        assertEquals(listOf(liked, owned), library.platformSections.first { it.provider == netease }.playlists)
        assertEquals(listOf(qqLiked, qqOwned), library.platformSections.first { it.provider == qq }.playlists)
        val merged = mergeLikedTracks(listOf(
            listOf(Track("a", "甲", "A"), Track("c", "丙", "A")),
            listOf(Track("b", "乙", "B"), Track("a", "甲", "B")),
        ))
        assertEquals(listOf("a", "b", "c"), merged.map(Track::id))
    }

    @Test fun kugouWithoutCollectionsDoesNotAdvertiseTheCollectionShortcut() {
        val library = tabletSidebarAggregateLibrary(listOf(MusicProvider.Kugou), mapOf(MusicProvider.Kugou to emptyList()))
        assertFalse(PhonePage.Collections in library.shortcuts)
        assertFalse(PhonePage.LikedSongs in library.shortcuts)
        assertTrue(PhonePage.OnlineHistory in library.shortcuts)
    }

    @Test fun avatarCycleChangesOnlyTheDisplayedIdentity() {
        val accounts = listOf(
            SavedMusicAccount(netease, "n", "网易", null, true),
            SavedMusicAccount(qq, "q", "QQ", null, true),
        )
        val order = listOf(netease, qq, qishui)
        assertEquals(qq, cyclePadDisplayedAccount(accounts, netease, 1))
        assertEquals(netease, cyclePadDisplayedAccount(accounts, qq, 1))
        assertEquals(accounts[1], resolvePadDisplayedAccount(accounts, qq))
        assertEquals(order, order.toList())
        assertEquals("2 个平台", padEnabledPlatformSummary(2, 3))
        assertEquals("1 个游客平台", padEnabledPlatformSummary(0, 1))
    }
}
