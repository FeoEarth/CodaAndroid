// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.media3.common.Player
import java.net.URI
import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Test

class PlaybackAccountsTest {
    @Test fun transportUsesMotionForPositionAndIntentForControls() {
        for (state in listOf(Player.STATE_IDLE, Player.STATE_BUFFERING, Player.STATE_READY, Player.STATE_ENDED)) {
            val paused = PlaybackTransport.from(true, state, false, false, false)
            assertFalse(paused.requested)
            assertFalse(paused.loading)
            val failed = PlaybackTransport.from(true, state, true, false, true)
            assertEquals(PlaybackTransport.Failed, failed)
            assertFalse(failed.requested)
            assertFalse(failed.loading)
        }
        assertEquals(PlaybackTransport.Playing, PlaybackTransport.from(true, Player.STATE_READY, true, true, false))
        assertEquals(PlaybackTransport.Suppressed, PlaybackTransport.from(true, Player.STATE_READY, true, false, false))
        assertEquals(PlaybackTransport.Ended, PlaybackTransport.from(true, Player.STATE_ENDED, true, false, false))
        val waiting = PlaybackTransport.from(true, Player.STATE_BUFFERING, true, false, false)
        assertTrue(waiting.loading)
        assertTrue(waiting.requested)
        assertEquals(PlaybackTransport.Empty, PlaybackTransport.from(false, Player.STATE_IDLE, false, false, false))
        assertEquals(PlaybackTransport.Initializing, PlaybackTransport.from(false, Player.STATE_IDLE, true, false, false))
        assertEquals(PlaybackTransport.Empty, PlaybackTransport.from(false, Player.STATE_ENDED, true, false, false))
    }

    @Test fun cancellingProbeCanSynchronouslyUnregisterAndStartAnotherProbe() {
        val registry = PlaybackSourceProbeRegistry()
        val replacement = Job()
        val jobs = List(4) { i ->
            val key = "old|$i"
            Job().also { job ->
                registry.replace(key, job)
                job.invokeOnCompletion {
                    registry.removeIfSame(key, job)
                    if (i == 0) registry.replace("new|1", replacement)
                }
            }
        }
        registry.cancelAll()
        assertTrue(jobs.all { it.isCancelled })
        assertTrue(replacement.isActive)
        registry.cancelAll()
        assertTrue(replacement.isCancelled)
    }

    @Test fun platformLoginCannotRevokeIndependentOrAlternateAuthority() {
        val original = Track("qq:abc", "Song", "Artist")
        val other = original.copy(id = "12345")
        val selected = ResolvedPlayback(PlaybackOrigin(other), OfficialAudio(URI("https://example.org/recording"), null))
        fun provider(stream: ResolvedPlayback?, scope: String? = null, track: Track = original) =
            playbackAuthority(track, stream, if (scope == null) PlaybackIntent.Normal else PlaybackIntent.Download,
                scope, PlaybackAttempt.Official, PlaybackSourceMode.Automatic)
        assertEquals(MusicProvider.Netease, provider(selected))
        assertEquals(MusicProvider.QQ, provider(null))
        assertNull(provider(selected.copy(origin = selected.origin.copy(scriptId = "authorized"))))
        assertNull(provider(null, OfflineScope.CUSTOM_SOURCE))
        assertNull(provider(null, track = original.copy(localUri = "content://local/song")))
        assertEquals(MusicProvider.Kugou, provider(null, "kugou-12"))
    }

    @Test fun renewalExceptionCannotCrossLogoutOrDisableBoundary() {
        val old = PlaybackAccount("123", "first", epoch = 1)
        val latest = old.copy(credentialFingerprint = "renewed")
        assertFalse(old.acceptsResolution(MusicProvider.QQ, latest))
        for (provider in MusicProvider.legacyIds) {
            assertFalse(old.acceptsResolution(provider, old.copy(epoch = 3)))
            assertFalse(old.acceptsResolution(provider, latest.copy(epoch = 3)))
            assertFalse(old.acceptsResolution(provider, old.copy(id = "456")))
        }
        assertEquals(old.cacheFingerprint(), old.copy(epoch = 3).cacheFingerprint())
    }

}
