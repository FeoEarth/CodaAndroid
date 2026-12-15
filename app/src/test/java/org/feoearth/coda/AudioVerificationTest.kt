// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.URI

class AudioVerificationTest {
    private val track = Track("qq:track-1", "晴天", "周杰伦", album = "范特西", duration = 240_000)

    @Before fun clearTrust() = AudioClaimTrust.reset()

    // ---- verification states -------------------------------------------------

    @Test fun anUninspectedResourceIsNeverVerified() {
        val declared = OfficialAudio(URI("https://audio.example/a.flac"), AudioQuality.HiRes,
            verification = AudioVerification.Declared, declaredQuality = AudioQuality.HiRes)
        assertFalse(declared.verified)
        assertNull(declared.actualQuality)
        assertEquals(AudioQuality.HiRes, declared.claimedQuality)
        assertTrue(declared.trustedForPlayback)
    }

    @Test fun aDefaultConstructedResourceClaimsNothing() {
        val bare = OfficialAudio(URI("https://audio.example/a.flac"), AudioQuality.Lossless)
        assertEquals(AudioVerification.Unknown, bare.verification)
        assertFalse(bare.verified)
        assertFalse(bare.trustedForPlayback)
        assertNull(bare.actualQuality)
    }

    @Test fun previewResourcesAreNeverTrustedForPlayback() {
        val preview = OfficialAudio(URI("https://audio.example/p.mp3"), AudioQuality.Standard,
            verification = AudioVerification.Declared, preview = true, declaredQuality = AudioQuality.Standard)
        assertFalse(preview.trustedForPlayback)
    }

    @Test fun inspectionClassifiesAgreementAndContradiction() {
        assertEquals(AudioVerification.Declared, audioVerification(false, AudioQuality.HiRes, null))
        assertEquals(AudioVerification.Unknown, audioVerification(false, null, null))
        assertEquals(AudioVerification.Verified, audioVerification(true, AudioQuality.HiRes, AudioQuality.HiRes))
        assertEquals(AudioVerification.Verified, audioVerification(true, null, AudioQuality.Lossless))
        assertEquals(AudioVerification.Verified, audioVerification(true, AudioQuality.HiRes, null))
        assertEquals(AudioVerification.Mismatch, audioVerification(true, AudioQuality.HiRes, AudioQuality.Standard))
    }

    @Test fun aMismatchStillReportsTheRealTierAndKeepsTheClaim() {
        val audio = OfficialAudio(URI("https://audio.example/a.flac"), AudioQuality.Standard,
            verification = audioVerification(true, AudioQuality.HiRes, AudioQuality.Standard),
            declaredQuality = AudioQuality.HiRes)
        assertEquals(AudioVerification.Mismatch, audio.verification)
        // The media was inspected, so the resource itself is verified; only the claim was wrong.
        assertTrue(audio.verified)
        assertFalse(audio.claimAccurate)
        assertEquals(AudioQuality.Standard, audio.actualQuality)
        assertEquals(AudioQuality.HiRes, audio.claimedQuality)
        assertTrue(audio.trustedForPlayback)
    }

    @Test fun anInspectedResourceIsVerifiedRegardlessOfClaimAccuracy() {
        val matched = OfficialAudio(URI("https://audio.example/a.flac"), AudioQuality.HiRes,
            verification = AudioVerification.Verified, declaredQuality = AudioQuality.HiRes)
        assertTrue(matched.verified)
        assertTrue(matched.claimAccurate)
        val mismatched = matched.copy(verification = AudioVerification.Mismatch)
        assertTrue(mismatched.verified)
        assertFalse(mismatched.claimAccurate)
        // An inconclusive inspection is never a verified resource.
        assertFalse(matched.copy(verification = AudioVerification.Unknown).verified)
        assertFalse(matched.copy(verification = AudioVerification.Declared).verified)
    }

    // ---- claim trust ledger -------------------------------------------------

    /** Independent recordings that really carried the declared tier are what proves a source. */
    private fun prove(
        source: String, tier: AudioQuality, revision: String? = null, platform: String? = null,
        samples: Int = 3, now: Long = System.currentTimeMillis(),
    ) = repeat(samples) { index ->
        AudioClaimTrust.observe(source, tier, tier, revision, platform, evidence = "$source-recording-$index", now = now)
    }

    @Test fun aSingleWrongClaimDoesNotYetCostTheSourceItsFastPath() {
        AudioClaimTrust.observe("src", AudioQuality.HiRes, AudioQuality.Standard)
        assertFalse(AudioClaimTrust.requiresVerification("src", AudioQuality.HiRes))
    }

    @Test fun repeatedWrongClaimsRestoreUpFrontVerification() {
        repeat(3) { AudioClaimTrust.observe("src", AudioQuality.HiRes, AudioQuality.Standard) }
        assertTrue(AudioClaimTrust.requiresVerification("src", AudioQuality.HiRes))
    }

    @Test fun anAccurateSourceKeepsItsFastPath() {
        prove("src", AudioQuality.HiRes, samples = 6)
        assertFalse(AudioClaimTrust.requiresVerification("src", AudioQuality.HiRes))
        assertEquals(1.0, AudioClaimTrust.accuracy("src", AudioQuality.HiRes)!!, 1e-9)
    }

    @Test fun trustIsScopedPerSourceAndPerDeclaredTier() {
        repeat(3) { AudioClaimTrust.observe("bad", AudioQuality.HiRes, AudioQuality.Standard) }
        assertTrue(AudioClaimTrust.requiresVerification("bad", AudioQuality.HiRes))
        assertFalse(AudioClaimTrust.requiresVerification("bad", AudioQuality.Lossless))
        assertFalse(AudioClaimTrust.requiresVerification("good", AudioQuality.HiRes))
    }

    @Test fun uninspectedResourcesNeverMoveTheLedger() {
        repeat(5) { AudioClaimTrust.observe("src", AudioQuality.HiRes, null) }
        assertFalse(AudioClaimTrust.requiresVerification("src", AudioQuality.HiRes))
        assertNull(AudioClaimTrust.accuracy("src", AudioQuality.HiRes))
    }

    @Test fun aSourceWithoutIdentityIsNeverJudged() {
        repeat(5) { AudioClaimTrust.observe(null, AudioQuality.HiRes, AudioQuality.Standard) }
        assertFalse(AudioClaimTrust.requiresVerification(null, AudioQuality.HiRes))
    }

    @Test fun staleRecordsDecaySoACorrectedSourceRecovers() {
        val start = 1_000_000L
        repeat(3) { AudioClaimTrust.observe("src", AudioQuality.HiRes, AudioQuality.Standard, now = start) }
        assertTrue(AudioClaimTrust.requiresVerification("src", AudioQuality.HiRes, now = start))
        assertFalse(AudioClaimTrust.requiresVerification("src", AudioQuality.HiRes, now = start + 31 * 60_000L))
    }

    @Test fun onlyTheMostRecentWindowCounts() {
        val now = 5_000_000L
        repeat(3) { AudioClaimTrust.observe("src", AudioQuality.HiRes, AudioQuality.Standard, now = now) }
        assertTrue(AudioClaimTrust.requiresVerification("src", AudioQuality.HiRes, now = now))
        // A corrected source recovers once enough accurate outcomes displace the bad ones.
        prove("src", AudioQuality.HiRes, samples = 8, now = now)
        assertFalse(AudioClaimTrust.requiresVerification("src", AudioQuality.HiRes, now = now))
    }

    // ---- fast vs strict path ------------------------------------------------

    private fun policy(
        intent: PlaybackIntent = PlaybackIntent.Normal,
        preference: PlaybackPreference = PlaybackPreference(AudioQuality.Lossless, highest = false),
        origin: PlaybackOrigin = PlaybackOrigin(track),
        recovery: StreamRecovery? = null,
    ) = audioVerificationPolicy(intent, preference, origin, recovery)

    @Test fun ordinaryPlaybackTakesTheFastPath() {
        assertEquals(AudioVerificationPolicy.Fast, policy())
    }

    @Test fun downloadsStayStrict() {
        assertEquals(AudioVerificationPolicy.Strict, policy(intent = PlaybackIntent.Download))
    }

    @Test fun alwaysHighestStaysStrict() {
        assertEquals(AudioVerificationPolicy.Strict,
            policy(preference = PlaybackPreference(AudioQuality.Lossless, highest = true)))
    }

    @Test fun spatialSelectionStaysStrict() {
        assertEquals(AudioVerificationPolicy.Strict,
            policy(preference = PlaybackPreference(AudioQuality.Lossless, highest = false, preferSpatialAudio = true)))
        assertEquals(AudioVerificationPolicy.Strict,
            policy(preference = PlaybackPreference(AudioQuality.Spatial, highest = false)))
    }

    @Test fun anExactPreferenceStaysStrict() {
        assertEquals(AudioVerificationPolicy.Strict,
            policy(preference = PlaybackPreference(AudioQuality.Lossless, highest = false, exact = true)))
    }

    @Test fun aPinnedSourceTokenOrResourceStaysStrict() {
        assertEquals(AudioVerificationPolicy.Strict,
            policy(origin = PlaybackOrigin(track, requestedToken = "token-a")))
        assertEquals(AudioVerificationPolicy.Strict,
            policy(origin = PlaybackOrigin(track, resourceIdentity = "resource-1")))
        assertEquals(AudioVerificationPolicy.Strict,
            policy(origin = PlaybackOrigin(track, resourceDiscovery = true)))
    }

    @Test fun anEchoedRequestedQualityDoesNotPinAnOrdinaryRequest() {
        // Custom-source resolution always copies the preference onto the origin; that alone must
        // not turn ordinary playback into a strict lookup.
        assertEquals(AudioVerificationPolicy.Fast,
            policy(origin = PlaybackOrigin(track, requestedQuality = AudioQuality.HiRes)))
    }

    @Test fun fastResolutionNeedsAnOrdinaryTierAndAProvenClaim() {
        assertEquals(AudioVerificationPolicy.Fast, prefetchVerification(track, PlaybackPreference(AudioQuality.Standard, false)))
        assertFalse("An unknown source keeps the up-front probe",
            fastResolutionAllowed(AudioVerificationPolicy.Fast, "netease", AudioQuality.Lossless))
        assertFalse(fastResolutionAllowed(AudioVerificationPolicy.Strict, "netease", AudioQuality.Lossless))
        assertFalse(fastResolutionAllowed(AudioVerificationPolicy.Fast, "netease", null))
        assertFalse(fastResolutionAllowed(AudioVerificationPolicy.Fast, "netease", AudioQuality.Spatial))
        assertFalse(fastResolutionAllowed(AudioVerificationPolicy.Fast, "netease", AudioQuality.Master))
        prove("netease", AudioQuality.Lossless)
        assertTrue("A source that proved its claim with real media may skip the probe",
            fastResolutionAllowed(AudioVerificationPolicy.Fast, "netease", AudioQuality.Lossless))
        assertFalse("A strict caller never skips the probe",
            fastResolutionAllowed(AudioVerificationPolicy.Strict, "netease", AudioQuality.Lossless))
    }

    @Test fun aDisprovedClaimWithdrawsTheFastPath() {
        repeat(3) { AudioClaimTrust.observe("netease", AudioQuality.Lossless, AudioQuality.Standard) }
        assertFalse(fastResolutionAllowed(AudioVerificationPolicy.Fast, "netease", AudioQuality.Lossless))
        // A different tier from the same source keeps its own record, and has to prove itself too.
        assertFalse(fastResolutionAllowed(AudioVerificationPolicy.Fast, "netease", AudioQuality.Extra))
        prove("netease", AudioQuality.Extra)
        assertTrue(fastResolutionAllowed(AudioVerificationPolicy.Fast, "netease", AudioQuality.Extra))
    }

    @Test fun anIdentityOrATokenAloneNeverEarnsTheFastPath() {
        // A script identity, a matched recording, a request token and a network grant say nothing
        // about the bytes behind an address.
        assertFalse(fastResolutionAllowed(AudioVerificationPolicy.Fast, "unknown-script", AudioQuality.Lossless, "revision-1"))
        assertFalse(fastResolutionAllowed(AudioVerificationPolicy.Fast, null, AudioQuality.Lossless))
        prove("too-few", AudioQuality.Lossless, samples = 2)
        assertFalse("Fewer observations than the ledger needs are not proof",
            fastResolutionAllowed(AudioVerificationPolicy.Fast, "too-few", AudioQuality.Lossless))
    }

    @Test fun aDecayedOrReplacedRecordIsNoLongerProof() {
        val start = System.currentTimeMillis()
        prove("src", AudioQuality.Lossless, revision = "rev-1", now = start)
        assertTrue(fastResolutionAllowed(AudioVerificationPolicy.Fast, "src", AudioQuality.Lossless, "rev-1"))
        assertFalse("A new source revision has to prove itself",
            fastResolutionAllowed(AudioVerificationPolicy.Fast, "src", AudioQuality.Lossless, "rev-2"))
        assertFalse("A record that decayed is no longer proof",
            AudioClaimTrust.proven("src", AudioQuality.Lossless, "rev-1", now = start + 31 * 60_000L))
    }

    @Test fun aResourceThatWasNeverProvedCompleteNeverEarnsTrust() {
        repeat(5) { AudioClaimTrust.observe("src", AudioQuality.Lossless, AudioQuality.Lossless, complete = false) }
        assertFalse("An inspected resource that never proved to be the whole recording is no evidence",
            fastResolutionAllowed(AudioVerificationPolicy.Fast, "src", AudioQuality.Lossless))
        assertTrue(AudioClaimTrust.requiresVerification("src", AudioQuality.Lossless))
    }

    @Test fun onlyMeasuredCompleteAudioProvesTheRecording() {
        val inspected = OfficialAudio(URI("https://audio.example/a.flac"), AudioQuality.HiRes,
            verification = AudioVerification.Verified, durationMs = track.duration,
            durationEvidence = AudioHeader.DurationEvidence.Actual)
        assertTrue(inspected.provesCompleteAudio(track))
        assertFalse("An uninspected resource proves nothing",
            inspected.copy(verification = AudioVerification.Declared).provesCompleteAudio(track))
        assertFalse("A preview is never the whole recording", inspected.copy(preview = true).provesCompleteAudio(track))
        assertFalse("A duration nobody measured proves nothing",
            inspected.copy(durationEvidence = AudioHeader.DurationEvidence.Unknown).provesCompleteAudio(track))
        assertFalse("A duration that does not match the recording is not that recording",
            inspected.copy(durationMs = 30_000).provesCompleteAudio(track))
    }

    @Test fun onlyAPlayerMeasuredDurationBecomesActualEvidence() {
        val declared = OfficialAudio(URI("https://audio.example/a.flac"), AudioQuality.HiRes,
            verification = AudioVerification.Declared, declaredQuality = AudioQuality.HiRes)
        val unmeasured = requireNotNull(declared.confirmedBy(
            PlaybackMediaEvidence(quality = AudioQuality.HiRes, mime = "audio/flac"),
        ))
        assertNull("A catalogue duration must never become media evidence", unmeasured.durationMs)
        assertEquals(AudioHeader.DurationEvidence.Unknown, unmeasured.durationEvidence)
        assertFalse(unmeasured.provesCompleteAudio(track))
        val measured = requireNotNull(declared.confirmedBy(
            PlaybackMediaEvidence(quality = AudioQuality.HiRes, mime = "audio/flac", measuredDurationMs = track.duration),
        ))
        assertEquals(track.duration, measured.durationMs)
        assertEquals(AudioHeader.DurationEvidence.Actual, measured.durationEvidence)
        assertTrue(measured.provesCompleteAudio(track))
    }

    @Test fun anExplicitRetryTargetStaysStrict() {
        assertEquals(AudioVerificationPolicy.Strict,
            policy(recovery = StreamRecovery(target = PlaybackOrigin(track))))
        assertEquals(AudioVerificationPolicy.Strict,
            policy(recovery = StreamRecovery(customTarget = PlaybackOrigin(track))))
    }

    @Test fun anEmptyRecoveryDoesNotMakeAnOrdinaryRequestStrict() {
        assertEquals(AudioVerificationPolicy.Fast, policy(recovery = StreamRecovery()))
    }
}
