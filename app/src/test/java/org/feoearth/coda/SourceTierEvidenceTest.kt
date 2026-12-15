// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.*
import org.junit.Test

class SourceTierEvidenceTest {
    private val song = Track("qq:picker-test", "Track", "Artist", duration = 180_000)
    private val provider = MusicProvider.QQ
    private val reported = PlaybackResourceFacts(
        provider, null, DetectedQuality(AudioQuality.HiRes), "audio/flac", 20_000_000, null,
        durationMs = song.duration, durationEvidence = AudioHeader.DurationEvidence.Actual,
        declaredQuality = AudioQuality.HiRes, requestedQuality = AudioQuality.HiRes,
        resourceIdentity = "origin",
    )
    private val official = PlaybackSourceOption("Platform",
        PlaybackSelection.Platform(provider, AudioQuality.HiRes, "origin"), reported)

    @Test fun onlyCompleteVerifiedResourcesParticipateAndPlaybackCanDisproveTheLabel() {
        val verified = reported.copy(verifiedQuality = AudioQuality.HiRes)
        val candidate = official.copy(facts = verified)
        assertNull(bestPlaybackSource(listOf(official), song))
        assertNull(bestPlaybackSource(listOf(candidate.copy(state = PlaybackSourceState.Unqueried)), song))
        assertNull(bestPlaybackSource(listOf(candidate.copy(facts = verified.copy(preview = true))), song))
        assertNull(bestPlaybackSource(listOf(candidate.copy(facts = verified.copy(durationMs = 30_000))), song))
        assertNull(bestPlaybackSource(listOf(candidate.copy(facts = verified.copy(
            durationEvidence = AudioHeader.DurationEvidence.Unknown))), song))
        val file = official.copy(selection = PlaybackSelection.Platform(provider, AudioQuality.Lossless, "file", "local"),
            facts = verified.copy(resourceIdentity = "file", verifiedQuality = AudioQuality.Lossless, local = true))
        assertSame(candidate, bestPlaybackSource(listOf(candidate, file), song))
        val decoded = verified.copy(quality = DetectedQuality(AudioQuality.Standard, 128_000),
            verifiedQuality = AudioQuality.Standard)
        assertSame(file, bestPlaybackSource(listOf(candidate, file), song, playing = decoded))
        assertSame(file, bestPlaybackSource(listOf(candidate, file), song, playing =
            decoded.copy(verifiedQuality = AudioQuality.Lossless)))
    }

    @Test fun playbackFactsAreBoundToOneTokenAndDoNotSupplyASecondDownloadGrant() {
        val declaration = PlaybackSourceOption("LX",
            PlaybackSelection.Script("script", provider, AudioQuality.HiRes, "x"),
            state = PlaybackSourceState.Unqueried, requestedQuality = AudioQuality.HiRes)
        val other = declaration.copy(selection = PlaybackSelection.Script("script", provider, AudioQuality.HiRes, "y"))
        val initial = PlaybackSourceQueryTree.seed(PlaybackSourceGeneration(song.id, 1),
            listOf(declaration, other), listOf(provider))
        val current = reported.copy(scriptId = "script", sourceId = "script", requestedToken = "x",
            verifiedQuality = AudioQuality.Lossless)
        val display = initial.showPlaying(current)
        assertEquals(1, display.options().count { it.matchesCurrentPlayback(current) })
        assertEquals(AudioQuality.Lossless, bestPlaybackSource(display.options(), song)?.facts?.verifiedQuality)
        assertTrue(initial.options().all { it.state == PlaybackSourceState.Unqueried && it.downloadOption() == null })
    }

    @Test fun matchingSpecialTiersRespectTheSpatialPreference() {
        fun tier(quality: AudioQuality) = official.copy(facts = reported.copy(verifiedQuality = quality))
        val master = tier(AudioQuality.Master)
        val spatial = tier(AudioQuality.Spatial)
        val effect = tier(AudioQuality.Effect)
        val options = listOf(effect, spatial, master)
        assertSame(master, bestPlaybackSource(options, song))
        assertSame(spatial, bestPlaybackSource(options, song, preferSpatial = true))
    }
}
