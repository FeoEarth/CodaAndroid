package org.feoearth.coda

import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class PlaybackSourceQueryTest {
    private fun pending(
        source: String = "source-a", platform: MusicProvider = MusicProvider.QQ, quality: AudioQuality?,
    ) = PlaybackSourceOption(
        source, PlaybackSelection.Script(source, platform, quality), error = "正在查询…",
        state = PlaybackSourceState.Loading, requestedQuality = quality,
    )

    @Test fun onlyExplicitlyIncludedSourcesCanStartDetailedQueries() = runBlocking {
        val track = Track("qq:1", "A", "B")
        val requests = mutableListOf<PlaybackSelection?>()
        val coordinator = PlaybackSourceQueryCoordinator(track, PlaybackSourceGeneration(track.id, 1), 77) { query ->
            requests += query.detail
            PlaybackSourceQueryResponse(emptyList())
        }
        val inventory = listOf(pending("free", quality = null), pending("metered", quality = null),
            pending("metered", MusicProvider.Kugou, null))
        val allowed = comparisonEntries(inventory, setOf("metered"))
        assertTrue(requests.isEmpty())
        coordinator.queryInitial(inventory) {}
        assertTrue(requests.isEmpty())
        assertEquals(1, allowed.size)
        coordinator.queryRemaining(excluded = setOf("metered")) {}
        assertEquals(listOf(PlaybackSelection.Script("free", MusicProvider.QQ)), requests)
    }

    private fun available(
        source: String = "source-a", platform: MusicProvider = MusicProvider.QQ,
        request: AudioQuality?, actual: AudioQuality = request ?: AudioQuality.Lossless,
    ): PlaybackSourceOption {
        val token = when (request) {
            AudioQuality.Standard -> "128k"
            AudioQuality.Higher, AudioQuality.Extra -> "320k"
            AudioQuality.Lossless -> "flac"
            AudioQuality.HiRes -> "flac24bit"
            else -> null
        }
        return PlaybackSourceOption(
        source, PlaybackSelection.Script(source, platform, request, token),
        facts = PlaybackResourceFacts(
            platform, source, DetectedQuality(actual), "audio/flac", 1_000L, 4L,
            sourceId = source, sourcePlatform = CustomSourceScript.platform(platform),
            requestedQuality = request, verifiedQuality = actual, requestedToken = token,
        ),
        state = PlaybackSourceState.Available, requestedQuality = request,
    )
    }

    @Test fun rowIdentityIsSourcePlatformAndRequestedTierNotTheReturnedTier() {
        val row = available(request = AudioQuality.Lossless, actual = AudioQuality.HiRes)
        assertEquals(PlaybackSourceRowKey("source-a", MusicProvider.QQ, AudioQuality.Lossless, "flac"), row.queryRowKey())
        assertNotEquals(row.queryRowKey(), available(source = "source-b", request = AudioQuality.Lossless).queryRowKey())
        assertNotEquals(row.queryRowKey(), available(platform = MusicProvider.Netease, request = AudioQuality.Lossless).queryRowKey())
        assertNotEquals(row.queryRowKey(), available(request = AudioQuality.HiRes, actual = AudioQuality.HiRes).queryRowKey())
        assertEquals(AudioQuality.Lossless, row.facts?.requestedQuality)
        assertEquals(AudioQuality.HiRes, row.facts?.verifiedQuality)
    }

    @Test fun exactTokenIsSentWithProbeAndManualSwitchCommands() {
        val option = available(request = AudioQuality.Lossless)
        val selection = requireNotNull(option.exactCustomSelection())
        assertEquals("flac", selection.token)
        assertEquals("flac", CustomSourcePin.from(selection)?.token)
        val controls = java.io.File("src/main/java/org/feoearth/coda/PlaybackSourceControls.kt").readText()
        assertTrue(controls.contains("putString(\"source-token\", detail.token)"))
        assertTrue(controls.contains("putBoolean(\"source-resource-discovery\", detail.resourceDiscovery)"))
        assertTrue(controls.contains("putString(\"source-token\", selection.token)"))
        assertTrue(controls.contains("putBoolean(\"source-resource-discovery\", selection.resourceDiscovery)"))
        val options = java.io.File("src/main/java/org/feoearth/coda/PlaybackSourceOptions.kt").readText()
        assertTrue(options.contains("getBoolean(\"source-resource-discovery\")"))
    }

    @Test fun aVerifiedHigherTierDoesNotRewriteTheRequestedTierInTheCustomPin() {
        val row = available(request = AudioQuality.Lossless, actual = AudioQuality.HiRes)
        val selection = requireNotNull(row.exactCustomSelection())
        val pin = requireNotNull(CustomSourcePin.from(selection))

        assertEquals(PlaybackSelection.Script("source-a", MusicProvider.QQ, AudioQuality.Lossless, "flac"), selection)
        assertEquals(CustomSourcePin("source-a", MusicProvider.QQ, AudioQuality.Lossless, "flac"), pin)
        assertEquals(AudioQuality.HiRes, row.facts?.verifiedQuality)
    }

    @Test fun outOfOrderPartialResultsStayGroupedAndLeaveUnfinishedRowsLoading() {
        val rows = listOf(
            pending(platform = MusicProvider.Netease, quality = AudioQuality.Standard),
            pending(platform = MusicProvider.QQ, quality = AudioQuality.Standard),
            pending(platform = MusicProvider.QQ, quality = AudioQuality.Lossless),
            pending(platform = MusicProvider.QQ, quality = AudioQuality.HiRes),
        )
        val generation = PlaybackSourceGeneration("track-a", 9)
        var tree = PlaybackSourceQueryTree.seed(generation, rows, listOf(MusicProvider.Netease, MusicProvider.QQ))
        tree = tree.mergeRows(generation, "source-a", MusicProvider.QQ,
            listOf(available(platform = MusicProvider.QQ, request = AudioQuality.Lossless)))
        tree = tree.mergeRows(generation, "source-a", MusicProvider.Netease,
            listOf(available(platform = MusicProvider.Netease, request = AudioQuality.Standard)))

        val source = tree.sources.single()
        assertEquals(listOf(MusicProvider.Netease, MusicProvider.QQ), source.platforms.map { it.platform })
        assertEquals(listOf(AudioQuality.HiRes, AudioQuality.Lossless, AudioQuality.Standard),
            source.platforms.last().rows.map { it.key.requestedQuality })
        assertEquals(PlaybackSourceState.Loading, source.platforms.last().rows.first().option.state)
        assertEquals(PlaybackSourceState.Available, source.platforms.last().rows[1].option.state)
        assertEquals(PlaybackSourceState.Loading, source.platforms.last().rows.last().option.state)
        assertEquals(4, tree.rows().size)
    }

    @Test fun duplicateSuccessAndFailureForOneRequestCollapseToTheVerifiedSuccess() {
        val generation = PlaybackSourceGeneration("track-a", 3)
        val tree = PlaybackSourceQueryTree.seed(generation,
            listOf(pending(quality = AudioQuality.Lossless)), listOf(MusicProvider.QQ))
        val duplicateFailure = PlaybackSourceOption(
            "source-a", PlaybackSelection.Script("source-a", MusicProvider.QQ, AudioQuality.Lossless, "flac"),
            error = "暂无匹配结果", state = PlaybackSourceState.NoMatch, requestedQuality = AudioQuality.Lossless,
        )
        val merged = tree.mergeRows(generation, "source-a", MusicProvider.QQ,
            listOf(duplicateFailure, available(request = AudioQuality.Lossless)))
        val rows = merged.platform("source-a", MusicProvider.QQ)!!.rows
        assertEquals(1, rows.size)
        assertEquals(PlaybackSourceState.Available, rows.single().option.state)
        assertEquals(AudioQuality.Lossless, rows.single().key.requestedQuality)
    }

    @Test fun exactTierArrivalReplacesTheGenericLoadingPlaceholder() {
        val generation = PlaybackSourceGeneration("track-a", 4)
        val tree = PlaybackSourceQueryTree.seed(generation,
            listOf(pending(quality = null)), listOf(MusicProvider.QQ))

        val merged = tree.mergeRows(generation, "source-a", MusicProvider.QQ,
            listOf(available(request = AudioQuality.Lossless)))

        assertEquals(listOf(AudioQuality.Lossless), merged.platform("source-a", MusicProvider.QQ)!!
            .rows.map { it.key.requestedQuality })
        assertTrue(merged.rows().none { it.option.state == PlaybackSourceState.Loading })
    }

    @Test fun timeoutStopsOnlyTheAffectedPlatformAndDoesNotSpendAnotherRequest() = runBlocking {
        val track = Track("qq:1", "A", "B")
        val source = CustomAudioSource("source-a", "音源 A", null, enabled = true,
            capabilities = mapOf("tx" to listOf("128k", "320k", "flac", "flac24bit"), "wy" to listOf("flac")))
        val rows = customTierRows(track, listOf(source),
            listOf(MusicProvider.QQ, MusicProvider.Netease, MusicProvider.Bodian))
        var calls = 0
        val coordinator = PlaybackSourceQueryCoordinator(track, PlaybackSourceGeneration(track.id, 1), 1) {
            calls++
            throw java.net.SocketTimeoutException()
        }
        var state = PlaybackSourceQuerySnapshot()
        coordinator.queryInitial(rows) { state = it }
        repeat(2) { coordinator.queryRemaining { state = it } }
        val completed = requireNotNull(state.tree).options()
        assertEquals(2, calls)
        val expired = completed.filter { it.state == PlaybackSourceState.Timeout }
        assertEquals(setOf(MusicProvider.QQ, MusicProvider.Netease), expired.mapNotNull(::selectionPlatform).toSet())
        assertEquals(3, completed.count { it.state == PlaybackSourceState.Unqueried })
        assertTrue(expired.all { it.canQuery })
    }

    @Test fun playbackVerifiedAfterEntryPreventsAnotherPaidRequest() = runBlocking {
        val track = Track("qq:1", "A", "B")
        val source = CustomAudioSource("source-a", "音源 A", null, enabled = true,
            capabilities = mapOf("tx" to listOf("128k", "flac")))
        val rows = customTierRows(track, listOf(source), listOf(MusicProvider.QQ))
        val coordinator = PlaybackSourceQueryCoordinator(track, PlaybackSourceGeneration(track.id, 1), 1) {
            error("the decoder has already confirmed the top tier")
        }
        coordinator.queryInitial(rows) {}
        val current = PlaybackResourceFacts(MusicProvider.QQ, source.id, null, null, null, null,
            requestedToken = "flac", verifiedQuality = AudioQuality.Lossless)
        coordinator.queryRemaining(playing = { current }) { error("no extra probe should start") }
    }

    @Test fun restrictedPlatformTierDoesNotHideAnAllowedLowerTier() = runBlocking {
        val track = Track("qq:1", "A", "B")
        val claims = declaredTierRows(MusicProvider.QQ, listOf(
            DetectedQuality(AudioQuality.HiRes, restriction = "会员专享"),
            DetectedQuality(AudioQuality.Lossless, offeredQuality = AudioQuality.Standard)), emptyList())
        assertEquals(AudioQuality.Standard, claims.last().offeredQuality)
        assertNull(bestPlaybackSource(claims, track))
        val requests = mutableListOf<AudioQuality?>()
        val coordinator = PlaybackSourceQueryCoordinator(track, PlaybackSourceGeneration(track.id, 1), 1) {
            requests += it.requestQuality
            PlaybackSourceQueryResponse(emptyList())
        }
        coordinator.queryInitial(claims) {}
        coordinator.queryRemaining(customOnly = false) {}
        assertEquals(listOf(AudioQuality.Lossless), requests)
    }

    @Test fun staleOrCancelledGenerationCannotOverwriteTheCurrentTree() {
        val generation = PlaybackSourceGeneration("track-current", 11)
        val current = PlaybackSourceQueryTree.seed(generation,
            listOf(pending(quality = AudioQuality.HiRes)), listOf(MusicProvider.QQ))
        val lateResult = available(request = AudioQuality.HiRes)
        val unchanged = current.mergeRows(PlaybackSourceGeneration("track-current", 10),
            "source-a", MusicProvider.QQ, listOf(lateResult))
        assertSame(current, unchanged)
        assertSame(current, current.mergeRows(PlaybackSourceGeneration("track-old", 11),
            "source-a", MusicProvider.QQ, listOf(lateResult)))
        assertEquals(PlaybackSourceState.Loading, unchanged.rows().single().option.state)
    }

    @Test fun probeRegistryCancelsOnlySupersededExactQueriesAndKeepsSiblingTiers() {
        val selection = PlaybackSelection.Script("source-a", MusicProvider.QQ)
        val hiresKey = playbackSourceProbeKey("item-1", false, selection, true, AudioQuality.HiRes)
        val losslessKey = playbackSourceProbeKey("item-1", false, selection, true, AudioQuality.Lossless)
        val rerunKey = playbackSourceProbeKey("item-1", false, selection, true, AudioQuality.HiRes, generation = 1L)
        assertNotEquals(hiresKey, losslessKey)
        assertNotEquals(hiresKey, rerunKey)
        assertEquals(hiresKey, playbackSourceProbeKey("item-1", false, selection, true, AudioQuality.HiRes))

        val registry = PlaybackSourceProbeRegistry()
        val oldHires = Job()
        val lossless = Job()
        val latestHires = Job()
        registry.replace(hiresKey, oldHires)
        registry.replace(losslessKey, lossless)
        registry.replace(hiresKey, latestHires)
        assertTrue(oldHires.isCancelled)
        assertFalse(lossless.isCancelled)
        assertFalse(latestHires.isCancelled)
        registry.cancelOtherItems("another-item")
        assertTrue(lossless.isCancelled)
        assertTrue(latestHires.isCancelled)
    }

    @Test fun progressIsScopedToTheExactQueryGenerationAndStopsAfterCancellation() = runBlocking {
        val track = Track("qq:test", "Test", "Artist", duration = 123_000L)
        val row = PlaybackSourceOption("Source", PlaybackSelection.Script("custom", MusicProvider.QQ,
            AudioQuality.HiRes, "flac24bit"), state = PlaybackSourceState.Unqueried,
            requestedQuality = AudioQuality.HiRes)
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        fun coordinator(generation: Long) = PlaybackSourceQueryCoordinator(track,
            PlaybackSourceGeneration(track.id, generation.toInt()), generation) { request ->
            assertEquals(generation, request.queryGeneration)
            calls++
            gate.await()
            PlaybackSourceQueryResponse(listOf(row.copy(state = PlaybackSourceState.NoMatch)))
        }
        val old = coordinator(1)
        val current = coordinator(2)
        var oldState = PlaybackSourceQuerySnapshot()
        var newState = PlaybackSourceQuerySnapshot()
        old.queryInitial(listOf(row)) { oldState = it }
        current.queryInitial(listOf(row)) { newState = it }
        val request = launch(start = CoroutineStart.UNDISPATCHED) { old.queryTier(row) { oldState = it } }
        assertEquals(PlaybackSourceState.Loading, oldState.tree?.options()?.single()?.state)
        old.queryTier(row) { error("a duplicate tap must not begin another request") }
        assertEquals(1, calls)
        request.cancelAndJoin()
        assertEquals(row, oldState.tree?.options()?.single())
        assertEquals(row, newState.tree?.options()?.single())
        gate.complete(Unit)
        current.queryTier(row) { newState = it }
        assertEquals(PlaybackSourceState.NoMatch, newState.tree?.options()?.single()?.state)
        assertEquals(row, oldState.tree?.options()?.single())
        assertEquals(2, calls)
    }

    @Test fun customSourcePinRequiresAndPreservesExactSourcePlatformAndTier() = runBlocking {
        val pin = CustomSourcePin("source-b", MusicProvider.QQ, AudioQuality.HiRes, "flac24bit")
        assertEquals(PlaybackSelection.Script("source-b", MusicProvider.QQ, AudioQuality.HiRes, "flac24bit"), pin.selection())
        assertNull(CustomSourcePin.from(PlaybackSelection.Script("source-b")))

        val track = Track("qq:abc", "晴天", "周杰伦", duration = 240_000)
        val audio = OfficialAudio(
            URI("https://audio.example/verified.flac"), AudioQuality.HiRes, verification = AudioVerification.Verified,
            durationMs = track.duration, sourceId = pin.sourceId, sourcePlatform = "tx",
            matchedTrackId = track.id, sourceRevision = "source-revision",
            requestedQuality = pin.quality, requestedToken = pin.token,
        )
        val seen = mutableListOf<PlaybackOrigin>()
        val routing = fixtureRouting(
            platformOrder = { listOf(MusicProvider.QQ) }, usable = { it == MusicProvider.QQ },
            stream = { origin, preference, _ ->
                seen += origin
                ResolvedPlayback(origin, audio, preference = preference)
            },
        )
        val result = routing.custom(track, pin.sourceId,
            PlaybackPreference(requireNotNull(pin.quality), highest = false, exact = true), pin.platform, pin.token)

        assertEquals(1, seen.size)
        assertEquals(pin.sourceId, seen.single().scriptId)
        assertEquals(pin.platform, seen.single().customProvider)
        assertEquals(pin.token, seen.single().requestedToken)
        assertEquals(pin.sourceId, result.origin.scriptId)
        assertEquals(pin.platform, result.origin.customProvider)
        assertEquals(pin.token, result.audio.requestedToken)
        assertNull(result.accountRevision)
        assertEquals(AudioQuality.HiRes, result.preference?.quality)
        assertTrue(result.preference?.exact == true)
    }

    private fun discovered(token: String, sampleRate: Int, bitDepth: Int): PlaybackSourceOption {
        val track = Track("qq:abc", "晴天", "周杰伦", duration = 240_000)
        val audio = OfficialAudio(
            URI("https://audio.example/verified.flac"), AudioQuality.HiRes,
            bitrate = 1_100_000, verification = AudioVerification.Verified, durationMs = track.duration,
            sourceId = "source-a", sourcePlatform = "tx", matchedTrackId = "matched-song",
            requestedToken = token, requestedQuality = CustomSourceScript.qualityOf(token),
            specification = AudioSpecification("audio/flac", sampleRate, bitDepth, 2),
        )
        val identity = audioResourceIdentity(audio)
        val origin = PlaybackOrigin(track, PlaybackAttempt.Custom, scriptId = "source-a",
            customProvider = MusicProvider.QQ, matchedTrackId = "matched-song", requestedToken = token,
            resourceDiscovery = true, resourceIdentity = identity)
        return PlaybackSourceOption("source-a",
            PlaybackSelection.Script("source-a", MusicProvider.QQ, AudioQuality.HiRes, token,
                resourceDiscovery = true, resourceIdentity = identity),
            facts = ResolvedPlayback(origin, audio).facts(), requestedQuality = AudioQuality.HiRes)
    }

    @Test fun sameVerifiedResourceAcrossDeclaredTokensMergesAndKeepsEveryExactAlias() {
        val first = discovered("flac24bit", 96_000, 24)
        val second = discovered("lossless-plus", 96_000, 24)
        assertEquals(first.facts?.resourceIdentity, second.facts?.resourceIdentity)

        val tree = PlaybackSourceQueryTree.seed(PlaybackSourceGeneration("track-a", 12),
            listOf(first, second), listOf(MusicProvider.QQ))
        val rows = tree.platform("source-a", MusicProvider.QQ)!!.rows
        assertEquals(1, rows.size)
        assertEquals(AudioQuality.HiRes, rows.single().option.facts?.verifiedQuality)
        assertEquals(setOf("flac24bit", "lossless-plus"), rows.single().option.facts?.requestedTokens?.toSet())
        val exact = requireNotNull(rows.single().option.exactCustomSelection())
        assertTrue(exact.resourceDiscovery)
        assertTrue(exact.token in rows.single().option.facts?.requestedTokens.orEmpty())
    }

    @Test fun sameQualityAtDifferentVerifiedMediaSpecificationsRemainsTwoResources() {
        val cd = discovered("hires-a", 96_000, 24)
        val studio = discovered("hires-b", 192_000, 24)
        assertEquals(AudioQuality.HiRes, cd.facts?.verifiedQuality)
        assertEquals(AudioQuality.HiRes, studio.facts?.verifiedQuality)
        assertNotEquals(cd.facts?.resourceIdentity, studio.facts?.resourceIdentity)

        val tree = PlaybackSourceQueryTree.seed(PlaybackSourceGeneration("track-a", 13),
            listOf(cd, studio), listOf(MusicProvider.QQ))
        val rows = tree.platform("source-a", MusicProvider.QQ)!!.rows
        assertEquals(2, rows.size)
        val identities = rows.map { (it.option.selection as PlaybackSelection.Script).resourceIdentity }
        assertEquals(setOf(cd.facts?.resourceIdentity, studio.facts?.resourceIdentity), identities.toSet())
        val optionsSource = java.io.File("src/main/java/org/feoearth/coda/PlaybackSourceOptions.kt").readText()
        assertTrue(optionsSource.contains("putString(\"selected-resource-identity\", selection.resourceIdentity)"))
        assertTrue(optionsSource.contains("getString(\"selected-resource-identity\")"))
    }

}
