package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.URI

class PlaybackQualityTest {
    private val track = Track("17", "歌曲", "歌手")
    private val resource = URI("https://example.org/song")

    @Test
    fun previousBadgeSurvivesResolutionWithoutCarryingItsSourceOrOptions() {
        val external = PlaybackOrigin(track.copy(id = "qq:sample"), PlaybackAttempt.Plugin)
        val served = DetectedQuality(AudioQuality.Lossless, 865_000, true)
        val old = PlaybackQualityState("first", track.id).resolved(external, served)
        val waiting = old.loading("second", "22")
        assertEquals(served, waiting.badge)
        assertNull(waiting.served)
        assertNull(waiting.origin)
        assertEquals("22", waiting.trackId)
        val unknown = waiting.resolved(PlaybackOrigin(track.copy(id = "22")), null)
        assertNull(unknown.badge)
        assertEquals(PlaybackQualityState(), old.loading(null, null))
    }

    @Test
    fun actualCodecAndBitrateTakePriorityOverTheRequestedTier() {
        val flac = OfficialAudio(resource, AudioQuality.HiRes, verification = AudioVerification.Verified)
        val lossy = decodedQuality(flac, "audio/mpeg", 44_100, 0, 128_000, 200_000)
        assertEquals(DetectedQuality(AudioQuality.Standard, 128_000, mime = "audio/mpeg", sampleRate = 44_100,
            bitrateSource = AudioBitrateSource.PlaybackFormat), lossy)
        assertEquals(AudioQuality.HiRes, decodedQuality(null, "audio/flac", 48_000, 24, 0, 180_000)?.quality)
        assertEquals(AudioQuality.Lossless, decodedQuality(null, "audio/flac", 44_100, 16, 0, 180_000)?.quality)
        assertNull(decodedQuality(null, "audio/aac", 44_100, 0, 0, 180_000))
    }

    @Test
    fun externalOptionsRetainTheServedEstimateAndMergeDuplicateHighQualityTiers() {
        val served = DetectedQuality(AudioQuality.HiRes, 937_700, estimated = true)
        val rows = PlayerQuality.menuOptions(
            listOf(DetectedQuality(AudioQuality.Higher), DetectedQuality(AudioQuality.Extra, 320_000),
                DetectedQuality(AudioQuality.HiRes)), served,
        )
        assertEquals(listOf(AudioQuality.Extra, AudioQuality.HiRes), rows.map(DetectedQuality::quality))
        assertEquals("高解析度无损 · 约937.7 kbps", PlayerQuality.label(rows.last()))
        assertEquals("高品质 · 320 kbps", PlayerQuality.label(rows.first()))
        assertTrue(served.quality.showsPlaybackWave)
        assertFalse(AudioQuality.Extra.showsPlaybackWave)
    }

    @Test
    fun bitrateEstimateComesFromServedFileSizeAndDuration() {
        val flac = OfficialAudio(resource, null, bytes = 24_000_000, verification = AudioVerification.Verified)
        val format = decodedQuality(flac, "audio/flac", 44_100, 16, 0, 200_000)
        assertEquals(DetectedQuality(AudioQuality.Lossless, 960_000, true, mime = "audio/flac", sampleRate = 44_100,
            bitDepth = 16, bitrateSource = AudioBitrateSource.FileEstimate), format)
    }

    @Test
    fun customQualityProbesUseUniqueWireTokensAndExactSelectionIsExplicit() {
        assertEquals(
            listOf(AudioQuality.HiRes, AudioQuality.Lossless, AudioQuality.Extra, AudioQuality.Standard),
            customQualityProbeTiers(AudioQualityPolicy.basic),
        )
        assertFalse(PlaybackPreference(AudioQuality.Extra, false).exact)
        assertTrue(PlaybackPreference(AudioQuality.Extra, false, exact = true).exact)
    }

    @Test
    fun verifiedHiResSatisfiesALosslessRequestAndIsTheDisplayedCustomTier() {
        val audio = OfficialAudio(
            resource, AudioQuality.HiRes, bytes = 24_000_000, bitrate = 1_110_000,
            estimatedBitrate = true, specification = AudioSpecification("audio/flac", 96_000, 24, 2),
            durationMs = 172_983, bitrateSource = AudioBitrateSource.FileEstimate, verification = AudioVerification.Verified
        )
        assertTrue(AudioQuality.Lossless.fulfilledBy(audio.quality))
        val candidates = AudioCandidates(listOf(AudioQuality.Lossless), RejectedAudio(), supportsDecoder = { true })
        candidates.offer(audio)
        assertEquals(audio, candidates.result())
        assertTrue(candidates.canStop(AudioQuality.Lossless))

        val stream = ResolvedPlayback(
            PlaybackOrigin(track, attempt = PlaybackAttempt.Custom, scriptId = "fixture-source"), audio,
        )
        val option = playbackSourceOption(stream, "測試音源")
        assertEquals(PlaybackSelection.Script("fixture-source", MusicProvider.Netease, AudioQuality.HiRes,
            resourceIdentity = option.facts?.resourceIdentity), option.selection)
        assertEquals(AudioQuality.HiRes, option.facts?.quality?.quality)
        assertEquals(AudioBitrateSource.FileEstimate, option.facts?.quality?.bitrateSource)
        assertEquals(172_983L, option.facts?.durationMs)
    }

    @Test
    fun timeoutOnALaterCustomQualityKeepsEarlierVerifiedRows() {
        val audio = OfficialAudio(
            resource, AudioQuality.HiRes, bitrate = 1_110_000, estimatedBitrate = true,
            specification = AudioSpecification("audio/flac", 96_000, 24, 2),
            bitrateSource = AudioBitrateSource.FileEstimate, verification = AudioVerification.Verified
        )
        val rows = PlaybackStreams.probeOptions(
            listOf(AudioQuality.HiRes, AudioQuality.Lossless, AudioQuality.Extra), resolve = { tier ->
            when (tier) {
                AudioQuality.HiRes -> audio
                AudioQuality.Lossless -> throw LxRequestTimeout("second tier stalled")
                else -> null
            }
        }, supportsDecoder = { true })
        assertEquals(listOf(AudioQuality.HiRes), rows.map(DetectedQuality::quality))
        assertEquals(AudioBitrateSource.FileEstimate, rows.single().bitrateSource)
    }

    @Test
    fun serviceLimitOrOutageOnALaterCandidateKeepsEarlierVerifiedRows() {
        val audio = OfficialAudio(
            resource, AudioQuality.HiRes, bitrate = 1_110_000, estimatedBitrate = true,
            specification = AudioSpecification("audio/flac", 96_000, 24, 2),
            bitrateSource = AudioBitrateSource.FileEstimate, verification = AudioVerification.Verified
        )
        val failures = listOf<Exception>(
            LxServiceLimit("fixture", 429, "限流"),
            LxServiceUnavailable("fixture", 503, "服务暂不可用"),
        )

        for (failure in failures) {
            val rows = PlaybackStreams.probeOptions(
                listOf(AudioQuality.HiRes, AudioQuality.Lossless), resolve = { tier ->
                    if (tier == AudioQuality.HiRes) audio else throw failure
                }, supportsDecoder = { true },
            )
            assertEquals(listOf(AudioQuality.HiRes), rows.map(DetectedQuality::quality))
            assertEquals(AudioBitrateSource.FileEstimate, rows.single().bitrateSource)
        }
    }

    @Test
    fun authorizationRevocationAndGlobalQueryCancellationStillPropagateAfterSuccess() {
        val audio = OfficialAudio(
            resource, AudioQuality.HiRes, specification = AudioSpecification("audio/flac", 96_000, 24, 2), verification = AudioVerification.Verified
        )
        val fatalErrors = listOf<Exception>(
            CustomSourceAccessDenied("fixture"),
            LxQueryCancelled("query cancelled"),
            java.util.concurrent.CancellationException("global cancellation"),
        )

        for (fatal in fatalErrors) {
            val error = runCatching {
                PlaybackStreams.probeOptions(
                    listOf(AudioQuality.HiRes, AudioQuality.Lossless), resolve = { tier ->
                        if (tier == AudioQuality.HiRes) audio else throw fatal
                    }, supportsDecoder = { true },
                )
            }.exceptionOrNull()
            assertEquals(fatal.javaClass, error?.javaClass)
        }
    }

    @Test
    fun candidateAuthorizationFailuresContinueOnlyWhileTheSourceRevisionIsUnchanged() {
        val attempted = mutableListOf<String>()
        val found = collectCustomAudioCandidates(
            tokens = listOf("approval-required", "access-denied", "usable"),
            sourceRevision = "source-revision-1",
            currentSourceRevision = { "source-revision-1" },
        ) { token ->
            attempted += token
            when (token) {
                "approval-required" -> throw CustomSourceApprovalRequired("https://media.example")
                "access-denied" -> throw CustomSourceAccessDenied("https://media.example")
                else -> "verified-resource"
            }
        }
        assertEquals(listOf("approval-required", "access-denied", "usable"), attempted)
        assertEquals(listOf("verified-resource"), found)

        val afterRevocation = mutableListOf<String>()
        var currentRevision = "source-revision-1"
        val revoked = assertThrows(IOException::class.java) {
            collectCustomAudioCandidates(
                tokens = listOf("revoked", "must-not-run"),
                sourceRevision = "source-revision-1",
                currentSourceRevision = { currentRevision },
            ) { token ->
                afterRevocation += token
                currentRevision = "source-revision-2"
                throw CustomSourceAccessDenied("https://media.example")
            }
        }
        assertTrue(revoked.message.orEmpty().contains("授权已变更"))
        assertEquals(listOf("revoked"), afterRevocation)
    }

    @Test
    fun automaticCustomPlaybackUsesMeasuredQualityButAnUnpinnedExactTokenStaysStrict() {
        val automatic = PlaybackOrigin(track, attempt = PlaybackAttempt.Custom,
            requestedQuality = AudioQuality.Standard)
        val exactToken = automatic.copy(requestedToken = "standard")

        assertTrue(customActualQualityMismatchAllowed(automatic))
        assertFalse(customActualQualityMismatchAllowed(exactToken))
        assertTrue(customActualQualityMismatchAllowed(exactToken.copy(resourceIdentity = "verified-row")))
        assertTrue(customActualQualityMismatchAllowed(exactToken.copy(resourceDiscovery = true)))
    }

    @Test
    fun spatialPreferenceIsIndependentOfLegacyPlatformName() {
        val regular = AudioQualityPolicy.order(MusicProvider.Netease, AudioQuality.Standard, alwaysHighest = false)
        val spatial = AudioQualityPolicy.order(MusicProvider.Netease, AudioQuality.Standard,
            alwaysHighest = false, preferSpatialAudio = true)

        assertEquals(AudioQuality.Standard, regular.first())
        assertEquals(AudioQuality.Spatial, spatial.first())
        assertTrue(AudioQuality.Standard in spatial)
        assertTrue(AudioQuality.Spatial in AudioQualityPolicy.order(
            MusicProvider.QQ, AudioQuality.Standard, alwaysHighest = true, preferSpatialAudio = true,
        ))
        assertEquals(PlaybackSourceMode.ThirdParty, PlaybackSourceMode.parse("third-party"))
        assertEquals(PlaybackSourceMode.Official, PlaybackSourceMode.parse("official"))
        assertEquals(PlaybackSourceMode.Automatic, PlaybackSourceMode.parse("unknown"))
    }
}
