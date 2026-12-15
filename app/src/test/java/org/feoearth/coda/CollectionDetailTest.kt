// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CollectionDetailTest {
    private val origin = MusicProvider.of("origin")
    private val target = MusicProvider.of("target")
    private val other = MusicProvider.of("other")
    private val artist = CatalogEntry(1, "Artist", "", null, CatalogKind.Artists, origin)

    @Test fun platformsRequireSearchAndADestinationOfTheSameKind() {
        val sources = listOf(origin, target, other, target)
        val supported = detailPlatforms(artist, sources) { provider, _, operation ->
            operation == "searchArtists" || provider == target && operation == "getArtistTracks"
        }
        assertEquals(listOf(origin, target), supported)
        assertEquals(listOf(origin), detailPlatforms(artist, sources) { _, _, _ -> false })
        assertTrue(detailPlatforms(artist.copy(kind = CatalogKind.Playlists), sources) { _, _, _ -> true }.isEmpty())
    }

    @Test fun replacementKeepsTheSimilarArtistsParentAndAvoidsCycles() {
        val parent = PhoneDestination(PhoneTab.Home, collection = artist,
            artistSection = ArtistSectionDestination(artist, ArtistSection.Similar))
        val child = parent.openRelated(artist.copy(id = 2))
        val changed = child.replaceCollection(artist.copy(id = 2, provider = target))
        assertEquals(parent, changed.parent())
        assertEquals(artist, changed.replaceCollection(artist).collection)
        assertNull(changed.replaceCollection(artist).ancestors)
    }

    @Test fun matchAndRetryReachOnlyTheSelectedProvider() = runBlocking {
        val calls = mutableListOf<MusicProvider>()
        val search = AggregateSearch(this, { listOf(origin, target, other) }, fetch = { provider, _, _, _ ->
            calls += provider
            if (calls.size == 1) error("offline")
            CatalogResults(entries = listOf(artist.copy(provider = provider)))
        })
        assertTrue(runRequest { search.versions(artist, listOf(target)) }.isFailure)
        assertEquals(listOf(artist.copy(provider = target)), search.versions(artist, listOf(target)))
        assertEquals(listOf(target, target), calls)
    }

    @Test fun mergedLikesKeepTheTimeOfTheChosenOccurrenceOnlyWithFullCoverage() {
        val a = Track("a", "A", "Artist")
        val b = Track("b", "B", "Artist")
        val first = CollectionDetails(listOf(a, a), addedTimes = listOf(1L, 2L))
        val second = CollectionDetails(listOf(b), addedTimes = listOf(3L))
        val merged = mergeLikedDetails(listOf(first, second))
        assertEquals(listOf(a, b), merged.tracks)
        assertEquals(listOf(1L, 3L), merged.addedTimes)
        assertTrue(mergeLikedDetails(listOf(first, second.copy(addedTimes = emptyList()))).addedTimes.isEmpty())
    }

    @Test fun similarArtistsRetryAndShareTheLoadedList() = runBlocking {
        val state = SimilarArtistState()
        state.load { error("offline") }
        assertNotNull(state.content.error)
        state.retry()
        assertTrue(state.content.loading)
        state.load { listOf(artist) }
        state.load { error("unexpected reload") }
        assertEquals(listOf(artist), state.content.entries)
    }

    @Test fun platformMissExpiresAndServiceFailureIsImmediatelyRetryable() = runBlocking {
        var now = 0L
        val pages = PlatformPageMatches { now }
        val hit = artist.copy(provider = target)
        assertNull(pages.find(artist, target) { null })
        assertNull(pages.find(artist, target) { error("duplicate lookup") })
        assertNull(pages.get(artist, other))
        now += 301_000_000_000L
        assertTrue(runRequest { pages.find(artist, target) { error("offline") } }.isFailure)
        assertEquals(hit, pages.find(artist, target) { hit })
        assertEquals(hit, pages.find(artist, target) { error("duplicate lookup") })
        assertNull(pages.get(artist.copy(title = "Different"), target))
    }
}
