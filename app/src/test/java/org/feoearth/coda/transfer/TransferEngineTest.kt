// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda.transfer

import org.feoearth.coda.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = android.app.Application::class, sdk = [35])
class TransferEngineTest {
    @get:org.junit.Rule
    val registry: org.junit.rules.TestRule = org.feoearth.coda.RegisteredPlatforms()

    private class Records : TransferRecords {
        val values = mutableMapOf<String, String>()
        override fun get(key: String) = values[key]
        override fun set(key: String, value: String) { values[key] = value }
    }

    private fun song(n: Int) = Track("kugou:$n", "歌曲 $n", "歌手", "专辑", duration = 200_000L)
    private fun entry(id: Long, provider: MusicProvider, title: String = "歌单 $id") =
        CatalogEntry(id, title, "", null, CatalogKind.Playlists, provider, providerSource = 2, owned = true)

    private inner class Fake(val to: MusicProvider = MusicProvider.Netease) : TransferRemote {
        override val route = TransferRoute(MusicRequestContext(MusicProvider.Kugou, "123"), MusicRequestContext(to, "456"), append = to == MusicProvider.Qishui)
        val records = Records()
        val journal = TransferJournal(route, records)
        var now = 1_000_000L
        fun engine() = TransferEngine(this, TransferJournal(route, records), clock = { now })
        val lists = mutableListOf(entry(1, MusicProvider.Kugou), entry(2, MusicProvider.Kugou), entry(10, to))
        val songs = mutableMapOf(1L to listOf(song(1), song(2), song(3)), 2L to listOf(song(2)), 10L to emptyList())
        val calls = mutableListOf<List<Track>>()
        var createCount = 0
        var searches = 0
        var active = true
        var onCreate: () -> Unit = {}
        var onWrite: (Int) -> Unit = {}
        var afterWrite: (Int) -> Unit = {}
        var onSearch: () -> Unit = {}
        var reverseBatch = false
        fun hit(n: Int): Track = song(n).copy(
            id = sourceTrackId(to.sourceId, n.toString()), sourceId = to.sourceId, remoteId = n.toString(),
        )

        override fun checkActive() {
            if (!active) throw TransferProblem("账号已切换")
        }
        override fun verify() = checkActive()
        override fun playlists(provider: MusicProvider) = lists.filter { it.provider == provider }
        override fun read(entry: CatalogEntry) = songs.getValue(entry.id)
        override fun search(query: String): List<Track> {
            searches++
            onSearch()
            return listOf(hit(query.split(" ")[1].toInt()))
        }
        override fun createPrivate(name: String): Long {
            createCount++
            val id = 100L + createCount
            lists += entry(id, to, name)
            songs[id] = emptyList()
            onCreate()
            return id
        }
        override fun add(entry: CatalogEntry, tracks: List<Track>) {
            calls += tracks
            onWrite(calls.size)
            val current = songs.getValue(entry.id)
            val block = if (reverseBatch) tracks.reversed() else tracks
            songs[entry.id] = if (to == MusicProvider.Qishui) current + block else block + current
            afterWrite(calls.size)
        }
        fun preview(selected: Map<Long, Long?>? = null): TransferPreview {
            val engine = engine()
            val catalog = engine.catalog()
            return engine.preview(catalog, selected ?: catalog.selected.ifEmpty { mapOf(1L to 10L) })
        }
    }

    @Test fun batchPreservesPositionsAndExistingTracksAndNeverBindsByTitle() {
        val fake = Fake()
        fake.lists[2] = fake.lists[2].copy(title = "歌单 2")
        fake.songs[1] = listOf(song(1), song(2), song(1), song(3), song(4).copy(title = ""))
        fake.songs[10] = listOf(fake.hit(7), fake.hit(2), fake.hit(8))
        val preview = fake.preview(mapOf(1L to 10L, 2L to null))
        assertEquals(listOf(Change.Add, Change.Present, Change.Duplicate, Change.Add, Change.Unavailable),
            preview.plans.first().rows.map { it.change })
        assertEquals("歌单 2 (2)", preview.plans.last().name)
        assertEquals(0, fake.createCount)
        assertTrue(fake.calls.isEmpty())
        val report = fake.engine().apply(preview)
        assertEquals(3, report.added)
        assertEquals(1, fake.createCount)
        assertEquals(listOf("1", "3", "7", "2", "8"), fake.songs.getValue(10).map(Track::id))
        assertEquals(listOf(fake.hit(2)), fake.songs[101])
        assertEquals(0, fake.preview().total)
        assertEquals(3, fake.searches)
        assertNotNull(fake.journal.link(2).report)
    }

    @Test fun chunkOrderAndReadBackForAllWritablePlatforms() {
        val targets = MusicProvider.entries.filter { it != MusicProvider.Kugou && it.writable }
        assertTrue(targets.isNotEmpty())
        for (provider in targets) {
            val fake = Fake(provider)
            val count = TransferEngine.BATCH_SIZE * 2 + 1
            fake.songs[1] = (1..count).map(::song)
            val preview = fake.preview()
            val report = fake.engine().apply(preview)
            assertNull(report.problem)
            assertEquals(preview.plans.single().projected(), fake.songs[10])
            assertEquals(3, fake.calls.size)
            assertEquals((1..count).map(fake::hit), fake.songs[10])
            assertEquals(count, report.added)
        }
    }

    @Test fun unknownOutcomeAfterCommitIsNotReplayedAndMissingRowsRequireExplicitRetry() {
        val fake = Fake()
        fake.afterWrite = { throw IOException("timeout") }
        val failed = fake.engine().apply(fake.preview())
        assertNotNull(failed.problem)
        assertEquals(3, fake.journal.link(1).pending.size)
        // A partial remote commit is visible on the next read. No successful ID is sent twice.
        fake.songs[10] = listOf(fake.hit(1), fake.hit(2))
        fake.afterWrite = {}
        val paused = fake.preview()
        assertEquals(Change.Uncertain, paused.plans.single().rows.last().change)
        assertEquals(0, paused.total)
        val plan = paused.plans.single().copy(retry = true).diff()
        fake.now += TransferEngine.RECONCILE_MS
        val resumed = fake.engine().apply(paused.replace(plan))
        assertEquals(1, resumed.added)
        assertEquals(listOf(fake.hit(3)), fake.calls.last())
        assertTrue(fake.journal.link(1).pending.isEmpty())
    }

    @Test fun fullyCommittedTimeoutIsReconciledOnceEvenWithoutAnotherWrite() {
        val fake = Fake()
        fake.afterWrite = { throw IOException("timeout") }
        assertNotNull(fake.engine().apply(fake.preview()).problem)
        assertEquals(0, fake.preview().total)
        assertTrue(fake.journal.link(1).pending.isEmpty())
        assertEquals(setOf("1", "2", "3"), fake.journal.link(1).confirmed)
        fake.songs[10] = listOf(fake.hit(1), fake.hit(2))
        assertEquals(Change.Removed, fake.preview().plans.single().rows.last().change)
        assertEquals(1, fake.calls.size)
    }

    @Test fun matchingPlaylistsAllowAnExplicitLocalBindingOnly() {
        val fake = Fake()
        fake.songs[10] = listOf(fake.hit(1), fake.hit(2), fake.hit(3))
        val preview = fake.preview()
        assertTrue(preview.canSave)
        assertEquals(0, preview.total)
        assertEquals(0, fake.engine().apply(preview).added)
        assertFalse(fake.preview().canSave)
        assertEquals(10L, fake.journal.link(1).targetId)
        assertTrue(fake.calls.isEmpty())
        assertEquals(0, fake.searches)
    }

    @Test fun uncertainCreationRequiresManualBindingAfterRestart() {
        val fake = Fake()
        fake.onCreate = { throw IOException("lost response") }
        assertNotNull(fake.engine().apply(fake.preview(mapOf(1L to null))).problem)
        assertNotNull(fake.journal.link(1).creating)
        assertThrows(TransferProblem::class.java) { fake.preview() }
        assertEquals(3, fake.engine().apply(fake.preview(mapOf(1L to 101L))).added)
        assertEquals(1, fake.createCount)
        assertEquals(101L, fake.journal.link(1).targetId)
    }

    @Test fun manualCorrectionAndSkipAreScopedPersistedAndInvalidatedByRecordingChange() {
        val fake = Fake()
        val preview = fake.preview()
        val plan = preview.plans.single()
        val choice = fake.hit(9).copy(providerToken = "secret", artwork = "https://secret")
        val edit = fake.engine().correct(plan, plan.rows.first(), choice)
        fake.engine().correct(edit, edit.rows.last(), null)
        val reloaded = fake.preview().plans.single()
        assertEquals(listOf(fake.hit(9), fake.hit(2)), reloaded.additions)
        assertEquals(Change.Skipped, reloaded.rows.last().change)
        assertTrue(fake.records.values.values.none { "secret" in it })
        fake.songs[2] = listOf(song(1))
        assertEquals(listOf(fake.hit(1)), fake.preview(mapOf(2L to 10L)).plans.single().additions)
        fake.songs[1] = listOf(song(1).copy(album = "另一张专辑"))
        assertEquals(Change.Review, fake.preview(mapOf(1L to 10L)).plans.single().rows.single().change)
    }

    @Test fun incrementalSyncLeavesRemovalsAloneAndCoalescesManyToOneMatches() {
        val fake = Fake()
        val first = fake.preview()
        val plan = first.plans.single()
        val edit = fake.engine().correct(plan, plan.rows.last(), fake.hit(1))
        assertEquals(Change.Duplicate, edit.rows.last().change)
        assertEquals(2, fake.engine().apply(first.replace(edit)).added)
        fake.songs[10] = listOf(fake.hit(2), fake.hit(20))
        fake.songs[1] = listOf(song(1), song(4))
        val incremental = fake.preview()
        assertEquals(Change.Removed, incremental.plans.single().rows.first().change)
        assertEquals(1, fake.engine().apply(incremental).added)
        assertEquals(listOf(fake.hit(4), fake.hit(2), fake.hit(20)), fake.songs[10])
        assertEquals(4, fake.searches)
    }

    @Test fun changingOwnerSourceTargetOrAccountInvalidatesTheConfirmation() {
        for (change in 1..4) {
            val fake = Fake()
            val preview = fake.preview()
            when (change) {
                1 -> fake.lists[2] = fake.lists[2].copy(owned = false)
                2 -> fake.songs[1] = listOf(song(8))
                3 -> fake.songs[10] = listOf(fake.hit(6))
                4 -> fake.lists[2] = fake.lists[2].copy(likedList = true)
            }
            assertNotNull(fake.engine().apply(preview).problem)
            assertTrue(fake.calls.isEmpty())
        }
        val fake = Fake()
        val preview = fake.preview()
        fake.active = false
        assertThrows(TransferProblem::class.java) { fake.engine().apply(preview) }
        assertTrue(fake.calls.isEmpty())
        fake.active = true
        val other = fake.route.copy(target = fake.route.target.copy(accountID = "999"))
        assertThrows(IllegalArgumentException::class.java) { fake.engine().apply(preview.copy(route = other)) }
        assertThrows(IllegalArgumentException::class.java) { TransferEngine(fake, TransferJournal(other, fake.records)) }
    }

    @Test fun checkpointBeforeDispatchAndGuardBetweenBatches() {
        val fake = Fake()
        fake.songs[1] = (1..55).map(::song)
        fake.onWrite = {
            assertTrue(fake.journal.link(1).pending.isNotEmpty())
            fake.active = false
        }
        val report = fake.engine().apply(fake.preview())
        assertNotNull(report.problem)
        assertEquals(1, fake.calls.size)
        fake.active = true
        fake.onWrite = {}
        val resume = fake.preview()
        assertEquals(50, resume.total)
        assertEquals(50, fake.engine().apply(resume).added)
        assertEquals((1..55).map(fake::hit), fake.songs[10])
    }

    @Test fun unexpectedPlatformOrderStopsLaterBatchesWithoutReorderingOrDeleting() {
        val fake = Fake()
        fake.songs[1] = (1..56).map(::song)
        fake.reverseBatch = true
        val result = fake.engine().apply(fake.preview())
        assertNotNull(result.problem)
        assertEquals(0, result.added)
        assertEquals(1, fake.calls.size)
    }

    @Test fun searchInterruptionResumesAndSameQueryIsFetchedOncePerBatch() {
        val fake = Fake()
        fake.onSearch = { if (fake.searches == 3) throw IOException("rate limit") }
        assertThrows(IOException::class.java) { fake.preview(mapOf(1L to 10L, 2L to null)) }
        assertTrue(fake.calls.isEmpty())
        fake.onSearch = {}
        assertEquals(4, fake.preview().total)
        assertEquals(4, fake.searches)
    }

    @Test fun searchBudgetStopsAtTheBoundaryAndResumesWithoutRepeatingPastSearches() {
        val fake = Fake()
        fake.songs[1] = (1..TransferEngine.MAX_SEARCHES + 2).map(::song)
        assertThrows(TransferProblem::class.java) { fake.preview() }
        assertEquals(TransferEngine.MAX_SEARCHES, fake.searches)
        assertEquals(TransferEngine.MAX_SEARCHES + 2, fake.preview().total)
        assertEquals(TransferEngine.MAX_SEARCHES + 2, fake.searches)
        assertTrue(fake.calls.isEmpty())
    }

    @Test fun aConsumedConfirmationCannotReplayOrReplaceANewerReport() {
        val fake = Fake()
        val preview = fake.preview()
        assertEquals(3, fake.engine().apply(preview).added)
        val link = fake.journal.link(1)
        assertNotNull(fake.engine().apply(preview).problem)
        assertEquals(link, fake.journal.link(1))
        assertEquals(1, fake.calls.size)
    }

    @Test fun staleCatalogCannotBeUsedToSearchOrSaveACorrectionForAnotherAccount() {
        val fake = Fake()
        val engine = fake.engine()
        val other = fake.route.copy(source = fake.route.source.copy(accountID = "different"))
        val catalog = engine.catalog().copy(route = other)
        assertThrows(IllegalArgumentException::class.java) { engine.preview(catalog, mapOf(1L to null)) }
        assertEquals(0, fake.searches)
        val plan = fake.preview().plans.single().copy(route = other)
        assertThrows(IllegalArgumentException::class.java) { engine.correct(plan, plan.rows.first(), null) }
        assertNull(fake.journal.correction(1, plan.rows.first().key))
    }

    @Test fun duplicateBindingsAndIncompleteReadsFailClosed() {
        val fake = Fake()
        assertThrows(TransferProblem::class.java) { fake.preview(mapOf(1L to 10L, 2L to 10L)) }
        fake.lists[2] = fake.lists[2].copy(trackCount = 10)
        assertThrows(TransferProblem::class.java) { fake.preview() }
        assertTrue(fake.calls.isEmpty())
    }
}
