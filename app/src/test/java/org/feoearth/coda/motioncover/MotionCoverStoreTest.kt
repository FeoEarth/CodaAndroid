// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class MotionCoverStoreTest {
    @get:Rule val root = TemporaryFolder()
    private val track = Track("1", "Song", "Singer", "Album", duration = 220000)
    private val sibling = track.copy(id = "2", title = "Another song")
    private val playlist = "https://mvod.itunes.apple.com/video.m3u8".toHttpUrl()
    private var time = 1_000_000L
    private var searches = 0
    private var downloads = 0
    private var result: MotionMatch = MotionMatch.Video("10", playlist)
    private var fetching: suspend () -> Unit = {}
    private var writing: suspend () -> Unit = {}
    private val source = object : MotionCoverSource {
        override suspend fun find(track: Track): MotionMatch {
            searches++
            fetching()
            return result
        }
        override suspend fun download(master: HttpUrl, destination: File) {
            downloads++
            destination.writeText("sample")
            writing()
        }
    }
    private fun store() = MotionCoverStore(MotionCoverCache(root.root, { time }, 12), source)

    @Test fun skipsDoNotFetchAndSimultaneousRequestsShareTheSameRelease() = runBlocking<Unit> {
        val store = store()
        val pending = launch { store.video(track) }
        delay(40)
        pending.cancelAndJoin()
        assertEquals(0, searches)
        val inFlight = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        fetching = { inFlight.complete(Unit); resume.await() }
        val first = async { store.video(track, 0) }
        inFlight.await()
        val second = async { store.video(track, 0) }
        val another = async { store.video(sibling, 0) }
        first.cancelAndJoin()
        resume.complete(Unit)
        assertNotNull(second.await())
        assertEquals(second.await(), another.await())
        assertEquals(1, searches)
        assertEquals(1, downloads)
        assertEquals(second.await(), store().video(track, 0))
        assertEquals(1, searches)
    }

    @Test fun missesApplyToSongsButConfirmedAbsenceAppliesToAlbums() = runBlocking<Unit> {
        result = MotionMatch.Unmatched
        val store = store()
        assertNull(store.video(track, 0))
        time += 86_399_999L
        assertNull(store().video(track, 0))
        assertEquals(1, searches)
        time++
        store.video(track, 0)
        result = MotionMatch.NoVideo
        store.video(sibling, 0)
        assertEquals(3, searches)
        time += 7 * 86_400_000L - 1
        store().video(track, 0)
        assertEquals(3, searches)
        time++
        store.video(track, 0)
        assertEquals(4, searches)
    }

    @Test fun transientFailuresAndDecoderRejectionDoNotPoisonTheAlbumIndex() = runBlocking<Unit> {
        val store = store()
        fetching = { throw IOException() }
        assertNull(store.video(track, 0))
        time += 299999
        store.video(track, 0)
        assertEquals(1, searches)
        time++
        fetching = {}
        val file = requireNotNull(store.video(track, 0))
        store.reject(file)
        assertFalse(file.exists())
        assertNull(store.video(sibling, 0))
        time += 300000
        assertNotNull(store.video(track, 0))
        assertEquals(2, downloads)
    }

    @Test fun clearingCancelsActiveWriteAndDiscardsEvenALateResult() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val store = store()
        writing = { started.complete(Unit); withContext(NonCancellable) { resume.await() } }
        val future = async { store.video(track, 0) }
        started.await()
        assertTrue(store.clear())
        resume.complete(Unit)
        future.join()
        assertTrue(future.isCancelled)
        assertTrue(root.root.listFiles().isNullOrEmpty())
        writing = {}
        assertNotNull(store.video(track, 0))
        assertEquals(2, downloads)
    }

    @Test fun trimProtectsTheMostRecentlyPlayedAndRecoversFromTruncation() = runBlocking<Unit> {
        val store = store()
        val first = requireNotNull(store.video(track, 0))
        time += 2000
        result = MotionMatch.Video("20", playlist)
        val second = requireNotNull(store.video(track.copy(album = "Other"), 0))
        time += 2000
        assertEquals(first, store.video(track, 0))
        time += 2000
        result = MotionMatch.Video("30", playlist)
        store.video(track.copy(album = "Third"), 0)
        assertFalse(second.exists())
        assertTrue(first.exists())
        first.writeText("x")
        result = MotionMatch.Video("10", playlist)
        assertEquals("sample", store.video(track, 0)?.readText())
        assertEquals(4, downloads)
    }
}
