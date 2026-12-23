// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PlaybackRoutingTest {
    private val track = Track("qq:track-1", "晴天", "周杰伦", album = "范特西", duration = 240_000)
    private val source = CustomAudioSource("custom-a", "自定义 A", null, enabled = true,
        capabilities = mapOf("tx" to listOf("lossless-plus")))

    private fun audio(token: String) = OfficialAudio(
        URI("https://audio.example/full.flac"), AudioQuality.HiRes,
        verification = AudioVerification.Verified, durationMs = track.duration, sourceId = source.id,
        sourcePlatform = "tx", matchedTrackId = "matched-track", requestedToken = token,
        specification = AudioSpecification("audio/flac", 96_000, 24, 2),
    )

    private fun customSource(id: String) = CustomAudioSource(
        id, id, null, enabled = true, capabilities = mapOf("tx" to listOf("lossless-plus")),
    )

    private fun sourceOption(title: String, selection: PlaybackSelection, quality: AudioQuality) =
        PlaybackSourceOption(title, selection, PlaybackResourceFacts(
            platform = MusicProvider.QQ,
            scriptId = (selection as? PlaybackSelection.Script)?.id,
            quality = DetectedQuality(quality, mime = if (quality == AudioQuality.Spatial) "audio/eac3-joc" else "audio/flac",
                sampleRate = if (quality == AudioQuality.HiRes) 96_000 else 48_000,
                bitDepth = if (quality == AudioQuality.HiRes) 24 else 16,
                channels = if (quality == AudioQuality.Spatial) 6 else 2),
            mime = if (quality == AudioQuality.Spatial) "audio/eac3-joc" else "audio/flac",
            bytes = 4_096, responseMs = 25,
            sampleRate = if (quality == AudioQuality.HiRes) 96_000 else 48_000,
            bitDepth = if (quality == AudioQuality.HiRes) 24 else 16,
            channels = if (quality == AudioQuality.Spatial) 6 else 2,
            verifiedQuality = quality,
            resourceIdentity = title,
        ))

    private fun resolvedCustom(origin: PlaybackOrigin, quality: AudioQuality, preference: PlaybackPreference): ResolvedPlayback {
        val id = requireNotNull(origin.scriptId)
        val token = CustomSourceScript.wantedToken(quality)
        val matchedTrackId = "matched-$id"
        val specification = when (quality) {
            AudioQuality.Spatial -> AudioSpecification("audio/eac3-joc", 48_000, 16, 6)
            AudioQuality.HiRes -> AudioSpecification("audio/flac", 96_000, 24, 2)
            AudioQuality.Lossless -> AudioSpecification("audio/flac", 44_100, 16, 2)
            else -> AudioSpecification("audio/mpeg", 44_100, 16, 2)
        }
        return ResolvedPlayback(
            origin.copy(customProvider = MusicProvider.QQ, matchedTrackId = matchedTrackId,
                requestedQuality = preference.quality, requestedToken = token, verifiedQuality = quality),
            OfficialAudio(URI("https://audio.example/$id-${quality.wire}.flac"), quality,
                verification = AudioVerification.Verified, durationMs = track.duration, sourceId = id, sourcePlatform = "tx",
                matchedTrackId = matchedTrackId, requestedToken = token, specification = specification),
            preference = preference,
        )
    }

    @Test fun translatedTitlesResolveThroughPlaybackWithoutPopulatingTheLibraryIndex() = runBlocking {
        val original = Track("spotify:unknown-planet", "Unknown Planet", "IU", "Unknown Planet", duration = 225_000)
        val korean = Track("456", "이 별로부터", "IU", original.album, duration = 225_800)
        val versions = PlaybackVersionIndex()
        val queries = mutableListOf<String>()
        val routing = fixtureRouting(
            platformOrder = { listOf(MusicProvider.Netease) },
            usable = { true },
            versions = versions,
            lookup = { _, query ->
                kotlinx.coroutines.yield()
                queries += query
                if (query == "IU") listOf(korean) else emptyList()
            },
            stream = { _, _, _ -> error("metadata lookup only") },
        )
        assertSame(korean, routing.version(original, MusicProvider.Netease, forPlayback = true))
        assertEquals(listOf("Unknown Planet IU", "Unknown Planet", "IU"), queries)
        assertNull(versions.version(original, MusicProvider.Netease))
    }

    @Test fun ordinaryPlaybackFallsBackToAnEnabledCustomSourceAfterOfficialFailure() = runBlocking {
        val seen = CopyOnWriteArrayList<PlaybackOrigin>()
        val routing = fixtureRouting(
            platformOrder = { listOf(MusicProvider.QQ) },
            usable = { true },
            customSources = { listOf(source) },
            stream = { origin, preference, _ ->
                seen += origin
                if (origin.attempt != PlaybackAttempt.Custom) throw TrackUnavailable("官方资源不可用")
                val resource = audio("lossless-plus")
                ResolvedPlayback(origin.copy(customProvider = MusicProvider.QQ,
                    matchedTrackId = resource.matchedTrackId, requestedToken = resource.requestedToken,
                    verifiedQuality = resource.quality), resource, preference = preference)
            },
        )

        val result = routing.resolve(track, PlaybackPreference(AudioQuality.Standard, highest = false), alternates = false)

        assertEquals(PlaybackAttempt.Custom, result.origin.attempt)
        assertEquals(source.id, result.origin.scriptId)
        assertEquals(MusicProvider.QQ, result.origin.customProvider)
        assertEquals("lossless-plus", result.audio.requestedToken)
        assertTrue(seen.any { it.attempt == PlaybackAttempt.Official })
        assertTrue(seen.any { it.attempt == PlaybackAttempt.Custom && it.scriptId == source.id })
        assertNull(result.accountRevision)
    }

    @Test fun preciseCustomSelectionKeepsTheDeclaredTokenAndDiscoveryContext() = runBlocking {
        val seen = CopyOnWriteArrayList<PlaybackOrigin>()
        val routing = fixtureRouting(
            platformOrder = { listOf(MusicProvider.QQ) },
            usable = { true },
            stream = { origin, preference, _ ->
                seen += origin
                ResolvedPlayback(origin, audio("lossless-plus"), preference = preference)
            },
        )

        val result = routing.custom(
            track, source.id, PlaybackPreference(AudioQuality.HiRes, highest = false, exact = true),
            exactProvider = MusicProvider.QQ, exactToken = "lossless-plus", resourceDiscovery = true,
        )

        assertEquals("lossless-plus", seen.single().requestedToken)
        assertTrue(seen.single().resourceDiscovery)
        assertEquals("lossless-plus", result.audio.requestedToken)
        assertEquals(AudioQuality.HiRes, result.audio.quality)
        assertNull(result.accountRevision)
    }

    @Test fun independentlyAuthorizedCustomSourceCanWinWhenOfficialPlatformIsUnavailable() = runBlocking {
        val seen = CopyOnWriteArrayList<PlaybackOrigin>()
        val routing = fixtureRouting(
            platformOrder = { listOf(MusicProvider.QQ) },
            usable = { false },
            customSources = { listOf(source) },
            stream = { origin, preference, _ ->
                seen += origin
                assertEquals(PlaybackAttempt.Custom, origin.attempt)
                val resource = audio("lossless-plus")
                ResolvedPlayback(origin.copy(
                    customProvider = MusicProvider.QQ,
                    matchedTrackId = resource.matchedTrackId,
                    requestedToken = resource.requestedToken,
                    verifiedQuality = resource.quality,
                ), resource, preference = preference)
            },
        )

        val result = routing.resolve(track, PlaybackPreference(AudioQuality.Standard, highest = false), alternates = false)

        assertEquals(source.id, result.origin.scriptId)
        assertEquals(MusicProvider.QQ, result.origin.customProvider)
        assertEquals(source.id, result.audio.sourceId)
        assertEquals("tx", result.audio.sourcePlatform)
        assertEquals("lossless-plus", result.audio.requestedToken)
        assertEquals(1, seen.size)
        assertNull(result.accountRevision)
    }

    @Test fun customFallbackWinsAfterEveryOfficialCandidateFailsAndKeepsIdentity() = runBlocking {
        val seen = CopyOnWriteArrayList<PlaybackOrigin>()
        val officialFailures = CountDownLatch(2)
        val routing = fixtureRouting(
            platformOrder = { listOf(MusicProvider.QQ, MusicProvider.Netease) },
            usable = { true },
            customSources = { listOf(source) },
            lookup = { provider, _ -> listOf(track.copy(id = if (provider == MusicProvider.Netease) "12345" else "qq:matched")) },
            stream = { origin, preference, _ ->
                seen += origin
                if (origin.attempt != PlaybackAttempt.Custom) {
                    officialFailures.countDown()
                    throw TrackUnavailable("官方候选不可用")
                }
                check(officialFailures.await(2, TimeUnit.SECONDS)) { "official failures did not complete" }
                val resource = audio("lossless-plus")
                ResolvedPlayback(origin.copy(
                    customProvider = MusicProvider.QQ,
                    matchedTrackId = resource.matchedTrackId,
                    requestedToken = resource.requestedToken,
                    verifiedQuality = resource.quality,
                ), resource, preference = preference)
            },
        )

        val result = routing.resolve(track, PlaybackPreference(AudioQuality.Standard, highest = false), alternates = true)

        assertEquals(2, seen.count { it.attempt != PlaybackAttempt.Custom })
        assertEquals(PlaybackAttempt.Custom, result.origin.attempt)
        assertEquals(source.id, result.origin.scriptId)
        assertEquals(source.id, result.audio.sourceId)
        assertEquals("tx", result.audio.sourcePlatform)
        assertEquals("matched-track", result.audio.matchedTrackId)
        assertEquals("lossless-plus", result.audio.requestedToken)
        assertNull(result.accountRevision)
    }

    @Test fun thirdPartyModeDoesNotProbeOfficialPlayback() = runBlocking {
        val seen = CopyOnWriteArrayList<PlaybackOrigin>()
        val routing = fixtureRouting(
            platformOrder = { listOf(MusicProvider.QQ) },
            usable = { true },
            customSources = { listOf(source) },
            stream = { origin, preference, _ ->
                seen += origin
                val resource = audio("lossless-plus")
                ResolvedPlayback(origin.copy(
                    customProvider = MusicProvider.QQ,
                    matchedTrackId = resource.matchedTrackId,
                    requestedToken = resource.requestedToken,
                    verifiedQuality = resource.quality,
                ), resource, preference = preference)
            },
        )

        val result = routing.resolve(track, PlaybackPreference(AudioQuality.Standard, false,
            sourceMode = PlaybackSourceMode.ThirdParty), alternates = false)

        assertEquals(source.id, result.origin.scriptId)
        assertTrue(seen.isNotEmpty())
        assertTrue(seen.all { it.attempt == PlaybackAttempt.Custom })
    }

    @Test fun thirdPartyFailurePreservesOriginalCauseWithoutExtraRequests() = runBlocking {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val cause = LxServiceLimit("https://service.example:443", 429, "limited")
        val routing = fixtureRouting(
            platformOrder = { listOf(MusicProvider.QQ) },
            usable = { true },
            customSources = { listOf(source) },
            stream = { _, _, _ ->
                calls.incrementAndGet()
                throw cause
            },
        )

        val failure = runCatching {
            routing.resolve(track, PlaybackPreference(AudioQuality.Standard, false,
                sourceMode = PlaybackSourceMode.ThirdParty), alternates = false)
        }.exceptionOrNull()

        assertTrue(failure is PlaybackResolutionFailure)
        failure as PlaybackResolutionFailure
        assertSame(cause, failure.causes[source.name])
        assertEquals(PlaybackFailureKind.RateLimited, failure.kind)
        assertEquals(1, calls.get())
    }

    @Test fun officialVersionRacePreservesAuthorizationAndIntegrityFailures() = runBlocking {
        val original = track.copy(id = "qq:original-race")
        val matched = original.copy(id = "qq:matched-race")
        val authorization = PluginFailure("auth", "登录已过期")
        val integrity = AudioProbeFailure("integrity verification failed")
        val seen = CopyOnWriteArrayList<String>()
        val versions = PlaybackVersionIndex().apply { remember(original, listOf(matched)) }
        val routing = fixtureRouting(
            platformOrder = { listOf(MusicProvider.QQ) },
            usable = { true },
            versions = versions,
            stream = { origin, _, _ ->
                seen += origin.track.id
                throw if (origin.track.id == original.id) authorization else integrity
            },
        )

        val failure = runCatching {
            routing.official(original, MusicProvider.QQ, PlaybackPreference(AudioQuality.Standard, false))
        }.exceptionOrNull()

        assertTrue(failure is PlaybackResolutionFailure)
        failure as PlaybackResolutionFailure
        assertTrue(generateSequence(failure.causes[original.id]) { it.cause }.any { it === authorization })
        assertTrue(generateSequence(failure.causes[matched.id]) { it.cause }.any { it === integrity })
        assertEquals(PlaybackFailureKind.Authorization, failure.kinds[original.id])
        assertEquals(PlaybackFailureKind.Integrity, failure.kinds[matched.id])
        assertEquals(2, seen.size)
    }

    @Test fun officialModeDoesNotProbeCustomSources() = runBlocking {
        val seen = CopyOnWriteArrayList<PlaybackOrigin>()
        val routing = fixtureRouting(
            platformOrder = { listOf(MusicProvider.QQ) },
            usable = { true },
            customSources = { listOf(source) },
            stream = { origin, preference, _ ->
                seen += origin
                ResolvedPlayback(origin, OfficialAudio(
                    URI("https://official.example/full.flac"), AudioQuality.Lossless,
                    verification = AudioVerification.Verified, durationMs = track.duration,
                ), preference = preference)
            },
        )

        val result = routing.resolve(track, PlaybackPreference(AudioQuality.Standard, false,
            sourceMode = PlaybackSourceMode.Official), alternates = false)

        assertEquals(PlaybackAttempt.Official, result.origin.attempt)
        assertTrue(seen.isNotEmpty())
        assertTrue(seen.all { it.attempt != PlaybackAttempt.Custom })
    }

    @Test fun highestQualityRaceChoosesBetterVerifiedAudioEvenWhenItArrivesLater() = runBlocking {
        val routing = fixtureRouting(
            platformOrder = { listOf(MusicProvider.QQ) },
            usable = { true },
            customSources = { listOf(source) },
            stream = { origin, preference, _ ->
                if (origin.attempt == PlaybackAttempt.Custom) {
                    Thread.sleep(2_750)
                    val resource = audio("lossless-plus")
                    ResolvedPlayback(origin.copy(
                        customProvider = MusicProvider.QQ,
                        matchedTrackId = resource.matchedTrackId,
                        requestedToken = resource.requestedToken,
                        verifiedQuality = resource.quality,
                    ), resource, preference = preference)
                } else ResolvedPlayback(origin, OfficialAudio(
                    URI("https://official.example/lossless.flac"), AudioQuality.Lossless,
                    verification = AudioVerification.Verified, durationMs = track.duration,
                    specification = AudioSpecification("audio/flac", 44_100, 16, 2),
                ), preference = preference)
            },
        )

        val result = routing.resolve(track, PlaybackPreference(AudioQuality.Standard, highest = true), alternates = false)

        assertEquals(source.id, result.origin.scriptId)
        assertEquals(AudioQuality.HiRes, result.audio.quality)
    }

    @Test fun ordinaryTargetStartsFromTheFirstCandidateThatMeetsItWithoutWaitingForSlowSibling() = runBlocking {
        val standard = customSource("source-standard")
        val lossless = customSource("source-lossless")
        val hiRes = customSource("source-hires")
        val seen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val routing = fixtureRouting(
            platformOrder = { listOf(MusicProvider.QQ) },
            usable = { true },
            customSources = { listOf(standard, lossless, hiRes) },
            stream = { origin, preference, _ ->
                val id = requireNotNull(origin.scriptId)
                seen += id
                when (id) {
                    standard.id -> Thread.sleep(10)
                    lossless.id -> Thread.sleep(35)
                    hiRes.id -> Thread.sleep(3_000)
                }
                resolvedCustom(origin, when (id) {
                    standard.id -> AudioQuality.Standard
                    lossless.id -> AudioQuality.Lossless
                    else -> AudioQuality.HiRes
                }, preference)
            },
        )

        val started = System.nanoTime()
        val result = routing.resolve(track, PlaybackPreference(AudioQuality.Lossless, highest = false,
            sourceMode = PlaybackSourceMode.ThirdParty), alternates = false)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertTrue(seen.containsAll(listOf(standard.id, lossless.id)))
        assertEquals(lossless.id, result.origin.scriptId)
        assertEquals(AudioQuality.Lossless, result.audio.quality)
        assertTrue("target candidate should not wait for slow sibling; elapsed=${elapsedMs}ms", elapsedMs < 1_000)
    }

    @Test fun bestAvailableCandidateWinsAtTheBoundedWindowWhenNoCandidateMeetsTarget() = runBlocking {
        data class Candidate(val quality: AudioQuality)
        val started = System.nanoTime()
        val result = racePlaybackBest(
            options = listOf("available", "slow"), windowMs = 50, deadlineMs = 600,
            comparator = Comparator<Candidate> { left, right -> left.quality.ordinal.compareTo(right.quality.ordinal) },
            acceptable = { it.quality == AudioQuality.HiRes },
            settleOnFirstAcceptable = false,
            settleBestAvailableAtWindow = true,
            fetch = { id ->
                if (id == "slow") {
                    delay(2_000)
                    Candidate(AudioQuality.HiRes)
                } else Candidate(AudioQuality.Lossless)
            },
        )
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertEquals("available", result.choice?.first)
        assertEquals(AudioQuality.Lossless, result.choice?.second?.quality)
        assertTrue("fallback should settle at the comparison window; elapsed=${elapsedMs}ms", elapsedMs < 500)
    }

    @Test fun highestQualityWaitsForSlowerBetterCandidateInsideItsComparisonWindow() = runBlocking {
        data class Candidate(val quality: AudioQuality)
        val started = System.nanoTime()
        val result = racePlaybackBest(
            options = listOf("fast-lossless", "slow-hires"), windowMs = 100, deadlineMs = 1_000,
            comparator = Comparator<Candidate> { left, right ->
                AudioQualityPolicy.highest.indexOf(left.quality).compareTo(AudioQualityPolicy.highest.indexOf(right.quality))
            },
            acceptable = { it.quality == AudioQuality.HiRes },
            settleOnFirstAcceptable = false,
            settleBestAvailableAtWindow = false,
            fetch = { id ->
                if (id == "slow-hires") {
                    delay(180)
                    Candidate(AudioQuality.HiRes)
                } else Candidate(AudioQuality.Lossless)
            },
        )
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertEquals("slow-hires", result.choice?.first)
        assertEquals(AudioQuality.HiRes, result.choice?.second?.quality)
        assertTrue("highest comparison must not settle at the 100ms grace window; elapsed=${elapsedMs}ms", elapsedMs >= 150)
    }

    @Test fun successfulCandidateIsKeptWhenSiblingLaterHitsServiceLimit() = runBlocking {
        data class Candidate(val quality: AudioQuality)
        val result = racePlaybackBest(
            options = listOf("verified", "limited"), windowMs = 80, deadlineMs = 600,
            comparator = Comparator<Candidate> { left, right -> left.quality.ordinal.compareTo(right.quality.ordinal) },
            acceptable = { it.quality == AudioQuality.HiRes },
            settleBestAvailableAtWindow = true,
            fetch = { id ->
                if (id == "limited") {
                    delay(10)
                    throw LxServiceLimit("fixture", 429, "限流")
                }
                Candidate(AudioQuality.Lossless)
            },
        )

        assertEquals("verified", result.choice?.first)
        assertEquals(AudioQuality.Lossless, result.choice?.second?.quality)
        assertEquals("限流", result.failures["limited"])
    }

    @Test fun fixedQualityFallsBackToTheBestActualTierOnlyWhenNoSourceCanMeetTheTarget() = runBlocking {
        val standard = customSource("source-standard")
        val lossless = customSource("source-lossless")
        val routing = fixtureRouting(
            platformOrder = { listOf(MusicProvider.QQ) },
            usable = { true },
            customSources = { listOf(standard, lossless) },
            stream = { origin, preference, _ ->
                resolvedCustom(origin, if (origin.scriptId == lossless.id) AudioQuality.Lossless else AudioQuality.Standard,
                    preference)
            },
        )

        val result = routing.resolve(track, PlaybackPreference(AudioQuality.HiRes, highest = false,
            sourceMode = PlaybackSourceMode.ThirdParty), alternates = false)

        assertEquals(lossless.id, result.origin.scriptId)
        assertEquals(AudioQuality.Lossless, result.audio.quality)
    }

    @Test fun spatialPreferenceUsesTheActualSpatialCandidateWhenItAlsoMeetsTheQualityTarget() = runBlocking {
        val hiRes = customSource("source-hires")
        val spatial = customSource("source-spatial")
        val routing = fixtureRouting(
            platformOrder = { listOf(MusicProvider.QQ) },
            usable = { true },
            customSources = { listOf(hiRes, spatial) },
            stream = { origin, preference, _ ->
                if (origin.scriptId == spatial.id) Thread.sleep(2_750)
                resolvedCustom(origin, if (origin.scriptId == spatial.id) AudioQuality.Spatial else AudioQuality.HiRes,
                    preference)
            },
        )

        val result = routing.resolve(track, PlaybackPreference(AudioQuality.HiRes, highest = false,
            sourceMode = PlaybackSourceMode.ThirdParty, preferSpatialAudio = true), alternates = false)

        assertEquals(spatial.id, result.origin.scriptId)
        assertEquals(AudioQuality.Spatial, result.audio.quality)
    }

    @Test fun automaticModeChoosesThePlatformThatMeetsTheFixedTargetOverAFasterDowngrade() = runBlocking {
        val original = Track("123", "晴天", "周杰伦", album = "范西", duration = 240_000)
        val qqVersion = original.copy(id = "qq:matched")
        val versions = PlaybackVersionIndex().apply { remember(original, listOf(qqVersion)) }
        val routing = fixtureRouting(
            platformOrder = { listOf(MusicProvider.QQ, MusicProvider.Netease) },
            usable = { true },
            versions = versions,
            lookup = { _, _ -> emptyList() },
            stream = { origin, preference, _ ->
                val provider = requireNotNull(origin.track.playbackProvider)
                val quality = if (provider == MusicProvider.QQ) AudioQuality.Standard else AudioQuality.Lossless
                Thread.sleep(if (provider == MusicProvider.QQ) 10 else 45)
                ResolvedPlayback(origin, OfficialAudio(
                    URI("https://official.example/${origin.track.id}.flac"), quality,
                    verification = AudioVerification.Verified, durationMs = origin.track.duration,
                    specification = if (quality == AudioQuality.Lossless)
                        AudioSpecification("audio/flac", 44_100, 16, 2) else null,
                ), preference = preference)
            },
        )

        val result = routing.resolve(original, PlaybackPreference(AudioQuality.Lossless, highest = false), alternates = true)

        assertEquals(MusicProvider.Netease, result.origin.track.playbackProvider)
        assertEquals(AudioQuality.Lossless, result.audio.quality)
    }

    @Test fun manualSourceQuickChoiceHonorsModeAndPrefersTheBestCandidateMeetingTheTarget() {
        val official = sourceOption("official-lossless",
            PlaybackSelection.Platform(MusicProvider.QQ, AudioQuality.Lossless), AudioQuality.Lossless)
        val thirdParty = sourceOption("third-party-hires",
            PlaybackSelection.Script("custom-hires", MusicProvider.QQ, AudioQuality.HiRes, "lossless-plus"),
            AudioQuality.HiRes)
        val standard = sourceOption("third-party-standard",
            PlaybackSelection.Script("custom-standard", MusicProvider.QQ, AudioQuality.Standard, "standard"),
            AudioQuality.Standard)
        val options = listOf(official, thirdParty, standard)

        assertEquals(official, preferredPlaybackSource(options,
            PlaybackPreference(AudioQuality.Lossless, highest = false, sourceMode = PlaybackSourceMode.Official)))
        assertEquals(thirdParty, preferredPlaybackSource(options,
            PlaybackPreference(AudioQuality.Lossless, highest = false, sourceMode = PlaybackSourceMode.ThirdParty)))
        assertEquals(thirdParty, preferredPlaybackSource(options,
            PlaybackPreference(AudioQuality.Lossless, highest = false, sourceMode = PlaybackSourceMode.Automatic)))
        assertEquals(thirdParty, preferredPlaybackSource(listOf(thirdParty, standard),
            PlaybackPreference(AudioQuality.HiRes, highest = false, sourceMode = PlaybackSourceMode.ThirdParty)))
    }

    @Test fun manualSourceQuickChoiceHonorsSpatialPreferenceAmongCandidatesMeetingTheTarget() {
        val hiRes = sourceOption("third-party-hires",
            PlaybackSelection.Script("custom-hires", MusicProvider.QQ, AudioQuality.HiRes, "lossless-plus"),
            AudioQuality.HiRes)
        val spatial = sourceOption("third-party-spatial",
            PlaybackSelection.Script("custom-spatial", MusicProvider.QQ, AudioQuality.Spatial, "spatial"),
            AudioQuality.Spatial)

        val selected = preferredPlaybackSource(listOf(hiRes, spatial), PlaybackPreference(
            AudioQuality.HiRes, highest = false, sourceMode = PlaybackSourceMode.ThirdParty,
            preferSpatialAudio = true,
        ))

        assertEquals(spatial, selected)
    }
}
