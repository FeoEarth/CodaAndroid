// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The playback recorder may only report what the player events prove. Every timestamp here is
 * supplied by the test, so the same path a device drives is checked without a device.
 *
 * The recorder keeps five stages apart: the user's play request, the source resolution, the player
 * turning ready, the player entering the playing state and the first audio that really reached the
 * output. Only the last one may be called first audio, so a player that reports `isPlaying` and
 * then stalls before a single sample is never given a first audio number.
 */
class PlaybackPerformanceTest {
    @Before fun resetBefore() {
        CodaLogger.setMode(LogMode.STANDARD)
        PlaybackPerformance.reset()
    }

    @After fun resetAfter() = CodaLogger.setMode(LogMode.OFF)

    @Test fun restoredCursorAndIdleTimeAreNeitherRebufferNorStartupLatency() {
        // Relative event times from the reported Auto session. The queue was restored
        // long before the explicit play and had a non-zero cursor.
        PlaybackPerformance.startItem("restore", 2_935, startPositionMs = 90_000)
        PlaybackPerformance.onState(PlaybackPerformance.BufferState.Buffering, 90_145, 90_000)
        PlaybackPerformance.onPlayRequested(90_146)
        PlaybackPerformance.onState(PlaybackPerformance.BufferState.Ready, 98_706)
        PlaybackPerformance.onPlaying(true, 98_707)
        PlaybackPerformance.onAudioOutput(99_010)
        val observed = PlaybackPerformance.snapshot()
        assertEquals(8_864L, observed.firstAudioMs)
        assertEquals(0, observed.rebufferCount)
        assertEquals(8_560L, observed.initialBufferingMs)
    }

    @Test fun prebufferAndAbandonedRequestDoNotInflateFirstOutputOrResume() {
        PlaybackPerformance.startItem("sample", 0)
        PlaybackPerformance.onState(PlaybackPerformance.BufferState.Buffering, 5)
        PlaybackPerformance.onState(PlaybackPerformance.BufferState.Ready, 405)
        PlaybackPerformance.onPlayRequested(500)
        PlaybackPerformance.onPause(530)
        PlaybackPerformance.onPlayRequested(8_000)
        PlaybackPerformance.onPlaying(true, 8_015)
        PlaybackPerformance.onAudioOutput(8_080, estimatedStartMs = 8_020)
        assertEquals(20L, PlaybackPerformance.snapshot().firstAudioMs)
        assertEquals(400L, PlaybackPerformance.currentItem()?.prebufferMs)
        assertEquals(0L, PlaybackPerformance.snapshot().initialBufferingMs)
        PlaybackPerformance.onPause(8_100)
        PlaybackPerformance.onPlayRequested(20_000)
        assertFalse(PlaybackPerformance.onAudioOutput(20_080))
        assertEquals(20L, PlaybackPerformance.snapshot().firstAudioMs)
    }

    @Test fun aPlayingPlayerIsNotYetFirstAudio() {
        PlaybackPerformance.startItem("song-a", atMs = 0)
        PlaybackPerformance.onState(PlaybackPerformance.BufferState.Buffering, atMs = 0)
        PlaybackPerformance.onState(PlaybackPerformance.BufferState.Ready, atMs = 800)
        assertTrue("The first playing event is the playing stage", PlaybackPerformance.onPlaying(true, atMs = 800))

        val started = PlaybackPerformance.snapshot()
        assertNull("A player that entered the playing state has not output a sample yet", started.firstAudioMs)
        assertEquals("The playing stage keeps its own time", 800L, started.playingMs)
        assertNull("Nothing reached the output, so no switch gap may be reported", started.trackSwitchMs)
        assertEquals("The playing state alone is not evidence that audio flowed", 0, started.unmeasuredFirstAudio)
        assertEquals("Buffering before audio is initial buffering", 800L, started.initialBufferingMs)
        assertNull("Nothing has been played or stalled yet", started.rebufferRate)
    }

    @Test fun aPlayingStateFollowedByBufferingAtTheStartIsStillInitialBuffering() {
        PlaybackPerformance.startItem("song-a", atMs = 0)
        PlaybackPerformance.onState(PlaybackPerformance.BufferState.Ready, atMs = 800)
        PlaybackPerformance.onPlaying(true, atMs = 800)
        PlaybackPerformance.onState(PlaybackPerformance.BufferState.Buffering, atMs = 900, positionMs = 0)

        val snapshot = PlaybackPerformance.snapshot(nowMs = 1_100)
        assertNull(snapshot.firstAudioMs)
        assertEquals(200L, snapshot.initialBufferingMs)
        assertEquals(0, snapshot.rebufferCount)
        assertEquals(0, snapshot.unmeasuredFirstAudio)
    }

    @Test fun firstAudioIsMeasuredFromTheOutputEventOnly() {
        PlaybackPerformance.startItem("song-a", atMs = 0)
        PlaybackPerformance.onState(PlaybackPerformance.BufferState.Buffering, atMs = 0)
        PlaybackPerformance.onLoadStarted(atMs = 0)
        PlaybackPerformance.onLoadCompleted(bytes = 40_000, loadDurationMs = 200, atMs = 200)
        PlaybackPerformance.onState(PlaybackPerformance.BufferState.Ready, atMs = 800)
        PlaybackPerformance.onPlaying(true, atMs = 800)
        assertTrue("The first output event is first audio", PlaybackPerformance.onAudioOutput(atMs = 1_200))

        val started = PlaybackPerformance.snapshot()
        assertEquals(1_200L, started.firstAudioMs)
        assertEquals(800L, started.playingMs)
        assertEquals("Buffering before audio is initial buffering", 800L, started.initialBufferingMs)
        assertEquals("Bytes loaded before audio are the initial buffer", 40_000L, started.initialBytes)
        assertEquals(0, started.rebufferCount)
        assertEquals(0, started.unmeasuredFirstAudio)
        assertEquals("Nothing stalled yet", 0.0, started.rebufferRate!!, 0.0001)

        assertFalse("Later output events are not first audio", PlaybackPerformance.onAudioOutput(atMs = 1_900))
        val later = PlaybackPerformance.snapshot(nowMs = 2_200)
        assertEquals("First audio is never moved by a later event", 1_200L, later.firstAudioMs)
        assertEquals(1_400L, later.playedMs)
        assertEquals(0.0, later.rebufferRate!!, 0.0001)
    }

    @Test fun everyStageKeepsItsOwnFirstTimestamp() {
        PlaybackPerformance.startItem("song-a", atMs = 0)
        PlaybackPerformance.onPlayRequested(atMs = 50)
        PlaybackPerformance.onSourceResolved("song-a", atMs = 300)
        PlaybackPerformance.onState(PlaybackPerformance.BufferState.Ready, atMs = 900)
        PlaybackPerformance.onPlaying(true, atMs = 950)
        PlaybackPerformance.onAudioOutput(atMs = 1_100)

        val snapshot = PlaybackPerformance.snapshot()
        assertEquals(50L, snapshot.playRequestedMs)
        assertEquals(300L, snapshot.sourceResolvedMs)
        assertEquals(900L, snapshot.readyMs)
        assertEquals(950L, snapshot.playingMs)
        assertEquals(1_050L, snapshot.firstAudioMs)

        val sample = snapshot.samples.single()
        assertEquals(50L, sample.requestedMs)
        assertEquals(300L, sample.resolvedMs)
        assertEquals(900L, sample.readyMs)
        assertEquals(950L, sample.playingMs)
        assertEquals(1_050L, sample.firstOutputMs)

        // A stage that reports again never moves the moment it first happened.
        PlaybackPerformance.onPlayRequested(atMs = 60)
        PlaybackPerformance.onSourceResolved("song-a", atMs = 400)
        PlaybackPerformance.onState(PlaybackPerformance.BufferState.Ready, atMs = 1_000)
        val again = PlaybackPerformance.snapshot()
        assertEquals(50L, again.playRequestedMs)
        assertEquals(300L, again.sourceResolvedMs)
        assertEquals(900L, again.readyMs)
    }

    @Test fun aResolutionAheadOfTheTransitionBelongsToTheItemItResolved() {
        PlaybackPerformance.startItem("song-a", atMs = 0)
        PlaybackPerformance.onSourceResolved("song-b", atMs = 500)

        assertNull("A resolution for another item never lands on the current one",
            PlaybackPerformance.snapshot().sourceResolvedMs)

        PlaybackPerformance.startItem("song-b", atMs = 800)
        assertEquals("A resource resolved before the item started cost that item no wait",
            0L, PlaybackPerformance.snapshot().sourceResolvedMs)
        assertEquals("The pending resolution is consumed, not counted twice",
            0L, PlaybackPerformance.currentItem()!!.resolvedMs)
    }

    @Test fun aResolutionWithoutAResourceIdIsNotRecorded() {
        PlaybackPerformance.startItem("song-a", atMs = 0)
        PlaybackPerformance.onSourceResolved(null, atMs = 100)
        PlaybackPerformance.onSourceResolved("  ", atMs = 200)

        assertNull("An unnamed resolution cannot be attributed to an item", PlaybackPerformance.snapshot().sourceResolvedMs)
    }

    @Test fun bytesAreCountedByWhereTheyReallyCameFrom() {
        PlaybackPerformance.onReadBytes(PlaybackReadPath.Network, 6_000, durationMs = 300)
        PlaybackPerformance.onReadBytes(PlaybackReadPath.Cache, 4_000)
        PlaybackPerformance.onReadBytes(PlaybackReadPath.Local, 2_000)

        val snapshot = PlaybackPerformance.snapshot()
        assertEquals(6_000L, snapshot.networkBytes)
        assertEquals("A cache hit is never reported as a network transfer", 4_000L, snapshot.cacheBytes)
        assertEquals("A local file is neither cache nor network", 2_000L, snapshot.localBytes)
        assertEquals("Throughput is network bytes over network time", 20_000L, snapshot.throughputBytesPerSecond)
    }

    @Test fun aNetworkOpenThatHandsOutNoByteStillCostsTime() {
        PlaybackPerformance.onReadBytes(PlaybackReadPath.Network, 0L, durationMs = 200)
        PlaybackPerformance.onReadBytes(PlaybackReadPath.Network, 1_000, durationMs = 100)

        val snapshot = PlaybackPerformance.snapshot()
        assertEquals(1_000L, snapshot.networkBytes)
        assertEquals("Opening a source counts as network time even when it returns nothing",
            3_333L, snapshot.throughputBytesPerSecond)
    }

    @Test fun percentilesUseOnlyTheItemsWhoseOutputWasMeasured() {
        var start = 0L
        listOf(100L, 200L, 300L).forEachIndexed { index, offset ->
            PlaybackPerformance.startItem("song-$index", atMs = start)
            PlaybackPerformance.onPlaying(true, atMs = start + 10)
            PlaybackPerformance.onAudioOutput(atMs = start + offset)
            start += 1_000
        }
        // The last item advances while buffering, but its output event never arrives.
        PlaybackPerformance.startItem("song-3", atMs = start)
        PlaybackPerformance.onPlaying(true, atMs = start + 10)
        PlaybackPerformance.onState(PlaybackPerformance.BufferState.Buffering, atMs = start + 20, positionMs = 1)

        val snapshot = PlaybackPerformance.snapshot()
        assertEquals(4, snapshot.items)
        assertEquals(listOf(100L, 200L, 300L, null), snapshot.samples.map { it.firstOutputMs })
        assertNull("The unmeasured item is never given a number", snapshot.firstAudioMs)
        assertEquals(1, snapshot.unmeasuredFirstAudio)
        assertEquals(200L, snapshot.firstAudioP50Ms)
        assertEquals(300L, snapshot.firstAudioP95Ms)
    }

    @Test fun aStallAfterAudioIsARebufferAndRaisesTheRate() {
        PlaybackPerformance.startItem("song-a", atMs = 0)
        PlaybackPerformance.onPlaying(true, atMs = 800)
        PlaybackPerformance.onAudioOutput(atMs = 850)
        PlaybackPerformance.onState(PlaybackPerformance.BufferState.Buffering, atMs = 2_000, positionMs = 1_200)
        PlaybackPerformance.onState(PlaybackPerformance.BufferState.Ready, atMs = 2_500)
        PlaybackPerformance.onPlaying(true, atMs = 2_500)

        val snapshot = PlaybackPerformance.snapshot(nowMs = 3_000)
        assertEquals(1, snapshot.rebufferCount)
        assertEquals(500L, snapshot.rebufferMs)
        assertEquals(1_700L, snapshot.playedMs)
        assertEquals(500.0 / 2_200.0, snapshot.rebufferRate!!, 0.0001)
        assertEquals("A stall after audio never counts as initial buffering", 0L, snapshot.initialBufferingMs)
        assertEquals("The first audio of the item is unchanged by a later stall", 850L, snapshot.firstAudioMs)
    }

    @Test fun aSeekThatStallsAfterAudioIsARebuffer() {
        PlaybackPerformance.startItem("song-a", atMs = 0)
        PlaybackPerformance.onPlaying(true, atMs = 100)
        PlaybackPerformance.onAudioOutput(atMs = 150)
        PlaybackPerformance.onState(PlaybackPerformance.BufferState.Buffering, atMs = 1_000, positionMs = 900)
        PlaybackPerformance.onState(PlaybackPerformance.BufferState.Ready, atMs = 1_200)
        PlaybackPerformance.onPlaying(true, atMs = 1_200)

        val snapshot = PlaybackPerformance.snapshot(nowMs = 1_500)
        assertEquals(1, snapshot.rebufferCount)
        assertEquals(200L, snapshot.rebufferMs)
        assertEquals(150L, snapshot.firstAudioMs)
        assertEquals(0L, snapshot.initialBufferingMs)
    }

    @Test fun aPauseStopsThePlayedTimeAndAResumeIsNotFirstAudio() {
        PlaybackPerformance.startItem("song-a", atMs = 0)
        PlaybackPerformance.onPlaying(true, atMs = 100)
        PlaybackPerformance.onAudioOutput(atMs = 150)
        PlaybackPerformance.onPlaying(false, atMs = 1_150)
        assertEquals("A pause closes the playing interval", 1_050L, PlaybackPerformance.snapshot(nowMs = 5_000).playedMs)

        assertFalse("Resuming is not the first playing state of the item",
            PlaybackPerformance.onPlaying(true, atMs = 2_000))
        assertFalse("Resuming is not first audio either", PlaybackPerformance.onAudioOutput(atMs = 2_050))

        val resumed = PlaybackPerformance.snapshot(nowMs = 2_500)
        assertEquals(1_550L, resumed.playedMs)
        assertEquals(150L, resumed.firstAudioMs)
        assertEquals(0, resumed.rebufferCount)
    }

    @Test fun continuousPlaybackAccumulatesAcrossItems() {
        PlaybackPerformance.startItem("song-a", atMs = 0)
        PlaybackPerformance.onPlaying(true, atMs = 100)
        PlaybackPerformance.onAudioOutput(atMs = 150)
        PlaybackPerformance.onPlaying(false, atMs = 1_100)
        PlaybackPerformance.startItem("song-b", atMs = 2_000)
        PlaybackPerformance.onPlaying(true, atMs = 2_100)
        PlaybackPerformance.onAudioOutput(atMs = 2_150)

        val snapshot = PlaybackPerformance.snapshot(nowMs = 3_000)
        assertEquals(2, snapshot.items)
        assertEquals(1_900L, snapshot.playedMs)
        assertEquals(2, snapshot.samples.size)
        assertEquals(listOf(150L, 150L), snapshot.samples.map { it.firstOutputMs })
        assertEquals(150L, snapshot.firstAudioP50Ms)
    }

    @Test fun aTrackChangeMeasuresTheSwitchGapAndARepeatDoesNot() {
        PlaybackPerformance.startItem("song-a", atMs = 0)
        PlaybackPerformance.onPlaying(true, atMs = 100)
        PlaybackPerformance.onAudioOutput(atMs = 120)
        PlaybackPerformance.startItem("song-b", atMs = 1_000)
        assertTrue("The next track is a track change", PlaybackPerformance.currentItem()!!.trackChange)
        PlaybackPerformance.onState(PlaybackPerformance.BufferState.Buffering, atMs = 1_000)
        PlaybackPerformance.onState(PlaybackPerformance.BufferState.Ready, atMs = 1_500)
        PlaybackPerformance.onPlaying(true, atMs = 1_500)
        PlaybackPerformance.onAudioOutput(atMs = 1_600)

        val switched = PlaybackPerformance.snapshot()
        assertEquals(2, switched.items)
        assertEquals(600L, switched.firstAudioMs)
        assertEquals("The switch gap is the wait before the next track's first audio", 600L, switched.trackSwitchMs)
        assertEquals(500L, switched.initialBufferingMs)
        assertEquals(0, switched.rebufferCount)

        PlaybackPerformance.startItem("song-b", atMs = 2_000, repeat = true)
        assertFalse("A replay of the same item is not a track change", PlaybackPerformance.currentItem()!!.trackChange)
        PlaybackPerformance.onPlaying(true, atMs = 2_100)
        PlaybackPerformance.onAudioOutput(atMs = 2_150)
        val replayed = PlaybackPerformance.snapshot()
        assertNull("A replay never reports a switch gap", replayed.trackSwitchMs)
        assertEquals("A replay is a new item with its own first audio", 150L, replayed.firstAudioMs)
    }

    @Test fun aStallThatSpansATransitionBelongsToTheNextItem() {
        PlaybackPerformance.startItem("song-a", atMs = 0)
        PlaybackPerformance.onPlaying(true, atMs = 100)
        PlaybackPerformance.onAudioOutput(atMs = 120)
        PlaybackPerformance.onState(PlaybackPerformance.BufferState.Buffering, atMs = 900)
        PlaybackPerformance.startItem("song-b", atMs = 1_000)
        PlaybackPerformance.onPlaying(true, atMs = 1_400)
        PlaybackPerformance.onAudioOutput(atMs = 1_450)

        val snapshot = PlaybackPerformance.snapshot()
        assertEquals("The wait before the next track is not a rebuffer of the previous one", 0, snapshot.rebufferCount)
        assertEquals(0L, snapshot.rebufferMs)
        assertEquals(500L, snapshot.initialBufferingMs)
        assertEquals(450L, snapshot.firstAudioMs)
    }

    @Test fun aTransitionOntoTheSameItemRestartsNothing() {
        PlaybackPerformance.startItem("song-a", atMs = 0)
        PlaybackPerformance.onPlaying(true, atMs = 100)
        PlaybackPerformance.onAudioOutput(atMs = 120)
        PlaybackPerformance.startItem("song-a", atMs = 500)

        val snapshot = PlaybackPerformance.snapshot()
        assertEquals(1, snapshot.items)
        assertEquals(120L, snapshot.firstAudioMs)
    }

    @Test fun audioThatCarriedAcrossATransitionIsNeverGivenAFakeFirstAudio() {
        PlaybackPerformance.startItem("song-a", atMs = 0)
        PlaybackPerformance.onPlaying(true, atMs = 100)
        PlaybackPerformance.onAudioOutput(atMs = 120)
        PlaybackPerformance.startItem("song-b", atMs = 1_000)
        // Audio carried over without an event, so the first audio of the new item was never seen.
        PlaybackPerformance.onState(PlaybackPerformance.BufferState.Buffering, atMs = 5_000, positionMs = 30_000)
        PlaybackPerformance.onState(PlaybackPerformance.BufferState.Ready, atMs = 5_500)
        assertTrue("The playing stage of an item that carried audio over is still its own",
            PlaybackPerformance.onPlaying(true, atMs = 5_500))

        val snapshot = PlaybackPerformance.snapshot()
        assertNull("An unobserved first audio is never invented", snapshot.firstAudioMs)
        assertEquals(4_500L, snapshot.playingMs)
        assertEquals(1, snapshot.unmeasuredFirstAudio)
        assertEquals("A stall after the item already advanced is a rebuffer", 1, snapshot.rebufferCount)
        assertEquals(500L, snapshot.rebufferMs)

        // A stall that starts at the very beginning of the new item is still its initial buffering.
        PlaybackPerformance.reset()
        PlaybackPerformance.startItem("song-a", atMs = 0)
        PlaybackPerformance.onPlaying(true, atMs = 100)
        PlaybackPerformance.onAudioOutput(atMs = 120)
        PlaybackPerformance.startItem("song-b", atMs = 1_000)
        PlaybackPerformance.onState(PlaybackPerformance.BufferState.Buffering, atMs = 1_000, positionMs = 0)
        PlaybackPerformance.onPlaying(true, atMs = 1_400)
        PlaybackPerformance.onAudioOutput(atMs = 1_450)
        val fresh = PlaybackPerformance.snapshot()
        assertEquals(450L, fresh.firstAudioMs)
        assertEquals(400L, fresh.initialBufferingMs)
        assertEquals(0, fresh.rebufferCount)
        assertEquals(0, fresh.unmeasuredFirstAudio)
    }

    @Test fun loadsAccountForDurationAndCancellation() {
        PlaybackPerformance.onLoadStarted(atMs = 0)
        PlaybackPerformance.onLoadCompleted(bytes = 1_000, loadDurationMs = 100, atMs = 100)
        PlaybackPerformance.onLoadStarted(atMs = 100)
        PlaybackPerformance.onLoadCanceled(bytes = 500, loadDurationMs = 50, atMs = 150)
        PlaybackPerformance.onBandwidthEstimate(bytesPerSecond = 2_000, atMs = 160)

        val snapshot = PlaybackPerformance.snapshot()
        assertEquals(150L, snapshot.loadDurationMs)
        assertEquals("A load reports no source, so it reports no bytes", 0L, snapshot.networkBytes)
        assertNull("Without counted network time there is no throughput", snapshot.throughputBytesPerSecond)
        assertEquals(2_000L, snapshot.bandwidthEstimateBytesPerSecond)
        assertEquals(2, snapshot.loadsStarted)
        assertEquals(1, snapshot.loadsCompleted)
        assertEquals(1, snapshot.loadsCanceled)
    }

    @Test fun theDiagnosticsSectionStaysEmptyUntilSomethingWasPlayed() {
        assertEquals("", PlaybackPerformance.section())
        PlaybackPerformance.startItem("song-a", atMs = 0)
        PlaybackPerformance.onPlaying(true, atMs = 700)
        val section = PlaybackPerformance.section()
        assertTrue(section.contains("播放性能（实测）"))
        assertTrue("A playing player without an output event is never counted as audio output",
            section.contains("firstAudioMs=-"))
        assertTrue(section.contains("playingMs=700"))
        assertTrue(section.contains("firstAudioUnmeasured=0"))
        assertTrue(section.contains("initialBufferingMs=0"))
        assertTrue(section.contains("rebuffer count=0"))
        assertTrue(section.contains("network bytes=0"))
        assertTrue(section.contains("cache bytes=0"))
        assertTrue(section.contains("local bytes=0"))

        PlaybackPerformance.reset()
        assertEquals("", PlaybackPerformance.section())
    }

    @Test fun theDiagnosticsSectionReportsEveryMeasuredItem() {
        PlaybackPerformance.startItem("song-a", atMs = 0)
        PlaybackPerformance.onPlaying(true, atMs = 100)
        PlaybackPerformance.onAudioOutput(atMs = 400)
        PlaybackPerformance.startItem("song-b", atMs = 1_000)
        PlaybackPerformance.onPlaying(true, atMs = 1_100)
        PlaybackPerformance.onAudioOutput(atMs = 1_300)
        PlaybackPerformance.onReadBytes(PlaybackReadPath.Network, 8_000, durationMs = 400)

        val section = PlaybackPerformance.section()
        assertTrue(section.contains("firstAudioMs=300"))
        assertTrue(section.contains("firstAudio p50=300"))
        assertTrue(section.contains("p95=400"))
        assertTrue(section.contains("samples=2"))
        assertTrue(section.contains("network bytes=8000"))
        assertTrue(section.contains("throughputBps=20000"))
    }
}
