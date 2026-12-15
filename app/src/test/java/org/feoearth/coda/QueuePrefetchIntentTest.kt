// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class QueuePrefetchIntentTest {
    @Test fun duplicateTrackEntriesKeepTheirOwnAggregateIntent() = runBlocking {
        val duplicate = Track("qq:duplicate", "Duplicate", "Artist")
        val request = QueuePrefetchRequest(
            currentTrackId = "qq:current",
            upcoming = listOf(duplicate, duplicate),
            preference = PlaybackPreference(AudioQuality.Standard, highest = false),
            aggregateIntents = listOf(false, true),
        )
        val engine = QueuePrefetchEngine(QueuePrefetchLimits(maxTracks = 2, maxWindowBytes = 1_000L))
        val ticket = requireNotNull(engine.beginWindow(request))
        val intents = mutableListOf<Boolean>()

        engine.runWindowWithAggregate(request, ticket, isDownloaded = { false }) { track, aggregate, _, _ ->
            assertEquals(duplicate.id, track.id)
            intents += aggregate
            PrefetchTrackOutcome.Prefetched(10L)
        }

        assertEquals(listOf(false, true), intents)
        assertEquals(listOf(duplicate.id, duplicate.id), engine.completedTrackIds)
    }

    @Test fun exactDuplicateIntentIsPrefetchedOnlyOnce() = runBlocking {
        val duplicate = Track("qq:duplicate", "Duplicate", "Artist")
        val request = QueuePrefetchRequest(
            currentTrackId = "qq:current",
            upcoming = listOf(duplicate, duplicate),
            preference = PlaybackPreference(AudioQuality.Standard, highest = false),
            aggregateIntents = listOf(false, false),
        )
        val engine = QueuePrefetchEngine(QueuePrefetchLimits(maxTracks = 2, maxWindowBytes = 1_000L))
        val ticket = requireNotNull(engine.beginWindow(request))
        var attempts = 0

        engine.runWindowWithAggregate(request, ticket, isDownloaded = { false }) { _, _, _, _ ->
            attempts++
            PrefetchTrackOutcome.Prefetched(10L)
        }

        assertEquals(1, attempts)
    }

    @Test fun onlyAnAffectedAccountRestartsTheWindowAndOldFailureCannotStopTheReplacement() {
        val engine = QueuePrefetchEngine()
        fun request() = QueuePrefetchRequest("local", listOf(Track("qq:next", "Next", "Artist")),
            PlaybackPreference(AudioQuality.Standard, highest = false))
        val first = requireNotNull(engine.beginWindow(request()))
        PlaybackAccounts.accessChanged(MusicProvider.Bodian)
        assertEquals(null, engine.beginWindow(request()))
        PlaybackAccounts.accessChanged(MusicProvider.QQ)
        val next = requireNotNull(engine.beginWindow(request()))
        assertEquals(false, engine.cancelIfCurrent(first))
        assertEquals(true, engine.isCurrent(next))
        assertEquals(true, engine.cancelIfCurrent(next))
        assertEquals(false, engine.isCurrent(next))
    }

    @Test fun byteLimitIncludesTrackWindowAndHalfOfTheCacheBudget() {
        assertEquals(20L, QueuePrefetchEngine.maxPrefetchBytes(
            cacheBudgetBytes = 40L, remainingWindowBytes = 30L, maxPerTrackBytes = 32L,
        ))
        assertEquals(12L, QueuePrefetchEngine.maxPrefetchBytes(
            cacheBudgetBytes = 100L, remainingWindowBytes = 12L, maxPerTrackBytes = 32L,
        ))
        assertEquals(0L, QueuePrefetchEngine.maxPrefetchBytes(
            cacheBudgetBytes = 1L, remainingWindowBytes = 100L, maxPerTrackBytes = 32L,
        ))
    }
}
