// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = android.app.Application::class, sdk = [35])
class LyricColdRestoreTest {
    @get:Rule val registry: org.junit.rules.TestRule = RegisteredPlatforms()
    @get:Rule val files = TemporaryFolder()
    private val track = Track("42", "重逢", "歌手", duration = 180_000)
    private val alternate = track.copy(id = "qq:alternate", providerToken = "full-authentication-token")
    private val idle = PlaybackQualityState(item = "cold", trackId = track.id)

    @Test fun pausedQueueUsesStaleCacheBeforeNetworkAndCanSwitchToAnImport() = runBlocking {
        val cache = LyricCache(files.newFolder())
        val request = LyricRequest(track)
        cache.write(request.cacheKey, selection(request, "上次缓存"), 0)
        cache.keepImport(track.id, LyricDocument(listOf(LyricLine(1000, "手动导入"))))
        val prefs = Preferences()
        val store = LyricsStore(this, repository(cache), prefs)
        assertTrue(store.bind(track, "cold", idle, slot = "occurrence", pausedRestore = true))
        ready(store)
        assertEquals("上次缓存", store.state.document!!.lines.single().text)
        assertEquals(track.id, store.storageId)
        store.select(track, LyricSource.Imported)
        ready(store)
        assertEquals("手动导入", store.state.document!!.lines.single().text)
        assertEquals(LyricSource.Imported, prefs.choice(track.id).source)
        assertTrue(store.bind(track, "cold", idle.copy(origin = PlaybackOrigin(track)), "occurrence"))
        assertEquals(LyricStatus.Ready, store.state.status)
        assertEquals(LyricSource.Imported, store.state.choice.source)
    }

    @Test fun previousAlternateCacheAndOffsetKeyFollowTheRestoredSlotOnly() = runBlocking {
        val prefs = Preferences()
        val cache = LyricCache(files.newFolder())
        val target = LyricRecording(track, alternate)
        prefs.save(target.storageId, LyricChoice(LyricSource.Lrclib))
        val request = LyricRequest(track, prefs.choice(target.storageId), recording = target)
        cache.write(request.cacheKey, selection(request, "另一版"), 0)
        val locator = requireNotNull(LyricResumeHint.forRequest("slot-A", request)).encode()
        assertFalse(locator.contains("full-authentication-token"))
        assertFalse(locator.contains(alternate.id))
        assertFalse(locator.contains("slot-A"))
        val hint = requireNotNull(LyricResumeHint.decode(locator))
        assertNull(LyricResumeHint.decode(locator + "/../"))
        assertFalse(hint.matches("slot-B", track))
        assertFalse(hint.matches("slot-A", track.copy(album = "现场版")))
        assertFalse(hint.accepts(request.copy(choice = LyricChoice())))
        prefs.resumeHint = hint
        val store = LyricsStore(this, repository(cache), prefs)
        store.bind(track, "cold", idle, "slot-A", pausedRestore = true)
        ready(store)
        assertEquals("另一版", store.state.document!!.lines.single().text)
        assertEquals(target.storageId, store.storageId)
        assertEquals(LyricSource.Lrclib, store.state.choice.source)
        cache.keepImport(track.id, LyricDocument(listOf(LyricLine(0, "原版"))))
        prefs.save(track.id, LyricChoice(LyricSource.Imported))
        store.bind(track, "cold", idle.copy(origin = PlaybackOrigin(track)), "slot-A")
        assertNull(store.state.document)
        ready(store)
        assertEquals(track.id, store.storageId)
        assertEquals("原版", store.state.document!!.lines.single().text)
        assertNull(prefs.resumeHint)
    }

    @Test fun idleResamplesDoNotDuplicateTheReadAndPromotionIgnoresLateUpdates() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var calls = 0
        val resolver = object : LyricResolver {
            override suspend fun resolve(request: LyricRequest, refresh: Boolean, update: (LyricSelection) -> Unit): LyricResolution {
                calls++
                val selected = selection(request, request.recording.actual.id)
                if (request.pausedRestore) withContext(NonCancellable) {
                    entered.complete(Unit)
                    finish.await()
                    update(selected)
                }
                return LyricResolution(selected)
            }
            override suspend fun manualSearch(track: Track, source: LyricSource, query: String) = emptyList<LyricHit>()
        }
        val prefs = Preferences()
        val store = LyricsStore(this, resolver, prefs)
        store.bind(track, "cold", idle, "slot-A", pausedRestore = true)
        entered.await()
        assertFalse(store.bind(track, "cold", idle, "slot-A", pausedRestore = true))
        assertFalse(store.bind(track, "cold", idle, "slot-A"))
        val next = PlaybackQualityState("deck-b", track.id, PlaybackOrigin(alternate))
        store.bind(track, "deck-b", next, "slot-B")
        yield()
        finish.complete(Unit)
        yield()
        assertEquals(2, calls)
        assertEquals(alternate.id, store.state.document!!.lines.single().text)
        assertFalse(store.bind(track, "deck-b", idle.copy(origin = PlaybackOrigin(track)), "slot-B"))
        assertTrue(prefs.resumeHint!!.matches("slot-B", track))
        assertFalse(prefs.resumeHint!!.matches("slot-A", track))
    }

    private suspend fun ready(store: LyricsStore) {
        withTimeout(3000) {
            while (store.state.status == LyricStatus.Loading) delay(5)
        }
        assertEquals(LyricStatus.Ready, store.state.status)
    }

    private fun selection(request: LyricRequest, text: String): LyricSelection {
        val doc = LyricDocument(listOf(LyricLine(1000, text)))
        return LyricSelection(LyricSource.Lrclib, request.recording.actual, doc, LyricMatch(100.0, LyricConfidence.Direct),
            LyricQuality.evaluate(doc, track.duration), binding = request.recording.binding)
    }

    private fun repository(cache: LyricCache) = LyricRepository(object : LyricGateway {
        override suspend fun fetch(hit: LyricHit): TrackLyrics = error("unexpected lyrics download")
        override suspend fun search(source: LyricSource, keyword: String): List<LyricHit> = error("unexpected search")
        override suspend fun artistAliases(provider: MusicProvider, id: Long, remoteId: String?): List<String> = emptyList()
    }, cache, { _, _ -> error("unexpected local lookup") }, connected = { error("unexpected connectivity check") })

    private class Preferences : LyricPreferences {
        override var localNetwork = false
        override var folder: String? = null
        override var resumeHint: LyricResumeHint? = null
        private val choices = mutableMapOf<String, LyricChoice>()
        override fun choice(trackId: String) = choices[trackId] ?: LyricChoice()
        override fun save(trackId: String, choice: LyricChoice) { choices[trackId] = choice }
    }
}
