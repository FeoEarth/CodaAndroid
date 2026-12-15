// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DownloadResumeIdentityTest {
    private val track = Track("track-1", "歌曲", "歌手", duration = 210_000)
    private val declaredPlatforms = setOf("tx", "wy", "kg")

    @Test
    fun authorizationResumeSelectsOnlyTheMatchingCustomSourceTask() {
        val official = failedTask(id = "official", scope = "qq-account-1")
        val otherSource = failedTask(id = "other-source", sourceId = "source-b")
        val otherPlatform = failedTask(id = "other-platform", provider = MusicProvider.Netease)
        val otherToken = failedTask(id = "other-token", token = "lossless-plus")
        val otherResource = failedTask(id = "other-resource", resourceIdentity = "asset-b")
        val matching = failedTask(id = "matching")

        assertEquals(
            matching,
            select(
                listOf(official, otherSource, otherPlatform, otherToken, otherResource, matching),
                resume(),
            ),
        )
        assertNull(select(listOf(official, otherSource), resume()))
    }

    @Test
    fun sourceOnlyTaskStillMatchesItsPinnedSourceAndPlatform() {
        val sourceOnly = failedTask(
            id = "source-only",
            mode = DownloadSelectionMode.Source,
            token = null,
            resourceIdentity = null,
        )

        assertEquals(sourceOnly, select(sourceOnly, resume()))
        assertNull(select(sourceOnly, resume(provider = MusicProvider.Netease)))
    }

    @Test
    fun providerNullSourceIdOnlyTaskResumesOnlyWithinTheSameSourcesDeclaredPlatforms() {
        val sourceOnly = failedTask(
            id = "source-flexible",
            mode = DownloadSelectionMode.Source,
            provider = null,
            token = null,
            resourceIdentity = null,
        )

        assertEquals(sourceOnly, select(sourceOnly, resume(), setOf("tx")))
        assertNull(select(sourceOnly, resume(sourceId = "source-b"), setOf("tx")))
        assertNull(select(sourceOnly, resume(provider = MusicProvider.Netease), setOf("tx")))
        assertEquals(sourceOnly, select(sourceOnly, resume(provider = MusicProvider.Netease), setOf("tx", "wy")))

        val tokenBound = sourceOnly.copy(selection = sourceOnly.selection.copy(requestedToken = "flac24bit"))
        assertNull(select(tokenBound, resume(token = "lossless-plus"), setOf("tx")))
        assertEquals(tokenBound, select(tokenBound, resume(token = "flac24bit"), setOf("tx")))
    }

    @Test
    fun providerNullSourceIdOnlyGrantRefreshesRevisionWithoutPinningPlatform() {
        val sourceOnly = failedTask(
            id = "source-flexible",
            mode = DownloadSelectionMode.Source,
            provider = null,
            token = null,
            resourceIdentity = null,
        )

        val updated = selectionAfterDownloadResume(
            sourceOnly.selection, resume(), setOf("tx"), "revision-after-grant",
        )
        assertEquals("revision-after-grant", updated?.sourceRevision)
        assertNull(updated?.provider)
        assertNull(selectionAfterDownloadResume(
            sourceOnly.selection, resume(sourceId = "source-b"), setOf("tx"), "bad-revision",
        ))
        assertNull(selectionAfterDownloadResume(
            sourceOnly.selection, resume(provider = MusicProvider.Netease), setOf("tx"), "bad-revision",
        ))
    }

    @Test
    fun exactSelectionCannotResumeWithoutItsOriginalTokenAndResourceIdentity() {
        val exact = failedTask(id = "exact")

        assertNull(select(exact, resume(token = "different-token")))
        assertNull(select(exact, resume(resourceIdentity = "different-asset")))
        assertNull(select(exact, resume(token = null)))
        assertNull(select(exact, resume(resourceIdentity = null)))
    }

    @Test
    fun automaticUnboundUnavailableTaskCanResumeAfterSourceApproval() {
        val automatic = failedTask(
            id = "automatic",
            scope = "qq-account-1",
            sourceId = null,
            provider = null,
            token = null,
            resourceIdentity = null,
            mode = DownloadSelectionMode.Automatic,
        ).copy(status = DownloadStatus.Unavailable)

        assertEquals(automatic, select(automatic, resume()))
        assertNull(select(automatic, resume().copy(trackId = "another-track")))
        assertEquals(
            automatic.selection,
            selectionAfterDownloadResume(automatic.selection, resume(), declaredPlatforms, "revision-after-grant"),
        )
    }

    @Test
    fun exactUnavailableTaskStillRequiresOriginalSourcePlatformTokenAndIdentity() {
        val exact = failedTask(id = "exact-unavailable").copy(status = DownloadStatus.Unavailable)

        assertEquals(exact, select(exact, resume()))
        assertNull(select(exact, resume(provider = MusicProvider.Netease)))
        assertNull(select(exact, resume(token = "other-token")))
        assertNull(select(exact, resume(resourceIdentity = "other-asset")))
    }

    private fun failedTask(
        id: String,
        scope: String = OfflineScope.CUSTOM_SOURCE,
        sourceId: String? = "source-a",
        provider: MusicProvider? = MusicProvider.QQ,
        token: String? = "flac24bit",
        resourceIdentity: String? = "asset-a",
        mode: DownloadSelectionMode = DownloadSelectionMode.Exact,
    ) = DownloadTaskRecord(
        id = id,
        scope = scope,
        track = track,
        requestedQuality = AudioQuality.Lossless,
        alwaysHighest = false,
        selection = DownloadSourceSelection(
            mode = mode,
            sourceId = sourceId,
            provider = provider,
            matchedTrackId = "qq:matched-track-42",
            requestedToken = token,
            resourceIdentity = resourceIdentity,
            actualQuality = AudioQuality.HiRes,
        ),
        status = DownloadStatus.Failed,
    )

    private fun resume(
        sourceId: String = "source-a",
        provider: MusicProvider? = MusicProvider.QQ,
        token: String? = "flac24bit",
        resourceIdentity: String? = "asset-a",
    ) = SourceResume(
        sourceId = sourceId,
        kind = SourceResumeKind.Download,
        trackId = track.id,
        customProvider = provider,
        requestedQuality = AudioQuality.Lossless,
        requestedToken = token,
        resourceIdentity = resourceIdentity,
    )

    private fun select(
        tasks: List<DownloadTaskRecord>,
        resume: SourceResume,
        capabilities: Set<String> = declaredPlatforms,
    ) = selectFailedDownloadTaskForResume(tasks, resume, capabilities)

    private fun select(
        task: DownloadTaskRecord,
        resume: SourceResume,
        capabilities: Set<String> = declaredPlatforms,
    ) = select(listOf(task), resume, capabilities)
}
