package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class PlaybackServiceSpatialAdaptationTest {
    @Test
    fun exactCustomResourcePinsAreNeverAutoAdaptedButUnpinnedAutomaticSpatialCanBe() {
        val track = Track("123", "Title", "Artist", duration = 180_000L)
        val preference = PlaybackPreference(
            quality = AudioQuality.Spatial,
            highest = false,
            sourceMode = PlaybackSourceMode.Automatic,
            preferSpatialAudio = true,
        )
        val audio = OfficialAudio(
            url = URI("https://media.example.com/audio"),
            quality = AudioQuality.Spatial,
            specification = AudioSpecification("audio/flac", sampleRate = 48_000, channels = 6), verification = AudioVerification.Verified
        )
        val exactCustom = ResolvedPlayback(
            origin = PlaybackOrigin(
                track = track,
                attempt = PlaybackAttempt.Custom,
                scriptId = "source-pinned",
                customProvider = MusicProvider.QQ,
                requestedToken = "flac24bit",
                resourceIdentity = "resource-pinned",
            ),
            audio = audio,
            preference = preference,
        )
        val unpinnedAutomatic = exactCustom.copy(
            origin = exactCustom.origin.copy(requestedToken = null, resourceIdentity = null, resourceDiscovery = false),
        )

        assertFalse(canAutomaticallyAdaptSpatialResource(exactCustom, preference))
        assertTrue(canAutomaticallyAdaptSpatialResource(unpinnedAutomatic, preference))
        assertEquals(
            listOf(OfflineScope.CUSTOM_SOURCE),
            offlinePlaybackLookup(
                intent = PlaybackIntent.Normal,
                requestedScope = null,
                sourceMode = preference.sourceMode,
                officialScope = null,
                attempt = PlaybackAttempt.Custom,
                supplied = false,
                recovery = null,
                origin = unpinnedAutomatic.origin,
                privateCloud = false,
            ).scopes,
        )
    }

    @Test
    fun routeChangesDuringBufferingOrSourceSwitchRetryOnlyWithTheLatestReadyGeneration() {
        val pending = PendingSpatialAdaptation()
        pending.defer(4L)
        assertFalse(pending.takeIfReady(currentGeneration = 4L, playerReady = false, switching = false))

        pending.defer(7L)
        assertFalse(pending.takeIfReady(currentGeneration = 7L, playerReady = true, switching = true))
        assertFalse(pending.takeIfReady(currentGeneration = 6L, playerReady = true, switching = false))
        assertTrue(pending.takeIfReady(currentGeneration = 7L, playerReady = true, switching = false))
        assertFalse(pending.takeIfReady(currentGeneration = 7L, playerReady = true, switching = false))
    }
}
