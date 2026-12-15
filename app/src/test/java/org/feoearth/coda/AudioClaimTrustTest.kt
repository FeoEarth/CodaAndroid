// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.URI

/**
 * What a source has to prove before its own declaration may skip the up-front probe.
 *
 * The fast path is earned by independent, real, complete media: three different recordings that
 * really carried the declared tier. Reading the same recording again — replayed, confirmed twice or
 * served from the buffer — is one sample, and media that was not the whole recording that was asked
 * for costs the source its proof at once.
 */
class AudioClaimTrustTest {
    private val track = Track("qq:track-1", "晴天", "周杰伦", album = "范特西", duration = 240_000)

    @Before fun clearTrust() = AudioClaimTrust.reset()

    private fun observe(
        recording: String, actual: AudioQuality? = AudioQuality.HiRes, declared: AudioQuality = AudioQuality.HiRes,
        source: String = "script", revision: String = "rev-1", platform: String = "tx",
        complete: Boolean = true, now: Long = System.currentTimeMillis(),
    ) = AudioClaimTrust.observe(
        source, declared, actual, revision, platform, evidence = recording, complete = complete, now = now,
    )

    private fun proven(
        source: String = "script", declared: AudioQuality = AudioQuality.HiRes, revision: String = "rev-1",
        platform: String = "tx", now: Long = System.currentTimeMillis(),
    ) = AudioClaimTrust.proven(source, declared, revision, platform, now)

    private fun requiresVerification(
        source: String = "script", declared: AudioQuality = AudioQuality.HiRes, revision: String = "rev-1",
        platform: String = "tx", now: Long = System.currentTimeMillis(),
    ) = AudioClaimTrust.requiresVerification(source, declared, revision, platform, now)

    @Test fun threeIndependentCompleteRecordingsOpenTheFastPath() {
        observe("recording-1")
        observe("recording-2")
        assertFalse("Two samples are not proof", proven())
        observe("recording-3")
        assertTrue("Three independent recordings that really carried the tier are proof", proven())
        assertTrue(
            fastResolutionAllowed(AudioVerificationPolicy.Fast, "script", AudioQuality.HiRes, "rev-1", "tx"),
        )
    }

    @Test fun theSameRecordingReadAgainIsNeverASecondSample() {
        repeat(10) { observe("recording-1") }
        assertFalse("A replayed, re-confirmed or buffered recording is still one sample", proven())
        assertEquals(
            "Only the first read of that recording entered the ledger",
            1.0, AudioClaimTrust.accuracy("script", AudioQuality.HiRes, "rev-1", "tx")!!, 1e-9,
        )
        observe("recording-2")
        observe("recording-3")
        assertTrue("Three different recordings are proof", proven())
    }

    @Test fun anObservationNobodyCanNameIsNeverIndependentProof() {
        repeat(5) { AudioClaimTrust.observe("script", AudioQuality.HiRes, AudioQuality.HiRes, "rev-1", "tx") }
        assertFalse("Media nobody can name cannot be told apart from a repeat", proven())
        assertNull(AudioClaimTrust.accuracy("script", AudioQuality.HiRes, "rev-1", "tx"))
    }

    @Test fun mediaWhoseTierStayedUnknownIsNeitherProofNorContradiction() {
        assertEquals(AudioClaimTrust.Outcome.Unknown, observe("recording-1", actual = null))
        assertFalse(proven())
        assertFalse("An unknown tier is not a wrong claim", requiresVerification())
        assertNull(AudioClaimTrust.accuracy("script", AudioQuality.HiRes, "rev-1", "tx"))
        // The unknown read never consumed that recording, so real evidence about it still counts.
        observe("recording-1")
        observe("recording-2")
        observe("recording-3")
        assertTrue(proven())
    }

    @Test fun anIntegrityFailureCostsTheSourceItsProofAtOnce() {
        observe("recording-1")
        observe("recording-2")
        observe("recording-3")
        assertTrue(proven())
        assertEquals(AudioClaimTrust.Outcome.Incomplete, observe("recording-4", complete = false))
        assertFalse("Media that was not the whole recording is never a near miss", proven())
        assertTrue(requiresVerification())
    }

    @Test fun aWrongRecordingAPreviewOrAnUnmeasuredDurationIsAnIntegrityFailure() {
        val inspected = OfficialAudio(
            URI("https://audio.example/a.flac"), AudioQuality.HiRes,
            verification = AudioVerification.Verified, declaredQuality = AudioQuality.HiRes,
            sourceId = "script", sourcePlatform = "tx", sourceRevision = "rev-1", matchedTrackId = track.id,
            durationMs = track.duration, durationEvidence = AudioHeader.DurationEvidence.Actual,
        )
        assertTrue("The whole recording is real evidence", inspected.provesCompleteAudio(track))
        listOf(
            "another recording" to inspected.copy(durationMs = 30_000),
            "a preview" to inspected.copy(preview = true),
            "a duration nobody measured" to inspected.copy(durationEvidence = AudioHeader.DurationEvidence.Unknown),
        ).forEach { (what, audio) ->
            assertEquals(
                "$what is an integrity failure",
                AudioClaimTrust.Outcome.Incomplete,
                AudioClaimTrust.observe(
                    source = audio.sourceId, declared = audio.declaredQuality, actual = audio.quality,
                    revision = audio.sourceRevision, platform = audio.sourcePlatform,
                    evidence = claimEvidenceId(audio, track), complete = audio.provesCompleteAudio(track),
                ),
            )
        }
        assertFalse(proven())
        assertTrue(requiresVerification())
    }

    @Test fun anIntegrityFailureIsNeverHiddenBehindAnEarlierReadOfTheSameRecording() {
        observe("recording-1")
        observe("recording-2")
        observe("recording-3")
        assertTrue(proven())
        // The same recording read again, now as a preview or as another recording, is still news.
        assertEquals(AudioClaimTrust.Outcome.Incomplete, observe("recording-1", complete = false))
        assertFalse(proven())
        assertTrue(requiresVerification())
    }

    @Test fun aMislabelledTierIsKeptApartFromAnIntegrityFailure() {
        observe("recording-1")
        observe("recording-2")
        observe("recording-3")
        assertEquals(
            AudioClaimTrust.Outcome.Mismatch,
            observe("recording-4", actual = AudioQuality.Standard),
        )
        assertTrue("A tier that is wrong once is not yet a pattern", proven())
        assertFalse(requiresVerification())
        assertEquals(
            0.75, AudioClaimTrust.accuracy("script", AudioQuality.HiRes, "rev-1", "tx")!!, 1e-9,
        )
    }

    @Test fun proofIsScopedPerPlatformAsWellAsPerSourceRevisionAndTier() {
        repeat(3) { observe("recording-$it") }
        assertTrue(proven(platform = "tx"))
        assertFalse("Another platform has to prove itself", proven(platform = "wy"))
        assertFalse(proven(revision = "rev-2"))
        assertFalse(proven(declared = AudioQuality.Lossless))
        assertFalse(proven(source = "another-script"))
        assertFalse(
            fastResolutionAllowed(AudioVerificationPolicy.Fast, "script", AudioQuality.HiRes, "rev-1", "wy"),
        )
    }

    @Test fun aSourceRecoversOnceTheBadOutcomesLeaveTheWindow() {
        observe("recording-1")
        observe("recording-2")
        observe("recording-3")
        observe("broken", complete = false)
        assertFalse(proven())
        repeat(8) { observe("fresh-$it") }
        assertTrue("A source that serves complete audio again recovers", proven())
        assertFalse(requiresVerification())
    }

    @Test fun theLedgerStaysBoundedAndForgetsItsOldestSource() {
        val start = 1_000_000L
        repeat(3) { observe("recording-$it", now = start) }
        assertTrue(proven(now = start))
        repeat(200) { index ->
            val now = start + 1_000L * (index + 1)
            repeat(3) { sample -> observe("recording-$index-$sample", source = "source-$index", now = now) }
        }
        assertFalse("The ledger is bounded, so its oldest record is forgotten", proven(now = start + 1_000L * 201))
    }

    @Test fun trustNeverStandsInForTheResourceInFrontOfTheCaller() {
        repeat(3) { observe("recording-$it") }
        val declared = OfficialAudio(
            URI("https://audio.example/a.flac"), AudioQuality.HiRes,
            verification = AudioVerification.Declared, declaredQuality = AudioQuality.HiRes,
            sourceId = "script", sourcePlatform = "tx", sourceRevision = "rev-1", matchedTrackId = track.id,
        )
        assertTrue(
            fastResolutionAllowed(AudioVerificationPolicy.Fast, "script", AudioQuality.HiRes, "rev-1", "tx"),
        )
        assertFalse("A proven source certifies nothing on its own", declared.verified)
        assertFalse(declared.provesCompleteAudio(track))
        val stream = ResolvedPlayback(PlaybackOrigin(track, scriptId = "script"), declared)
        assertTrue("An ordinary request may defer the probe", stream.stillServable(AudioVerificationPolicy.Fast))
        assertFalse("A strict caller never takes an uninspected resource", stream.stillServable(AudioVerificationPolicy.Strict))
        // The media in front of the caller still has to prove itself, whatever the history says.
        val confirmed = requireNotNull(
            declared.confirmedBy(PlaybackMediaEvidence(quality = AudioQuality.HiRes, mime = "audio/flac")),
        )
        assertFalse(
            "A duration nobody measured is still no proof of the whole recording",
            confirmed.provesCompleteAudio(track),
        )
    }
}
