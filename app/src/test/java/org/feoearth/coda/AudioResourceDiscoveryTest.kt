// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class AudioResourceDiscoveryTest {
    @Test fun sameTierResourcesWithDifferentMediaSpecificationsRemainSelectable() {
        val lossless44 = OfficialAudio(
            URI("https://audio.example/44k.flac"), AudioQuality.Lossless, verification = AudioVerification.Verified,
            specification = AudioSpecification("audio/flac", 44_100, 16, 2),
        )
        val lossless96 = OfficialAudio(
            URI("https://audio.example/96k.flac"), AudioQuality.Lossless, verification = AudioVerification.Verified,
            specification = AudioSpecification("audio/flac", 96_000, 24, 2),
        )
        val detected = listOf(lossless44, lossless96).qualityOptions { true }
        assertEquals(2, detected.size)
        assertEquals(listOf(96_000, 44_100), detected.map(DetectedQuality::sampleRate))
        assertEquals(listOf(24, 16), detected.map(DetectedQuality::bitDepth))
        assertTrue(detected.map(DetectedQuality::resourceIdentity).distinct().size == 2)
    }

    @Test fun repeatedResourceMergesOnlyItsDeclaredRequestMappings() {
        val uri = URI("https://audio.example/same.flac")
        val platform = CustomAudioToken("wy", "token-a", "track-1")
        val extension = CustomAudioToken("wy", "token-b", "track-1")
        val first = OfficialAudio(uri, AudioQuality.HiRes, specification = AudioSpecification("audio/flac", 96_000, 24, 2),
            sourcePlatform = "wy", matchedTrackId = "track-1", requestedToken = "token-a", requestMappings = listOf(platform), verification = AudioVerification.Verified)
        val second = first.copy(requestedToken = "token-b", requestMappings = listOf(extension))
        val detected = listOf(first, second).qualityOptions { true }
        assertEquals(1, detected.size)
        assertEquals(listOf("token-a", "token-b"), detected.single().requestMappings.map(CustomAudioToken::token))
        assertEquals(uri.toASCIIString(), detected.single().resourceIdentity)
    }

    @Test fun sameMediaFromDifferentPlatformsOrMatchedTracksStaysSeparateAndStable() {
        val uri = URI("https://audio.example/shared.flac")
        val specification = AudioSpecification("audio/flac", 96_000, 24, 2)
        fun candidate(platform: String, trackId: String, token: String) = OfficialAudio(
            uri, AudioQuality.HiRes, fileId = "shared-file", verification = AudioVerification.Verified,
            specification = specification, sourcePlatform = platform, matchedTrackId = trackId,
            requestedToken = token, requestMappings = listOf(CustomAudioToken(platform, token, trackId)),
        )
        val candidates = listOf(
            candidate("wy", "track-1", "wy-a"),
            candidate("tx", "track-1", "tx-a"),
            candidate("wy", "track-2", "wy-b"),
        )

        val forward = candidates.qualityOptions { true }
        val reverse = candidates.reversed().qualityOptions { true }
        val forwardMappings = forward.map { it.requestMappings.single() }

        assertEquals(3, forward.size)
        assertEquals(3, reverse.size)
        assertEquals(setOf("shared-file"), forward.mapNotNull(DetectedQuality::resourceIdentity).toSet())
        assertEquals(
            setOf(
                CustomAudioToken("wy", "wy-a", "track-1"),
                CustomAudioToken("tx", "tx-a", "track-1"),
                CustomAudioToken("wy", "wy-b", "track-2"),
            ),
            forwardMappings.toSet(),
        )
        assertEquals(forwardMappings, reverse.map { it.requestMappings.single() })
    }

    @Test fun unknownTokensAndHighBitrateLossyMediaNeverImplyMaster() {
        assertNull(CustomSourceScript.qualityOf("master24"))
        assertEquals(AudioQuality.Extra, AudioSpecification("audio/mpeg", 48_000, bitrate = 1_000_000).tier(1_000_000))
        assertEquals(AudioQuality.HiRes, AudioSpecification("audio/flac", 96_000, 24).tier(null))
        assertTrue(AudioQuality.Master.isSpecial)
    }
}
