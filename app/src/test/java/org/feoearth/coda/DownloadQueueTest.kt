// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DownloadQueueTest {
    @get:Rule val temp = TemporaryFolder()
    private val scopes = setOf("active")
    private val wifi = DownloadNetworkState(true, false)
    private val mobile = DownloadNetworkState(true, true)
    private val target = PlaybackPreference(AudioQuality.Extra, false)
    private val explicit = DownloadSourceSelection(DownloadSelectionMode.Source, provider = MusicProvider.QQ)

    private fun task(id: String, created: Long = 1L) = DownloadTaskRecord(
        id, "active", Track(id, "Song", "Artist"), AudioQuality.Lossless, false, createdAt = created,
    )

    private fun queue(vararg tasks: DownloadTaskRecord): DownloadQueue =
        DownloadQueue(DownloadCatalogStore(temp.newFolder())).apply { catalog = DownloadCatalog(tasks = tasks.toList()) }

    @Test fun automaticSelectionCannotStarveAnEarlierReadyTransfer() {
        val queue = queue(task("automatic", 2), task("chosen").copy(selection = explicit))
        assertEquals("chosen", queue.ready(scopes, wifi, 1).single().id)
    }

    @Test fun networkChangeFencesOldWorkerAndOnlyRetargetsFollowingTasks() {
        val following = task("follow").copy(followPlayback = true, originalSelection = DownloadSourceSelection.Automatic,
            selection = explicit, status = DownloadStatus.Downloading, attemptId = "old", receivedBytes = 25,
            expectedBytes = 90, speedBytesPerSec = 5, allowsMetered = true)
        val fixed = task("fixed").copy(selection = explicit, allowsMetered = true)
        val queue = queue(following, fixed)
        assertEquals(listOf(following), queue.reconcile(scopes, mobile, target, 100))
        val next = queue.catalog.tasks.first()
        assertEquals(AudioQuality.Extra, next.requestedQuality)
        assertEquals(DownloadSourceSelection.Automatic, next.selection)
        assertEquals(0L, next.receivedBytes)
        assertNull(next.attemptId)
        assertFalse(queue.update("follow", "old") { it.copy(status = DownloadStatus.Failed) })
        assertEquals(fixed, queue.catalog.tasks.last())
        assertTrue(queue.reconcile(scopes, wifi, target.copy(highest = true), 101).isEmpty())
        assertTrue(queue.catalog.tasks.first().alwaysHighest)
    }

    @Test fun blockedWorkFreesSlotWhileRetainingResumeBytes() {
        val blocked = task("blocked").copy(attemptId = "worker", receivedBytes = 12)
        val permitted = task("permitted").copy(allowsMetered = true)
        val queue = queue(blocked, permitted)
        assertEquals(listOf(blocked), queue.reconcile(scopes, mobile, target, 10))
        assertEquals(permitted, queue.ready(scopes, mobile, 1).single())
        assertEquals(12L, queue.catalog.tasks.first().receivedBytes)
        queue.reconcile(scopes, wifi, target, 11)
        assertEquals("blocked", queue.ready(scopes, wifi, 1).single().id)
    }

    @Test fun durableIntentDefaultsToFixedForOlderRecords() {
        val record = task("follow").copy(followPlayback = true, originalSelection = explicit)
        val json = record.toJson()
        val loaded = requireNotNull(DownloadTaskRecord.fromJson(json))
        assertTrue(loaded.followPlayback)
        assertEquals(explicit, loaded.originalSelection)
        json.remove("followPlayback")
        json.remove("originalSelection")
        assertFalse(requireNotNull(DownloadTaskRecord.fromJson(json)).followPlayback)
    }

    @Test fun resumeAndRetryDoNotCrossAccountsOrReplayEachOther() {
        val failed = task("failed").copy(status = DownloadStatus.Failed, retries = 2)
        val paused = task("paused").copy(status = DownloadStatus.Paused)
        val inactive = failed.copy(id = "inactive", scope = "old")
        val queue = queue(failed, paused, inactive)
        queue.resume(null, scopes, wifi, null, false, 3)
        assertEquals(failed, queue.catalog.tasks.first())
        assertEquals(DownloadStatus.Queued, queue.catalog.tasks[1].status)
        queue.resume(null, scopes, wifi, null, true, 4)
        assertEquals(0, queue.catalog.tasks.first().retries)
        assertEquals(inactive, queue.catalog.tasks.last())
    }

    @Test fun diagnosticsNeverEchoUntrustedTransportMessages() {
        val secret = "https://private.invalid/?token=private"
        assertEquals(DownloadFailure.NetworkPermission, DownloadFailure.from(CustomSourceAccessDenied(secret)))
        assertEquals(DownloadFailure.DownloadPermission, DownloadFailure.from(DownloadNotAuthorizedException(secret)))
        assertEquals(DownloadFailure.Storage, DownloadFailure.from(IOException("ENOSPC $secret")))
        assertEquals(DownloadFailure.Source, DownloadFailure.from(TrackUnavailable(secret)))
        assertFalse(DownloadFailure.from(IOException(secret)).message.contains("private"))
    }

    @Test fun unknownBatchSizeMustNotShowFabricatedEta() {
        val working = task("working").copy(status = DownloadStatus.Downloading, receivedBytes = 3, expectedBytes = 10, speedBytesPerSec = 1)
        val snapshot = requireNotNull(DownloadNotificationFormatter.summarize(listOf(working, task("unknown"))))
        assertTrue(snapshot.indeterminate)
        assertNull(snapshot.etaSeconds)
    }
}
