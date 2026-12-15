// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HomeLoadStabilityTest {
    private val source = MusicProvider.of("source")
    private val home = ProviderHomeData(source, "account", 1)

    @Test fun firstPlatformSnapshotDoesNotInvalidateRestoredAccountsButRealChangesDo() {
        val record = PluginRecord(
            PluginManifest.parse(JSONObject("""{
              "id":"source","version":"1.0.0","name":"Demo","coda":1,"main":"index.js","permissions":[],
              "sources":[{"id":"source","name":"Demo","requires":["search@1","auth@1"]}]
            }""")), "digest", null, "local", null, true, true, mapOf("source" to SourceMode.Enabled), PluginGrants()
        )
        val restored = platformSnapshot(listOf(record))
        assertEquals(setOf(source), restored.keys)
        assertTrue(changedPlatforms(restored, platformSnapshot(listOf(record.copy()))).isEmpty())
        listOf(record.copy(revision = record.revision + 1), record.copy(registration = "{ }"),
            record.copy(enabled = false), record.copy(installation = "second")).forEach {
            assertEquals(setOf(source), changedPlatforms(restored, platformSnapshot(listOf(it))))
        }
        assertEquals(setOf(source), changedPlatforms(emptyMap(), restored))
    }

    @Test fun cancellationPublishesPreviousStagesAndResumeDoesNotRepeatThem() = runBlocking {
        val order = mutableListOf<HomeStage>()
        val visible = mutableListOf<HomeStage>()
        val load = HomeLoad(force = true, failedOnly = false, seed = Track("seed", "title", "artist"))
        var checkpoint: HomeLoad? = load
        val publish = { stage: HomeStage, data: ProviderHomeData, next: HomeLoad? ->
            assertSame(home, data)
            visible.add(stage)
            checkpoint = next
        }
        try {
            load.run({ true }, { stage ->
                order.add(stage)
                if (stage == HomeStage.Songs) {
                    assertEquals(HomeStage.Radars, visible.last())
                    throw CancellationException()
                }
                home
            }, publish)
            fail("cancellation swallowed")
        } catch (_: CancellationException) {}
        assertEquals(load.copy(next = HomeStage.Songs), checkpoint)
        requireNotNull(checkpoint).run({ true }, { stage -> order.add(stage); home }, publish)
        assertNull(checkpoint)
        assertEquals(HomeStage.entries, visible)
        assertEquals(1, order.count { it == HomeStage.Primary })
        assertEquals(2, order.count { it == HomeStage.Songs })
    }

    @Test fun staleResponseCannotPublishOrScheduleFollowingStages() = runBlocking {
        var current = true
        var sent = 0
        HomeLoad(false, false, null).run({ current }, {
            sent++
            current = false
            home
        }, { _, _, _ -> fail("published to a new account") })
        assertEquals(1, sent)
    }

    @Test fun budgetLimitsFanOutAndQueuedCancellationNeverReachesPlugin() = runBlocking {
        val scheduler = HomeRequestScheduler(2)
        val inFlight = AtomicInteger()
        val peak = AtomicInteger()
        val started = CountDownLatch(2)
        val release = CountDownLatch(1)
        val calls = List(8) { index ->
            async(start = CoroutineStart.UNDISPATCHED) {
                scheduler.request {
                    peak.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
                    started.countDown()
                    try {
                        assertTrue(release.await(8, TimeUnit.SECONDS))
                        index
                    } finally { inFlight.decrementAndGet() }
                }
            }
        }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val queued = async(start = CoroutineStart.UNDISPATCHED) { scheduler.request { fail("cancelled work dispatched") } }
            queued.cancel()
        } finally { release.countDown() }
        assertEquals((0..7).toList(), calls.awaitAll())
        assertEquals(2, peak.get())
        assertEquals(0, inFlight.get())
    }

    @Test fun failureReleasesBudgetAndRetriesOnlyUnresolvedSongs() = runBlocking {
        val scheduler = HomeRequestScheduler(1)
        val calls = mutableListOf<Int>()
        val initial = home.copy(blocks = listOf(
            ScriptBlock("trending", "热播", DiscoveryState(error = "missing")),
            ScriptBlock("regional", "分区", DiscoveryState(error = "missing")),
        ))
        val partial = fillScriptHomeSongs(initial, 0, scheduler) { area ->
            calls.add(area)
            if (area == 0) throw java.io.IOException()
            listOf(Track("$area", "track", "artist"))
        }
        assertTrue(partial.feedFailed)
        assertEquals(5, calls.size)
        calls.clear()
        val recovered = fillScriptHomeSongs(partial, 0, scheduler) { area ->
            calls.add(area)
            listOf(Track("t", "track", "artist"))
        }
        assertFalse(recovered.failed)
        assertEquals(listOf(0), calls)
        assertEquals(partial.blocks.last(), recovered.blocks.last())
    }
}
