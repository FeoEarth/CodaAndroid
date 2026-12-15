// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class StartupHealthTest {
    private val journal = ByteBuffer.allocate(24)
    private var clock = 1_800_000_000_000L

    private fun launch(exit: StartupExit = StartupExit.Unknown): StartupHealth {
        clock += 1000
        return StartupHealth(journal).apply {
            inspect(clock) { pid, started ->
                assertEquals(42, pid)
                assertEquals(clock - 1000, started)
                exit
            }
            begin(clock, 42, needsChoice)
        }
    }

    @Test fun onlyConfirmedConsecutiveFailuresOfferRecoveryAndCancellingPreservesTheChoice() {
        launch().crashed()
        val retry = launch()
        assertFalse(retry.needsChoice)
        assertEquals(StartupExit.Java, retry.previous)
        val prompt = launch(StartupExit.Native)
        assertTrue(prompt.needsChoice)
        assertEquals(StartupExit.Native, prompt.previous)
        prompt.finish()
        val reopened = launch()
        assertTrue(reopened.needsChoice)
        reopened.begin(clock, 42, choosing = false)
        reopened.crashed()
        val again = launch()
        assertTrue(again.needsChoice)
        again.begin(clock, 42, choosing = false)
        again.finish()
        again.crashed()
        assertEquals(0, launch().failures)
    }

    @Test fun reclaimUnknownAndNormalExitNeverEscalateAnIsolatedFailure() {
        for (exit in listOf(StartupExit.Clean, StartupExit.Reclaimed, StartupExit.Unknown)) {
            launch().crashed()
            assertEquals(1, launch().failures)
            val afterReclaim = launch(exit)
            assertEquals(exit, afterReclaim.previous)
            assertEquals(0, afterReclaim.failures)
            afterReclaim.finish()
        }
    }

    @Test fun staleAttemptsAndClockRollbackCannotCauseARecoveryLoop() {
        launch().crashed()
        clock += 11 * 60_000
        assertEquals(0, launch().failures)
        clock -= 100_000
        assertEquals(0, launch(StartupExit.Anr).failures)
        assertEquals(1, launch(StartupExit.Anr).failures)
        assertTrue(launch(StartupExit.Initialization).needsChoice)
    }

    @Test fun healthyLaunchDisarmsTheMarkerAndSkipsExitHistory() {
        val start = launch()
        start.finish()
        start.crashed()
        val next = StartupHealth(journal)
        next.inspect(clock) { _, _ -> error("unnecessary system call") }
        assertEquals(StartupExit.Clean, next.previous)
        assertFalse(next.needsChoice)
    }

    @Test fun aVerifiedFailureAfterRestoringGraphicsGoesStraightBackToRecovery() {
        for (exit in listOf(StartupExit.Native, StartupExit.Reclaimed, StartupExit.Unknown, StartupExit.Java)) {
            val record = ByteBuffer.allocate(28)
            fun attempt(mode: RuntimeMode, reason: StartupExit): StartupHealth {
                return StartupHealth(record).apply {
                    inspect(clock) { _, _ -> reason }
                    begin(clock, 7, needsChoice)
                    if (!needsChoice) watchMode(mode)
                }
            }
            attempt(RuntimeMode.Graphics, StartupExit.Clean).finish()
            val restored = attempt(RuntimeMode.Normal, StartupExit.Clean)
            assertFalse(restored.needsChoice)
            if (exit == StartupExit.Java) restored.crashed()
            val next = attempt(RuntimeMode.Normal, exit)
            assertEquals(exit.failure, next.needsChoice)
            assertEquals(if (exit.failure) 1 else 0, next.failures)
            if (next.needsChoice) assertTrue(attempt(RuntimeMode.Normal, StartupExit.Unknown).needsChoice)
        }
    }
}
