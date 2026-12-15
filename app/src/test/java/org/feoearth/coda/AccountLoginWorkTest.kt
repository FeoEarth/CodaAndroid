// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AccountLoginWorkTest {
    private val provider = MusicProvider.of("demo")

    @Test fun replacementDuringSaveCannotStartQrOrLoseSuccessOnDisposal() = runBlocking {
        val work = AccountLoginWork()
        val revision = work.revision(provider)
        val publish = CompletableDeferred<Unit>()
        val form = launch(start = CoroutineStart.UNDISPATCHED) {
            work.run(provider, revision) {
                work.save(provider) { publish.await() }
            }
        }
        assertTrue(work.saving(provider))
        work.cancel(provider)
        assertTrue(form.isActive)
        form.cancel() // the script revision invalidated the Compose form
        work.run(provider, revision) { fail("started QR during save") }
        publish.complete(Unit)
        form.join()
        assertFalse(work.saving(provider))
        assertEquals(revision + 1, work.revision(provider))
        work.run(provider, revision) { fail("restarted QR after save") }
        var fresh = false
        work.run(provider, work.revision(provider)) { fresh = true }
        assertTrue(fresh)
    }

    @Test fun refreshingAndClosingCancelOnlyTheOwningLogin() = runBlocking {
        val work = AccountLoginWork()
        val other = MusicProvider.of("other")
        fun start(source: MusicProvider) = launch(start = CoroutineStart.UNDISPATCHED) {
            work.run(source, 0) { awaitCancellation() }
        }
        val first = start(provider)
        val peer = start(other)
        val replacement = start(provider)
        first.join()
        assertTrue(first.isCancelled)
        assertTrue(replacement.isActive)
        work.cancel(provider)
        work.cancel(provider)
        replacement.join()
        assertTrue(replacement.isCancelled)
        assertTrue(peer.isActive)
        work.cancel(other)
        peer.join()
    }

    @Test fun failedSaveDoesNotMarkTheFormCompleteOrBlockRetry() = runBlocking {
        val work = AccountLoginWork()
        work.run(provider, 0) {
            val failure = runCatching { work.save(provider) { error("disk") } }
            assertTrue(failure.isFailure)
            assertFalse(work.saving(provider))
            assertEquals(0, work.revision(provider))
            work.save(provider) {}
        }
        assertEquals(1, work.revision(provider))
    }
}
