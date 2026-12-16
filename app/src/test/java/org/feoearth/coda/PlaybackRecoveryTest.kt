package org.feoearth.coda

import java.net.URI
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class PlaybackRecoveryTest {
    private val netease = Track("123", "晴天", "周杰倫", "葉惠美", duration = 240_000)
    private val qq = netease.copy(id = "qq:123", title = "晴天 (专辑版)", artist = "周杰伦", album = "叶惠美")
    private val soda = qq.copy(id = "qishui:123")
    private val settings = PlaybackPreference(AudioQuality.Standard, highest = false)

    private fun audio(origin: PlaybackOrigin, preview: Boolean = false, duration: Long? = 240_000) =
        ResolvedPlayback(origin, OfficialAudio(URI("https://cdn.example.com/sound.mp3"), AudioQuality.Standard,
            preview = preview, durationMs = duration, tierCode = "basic", fileId = "one", verification = AudioVerification.Verified),
            accountRevision = PlaybackAccount(null, ""))

    @Test fun rankedPlaybackWaitsForAPlayableHigherPriority() = runBlocking {
        val order = listOf(MusicProvider.QQ, MusicProvider.Netease, MusicProvider.Kugou)
        val result = racePlayback(order, 1_000, 2_000) {
            when (it) {
                MusicProvider.QQ -> { delay(40); "preferred" }
                MusicProvider.Netease -> "ready"
                else -> awaitCancellation()
            }
        }
        assertEquals(MusicProvider.QQ to "preferred", result.choice)
    }

    @Test fun targetAwareRaceWaitsBeyondTheGraceForAResultThatMeetsTheFixedQuality() = runBlocking {
        val preference = PlaybackPreference(AudioQuality.Lossless, highest = false)
        val result = racePlaybackBest(
            listOf(netease, qq), 30, 1_000,
            comparator = playbackQualityComparator(preference),
            acceptable = { playbackQualityTargetSatisfied(preference, it.audio.quality) },
            fetch = { track ->
                val resource = audio(PlaybackOrigin(track, if (track == netease) PlaybackAttempt.Official else PlaybackAttempt.Plugin))
                if (track == qq) {
                    delay(90)
                    resource.copy(audio = resource.audio.copy(quality = AudioQuality.HiRes))
                } else resource
            },
        )

        assertEquals(AudioQuality.HiRes, result.choice?.second?.audio?.quality)
    }

    @Test fun alwaysHighestRaceWaitsPastGraceForALaterBetterCandidateWithinBudget() = runBlocking {
        val preference = PlaybackPreference(AudioQuality.Standard, highest = true)
        val lowReturned = CompletableDeferred<Unit>()
        val highStarted = CompletableDeferred<Unit>()
        val releaseHigh = CompletableDeferred<Unit>()
        val raced = async {
            racePlaybackBest(
                listOf(netease, qq), 50, 5_000,
                comparator = playbackQualityComparator(preference),
                acceptable = { playbackQualityTargetSatisfied(preference, it.audio.quality) },
                fetch = { track ->
                    val resource = audio(PlaybackOrigin(track,
                        if (track == netease) PlaybackAttempt.Official else PlaybackAttempt.Plugin))
                    if (track == netease) {
                        lowReturned.complete(Unit)
                        resource
                    } else {
                        highStarted.complete(Unit)
                        releaseHigh.await()
                        resource.copy(audio = resource.audio.copy(quality = AudioQuality.HiRes))
                    }
                },
            )
        }

        try {
            withTimeout(1_000) { lowReturned.await(); highStarted.await() }
            delay(150)
            assertFalse("highest-quality race settled before the later candidate completed", raced.isCompleted)
            releaseHigh.complete(Unit)
            val result = withTimeout(1_000) { raced.await() }
            assertEquals(AudioQuality.HiRes, result.choice?.second?.audio?.quality)
        } finally {
            releaseHigh.complete(Unit)
            if (!raced.isCompleted) raced.cancel()
        }
    }

    @Test fun oneProbeErrorCannotCancelTheOthers() = runBlocking {
        val result = racePlayback(listOf("bad", "good"), 0, 2_000) { id ->
            if (id == "bad") throw StackOverflowError("script")
            id
        }
        assertEquals("good" to "good", result.choice)
        assertTrue(result.failures.getValue("bad").contains("StackOverflowError"))
    }

    @Test fun graceDoesNotWaitForALosingTransportToUnwind() = runBlocking {
        val release = CompletableDeferred<Unit>()
        try {
            val result = withTimeout(1_000) { racePlayback(listOf(1, 2), 40, 3_000) { rank ->
                if (rank == 1) withContext(NonCancellable) { release.await() }
                rank
            } }
            assertEquals(2 to 2, result.choice)
        } finally {
            release.complete(Unit)
        }
    }

    @Test fun aggregateVersionsReachPlaybackAndPreviewIsRejected() = runBlocking {
        val index = PlaybackVersionIndex()
        index.remember(netease, listOf(qq), aggregate = true)
        // These synchronous fixtures must finish verification on the race loop.
        // A signal from inside stream() would fire before the preview is rejected.
        val routing = fixtureRouting({ listOf(MusicProvider.Netease, MusicProvider.QQ) }, { true }, versions = index,
            lookup = { _, _ -> error("known version must travel from search") },
            io = Dispatchers.Unconfined) { origin, _, _ ->
            audio(origin, preview = origin.track.playbackProvider == MusicProvider.Netease)
        }
        val result = routing.resolve(netease, settings, alternates = true, aggregatePlayback = true)
        assertEquals(qq.id, result.origin.track.id)
        assertEquals(PlaybackAttempt.Plugin, result.origin.attempt)
        assertEquals("该版本没有可核验的完整音频", result.previousFailures[MusicProvider.Netease.label])
        assertFalse(result.audio.preview)
    }

    @Test fun firstAcceptableSettlesWithoutWaitingAndKeepsArrivedFailures() = runBlocking {
        // Launch order on the runBlocking dispatcher is deterministic: "good"
        // enqueues its acceptable result first, "bad" enqueues its failure
        // before the race loop resumes, and "slow" never completes. Settling
        // on "good" must retain the arrived failure, must not wait for "slow",
        // and must not record the cancelled "slow" candidate as a fault.
        val result = withTimeout(1_000) {
            racePlaybackBest(
                listOf("good", "bad", "slow"), 5_000, 5_000,
                comparator = naturalOrder<String>(),
                acceptable = { it == "good" },
                settleOnFirstAcceptable = true,
                fetch = { id ->
                    when (id) {
                        "good" -> "good"
                        "bad" -> throw TrackUnavailable("preview rejected")
                        else -> awaitCancellation()
                    }
                },
            )
        }
        assertEquals("good" to "good", result.choice)
        assertEquals("preview rejected", result.failures["bad"])
        assertFalse(result.failures.containsKey("slow"))
    }

    @Test fun sodaStandaloneFailureIsVisibleEvenAfterAnAggregateLookup() = runBlocking {
        val index = PlaybackVersionIndex()
        index.remember(soda, listOf(qq), aggregate = true)
        // Deliver the signer's failure before the QQ winner. Releasing QQ before
        // throwing on an IO thread lets it win before the failure even exists.
        val routing = fixtureRouting({ listOf(MusicProvider.Qishui, MusicProvider.QQ) }, { true },
            versions = index, io = Dispatchers.Unconfined) { origin, _, _ ->
            if (origin.track == soda) throw TrackUnavailable("第三方服务尚未授权")
            audio(origin)
        }
        val failure = runCatching { routing.resolve(soda, settings, alternates = false) }.exceptionOrNull()
        assertTrue(failure is PlaybackResolutionFailure)
        assertTrue(failure?.message?.contains("第三方服务") == true)
        val result = routing.resolve(soda, settings, alternates = true, aggregatePlayback = true)
        assertEquals(qq.id, result.origin.track.id)
        assertTrue(result.previousFailures.containsKey(MusicProvider.Qishui.label))
        assertTrue(result.previousFailures[MusicProvider.Qishui.label]?.contains("第三方服务") == true)
    }

    @Test fun retryTargetsTheActualProviderAndDoesNotRetryExhaustedResources() = runBlocking {
        val index = PlaybackVersionIndex()
        index.remember(netease, listOf(qq))
        val routing = fixtureRouting({ listOf(MusicProvider.Netease, MusicProvider.QQ) }, { true }, versions = index) { origin, _, rejected ->
            assertEquals(qq, origin.track)
            assertEquals(setOf("lower"), rejected.variants)
            audio(origin)
        }
        val qqOrigin = PlaybackOrigin(qq, PlaybackAttempt.Plugin)
        val result = routing.resolve(netease, settings, alternates = true, retry = qqOrigin,
            rejected = mapOf(qqOrigin to RejectedAudio(variants = setOf("lower"))), exhausted = setOf(PlaybackOrigin(netease)))
        assertEquals(qqOrigin.track, result.origin.track)
        assertEquals(qqOrigin.attempt, result.origin.attempt)
        assertEquals(audioResourceIdentity(result.audio), result.origin.resourceIdentity)
    }

    @Test fun officialRetryKeepsItsExplicitSourceMode() = runBlocking {
        val officialPreference = settings.copy(sourceMode = PlaybackSourceMode.Official)
        val seenPreferences = mutableListOf<PlaybackPreference>()
        val routing = fixtureRouting({ listOf(MusicProvider.Netease, MusicProvider.QQ) }, { true }) { origin, preference, _ ->
            seenPreferences += preference
            audio(origin).copy(preference = preference)
        }

        val result = routing.resolve(netease, officialPreference, alternates = false,
            retry = PlaybackOrigin(qq, PlaybackAttempt.Plugin))

        assertEquals(listOf(officialPreference), seenPreferences)
        assertEquals(officialPreference, result.preference)
    }

    @Test fun retryWithResourceIdentityCannotFallBackToAnotherPlatformOrMediaResource() = runBlocking {
        val targetAudio = audio(PlaybackOrigin(qq, PlaybackAttempt.Plugin)).audio
        val requiredIdentity = audioResourceIdentity(targetAudio)
        val context = PlaybackRequestContext("resource-1", "slot-1", "request-1")
        val seen = mutableListOf<PlaybackOrigin>()
        val routing = fixtureRouting(
            platformOrder = { listOf(MusicProvider.Netease, MusicProvider.QQ) },
            usable = { true },
            stream = { origin, preference, _ ->
                seen += origin
                val wrongAsset = if (origin.track.playbackProvider == MusicProvider.QQ) {
                    targetAudio.copy(fileId = "different-qq-asset")
                } else {
                    audio(origin).audio.copy(fileId = "different-platform-asset")
                }
                ResolvedPlayback(origin, wrongAsset, preference = preference)
            },
        )

        val failure = runCatching {
            routing.resolve(netease, settings, alternates = true,
                retry = PlaybackOrigin(qq, PlaybackAttempt.Plugin, resourceIdentity = requiredIdentity),
                requestContext = context)
        }.exceptionOrNull()

        assertTrue(failure is PlaybackResolutionFailure)
        assertEquals(listOf(qq.id), seen.map { it.track.id })
        assertEquals(context, seen.single().requestContext)
    }

    @Test fun anotherVersionOnTheSamePlatformCanPlayWhenTheFirstOnlyOffersPreview() = runBlocking {
        val index = PlaybackVersionIndex()
        val differentQqId = qq.copy(id = "qq:second")
        index.remember(netease, listOf(qq, differentQqId), aggregate = true)
        assertEquals(listOf(qq.id, differentQqId.id), index.candidates(netease, MusicProvider.QQ).map(Track::id))
        val routing = fixtureRouting({ listOf(MusicProvider.Netease, MusicProvider.QQ) }, { true }, versions = index,
            lookup = { _, _ -> error("recordings from the search session were already retained") }) { origin, _, _ ->
            audio(origin, preview = origin.track.id != differentQqId.id)
        }
        val chosen = routing.resolve(netease, settings, alternates = true, aggregatePlayback = true)
        assertEquals(differentQqId.id, chosen.origin.track.id)
    }

    @Test fun officialPlaybackUsesAnISRCOnlyWithTheSameEditionCreditsAndDuration() {
        val original = netease.copy(isrc = "TW-A53-03-00003")
        val reissue = qq.copy(album = "杰伦金曲", isrc = "TWA530300003")
        assertTrue(PlaybackIdentity.matches(original, reissue))
        assertFalse(PlaybackIdentity.matches(original, reissue.copy(artist = "翻唱者")))
        assertFalse(PlaybackIdentity.matches(original, reissue.copy(title = "晴天 (Live)")))
        assertFalse(PlaybackIdentity.matches(original, reissue.copy(duration = 190_000)))
        assertFalse(PlaybackIdentity.matches(original, qq.copy(isrc = "TWA530300004")))
    }

    @Test fun pluginHttpFailureDoesNotResetItsBudgetWithNewRequestIds() {
        val first = audio(PlaybackOrigin(qq, requestContext = PlaybackRequestContext("a", "slot", "1")))
        val next = audio(first.origin.copy(requestContext = PlaybackRequestContext("b", "slot", "2")))
        val initial = StreamRecovery()
        val retry = requireNotNull(initial.afterPluginHttpFailure(first, 403))
        assertTrue(retry.refreshAddress)
        assertNull(retry.state.afterPluginHttpFailure(next, 403))
        assertNull(retry.state.afterPluginHttpFailure(next, 503))
        for (code in listOf(0, 400, 401, 429, 451)) assertNull(initial.afterPluginHttpFailure(first, code))
    }

    @Test fun officialRecoveryRefreshesAnExpiredAddressOnlyOnceBeforeExcludingIt() {
        val original = audio(PlaybackOrigin(netease))
        val refresh = requireNotNull(StreamRecovery().afterFailure(original, refresh = true))
        assertTrue(refresh.refreshAddress)
        assertTrue(refresh.state.rejected.values.single().variants.isEmpty())
        val retry = requireNotNull(refresh.state.afterFailure(original, refresh = true))
        assertFalse(retry.refreshAddress)
        assertEquals(original.origin, retry.state.target)
        assertTrue(retry.state.rejected.values.single().variants.isNotEmpty())
        assertNull(requireNotNull(retry.state.afterFailure(original, true)).state.target)
    }

    @Test fun officialRecoveryRestoresThePreferenceSnapshotInsteadOfTheCurrentMode() {
        val resolvedPreference = PlaybackPreference(AudioQuality.HiRes, highest = true, exact = true,
            sourceMode = PlaybackSourceMode.Official, preferSpatialAudio = true)
        val currentPreference = settings.copy(sourceMode = PlaybackSourceMode.ThirdParty)
        val stream = audio(PlaybackOrigin(netease)).copy(preference = resolvedPreference)

        val recovery = requireNotNull(StreamRecovery().afterFailure(stream, refresh = true)).state

        assertEquals(resolvedPreference, recovery.playbackPreference)
        assertEquals(resolvedPreference, recovery.playbackPreferenceOr(currentPreference))
    }

    @Test fun thirdPartyRecoveryRestoresThePreferenceSnapshotAndKeepsItsExactSource() {
        val resolvedPreference = PlaybackPreference(AudioQuality.Lossless, highest = false,
            sourceMode = PlaybackSourceMode.ThirdParty)
        val currentPreference = settings.copy(sourceMode = PlaybackSourceMode.Official)
        val origin = PlaybackOrigin(netease, PlaybackAttempt.Custom, scriptId = "source-a",
            customProvider = MusicProvider.QQ, requestedQuality = resolvedPreference.quality,
            requestedToken = "lossless")
        val stream = audio(origin).copy(preference = resolvedPreference)

        val recovery = requireNotNull(StreamRecovery().afterFailure(stream, refresh = true)).state

        assertEquals(resolvedPreference, recovery.playbackPreference)
        assertEquals(resolvedPreference, recovery.playbackPreferenceOr(currentPreference))
        assertEquals(origin, recovery.customTarget)
    }

    @Test fun pluginRenewalCannotReuseAnOlderAccountFingerprint() {
        val original = PlaybackAccount("account", "old")
        assertFalse(original.acceptsResolution(MusicProvider.QQ, PlaybackAccount("account", "renewed")))
        assertFalse(original.acceptsResolution(MusicProvider.QQ, PlaybackAccount("another", "renewed")))
        assertFalse(original.acceptsResolution(MusicProvider.Qishui, PlaybackAccount("account", "renewed")))
    }

    @Test fun failedCustomPlaybackKeepsItsExactPinAndNeverCreatesAnOfficialRetry() {
        val origin = PlaybackOrigin(
            netease, PlaybackAttempt.Custom, scriptId = "source-a", customProvider = MusicProvider.QQ,
            matchedTrackId = "qq:matched", requestedQuality = AudioQuality.HiRes,
            requestedToken = "flac24bit", verifiedQuality = AudioQuality.HiRes,
            customPlatforms = listOf(MusicProvider.QQ),
        )
        val failedAudio = audio(origin).audio.copy(
            sourceId = "source-a", sourcePlatform = "tx", matchedTrackId = "qq:matched",
            sourceRevision = "revision-1", requestedQuality = AudioQuality.HiRes,
            requestedToken = "flac24bit",
        )
        val first = requireNotNull(StreamRecovery().afterFailure(ResolvedPlayback(origin, failedAudio), refresh = true))
        assertNull(first.state.target)
        assertEquals(origin, first.state.customTarget)
        assertFalse(first.refreshAddress)
        assertNull(first.state.afterFailure(ResolvedPlayback(origin, failedAudio), refresh = false))
    }

    @Test fun authorizationResumeRecreatesTheExactPendingCustomResourceWithoutReadingAnOldStream() {
        val resume = SourceResume("source-a", SourceResumeKind.Playback, netease.id, MusicProvider.QQ,
            AudioQuality.HiRes, "flac24bit", resourceDiscovery = false)
        val selection = requireNotNull(resume.playbackSelection())
        assertEquals(PlaybackSelection.Script("source-a", MusicProvider.QQ, AudioQuality.HiRes, "flac24bit"), selection)
        assertEquals(CustomSourcePin("source-a", MusicProvider.QQ, AudioQuality.HiRes, "flac24bit"),
            CustomSourcePin.from(selection))
    }

    @Test fun authorizationResumeBeforeTokenDiscoveryRemainsSourcePinnedWithoutInventingAToken() {
        val resume = SourceResume("source-a", SourceResumeKind.Playback, netease.id, MusicProvider.QQ,
            AudioQuality.Standard, requestedToken = null, resourceDiscovery = true)
        val selection = requireNotNull(resume.playbackSelection())
        assertEquals(PlaybackSelection.Script("source-a", MusicProvider.QQ, AudioQuality.Standard, null,
            resourceDiscovery = true), selection)
        assertNull(CustomSourcePin.from(selection))
    }

    @Test fun delayedAuthorizationResumeCannotHijackANewerRequestForTheSameSong() {
        val resourceId = "resource-1"
        val slotId = "slot-1"
        val stale = SourceResume(
            sourceId = "source-a", kind = SourceResumeKind.Playback, trackId = netease.id,
            customProvider = MusicProvider.QQ, requestedQuality = AudioQuality.HiRes,
            requestedToken = "flac24bit", resourceIdentity = "old-resource",
            requestContext = PlaybackRequestContext(resourceId, slotId, "request-old"),
        )
        val current = stale.copy(
            sourceId = "source-b", customProvider = MusicProvider.Netease,
            requestedToken = "lossless", resourceIdentity = "current-resource",
            requestContext = PlaybackRequestContext(resourceId, slotId, "request-current"),
        )

        assertFalse(stale.matchesPlaybackContext(netease.id, resourceId, slotId, "request-current"))
        assertFalse(stale.matchesPlaybackContext(netease.id, resourceId, "slot-next", "request-old"))
        assertTrue(current.matchesPlaybackContext(netease.id, resourceId, slotId, "request-current"))
        assertEquals(PlaybackSelection.Script("source-b", MusicProvider.Netease, AudioQuality.HiRes,
            "lossless", resourceIdentity = "current-resource"), current.playbackSelection())
    }

    @Test fun authorizationResumeRequiresKnownCurrentGenerationForSameSongAndQueueSlot() {
        val resourceId = "resource-same-item"
        val slotId = "slot-same-item"
        val oldEvent = SourceResume(
            sourceId = "source-old",
            kind = SourceResumeKind.Playback,
            trackId = netease.id,
            customProvider = MusicProvider.QQ,
            requestedQuality = AudioQuality.HiRes,
            resourceIdentity = "old-pin",
            requestContext = PlaybackRequestContext(resourceId, slotId, "generation-old"),
        )
        val currentEvent = oldEvent.copy(
            sourceId = "source-current",
            customProvider = MusicProvider.Netease,
            resourceIdentity = "current-pin",
            requestContext = PlaybackRequestContext(resourceId, slotId, "generation-current"),
        )

        assertFalse(oldEvent.matchesPlaybackContext(netease.id, resourceId, slotId, latestRequestId = null))
        assertFalse(oldEvent.matchesPlaybackContext(netease.id, resourceId, slotId, "generation-current"))
        assertTrue(currentEvent.matchesPlaybackContext(netease.id, resourceId, slotId, "generation-current"))
    }

    @Test fun equalVerifiedQualityFavorsOfficialAndFailedOptionsCannotWin() {
        fun option(name: String, selection: PlaybackSelection, quality: AudioQuality, error: String? = null) =
            PlaybackSourceOption(name, selection, PlaybackResourceFacts(MusicProvider.QQ, null, DetectedQuality(quality),
                "audio/flac", 10_000L, 120L, verifiedQuality = quality), error)
        val official = option("official", PlaybackSelection.Platform(MusicProvider.QQ, AudioQuality.Lossless), AudioQuality.Lossless)
        val same = option("script", PlaybackSelection.Script("a"), AudioQuality.Lossless)
        val better = option("script 2", PlaybackSelection.Script("b"), AudioQuality.HiRes)
        assertEquals(official, bestPlaybackSource(listOf(same, official, better.copy(error = "unavailable"))))
        assertEquals(better, bestPlaybackSource(listOf(official, better)))
    }

    @Test fun rejectsPrivateCloudCrossPlatformAndUnverifiedCustomPlayback() = runBlocking {
        val index = PlaybackVersionIndex()
        val cloud = netease.copy(privateCloud = true, cloudAccount = "owner")
        index.remember(cloud, listOf(qq), aggregate = true)
        assertNull(index.version(cloud, MusicProvider.QQ))
        var customAudio = audio(PlaybackOrigin(netease)).audio.copy(
            sourceId = "script", sourcePlatform = "wy", matchedTrackId = netease.id,
            sourceRevision = "revision-1", requestedQuality = AudioQuality.Standard,
            requestedToken = "128k",
        )
        val routing = fixtureRouting({ MusicProvider.legacyIds }, { true }, versions = index) { origin, preference, _ ->
            ResolvedPlayback(origin, customAudio, preference = preference)
        }
        customAudio = customAudio.copy(preview = true)
        assertTrue(runCatching { routing.custom(netease, "script", settings) }
            .exceptionOrNull() is TrackUnavailable)
        customAudio = audio(PlaybackOrigin(netease), duration = 45_000).audio.copy(
            sourceId = "script", sourcePlatform = "wy", matchedTrackId = netease.id,
            sourceRevision = "revision-1", requestedQuality = AudioQuality.Standard,
            requestedToken = "128k",
        )
        assertTrue(runCatching { routing.custom(netease, "script", settings) }
            .exceptionOrNull() is TrackUnavailable)
        assertTrue(runCatching { routing.official(cloud, MusicProvider.Netease, settings) }
            .exceptionOrNull() is TrackUnavailable)
        assertFalse(PlaybackIdentity.matches(netease, qq.copy(title = "晴天 (Live)")))
        assertFalse(PlaybackDuration.matches(900, 25))
    }
}
