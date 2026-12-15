package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class CustomSourceIdentityTest {
    @Test
    fun pinnedPlatformNeverFallsBackToAnotherDeclaredAdapter() {
        val declared = setOf("wy", "tx", "kg")
        assertEquals(listOf("tx"), CustomSourceScript.platforms(MusicProvider.Netease, declared, MusicProvider.QQ))
        assertTrue(CustomSourceScript.platforms(MusicProvider.Netease, declared, MusicProvider.Bodian).isEmpty())
        assertEquals(listOf("wy", "tx", "kg"), CustomSourceScript.platforms(MusicProvider.Netease, declared))
    }

    @Test
    fun verifiedQualityCarriesTheMatchedPlatformAndTrackIdentity() {
        val audio = OfficialAudio(
            URI("https://audio.example/stream"), AudioQuality.HiRes, verification = AudioVerification.Verified,
            specification = AudioSpecification("audio/flac", 96_000, 24, 2),
            durationMs = 172_983, durationEvidence = AudioHeader.DurationEvidence.Actual,
            sourceId = "source-id", sourcePlatform = "tx", matchedTrackId = "qq:matched-42",
            sourceRevision = "revision-hash",
            requestedToken = "flac", requestedQuality = AudioQuality.Lossless,
        )
        val stream = ResolvedPlayback(
            PlaybackOrigin(Track("17", "歌曲", "歌手"), PlaybackAttempt.Custom, scriptId = "source-id"), audio,
        )
        val option = playbackSourceOption(stream, "來源")
        assertEquals(PlaybackSelection.Script("source-id", MusicProvider.QQ, AudioQuality.Lossless, "flac",
            resourceIdentity = option.facts?.resourceIdentity), option.selection)
        assertEquals("source-id", option.facts?.sourceId)
        assertEquals("tx", option.facts?.sourcePlatform)
        assertEquals("qq:matched-42", option.facts?.matchedTrackId)
        assertEquals("revision-hash", option.facts?.sourceRevision)
        assertEquals(AudioQuality.Lossless, option.facts?.requestedQuality)
        assertEquals(AudioQuality.HiRes, option.facts?.verifiedQuality)
    }

    @Test
    fun previewNeedsAnExplicitFlagOrAnActualDurationMismatchNotLowBitrate() {
        val fullLowBitrate = OfficialAudio(
            URI("https://audio.example/full"), AudioQuality.Standard, bitrate = 32_000,
            verification = AudioVerification.Verified, durationMs = 172_983, durationEvidence = AudioHeader.DurationEvidence.Actual,
        )
        val shortHighBitrate = fullLowBitrate.copy(bitrate = 320_000, durationMs = 30_000)
        val unknownLength = fullLowBitrate.copy(durationMs = null, durationEvidence = AudioHeader.DurationEvidence.Unknown)
        assertFalse(CustomSourceScript.isPreview(fullLowBitrate, 172_983))
        assertTrue(CustomSourceScript.isPreview(shortHighBitrate, 172_983))
        assertFalse(CustomSourceScript.isPreview(unknownLength, 172_983))
        assertTrue(CustomSourceScript.isPreview(fullLowBitrate.copy(preview = true), 172_983))
    }
}
