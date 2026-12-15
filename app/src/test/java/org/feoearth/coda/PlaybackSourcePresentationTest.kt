package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackSourcePresentationTest {
    private fun available(
        sourceId: String,
        provider: MusicProvider,
        quality: AudioQuality,
        sampleRate: Int,
        bitDepth: Int,
        token: String,
        requestedQuality: AudioQuality = quality,
    ): PlaybackSourceOption {
        val identity = "$sourceId:${provider.name}:$sampleRate:$bitDepth:$token"
        val facts = PlaybackResourceFacts(
            platform = provider,
            scriptId = sourceId.takeUnless { it.startsWith(PlaybackSourceQueryTree.OFFICIAL_SOURCE_PREFIX) },
            quality = DetectedQuality(quality, bitrate = 1_000_000, mime = "audio/flac",
                sampleRate = sampleRate, bitDepth = bitDepth, channels = 2),
            mime = "audio/flac",
            bytes = 20_000_000,
            responseMs = 80,
            sampleRate = sampleRate,
            bitDepth = bitDepth,
            channels = 2,
            durationMs = 240_000,
            sourceId = sourceId,
            sourcePlatform = CustomSourceScript.platform(provider),
            matchedTrackId = "matched-track",
            requestedQuality = requestedQuality,
            requestedToken = token,
            verifiedQuality = quality,
            resourceIdentity = identity,
        )
        val selection = if (sourceId.startsWith(PlaybackSourceQueryTree.OFFICIAL_SOURCE_PREFIX)) {
            PlaybackSelection.Platform(provider, quality)
        } else {
            PlaybackSelection.Script(sourceId, provider, requestedQuality, token)
        }
        return PlaybackSourceOption(sourceId, selection, facts, requestedQuality = requestedQuality)
    }

    private fun failure(
        sourceId: String,
        title: String,
        provider: MusicProvider,
        quality: AudioQuality?,
        state: PlaybackSourceState,
        error: String,
    ) = PlaybackSourceOption(
        title = title,
        selection = if (sourceId.startsWith(PlaybackSourceQueryTree.OFFICIAL_SOURCE_PREFIX)) {
            PlaybackSelection.Platform(provider, quality)
        } else {
            PlaybackSelection.Script(sourceId, provider, quality)
        },
        error = error,
        state = state,
        requestedQuality = quality,
    )

    @Test fun failedTiersRemainVisibleButOnlyVerifiedMediaCanBecomeBest() {
        val sourceId = "custom-source"
        val highRate = available(sourceId, MusicProvider.QQ, AudioQuality.HiRes, 192_000, 24, "hires-192",
            requestedQuality = AudioQuality.Lossless)
        val lowerRate = available(sourceId, MusicProvider.QQ, AudioQuality.Lossless, 96_000, 16, "lossless",
            requestedQuality = AudioQuality.HiRes)
        val failedPlatform = failure(sourceId, "自定义音源", MusicProvider.Netease, AudioQuality.Lossless,
            PlaybackSourceState.Failed, "连接超时；服务端返回错误")
        val generation = PlaybackSourceGeneration("track-1", 1)
        val tree = PlaybackSourceQueryTree.seed(generation,
            listOf(lowerRate, failedPlatform, highRate), listOf(MusicProvider.QQ, MusicProvider.Netease))

        val group = tree.sources.single()
        assertEquals("custom-source", group.id)
        assertFalse(group.official)
        assertEquals(listOf(MusicProvider.QQ, MusicProvider.Netease), group.platforms.map { it.platform })
        assertEquals(listOf(lowerRate, highRate).map { it.facts?.resourceIdentity },
            group.platforms.first().rows.map { it.option.facts?.resourceIdentity })
        assertEquals(highRate.facts?.resourceIdentity, bestPlaybackSource(tree.options())?.facts?.resourceIdentity)
        val failure = group.platforms.last().rows.single().option
        assertEquals("查询失败", failure.statusLabel())
        assertEquals("连接超时；服务端返回错误", failure.error)
        assertTrue(failure.canQuery)
    }

    @Test fun activeLoadingAndRateLimitCountdownAreCompactProgressNotFailureRows() {
        val sourceId = "custom-source"
        val loading = PlaybackSourceOption(
            "自定义音源", PlaybackSelection.Script(sourceId, MusicProvider.Netease),
            error = "正在查询…", state = PlaybackSourceState.Loading,
        )
        val rateLimited = failure(sourceId, "自定义音源", MusicProvider.QQ, AudioQuality.Lossless,
            PlaybackSourceState.RateLimited, "服务限流，3 秒后自动重试")
        val tree = PlaybackSourceQueryTree.seed(PlaybackSourceGeneration("track-1", 2),
            listOf(loading, rateLimited), listOf(MusicProvider.Netease, MusicProvider.QQ))

        assertEquals(2, tree.sources.single().platforms.size)
        val retry = tree.platform(sourceId, MusicProvider.QQ)!!.rows.single().option
        assertTrue(retry.isWaitingForRetry())
        assertEquals("请求受限", retry.statusLabel())
        assertEquals("服务限流，3 秒后自动重试", retry.error)
        assertEquals("查询中", tree.options().first().statusLabel())
        assertFalse(tree.canQueryRemaining())
    }

    @Test fun timedOutTokenTransitionsThroughRetryAndSettlesWithoutDroppingSiblingState() {
        val sourceId = "custom-source"
        val retryToken = "retry-token"
        val siblingToken = "sibling-token"
        val existingResource = available(sourceId, MusicProvider.QQ, AudioQuality.Lossless,
            96_000, 16, "existing-token")
        val genericLoading = PlaybackSourceOption(
            "自定义音源", PlaybackSelection.Script(sourceId, MusicProvider.QQ),
            error = "正在查找可用资源…", state = PlaybackSourceState.Loading,
        )
        fun tokenRequest(token: String, state: PlaybackSourceState, error: String) = PlaybackSourceOption(
            "自定义音源", PlaybackSelection.Script(sourceId, MusicProvider.QQ, AudioQuality.Lossless, token),
            error = error, state = state, requestedQuality = AudioQuality.Lossless,
        )
        val siblingProgress = tokenRequest(siblingToken, PlaybackSourceState.Loading, "正在查询同档 token…")
        val generation = PlaybackSourceGeneration("track-1", 20)
        val initial = PlaybackSourceQueryTree.seed(generation,
            listOf(existingResource, genericLoading, siblingProgress), listOf(MusicProvider.QQ))
        val timeoutWait = tokenRequest(retryToken, PlaybackSourceState.Timeout, "请求超时，稍后重试")
        val waiting = initial.mergeRows(generation, sourceId, MusicProvider.QQ, listOf(timeoutWait))
        assertEquals(2, waiting.options().count { it.state == PlaybackSourceState.Loading || it.isWaitingForRetry() })
        assertEquals("请求超时，稍后重试", waiting.options().single { it.isWaitingForRetry() }.error)
        assertTrue(waiting.platform(sourceId, MusicProvider.QQ)!!.rows.none {
            it.option.state == PlaybackSourceState.Loading &&
                (it.option.selection as? PlaybackSelection.Script)?.token == null
        })

        val activeRetry = tokenRequest(retryToken, PlaybackSourceState.Loading, "正在重试请求…")
        val retrying = waiting.mergeRows(generation, sourceId, MusicProvider.QQ, listOf(activeRetry))
        assertFalse(retrying.options().any { it.isWaitingForRetry() })
        assertEquals(2, retrying.options().count { it.state == PlaybackSourceState.Loading })
        assertTrue(retrying.options().any { it.error == "正在重试请求…" })

        val retrySuccess = available(sourceId, MusicProvider.QQ, AudioQuality.Lossless,
            192_000, 24, retryToken)
        val succeeded = retrying.mergeRows(generation, sourceId, MusicProvider.QQ,
            listOf(activeRetry, retrySuccess))
        val succeededRows = succeeded.platform(sourceId, MusicProvider.QQ)!!.rows
        assertEquals(2, succeededRows.count { it.option.statusLabel() == "已验证" })
        assertEquals(1, succeededRows.count { it.option.statusLabel() == "查询中" })
        assertFalse(succeededRows.any { it.option.isWaitingForRetry() })
        assertTrue(succeededRows.any { it.option.facts?.resourceIdentity == existingResource.facts?.resourceIdentity })
        assertTrue(succeededRows.any {
            (it.option.selection as? PlaybackSelection.Script)?.token == siblingToken &&
                it.option.state == PlaybackSourceState.Loading
        })
        assertTrue(succeededRows.none {
            (it.option.selection as? PlaybackSelection.Script)?.token == retryToken &&
                (it.option.state == PlaybackSourceState.Timeout || it.option.state == PlaybackSourceState.Loading)
        })

        val finalFailure = tokenRequest(retryToken, PlaybackSourceState.Timeout, "请求超时")
        val failed = waiting.mergeRows(generation, sourceId, MusicProvider.QQ,
            listOf(timeoutWait, finalFailure))
        val failedRows = failed.platform(sourceId, MusicProvider.QQ)!!.rows
        assertEquals(1, failedRows.count { it.option.statusLabel() == "查询中" })
        assertFalse(failedRows.any { it.option.isWaitingForRetry() })
        assertEquals("请求超时", failedRows.single { it.option.statusLabel() == "查询超时" }.option.error)
        assertTrue(failedRows.any { it.option.facts?.resourceIdentity == existingResource.facts?.resourceIdentity })
        assertTrue(failedRows.any {
            (it.option.selection as? PlaybackSelection.Script)?.token == siblingToken &&
                it.option.state == PlaybackSourceState.Loading
        })
    }

    @Test fun inconsistentAvailableStateIsDiagnosedInsteadOfSilentlyPromotedOrDiscarded() {
        val conflict = PlaybackSourceOption(
            title = "自定义音源",
            selection = PlaybackSelection.Script("custom-source", MusicProvider.QQ, AudioQuality.Lossless),
            error = "资源校验返回错误",
            state = PlaybackSourceState.Available,
            requestedQuality = AudioQuality.Lossless,
        )
        val tree = PlaybackSourceQueryTree.seed(PlaybackSourceGeneration("track-1", 4),
            listOf(conflict), listOf(MusicProvider.QQ))

        assertEquals("不可用", tree.options().single().statusLabel())
        assertNull(bestPlaybackSource(tree.options()))
        assertNull(tree.options().single().downloadOption())
        val original = tree.platform("custom-source", MusicProvider.QQ)!!.rows.single().option
        assertEquals(PlaybackSourceState.Available, original.state)
        assertEquals("资源校验返回错误", original.error)
        assertNull(original.facts)
    }

    @Test fun currentPlaybackMarkerUsesResourceIdentityBeforeFallingBackToQuality() {
        val current = available("custom-source", MusicProvider.QQ, AudioQuality.HiRes,
            192_000, 24, "hires-192")
        val sameTierDifferentResource = available("custom-source", MusicProvider.QQ, AudioQuality.Lossless,
            96_000, 16, "lossless", requestedQuality = AudioQuality.HiRes)
        val actual = requireNotNull(current.facts)

        assertTrue(current.matchesCurrentPlayback(actual))
        assertFalse(sameTierDifferentResource.matchesCurrentPlayback(actual))

        val noIdentity = current.copy(facts = actual.copy(resourceIdentity = null))
        assertTrue(noIdentity.matchesCurrentPlayback(actual.copy(resourceIdentity = null)))
        assertFalse(noIdentity.matchesCurrentPlayback(actual.copy(local = true)))
    }

    @Test fun sameQualityResourcesWithDifferentSpecificationsRemainSeparateRows() {
        val lower = available("custom-source", MusicProvider.QQ, AudioQuality.Lossless,
            44_100, 16, "lossless-44")
        val higher = available("custom-source", MusicProvider.QQ, AudioQuality.Lossless,
            96_000, 24, "lossless-96")
        val tree = PlaybackSourceQueryTree.seed(PlaybackSourceGeneration("track-1", 5),
            listOf(lower, higher), listOf(MusicProvider.QQ))

        val resources = tree.options()
        assertEquals(2, resources.size)
        assertEquals(setOf(96_000, 44_100), resources.map { it.facts?.sampleRate }.toSet())
        assertEquals(setOf(24, 16), resources.map { it.facts?.bitDepth }.toSet())
        assertEquals(96_000, bestPlaybackSource(resources)?.facts?.sampleRate)
    }
}
