// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class CarLibraryTest {
    private val guest = CarAccess(listOf(MusicProvider.Netease), emptyMap(), false)
    private val all = CarAccess(MusicProvider.legacyIds, MusicProvider.legacyIds.associateWith { PlaybackAccount("42", "token") }, true)
    private val song = Track("7", "夜曲", "周杰伦", "十一月的萧邦")

    @Test fun fourTabsAndSmallerHostHintsKeepAllDestinationsReachable() {
        assertEquals(listOf("推荐", "精选", "漫游", "我的"), carTabs.map { it.title })
        for (max in 1..4) {
            val root = carTabs(max)
            assertEquals(max, root.size)
            assertFalse(root.any { it.playable })
            if (max < 4) assertEquals(carTabs, root.dropLast(1) + carTabs.drop(max - 1))
        }
        assertEquals(listOf(CAR_LOCAL), carMenu(CAR_EXPLORE, guest).map { it.id })
    }

    @Test fun customTabsAreKnownUniqueVisibleAndRespectLimitsWithoutDroppingItems() {
        val order = listOf(CAR_MINE, "unknown", CAR_MINE, CAR_HOME)
        val preferences = AutoPreferences(order, setOf(CAR_EXPLORE, "unknown")).normalized()
        assertEquals(listOf(CAR_MINE, CAR_HOME, CAR_EXPLORE, CAR_RADIO), preferences.order)
        assertEquals(setOf(CAR_EXPLORE), preferences.hidden)
        val visible = preferences.tabs()
        assertEquals(listOf(CAR_MINE, CAR_HOME, CAR_RADIO), visible.map(CarRow::id))
        for (limit in 1..4) {
            val first = carLandingPage(CAR_ROOT, limit, visible) { error("unexpected") }!!.rows
            assertTrue(first.size <= limit)
            if (limit >= visible.size) assertEquals(visible, first) else {
                val others = carLandingPage(first.last().id, limit, visible) { error("unexpected") }!!.rows
                assertEquals(visible, first.dropLast(1) + others)
            }
        }
        assertEquals(CAR_MINE, AutoPreferences(order, preferences.order.toSet()).normalized().tabs().single().id)
        val offline = carLandingPage(AUTO_OFFLINE, 1) { error("unexpected") }!!.rows.single()
        assertEquals(listOf(CAR_LOCAL, CAR_DOWNLOADS), carLandingPage(offline.id, 1) { error("unexpected") }!!.rows.map(CarRow::id))
    }

    @Test fun hostConnectionLifetimesCannotTearDownAnotherSession() {
        val hosts = MediaHostConnection()
        val first = Any()
        val second = Any()
        assertFalse(hosts.connected.value)
        hosts.update(first, true)
        hosts.update(first, true)
        hosts.update(second, true)
        hosts.update(first, false)
        assertTrue(hosts.connected.value)
        hosts.update(second, false)
        assertFalse(hosts.connected.value)
    }

    @Test fun guestCannotEnumeratePersonalResourcesOrCrossAccounts() {
        val available = carPermittedLists(guest)
        assertFalse(available.any { "daily" in it || "cloud" in it || "radar" in it || "likes" in it })
        assertTrue(available.containsAll(listOf(CAR_DOWNLOADS, CAR_LOCAL, CAR_FAVORITES, CAR_RECENT)))
        assertTrue(carMenu(CAR_RADIO, guest).isEmpty())
        assertTrue(carMenu(CAR_RADIO, all).isEmpty())
        assertFalse(carMenu(CAR_MINE, all).any { "daily" in it.id })
        assertTrue(guest.permits(song, "42"))
        assertTrue(all.permits(song, "42"))
        assertFalse(all.permits(song, "../42"))
        assertFalse(guest.permits(song.copy(privateCloud = true), "42"))
        assertFalse(guest.permits(song.copy(id = "qq:9")))
        assertFalse(guest.permits(song.copy(privateCloud = true)))
        assertFalse(all.permits(song.copy(privateCloud = true, cloudAccount = "43")))
        assertTrue(all.permits(song.copy(privateCloud = true, cloudAccount = "42")))
        assertFalse(guest.permits(song, OfflineScope.CUSTOM_SOURCE))
    }

    @Test fun fullLoadedPlaylistAndOccurrenceSurvivePagingAndReorder() {
        val songs = (1..305).map { CarSong(song.copy(id = it.toString()), source = 55) } + CarSong(song)
        val page = songPage("auto/test", songs, all)
        assertEquals(307, page.rows.size)
        assertEquals(0, page.rows.first().index)
        val last = page.slice("auto/test", 30, 10).last()
        assertEquals(305, last.index)
        assertEquals(songs, page.songs)
        assertNotEquals(page.rows[7].id, last.id)
        assertEquals(last.id, songPage("auto/test", listOf(CarSong(song.copy(id = "306"))) + songs, all).rows.last().id)
        assertNotEquals(last.id, songPage("auto/test", songs, guest).rows.last().id)
        assertTrue(page.slice("auto/test", Int.MAX_VALUE, Int.MAX_VALUE).isEmpty())
        assertThrows(IllegalArgumentException::class.java) { page.slice("auto/test", -1, 100) }
        val emitted = mutableListOf<CarRow>()
        var parent = "auto/test"
        while (true) {
            val rows = page.slice(parent, 0, Int.MAX_VALUE)
            assertTrue(rows.size <= CAR_MAX_PAGE)
            emitted.addAll(rows.filter { it.playable })
            if (rows.last().playable) break
            parent = rows.last().id
        }
        assertEquals(page.rows, emitted)
    }

    @Test fun localPagesReadOnlyVisibleSongsAndMatchSelectionIds() {
        val tracks = List(305) { song.copy(id = "local:$it", localUri = "content://audio/$it") }
        val full = songPage(CAR_LOCAL, tracks.map { CarSong(it) }, all)
        val reads = mutableListOf<Pair<Int, Int>>()
        fun page(id: String, page: Int = 0, size: Int = Int.MAX_VALUE) =
            carLocalSlice(id, page, size, tracks.size, all) { start, count ->
                reads += start to count
                tracks.subList(start, start + count)
            }.also { assertEquals(full.slice(id, page, size), it) }
        assertEquals(1, page(CAR_LOCAL, 0, 1).size)
        assertTrue(reads.isEmpty())
        val first = page(CAR_LOCAL)
        assertEquals(0 to 98, reads.single())
        val next = page(first.last().id)
        assertEquals(98 to 99, reads.last())
        page(next.last().id)
        page(CAR_LOCAL, 3, 100)
        assertEquals(299 to 6, reads.last())
        page(CAR_LOCAL, Int.MAX_VALUE, Int.MAX_VALUE)
        assertEquals(4, reads.size)
        assertTrue(carLocalSlice(CAR_LOCAL, 0, 5, 0, all) { _, _ -> error("empty") }.isEmpty())
        val requested = carLocalSlice(CAR_LOCAL, 0, Int.MAX_VALUE, 50_000, all) { start, count ->
            assertEquals(0, start)
            assertEquals(98, count)
            tracks.take(count)
        }
        assertEquals(CAR_MAX_PAGE, requested.size)
        assertEquals("$CAR_LOCAL~99", requested.last().id)
    }

    @Test fun queueRetainsDuplicateSlotsAndWrapsOnlyForRepeatAll() {
        val slots = List(305) { QueueSlot(QueueSlot.newId(), song) }
        val queue = PlaybackQueue(slots = slots, currentId = slots[3].id)
        val rows = queueRows(queue, QueueRepeat.Off, all, CAR_QUEUE, 0, Int.MAX_VALUE)
        assertEquals("正在播放", rows.first().group)
        assertEquals("即将播放 · 301 首", rows[98].group)
        assertEquals("$CAR_QUEUE/${slots[5].id}", rows[2].id)
        assertEquals(100, rows.size)
        assertEquals("$CAR_QUEUE~99", rows.last().id)
        val more = queueRows(queue, QueueRepeat.Off, all, rows.last().id, 0, Int.MAX_VALUE)
        assertEquals("$CAR_QUEUE/${slots[102].id}", more.first().id)
        assertEquals(rows, queueRows(queue, QueueRepeat.One, all, CAR_QUEUE, 0, Int.MAX_VALUE))
        assertEquals(slots[2].id, queueRows(queue, QueueRepeat.All, all, CAR_QUEUE, 304, 1).single().id.substringAfterLast('/'))
        assertTrue(queueRows(PlaybackQueue(), QueueRepeat.Off, all, CAR_QUEUE, 0, 10).isEmpty())
    }

    @Test fun searchIdsAreVersionedByKindAndRejectMalformedPaths() {
        val query = "路 / 雨 + #2 🎵"
        CatalogKind.entries.forEach { kind ->
            val id = carSearchId(query, kind)
            assertEquals(query to kind, parseCarSearch(id))
            assertNull(parseCarSearch("$id/other"))
        }
        assertNull(parseCarSearch("auto/search-Songs-%%"))
        assertNull(parseCarSearch(carSearchId("x".repeat(251))))
        assertNull(parseCarSearch(carSearchId("a\nb")))
    }

    @Test fun emptyResultsReconnectWithinTtlOfflineFallbackExpiresAndFailureDoesNotPoisonCache() = runBlocking {
        var now = 1L
        val cache = CarCache<String, List<Int>>(this, ttl = 10, clock = { now })
        var calls = 0
        suspend fun fetch(online: Boolean, fail: Boolean = false) = cache.get("daily", online, { listOf(-1) }) {
            calls++
            if (fail) throw IOException()
            if (calls == 1) emptyList() else listOf(calls)
        }
        assertEquals(listOf(-1), fetch(false))
        assertEquals(emptyList<Int>(), fetch(true))
        assertEquals(emptyList<Int>(), fetch(true))
        assertEquals(1, calls)
        now += 10
        assertEquals(listOf(2), fetch(true))
        now += 10
        assertEquals(listOf(2), fetch(true, fail = true))
        assertEquals(listOf(4), fetch(true))
        cache.invalidate()
        assertEquals(listOf(-1), fetch(false))
        assertEquals(listOf(5), fetch(true))
    }

    @Test fun concurrentRequestsShareOneFlightAndOneDisconnectDoesNotCancelOthers() = runBlocking {
        val cache = CarCache<Int, Int>(this, clock = { 0L })
        val calls = AtomicInteger()
        val gate = CompletableDeferred<Int>()
        fun start() = async(start = CoroutineStart.UNDISPATCHED) {
            cache.get(1, true, { 0 }) {
                calls.incrementAndGet()
                gate.await()
            }
        }
        val first = start()
        val other = start()
        first.cancelAndJoin()
        gate.complete(42)
        assertEquals(42, other.await())
        assertEquals(42, start().await())
        assertEquals(1, calls.get())
    }

    @Test fun radioCursorIsAccountBoundAndSurvivesQueueCodec() {
        val radio = RadioState(RadioMode.Radar, carDigest("42"), page = 8)
        val slot = QueueSlot(QueueSlot.newId(), song.copy(id = "qq:7"), radio = radio)
        val original = QueueArrangement(listOf(slot), listOf(0), false)
        assertEquals(original, PlaybackQueueCodec.decode(PlaybackQueueCodec.encode(original)))
        assertTrue(radio.allowed(all))
        assertFalse(radio.allowed(guest))
    }

    @Test fun remotePagesUseIndependentValidatedCursorsAndKeepSearchScope() {
        val parent = carSearchId("夜曲")
        val page = CarPage(emptyList()).more(parent, listOf(MusicProvider.Netease to 30L, MusicProvider.QQ to 2L))
        val id = page.rows.single().id
        assertEquals(parent, id.substringBefore('!'))
        assertEquals(mapOf(MusicProvider.Netease to 30L, MusicProvider.QQ to 2L), carCursors(id, all))
        assertThrows(IllegalArgumentException::class.java) { carCursors(id, guest) }
        for (bad in listOf("auto/cloud!Netease.1", "auto/new!Unregistered.2", "auto/hot!Netease.-1",
                "$parent!QQ.0", "$parent!QQ.2,QQ.9", "$parent!QQ.9999999999")) {
            assertThrows(IllegalArgumentException::class.java) { carCursors(bad, all) }
        }
        assertEquals(1_800_000_000_000L, carCursors("auto/quality!Netease.1800000000000", guest)[MusicProvider.Netease])
    }

    @Test fun rejectedResourcesAreRemovedFromSavedShuffleWithoutChangingSurvivingOccurrences() {
        val slots = listOf(
            QueueSlot("first", song), QueueSlot("cloud", song.copy(privateCloud = true, cloudAccount = "41")),
            QueueSlot("radio", song, radio = RadioState(RadioMode.Personal, carDigest("41"))),
            QueueSlot("last", song), QueueSlot("download", song, offlineScope = "invalid"),
        )
        val checkpoint = QueueCheckpoint(QueueArrangement(slots, listOf(1, 4, 3, 2, 0), true), "cloud", 5000, QueueRepeat.All)
        val filtered = checkpoint.retaining(all::permits)
        assertEquals(listOf("first", "last"), filtered.arrangement.slots.map { it.id })
        assertEquals(listOf(1, 0), filtered.arrangement.permutation)
        assertEquals("last", filtered.currentId)
        assertEquals(0L, filtered.position)
        assertEquals(5000L, checkpoint.copy(currentId = "first").retaining(all::permits).position)
        assertNull(checkpoint.retaining { false }.currentId)
        assertSame(filtered, filtered.retaining(all::permits))
    }

    @Test fun accountSwitchCancelsInFlightWorkAndDoesNotReviveAnOldSnapshot() = runBlocking {
        val cache = CarCache<CarAccess, Int>(this, clock = { 0L })
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Int>()
        val pending = async { cache.get(all, true, { 0 }) { started.complete(Unit); gate.await() } }
        started.await()
        cache.invalidate()
        gate.complete(1)
        pending.join()
        assertTrue(pending.isCancelled)
        assertEquals(2, cache.get(all.copy(generation = 2), true, { 0 }) { 2 })
    }
}
