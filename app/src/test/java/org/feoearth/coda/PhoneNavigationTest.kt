package org.feoearth.coda

import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneNavigationTest {
    @Test fun interruptedSlidesKeepBothPageEdgesOnReversalAndOnAThirdTap() = runBlocking {
        for (width in listOf(321, 720, 1081)) {
            val slide = PhoneTabSlide(PhoneTab.Home).toward(PhoneTab.Explore)
            fun PhoneTabSlide.x(tab: PhoneTab) = startPixel(width) + pages.indexOf(tab) * width
            for (i in 0..60) {
                slide.position.snapTo(i / 60f)
                val back = slide.toward(PhoneTab.Home)
                val third = slide.toward(PhoneTab.Library)
                for (next in listOf(back, third)) {
                    assertEquals(slide.x(PhoneTab.Home), next.x(PhoneTab.Home))
                    assertEquals(slide.x(PhoneTab.Explore), next.x(PhoneTab.Explore))
                    assertEquals(next.x(PhoneTab.Home) + width, next.x(PhoneTab.Explore))
                    next.position.snapTo(next.destination)
                    assertEquals(0, next.x(next.target))
                }
            }
        }
    }

    private val playlist = CatalogEntry(123, "歌单", "", null, CatalogKind.Playlists)

    @Test
    fun sidebarSelectionStartsAtItsOwnRootAndPersistsOnRelatedPages() {
        val key = sidebarPlaylistKey(playlist)
        val selected = PhoneNavigation().openSidebar(PhoneDestination(PhoneTab.Library, collection = playlist), key)
        val artist = CatalogEntry(135, "歌手", "", null, CatalogKind.Artists)
        val related = selected.current.openRelated(artist)

        assertTrue(selected.current.isSidebarRoot)
        assertFalse(related.isSidebarRoot)
        assertEquals(key, related.sidebarRoot?.key)
        assertEquals(selected.current, related.parent())
        assertEquals(PhoneDestination(PhoneTab.Library), selected.current.parent())
        assertEquals(PhoneDestination(PhoneTab.Home), selected.replace(related).remove(playlist).current)
    }

    @Test
    fun selectingASidebarTabDoesNotRestoreItsOldDetailPage() {
        val saved = PhoneNavigation().replace(PhoneDestination(PhoneTab.Explore, collection = playlist)).select(PhoneTab.Library)
        val root = PhoneDestination(PhoneTab.Explore)

        assertEquals(root, saved.openSidebar(root, sidebarTabKey(PhoneTab.Explore)).current)
        assertEquals(playlist, saved.select(PhoneTab.Explore).current.collection)
    }

    @Test
    fun switchingTabsRestoresTheStackAndReselectingPopsOnlyThatTab() {
        val charts = PhoneDestination(PhoneTab.Home, PhonePage.Charts)
        val detail = charts.copy(collection = playlist)
        val history = PhoneDestination(PhoneTab.Library, PhonePage.History)
        val navigation = PhoneNavigation().replace(detail).select(PhoneTab.Library).replace(history)

        assertEquals(history, navigation.current)
        assertEquals(detail, navigation.select(PhoneTab.Home).current)
        assertEquals(charts, detail.parent())

        val popped = navigation.select(PhoneTab.Home).select(PhoneTab.Home)
        assertEquals(PhoneDestination(PhoneTab.Home), popped.current)
        assertEquals(history, popped.select(PhoneTab.Library).current)
    }

    @Test
    fun draggingAcrossTabsAndSettlingPreservesBothStacks() {
        val history = PhoneDestination(PhoneTab.Library, PhonePage.History)
        val detail = PhoneDestination(
            PhoneTab.Explore, PhonePage.ExploreCategory, collection = playlist, exploreCategory = "精品歌单",
        )
        val navigation = PhoneNavigation(tab = PhoneTab.Library).replace(history).replace(detail)

        val dragged = navigation.select(PhoneTab.Explore, popToRootOnReselect = false)
        assertEquals(detail, dragged.current)
        assertEquals(dragged, dragged.select(PhoneTab.Explore, popToRootOnReselect = false))
        val draggedBack = dragged.select(PhoneTab.Library, popToRootOnReselect = false)
        assertEquals(history, draggedBack.current)
        assertEquals(detail, draggedBack.destination(PhoneTab.Explore))
    }

    @Test
    fun deletingAPlaylistRemovesItFromOtherTabsWithoutTouchingOtherProviders() {
        val spare = playlist.copy(provider = MusicProvider.QQ)
        val source = PhoneNavigation()
            .replace(PhoneDestination(PhoneTab.Home, PhonePage.Playlists, playlist))
            .replace(PhoneDestination(PhoneTab.Explore, collection = playlist.copy(title = "新名称")))
            .replace(PhoneDestination(PhoneTab.Library, collection = spare))

        val after = source.remove(playlist)
        assertEquals(PhoneDestination(PhoneTab.Home, PhonePage.Playlists), after.current)
        assertEquals(PhoneDestination(PhoneTab.Explore), after.select(PhoneTab.Explore).current)
        assertEquals(spare, after.select(PhoneTab.Library).current.collection)
    }

    @Test
    fun albumBackReturnsToTheArtistAndPreservesItsStateKey() {
        val artist = CatalogEntry(8, "Artist", "", null, CatalogKind.Artists, MusicProvider.QQ, remoteKey = "artistMID")
        val album = CatalogEntry(9, "Album", "", null, CatalogKind.Albums, MusicProvider.QQ, remoteKey = "albumMID")
        val artistRoute = PhoneDestination(PhoneTab.Explore, collection = artist)
        val albumRoute = artistRoute.openRelated(album)
        assertEquals(2, albumRoute.depth)
        assertEquals(listOf(artist, album), albumRoute.collections)
        assertEquals(artistRoute, albumRoute.parent())
        assertEquals(artistRoute.collectionStateKey, albumRoute.collectionStateKeys.first())
        assertEquals(artistRoute, albumRoute.openRelated(artist))
        val navigation = PhoneNavigation().select(PhoneTab.Explore).replace(albumRoute)
        assertEquals(albumRoute, navigation.select(PhoneTab.Library).select(PhoneTab.Explore).current)
        assertEquals(artistRoute, navigation.remove(album).current)
    }

    @Test
    fun closingAnExplorePlaylistReturnsToItsCategory() {
        val category = PhoneDestination(PhoneTab.Explore, PhonePage.ExploreCategory, exploreCategory = "精品歌单")
        val detail = category.copy(collection = playlist)

        assertEquals("精品歌单", detail.pageTitle)
        assertEquals(category, detail.parent())
        assertEquals(PhoneDestination(PhoneTab.Explore), category.parent())
    }

    @Test
    fun openingAnAlbumFromTheFullArtistSectionRetainsBothScrollPositions() {
        val artist = CatalogEntry(8, "歌手", "", null, CatalogKind.Artists)
        val album = CatalogEntry(9, "专辑", "", null, CatalogKind.Albums)
        val artistRoute = PhoneDestination(PhoneTab.Explore, collection = artist)
        val section = artistRoute.copy(artistSection = ArtistSectionDestination(artist, ArtistSection.Albums))
        val albumRoute = section.openRelated(album)

        assertEquals(3, albumRoute.depth)
        assertEquals(section, albumRoute.parent())
        assertEquals(artistRoute, section.parent())
        assertEquals(setOf(artistRoute.collectionStateKey, section.collectionStateKey, albumRoute.collectionStateKey),
            albumRoute.collectionStateKeys.toSet())
    }

    @Test
    fun navigationSurvivesSavedStateSerialization() {
        val before = PhoneNavigation()
            .replace(PhoneDestination(PhoneTab.Home, PhonePage.Charts))
            .select(PhoneTab.Explore)
            .replace(PhoneDestination(PhoneTab.Explore, collection = playlist.copy(artwork = "https://example.org/art", remoteKey = "key")))
        val bytes = ByteArrayOutputStream()
        ObjectOutputStream(bytes).use { it.writeObject(before) }

        val restored = ObjectInputStream(ByteArrayInputStream(bytes.toByteArray())).use { it.readObject() }
        assertEquals(before, restored)
    }
}
