package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackFailureRecoveryTest {
    private fun failure(vararg kinds: Pair<String, PlaybackFailureKind>) =
        PlaybackResolutionFailure(kinds.associate { it.first to "x" }, kinds.toMap())

    @Test fun timeoutResolutionFailureRetriesInsteadOfPreview() {
        val reason = failure("网易云" to PlaybackFailureKind.Unavailable, "QQ" to PlaybackFailureKind.Timeout)
        assertEquals(PlaybackAttempt.Refresh, nextRecoveryAttempt(PlaybackAttempt.Official, StreamRecovery(), reason,
            PlaybackSourceMode.Automatic, canPreview = true))
    }

    @Test fun transientRetriesAreBoundedAndNeverDegradeToPreview() {
        val reason = failure("QQ" to PlaybackFailureKind.Timeout)
        assertNull(nextRecoveryAttempt(PlaybackAttempt.Refresh,
            StreamRecovery(transientRetries = PLAYBACK_TRANSIENT_RETRY_LIMIT), reason,
            PlaybackSourceMode.Automatic, canPreview = true))
    }

    @Test fun definitiveFailureFallsBackToPreview() {
        val reason = failure("网易云" to PlaybackFailureKind.Unavailable)
        assertEquals(PlaybackAttempt.Preview, nextRecoveryAttempt(PlaybackAttempt.Official, StreamRecovery(), reason,
            PlaybackSourceMode.Automatic, canPreview = true))
    }

    @Test fun customOnlyModeNeverUsesOfficialPreview() {
        val reason = failure("源" to PlaybackFailureKind.Unavailable)
        assertNull(nextRecoveryAttempt(PlaybackAttempt.Official, StreamRecovery(), reason,
            PlaybackSourceMode.ThirdParty, canPreview = true))
    }

    @Test fun authorizationAndIntegrityNeverFallBackToPreview() {
        for (kind in listOf(PlaybackFailureKind.Authorization, PlaybackFailureKind.Integrity)) {
            assertNull(nextRecoveryAttempt(PlaybackAttempt.Official, StreamRecovery(retriedUnresolved = true), failure("源" to kind),
                PlaybackSourceMode.Automatic, canPreview = true))
        }
    }

    @Test fun cancelledResolutionIsTerminal() {
        assertNull(nextRecoveryAttempt(PlaybackAttempt.Official, StreamRecovery(), LxQueryCancelled(),
            PlaybackSourceMode.Automatic, canPreview = true))
    }

    @Test fun retryDelayHonoursServerCooldown() {
        LxServiceCooldown.clear()
        try {
            LxServiceCooldown.clockMs = { 1_000L }
            LxServiceCooldown.wallClockMs = { 1_000L }
            val address = java.net.URI("https://service.example/audio")
            val failure = LxServiceLimit("https://service.example:443", 429, "limited")
            LxServiceCooldown.note(address, 429, "9")
            assertEquals(9_000L, playbackRetryDelayMs(0, PlaybackFailureKind.RateLimited, failure))
        } finally {
            LxServiceCooldown.clear()
        }
    }

    @Test fun wrappedRateLimitKeepsOriginAndCooldown() {
        LxServiceCooldown.clear()
        try {
            LxServiceCooldown.clockMs = { 1_000L }
            LxServiceCooldown.wallClockMs = { 1_000L }
            val address = java.net.URI("https://service.example/audio")
            val cause = LxServiceLimit("https://service.example:443", 429, "limited")
            val reason = PlaybackResolutionFailure(mapOf("网易云" to "limited"),
                mapOf("网易云" to PlaybackFailureKind.RateLimited), mapOf("网易云" to cause))
            LxServiceCooldown.note(address, 429, "9")
            assertEquals(cause, reason.causes["网易云"])
            assertEquals(PlaybackFailureKind.RateLimited, classifyPlaybackFailure(reason))
            assertEquals(9_000L, playbackRetryDelayMs(0, reason.kind, reason))
            assertEquals(PlaybackFailureKind.RateLimited,
                classifyPlaybackFailure(java.io.IOException(LxServiceCoolingDown(cause.origin, 429, "cooling"))))
        } finally {
            LxServiceCooldown.clear()
        }
    }

    @Test fun exhaustedRetryCanUseConfirmedOwningPlatformPreview() {
        val reason = failure("网易云" to PlaybackFailureKind.Unavailable, "QQ" to PlaybackFailureKind.Timeout)
        assertEquals(PlaybackAttempt.Preview, nextRecoveryAttempt(PlaybackAttempt.Refresh,
            StreamRecovery(transientRetries = PLAYBACK_TRANSIENT_RETRY_LIMIT), reason,
            PlaybackSourceMode.Automatic, canPreview = true, owningPlatformLabel = "网易云"))
        assertNull(nextRecoveryAttempt(PlaybackAttempt.Refresh,
            StreamRecovery(transientRetries = PLAYBACK_TRANSIENT_RETRY_LIMIT), reason,
            PlaybackSourceMode.Automatic, canPreview = true, owningPlatformLabel = "QQ"))
    }

    @Test fun classifiesWrappedCauses() {
        assertEquals(PlaybackFailureKind.Timeout, classifyPlaybackFailure(java.io.IOException(LxRequestTimeout())))
        assertEquals(PlaybackFailureKind.RateLimited, classifyPlaybackFailure(LxServiceLimit("o", 429, "limit")))
        assertEquals(PlaybackFailureKind.Unavailable, classifyPlaybackFailure(TrackUnavailable()))
        assertEquals(PlaybackFailureKind.Network, classifyPlaybackFailure(java.net.UnknownHostException()))
    }
}
