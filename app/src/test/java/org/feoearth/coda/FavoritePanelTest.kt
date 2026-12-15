// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.*
import org.junit.Test

class FavoritePanelTest {
    private val spotify = MusicProvider.of("spotify")
    private val qq = MusicProvider.QQ
    private val netease = MusicProvider.Netease

    @Test fun ownPlatformFirstWithoutIntroducingDisabledSignedOutOrGuestTargets() {
        val directory = PlatformDirectory(listOf(qq, spotify, netease, MusicProvider.Kugou),
            disabled = setOf(netease), guests = setOf(MusicProvider.Kugou))
        fun saved(p: MusicProvider, active: Boolean = true) = SavedMusicAccount(p, "id", "User", null, active)
        val live = listOf(saved(spotify), saved(qq, false), saved(qq), saved(netease))
        val active = directory.providers(live)
        assertEquals(listOf(spotify, qq), favoriteOrder(active, spotify))
        assertEquals(listOf(qq, spotify), favoriteOrder(active, netease))
        assertEquals(listOf(qq, spotify), favoriteOrder(active + qq, null))
        assertTrue(favoriteOrder(emptyList(), spotify).isEmpty())
    }

    @Test fun onlyCatalogTracksWithCanonicalIdentitiesOfferPlatformDestinations() {
        val track = Track("spotify:123", "Song", "Artist", sourceId = "spotify", remoteId = "123")
        assertTrue(track.canSaveToPlatform())
        assertFalse(track.copy(localUri = "content://music/123").canSaveToPlatform())
        assertFalse(track.copy(privateCloud = true).canSaveToPlatform())
        assertFalse(track.copy(sourceId = "qq").canSaveToPlatform())
        assertFalse(track.copy(remoteId = "").canSaveToPlatform())
    }

    @Test fun cloudSongsOnlyOfferTheActiveOwningAccountAndLegacyIdsStillWork() {
        val song = Track("cloud/spotify:123", "Song", "Artist", sourceId = "spotify", remoteId = "123",
            privateCloud = true, cloudAccount = "owner")
        val owner = SavedMusicAccount(spotify, "owner", "Name", null, true)
        assertTrue(song.canSaveToPlatform())
        assertTrue(song.allowsFavoriteAccount(owner))
        assertFalse(song.allowsFavoriteAccount(owner.copy(active = false)))
        assertFalse(song.allowsFavoriteAccount(owner.copy(id = "other")))
        assertFalse(song.allowsFavoriteAccount(owner.copy(provider = qq)))
        assertTrue(Track("netease:123", "Song", "Artist").canSaveToPlatform())
    }

    @Test fun membershipMustBeKnownAndUnchangedBeforeChoosingAnyWrite() {
        for (known in listOf(null, true, false)) {
            assertEquals(FavoriteIntent.Query, favoriteIntent(null, known))
            assertEquals(FavoriteIntent.Query, favoriteIntent(known, null))
        }
        assertEquals(FavoriteIntent.Changed, favoriteIntent(true, false))
        assertEquals(FavoriteIntent.Changed, favoriteIntent(false, true))
        assertEquals(FavoriteIntent.Add, favoriteIntent(false, false))
        assertEquals(FavoriteIntent.Remove, favoriteIntent(true, true))
    }

    @Test fun onlySuccessfulAdditionsCloseThePicker() {
        for (intent in FavoriteIntent.entries) {
            assertFalse(FavoriteResult(false, "失败").completesFavorite(intent))
            assertEquals(intent == FavoriteIntent.Add, FavoriteResult(true, "成功").completesFavorite(intent))
        }
    }

    @Test fun partialCreationEndsEditingWithoutDismissingOrReplayingCreation() {
        val list = CatalogEntry(12, "New", "", null, CatalogKind.Playlists, spotify, owned = true)
        val events = mutableListOf<String>()
        fun finish(result: FavoriteResult) =
            result.finishCreation({ events += "created" }, { events += it })
        finish(FavoriteResult(false, "create failed"))
        assertTrue(events.isEmpty())
        finish(FavoriteResult(false, "add failed", list))
        assertEquals(listOf("created"), events)
        events.clear()
        finish(FavoriteResult(true, "added", list))
        assertEquals(listOf("created", "added"), events)
    }

    @Test fun searchRetainsOriginalHandlesAndRemovesReadOnlyDuplicateAndForeignEntries() {
        val first = CatalogEntry(12, "Late Night", "", null, CatalogKind.Playlists, spotify,
            remoteId = "id-1", owned = true, opaqueData = "opaque")
        val second = first.copy(title = "Morning", remoteId = "id-2")
        val rows = listOf(
            first.copy(likedList = true), first.copy(owned = false), first.copy(provider = qq),
            first.copy(isRadio = true), first.copy(isChart = true), first.copy(kind = CatalogKind.Albums),
            first.copy(remoteId = "@liked"), first, first.copy(title = "Duplicate"), second,
        )
        assertEquals(listOf(first, second), favoritePlaylists(spotify, rows, ""))
        assertSame(first, favoritePlaylists(spotify, rows, " night ").single())
        assertSame(second, favoritePlaylists(spotify, rows, "MORNING").single())
        assertTrue(favoritePlaylists(netease, rows, "").isEmpty())
    }
}
