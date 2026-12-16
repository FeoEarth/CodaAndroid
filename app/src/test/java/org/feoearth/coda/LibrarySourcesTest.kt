// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class LibrarySourcesTest {
    private val a = MusicProvider.of("alpha")
    private val b = MusicProvider.of("beta")
    private val one = Track("alpha:1", "Song 10", "Artist", "Blue")
    private val two = Track("beta:1", "Song 2", "Singer", "Blue")
    private val other = Track("beta:2", "Piano", "Alice", "Black")
    private val files = linkedMapOf(
        a to listOf(ScriptCloudItem(1, one.title, one), ScriptCloudItem(2, one.title, one)),
        b to listOf(ScriptCloudItem(1, two.title, two), ScriptCloudItem(5, other.title, other),
            ScriptCloudItem(7, "Live.flac", null)),
    )

    @Test fun playAndDeleteKeepExactCloudFileAfterSearchAndSort() {
        val list = cloudSection(files, "  BLUE ", SongOrder.Title)
        assertEquals(listOf(two, one, one), list.queue)
        assertEquals(listOf(b to 1, a to 1, a to 2), list.songs.map { it.provider to it.item.id })
        assertTrue(list.unmatched.isEmpty())
        val reverse = cloudSection(files, "artist", SongOrder.Reverse)
        assertEquals(listOf(2, 1), reverse.songs.map { it.item.id })
        assertEquals(list.songs.drop(1).reversed().map { it.key }, reverse.songs.map { it.key })
        assertNotEquals(reverse.songs.first().key, reverse.songs.last().key)
        assertEquals(listOf(two), cloudSection(files, "Song 2", SongOrder.Original).queue)
    }

    @Test fun unmatchedAndMissingPagesNeverAddQueuePositions() {
        val full = cloudSection(files, "", SongOrder.Original)
        assertEquals(listOf(one, one, two, other), full.queue)
        val partial = cloudSection(files + (a to emptyList()), "", SongOrder.Original)
        assertEquals(listOf(two, other), partial.queue)
        val result = cloudSection(files, "LIVE", SongOrder.Original)
        assertTrue(result.queue.isEmpty())
        assertEquals(CloudFile(b, files.getValue(b).last(), 2), result.unmatched.single())
    }

    @Test fun cloudQueuesFollowProviderOrderAndReuseTheMergedQueue() {
        val pages = files.toList().reversed()
        val grouped = CloudListing(pages, "", SongOrder.Reverse, grouped = true)
        assertEquals(listOf(other, two), grouped.byProvider.getValue(b).queue)
        assertEquals(listOf(other, two, one, one), grouped.queue)
        val merged = CloudListing(pages, "", SongOrder.Original, grouped = false)
        assertEquals(listOf(two, other, one, one), merged.queue)
        assertSame(requireNotNull(merged.merged).queue, merged.queue)
        assertFalse(CloudListing(pages, "live", SongOrder.Original, grouped = true).empty)
        assertTrue(CloudListing(pages, "missing", SongOrder.Original, grouped = false).empty)
    }

    @Test fun persistedHistoryDeduplicatesBeforeSingleTrackUpdates() {
        val library = Library(RuntimeEnvironment.getApplication())
        val stored = org.json.JSONArray().put(one.toJson()).put(two.toJson()).put(one.copy(title = "Older").toJson())
        library.preferences.edit().putString(Library.HISTORY, stored.toString()).apply()
        try {
            assertEquals(listOf(one, two), library.tracks(Library.HISTORY))
            library.prependHistory(listOf(other), library.historyRevision())
            assertEquals(listOf(other, one, two), library.tracks(Library.HISTORY))
        } finally {
            library.update(Library.HISTORY, emptyList())
        }
    }

    @Test fun recentHistoryKeepsLatestMetadataAndStableUndatedEntries() {
        val updated = one.copy(title = "Remastered")
        val last = other.copy(id = "beta:3")
        val states = listOf(
            ListeningState(listOf(ListeningEntry(one, playedAtMillis = 2), ListeningEntry(other))),
            ListeningState(error = true),
            ListeningState(listOf(ListeningEntry(two, playedAtMillis = 3), ListeningEntry(last),
                ListeningEntry(updated, playedAtMillis = 4))),
        )
        assertEquals(listOf(updated, two, other, last), recentSongs(states))
    }

    @Test fun disabledHistorySourceFallsBackToDeviceAndPreservesSidebar() {
        val history = PhoneDestination(PhoneTab.Library, page = PhonePage.OnlineHistory, platform = a)
        val nav = PhoneNavigation().openSidebar(history, "recent")
        assertEquals(nav, nav.withoutPlatform(b))
        val local = nav.withoutPlatform(a).current
        assertEquals(PhonePage.History, local.page)
        assertNull(local.platform)
        assertTrue(local.isSidebarRoot)
        val nested = nav.replace(nav.current.openRelated(CatalogEntry(3, "Album", "", null, CatalogKind.Albums, a)))
        assertEquals(local, nested.withoutPlatform(a).current)
    }
}
