package org.feoearth.coda

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.net.URI

class PlaybackSourceSwitchTest {
    private val song = Track("qq:abc", "晴天", "周杰伦", "叶惠美", duration = 240_000)
    private val audio = ResolvedPlayback(PlaybackOrigin(song, PlaybackAttempt.Plugin),
        OfficialAudio(URI("https://example.org/song.flac"), AudioQuality.Lossless, durationMs = song.duration, fileId = "version", verification = AudioVerification.Verified))

    @Test fun media3ReplacementInstallsAndSeeksBeforePreparingWhileRestoringPausedIntent() {
        for (expectedIntent in listOf(false, true)) {
            val calls = mutableListOf<String>()
            var playWhenReady = !expectedIntent

            applyPlaybackReplacement(
                replace = { calls += "replace" },
                seek = { calls += "seek" },
                setPlayWhenReady = { playWhenReady = expectedIntent; calls += "playWhenReady=$expectedIntent" },
                prepare = { calls += "prepare" },
            )

            assertEquals(listOf("replace", "seek", "playWhenReady=$expectedIntent", "prepare"), calls)
            assertEquals(expectedIntent, playWhenReady)
        }
    }

    @Test fun switchFromAPlayerErrorCanResumeTheSameOccurrence() = runBlocking {
        val switch = PlaybackSourceSwitch(this, onChange = {})
        val port = Port(SourceSwitchCursor("old", 47_115, playing = true, ready = false))
        var pendingBeforeLoad: String? = null
        port.onLoad = {
            pendingBeforeLoad = switch.pendingResourceId
            switch.prepared("trial", complete = true)
        }
        val done = CompletableDeferred<String?>()
        switch.start("old", port, find = { audio }, validate = {}, unchanged = { true },
            attempted = { true }, retry = false, success = { "switched" }, done = { done.complete(it) })
        assertEquals("switched", done.await())
        assertEquals(listOf(47_115L), port.staged)
        assertTrue(port.current.playing)
        assertEquals("trial", port.current.resource)
        assertEquals("trial", pendingBeforeLoad)
        assertNull(switch.pendingResourceId)
        assertSame(audio, port.attached)
        assertNull(port.restored)
        assertFalse(switch.active)
    }

    @Test fun manualPlatformSwitchRacesVersionsWithTheFullQualityAndSpatialPreference() = runBlocking {
        val preference = PlaybackPreference(AudioQuality.HiRes, highest = false,
            sourceMode = PlaybackSourceMode.Official, preferSpatialAudio = true)
        val versions = PlaybackVersionIndex().apply { remember(song, listOf(song.copy(id = "qq:variant"))) }
        val routing = fixtureRouting(
            platformOrder = { listOf(MusicProvider.QQ) },
            usable = { true },
            versions = versions,
        ) { origin, requested, _ ->
            val quality = if (origin.track.id == "qq:variant") AudioQuality.Spatial else AudioQuality.HiRes
            ResolvedPlayback(origin, OfficialAudio(
                URI("https://example.org/${origin.track.id}.audio"), quality,
                verification = AudioVerification.Verified, durationMs = song.duration,
                specification = if (quality == AudioQuality.Spatial)
                    AudioSpecification("audio/eac3-joc", 48_000, 16, 6)
                else AudioSpecification("audio/flac", 96_000, 24, 2),
            ), preference = requested)
        }
        val switch = PlaybackSourceSwitch(this, onChange = {})
        val port = Port(SourceSwitchCursor("old", 8_500, playing = true, ready = false))
        port.onLoad = { switch.prepared("trial", complete = true) }
        val done = CompletableDeferred<String?>()

        switch.start("old", port,
            find = { rejected -> routing.official(song, MusicProvider.QQ, preference, rejected) },
            validate = {}, unchanged = { false }, attempted = { true }, retry = false,
            success = { "switched" }, done = { done.complete(it) })

        assertEquals("switched", done.await())
        assertEquals(AudioQuality.Spatial, port.attached?.audio?.quality)
        assertEquals(preference, port.attached?.preference)
        assertEquals(listOf(8_500L), port.staged)
    }

    @Test fun mediaValidationFailureRollsBackTheNewestPositionAndPausedIntent() = runBlocking {
        val switch = PlaybackSourceSwitch(this, onChange = {})
        val port = Port(SourceSwitchCursor("old", 3_000, playing = true, ready = true))
        port.onLoad = { switch.prepared("trial", complete = true) }
        val ready = CompletableDeferred<Unit>()
        val done = CompletableDeferred<String?>()
        switch.start("old", port, find = { ready.await(); audio }, validate = {}, unchanged = { false },
            attempted = { false }, retry = false, success = { error("unverified audio committed") }, done = { done.complete(it) })
        port.current = port.current.copy(position = 8_001L, playing = false)
        ready.complete(Unit)
        assertTrue(done.await()?.contains("已恢复") == true)
        assertEquals(listOf(8_001L), port.staged)
        assertEquals(SourceSwitchCursor("old", 8_001L, playing = false, ready = true), port.restored)
    }

    @Test fun pauseAfterStagingWinsOnBothCommitAndRollback() = runBlocking {
        for (verified in listOf(true, false)) {
            val switch = PlaybackSourceSwitch(this, onChange = {})
            val port = Port(SourceSwitchCursor("old", 1000, playing = true, ready = true))
            val done = CompletableDeferred<String?>()
            port.onLoad = {
                assertEquals(setOf("old", "trial"), switch.retainedResources())
                assertTrue(switch.requestPlayback(false))
                switch.prepared("trial", complete = verified)
            }
            switch.start("old", port, find = { audio }, validate = {}, unchanged = { false },
                attempted = { true }, retry = false, success = { null }, done = { done.complete(it) })
            done.await()
            assertEquals(if (verified) "trial" else "old", port.current.resource)
            assertFalse(port.current.playing)
            assertFalse(switch.requestPlayback(true))
            assertTrue(switch.retainedResources().isEmpty())
        }
    }

    @Test fun aSeekDuringVerificationSurvivesRollback() = runBlocking {
        val switch = PlaybackSourceSwitch(this, onChange = {})
        val port = Port(SourceSwitchCursor("old", 1000, playing = true, ready = true))
        val done = CompletableDeferred<Unit>()
        port.onLoad = {
            switch.seek("trial", 21700)
            switch.seek("stale", 0)
            switch.prepared("trial", complete = false)
        }
        switch.start("old", port, find = { audio }, validate = {}, unchanged = { false },
            attempted = { false }, retry = false, success = { null }, done = { done.complete(Unit) })
        done.await()
        assertEquals(SourceSwitchCursor("old", 21700, playing = true, ready = true), port.restored)
        assertTrue(switch.retainedResources().isEmpty())
    }

    @Test fun lateFailureDoesNotRollbackOverTheNewlyChosenSong() = runBlocking {
        val switch = PlaybackSourceSwitch(this, onChange = {})
        val port = Port(SourceSwitchCursor("old", 50_000, playing = false, ready = false))
        val staged = CompletableDeferred<Unit>()
        port.onLoad = { staged.complete(Unit) }
        val done = CompletableDeferred<String?>()
        switch.start("old", port, find = { audio }, validate = {}, unchanged = { false },
            attempted = { true }, retry = false, success = { error("unexpected commit") }, done = { done.complete(it) })
        staged.await()
        port.current = SourceSwitchCursor("other", 0, playing = true, ready = true)
        switch.currentChanged("other")
        withTimeout(1_000) { done.await() }
        assertNull(port.restored)
        assertEquals("other", port.current.resource)
        assertFalse(switch.active)
    }

    @Test fun resolutionTimeoutDoesNotTouchThePlayerOrLeaveTheSwitchLocked() = runBlocking {
        val switch = PlaybackSourceSwitch(this, onChange = {}, deadlineMs = 50)
        val port = Port(SourceSwitchCursor("old", 55, playing = false, ready = false))
        val done = CompletableDeferred<String?>()
        switch.start("old", port, find = { delay(1_000); audio }, validate = {}, unchanged = { false },
            attempted = { true }, retry = false, success = { error("timeout started playback") }, done = { done.complete(it) })
        assertTrue(done.await()?.contains("超时") == true)
        assertTrue(port.staged.isEmpty())
        assertFalse(switch.active)
    }

    @Test fun aFailedRestorationReleasesTheTransactionForSubsequentSwitches() = runBlocking {
        val switch = PlaybackSourceSwitch(this, onChange = {})
        val port = Port(SourceSwitchCursor("old", 55, playing = false, ready = true))
        port.onLoad = { switch.prepared("trial", complete = false) }
        port.onRestore = { error("queue changed during recovery") }
        val result = CompletableDeferred<String?>()
        switch.start("old", port, find = { audio }, validate = {}, unchanged = { false },
            attempted = { true }, retry = false, success = { error("unverified audio committed") }, done = { result.complete(it) })
        assertEquals("切换失败，原音源恢复失败", result.await())
        assertFalse(switch.active)
        assertFalse(switch.preparing)
    }

    @Test fun fatalErrorsAreNotConvertedIntoOrdinarySwitchFailures() {
        val failures = mutableListOf<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + CoroutineExceptionHandler { _, error ->
            failures += error
        })
        try {
            val switch = PlaybackSourceSwitch(scope, onChange = {})
            val port = Port(SourceSwitchCursor("old", 0, playing = false, ready = true))
            var completed = false
            switch.start("old", port, find = { throw AssertionError("fatal source probe") }, validate = {},
                unchanged = { false }, attempted = { true }, retry = false, success = { null }, done = { completed = true })

            assertEquals("fatal source probe", failures.single().message)
            assertTrue(completed)
            assertFalse(switch.active)
        } finally {
            scope.cancel()
        }
    }

    @Test fun pauseDuringVerificationWinsOnSuccessAndRollback() = runBlocking {
        for (verified in listOf(true, false)) {
            val switch = PlaybackSourceSwitch(this, onChange = {})
            val port = Port(SourceSwitchCursor("old", 32_000, playing = true, ready = true))
            val done = CompletableDeferred<Unit>()
            switch.start("old", port, find = { audio }, validate = {}, unchanged = { false },
                attempted = { true }, retry = false, success = { null }, done = { done.complete(Unit) })
            assertEquals(true, switch.intent("trial"))
            assertFalse(switch.request("old", false))
            assertTrue(switch.request("trial", false))
            assertTrue(switch.prepared("trial", verified))
            done.await()
            assertFalse(port.current.playing)
            assertEquals(if (verified) "trial" else "old", port.current.resource)
            assertNull(switch.intent("trial"))
        }
    }

    @Test fun revokedSwitchCannotRestoreOldStreamOrOverwriteNewerItem() = runBlocking {
        val switch = PlaybackSourceSwitch(this, onChange = {})
        val port = Port(SourceSwitchCursor("old", 32_000, playing = true, ready = true))
        val done = CompletableDeferred<Unit>()
        switch.start("old", port, find = { audio }, validate = {}, unchanged = { false },
            attempted = { true }, retry = false, success = { null }, done = { done.complete(Unit) })
        switch.invalidateAccount(MusicProvider.Kugou, false)
        assertTrue(switch.active)
        switch.invalidateAccount(MusicProvider.QQ, true)
        done.await()
        assertNull(port.restored)
        assertFalse(switch.active)
    }

    private class Port(var current: SourceSwitchCursor) : SourceSwitchTransport {
        val staged = mutableListOf<Long>()
        var restored: SourceSwitchCursor? = null
        var attached: ResolvedPlayback? = null
        var onLoad: () -> Unit = {}
        var onRestore: () -> Unit = {}

        override fun current() = current
        override fun attachment(audio: ResolvedPlayback): SourceAttachment {
            attached = audio
            return SourceAttachment("trial") { position ->
                staged += position
                current = SourceSwitchCursor("trial", position, playing = false, ready = true)
                onLoad()
            }
        }
        override fun restore(cursor: SourceSwitchCursor) { onRestore(); current = cursor; restored = cursor }
        override fun finish(playing: Boolean) { current = current.copy(playing = playing) }
    }
}
