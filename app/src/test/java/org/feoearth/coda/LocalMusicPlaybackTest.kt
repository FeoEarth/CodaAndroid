// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.os.Looper
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@androidx.annotation.OptIn(UnstableApi::class)
class LocalMusicPlaybackTest {
    @Test fun queueRestoreResolvesNewUriAndPreservesSlotsRepeatShuffleAndPosition() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences(UUID.randomUUID().toString(), Context.MODE_PRIVATE)
        val old = Track("local:original", "Saved", "Artist", localUri = "content://old/song", duration = 100_000)
        val latest = old.copy(localUri = "content://current/song")
        val slot = QueueSlot(QueueSlot.newId(), old)
        val other = QueueSlot(QueueSlot.newId(), old)
        val checkpoint = QueueCheckpoint(QueueArrangement(listOf(slot, other), listOf(1, 0), true),
            slot.id, 4000L, QueueRepeat.All)
        val store = PlaybackQueueStore(prefs)
        store.save(checkpoint)
        store.awaitPendingWrites()
        val player = ExoPlayer.Builder(context).setLooper(Looper.getMainLooper()).build()
        val queue = PlaybackQueueController(player, store, resolveTracks = { songs -> songs.map { latest } })
        try {
            val prepared = withContext(Dispatchers.IO) { queue.prepareRestore() }
            assertTrue(queue.applyPreparedRestore(prepared))
            shadowOf(Looper.getMainLooper()).idle()
            val restored = queue.capture()
            assertEquals(slot.id, restored.currentId)
            assertEquals(QueueRepeat.All, restored.repeat)
            assertEquals(listOf(1, 0), restored.arrangement.permutation)
            assertEquals(4000L, restored.position)
            assertEquals(latest, player.currentMediaItem?.track())
            val edited = latest.copy(title = "Edited")
            queue.refreshLocal(restored.arrangement.slots, listOf(edited, edited))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(edited, queue.capture().arrangement.slots.first().track)
            assertEquals(4000L, queue.capture().position)
            assertEquals(slot.id, player.currentMediaItem?.queueSlotId())
            // An older asynchronous result must never overwrite a subsequent edit.
            queue.refreshLocal(restored.arrangement.slots, listOf(old, old))
            assertEquals(edited, player.currentMediaItem?.track())
        } finally {
            queue.close()
            store.awaitPendingWrites()
            player.release()
        }
    }

    @Test fun mediaBrowserPagesResolveOnlyKnownIdsAndExcludeUnavailableMusic() {
        val app = RuntimeEnvironment.getApplication()
        val repository = LocalMusicRepository(app)
        val db = repository.index
        val browser = LocalMediaBrowser(Library(app), repository)
        db.beginScan()
        db.stage((1..4).map {
            LocalProbe(LocalFile("doc$it", "content://library/$it", "$it.flac", "Music", 20L, 25L),
                LocalTags(mapOf(LocalField.Title to "Track $it"), 4000L))
        })
        db.finishScan("documents", true)
        val parent = browser.children(LIBRARY_ROOT, 0, 10).first { it.mediaMetadata.title == app.getString(R.string.nav_local_music) }
        val page = browser.children(parent.mediaId, 1, 2)
        assertEquals(listOf("Track 3", "Track 4"), page.map { it.mediaMetadata.title })
        assertEquals(4, browser.searchCount("Track"))
        assertEquals(page.first().mediaId, browser.search("Track 3", 0, 2).single().mediaId)
        assertEquals("content://library/3", browser.track(page.first().mediaId)?.localUri)
        assertNull(browser.track("content://untrusted/file"))
        db.revoke("documents")
        assertEquals(0, browser.searchCount("Track"))
        assertNull(browser.track(page.first().mediaId))
        db.close()
    }
}
