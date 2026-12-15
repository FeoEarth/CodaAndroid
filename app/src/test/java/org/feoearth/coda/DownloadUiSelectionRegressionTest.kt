package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadUiSelectionRegressionTest {
    @Test
    fun eachCustomScriptHasOneTopLevelEntryAndOnlyDiscoveredPlatformsInItsDetail() {
        val options = listOf(
            option("script-a", "來源 A", MusicProvider.QQ, AudioQuality.Lossless, "a-qq-lossless"),
            option("script-a", "來源 A", MusicProvider.Netease, AudioQuality.HiRes, "a-netease-hires"),
            option("script-a", "來源 A", MusicProvider.Netease, AudioQuality.Lossless, "a-netease-lossless"),
            option("script-b", "來源 B", MusicProvider.QQ, AudioQuality.Standard, "b-qq-standard"),
            DownloadProbeOption(
                quality = AudioQuality.Lossless,
                provider = MusicProvider.Netease,
                sourceName = "官方来源",
                resourceIdentity = "official-lossless",
                exactSelectable = true,
            ),
        )

        val groups = tree(options.map { it.row() }).sources
        val custom = groups.filterNot { it.official }
        assertEquals(3, groups.size)
        assertEquals(setOf("script-a", "script-b"), custom.map { it.id }.toSet())
        val scriptA = custom.single { it.id == "script-a" }
        assertEquals("來源 A", scriptA.title)
        assertEquals(listOf(MusicProvider.Netease, MusicProvider.QQ), scriptA.platforms.map { it.platform })
        assertEquals(listOf(AudioQuality.HiRes, AudioQuality.Lossless),
            scriptA.platforms.first().rows.map { it.option.downloadOption()?.quality })
    }

    @Test
    fun preferenceSelectionSearchesAllActualPlatformsAndPinsOnlyTheChosenResource() {
        val options = listOf(
            option("multi-platform", "多平台腳本", MusicProvider.QQ, AudioQuality.Lossless, "qq-lossless"),
            option("multi-platform", "多平台腳本", MusicProvider.Netease, AudioQuality.HiRes, "netease-hires"),
        )

        val choice = chooseDownloadSourceChoice(
            options,
            DownloadQualityPreference(quality = AudioQuality.Lossless, alwaysHighest = true),
        )

        assertNotNull(choice)
        assertEquals(AudioQuality.HiRes, choice!!.option.quality)
        assertEquals(MusicProvider.Netease, choice.selection.provider)
        assertEquals("multi-platform", choice.selection.sourceId)
        assertEquals("netease-hires", choice.selection.resourceIdentity)
        assertEquals(DownloadSelectionMode.Resolved, choice.selection.mode)
    }

    @Test
    fun specifiedTierChoosesMatchingPlatformWithoutSilentCrossTierFallback() {
        val options = listOf(
            option("multi-platform", "多平台腳本", MusicProvider.QQ, AudioQuality.Lossless, "qq-lossless"),
            option("multi-platform", "多平台腳本", MusicProvider.Netease, AudioQuality.HiRes, "netease-hires"),
        )

        val lossless = chooseDownloadSourceChoice(
            options,
            DownloadQualityPreference(quality = AudioQuality.Lossless, alwaysHighest = false),
        )
        assertNotNull(lossless)
        assertEquals(AudioQuality.Lossless, lossless!!.option.quality)
        assertEquals(MusicProvider.QQ, lossless.selection.provider)

        val unavailableMaster = chooseDownloadSourceChoice(
            options,
            DownloadQualityPreference(quality = AudioQuality.Master, alwaysHighest = false),
        )
        assertNull("a source row must not silently fall back to a different tier", unavailableMaster)
    }

    @Test
    fun sourceLevelSelectionKeepsTheWholeScriptRangeDuringPartialDiscovery() {
        val partial = option("multi-platform", "多平台脚本", MusicProvider.QQ, AudioQuality.Lossless, "partial-qq")
        val other = PlaybackSourceOption("多平台脚本",
            PlaybackSelection.Script("multi-platform", MusicProvider.Netease, AudioQuality.HiRes, "hires"),
            state = PlaybackSourceState.Unqueried)
        val group = tree(listOf(partial.row(), other)).sources.single()
        val selection = group.downloadSelection()

        assertEquals(DownloadSelectionMode.Source, selection.mode)
        assertEquals("multi-platform", selection.sourceId)
        assertNull(selection.provider)
        assertNull(selection.requestedToken)
        assertNull(selection.resourceIdentity)
        assertEquals("rev-1", selection.sourceRevision)
    }

    @Test
    fun progressiveTierUpdatesKeepEarlierVerifiedResources() {
        val first = option("script-a", "來源 A", MusicProvider.QQ, AudioQuality.Lossless, "resource-one")
        val second = option("script-a", "來源 A", MusicProvider.QQ, AudioQuality.HiRes, "resource-two")
        val pending = second.row().copy(state = PlaybackSourceState.Loading, facts = null)
        val initial = tree(listOf(first.row(), pending))
        assertEquals(1, initial.options().mapNotNull { it.downloadOption() }.size)
        val final = initial.mergeRows(initial.generation, "script-a", MusicProvider.QQ, listOf(second.row()))
        assertEquals(setOf("resource-one", "resource-two"), final.options().mapNotNull {
            it.downloadOption()?.resourceIdentity }.toSet())
        assertFalse(final.options().any { it.state == PlaybackSourceState.Loading })
    }

    @Test
    fun sameStableResourceMergesTokenAliasesButDifferentIdentitiesRemainSeparate() {
        val first = option("script-a", "來源 A", MusicProvider.QQ, AudioQuality.Lossless, "same-resource")
        val alias = first.copy(requestedToken = "alias-token")
        val different = first.copy(requestedToken = "different-token", resourceIdentity = "different-resource")

        val merged = mergeDownloadProbeOptions(listOf(first), listOf(alias, different))

        assertEquals(2, merged.size)
        val sameResource = merged.single { it.resourceIdentity == "same-resource" }
        assertEquals(setOf(AudioQuality.Lossless.wire, "alias-token"), sameResource.requestedTokens)
        assertEquals("different-token", merged.single { it.resourceIdentity == "different-resource" }.requestedToken)
    }

    @Test
    fun sourceGroupsRetainEmptyPlatformsWithUnqueriedTiers() {
        val rows = listOf(MusicProvider.QQ, MusicProvider.Netease).flatMap { provider ->
            listOf(PlaybackSourceState.Failed, PlaybackSourceState.Unqueried).map { state ->
                PlaybackSourceOption("來源 A", PlaybackSelection.Script("script-a", provider, token = state.name),
                    state = state)
            }
        }
        val query = tree(rows)
        val group = query.sources.single()
        assertEquals("script-a", group.id)
        assertEquals(listOf(MusicProvider.Netease, MusicProvider.QQ), group.platforms.map { it.platform })
        assertTrue(group.platforms.all { platform -> platform.rows.all { it.option.downloadOption() == null } })
        assertTrue(query.canQueryRemaining())
    }

    private fun tree(rows: List<PlaybackSourceOption>) = PlaybackSourceQueryTree.seed(
        PlaybackSourceGeneration("track-1", 1), rows, listOf(MusicProvider.Netease, MusicProvider.QQ),
    )

    private fun DownloadProbeOption.row(): PlaybackSourceOption {
        val source = sourceId
        val platform = requireNotNull(provider)
        val choice = if (source != null) PlaybackSelection.Script(source, platform, quality,
            requestedToken, resourceIdentity = resourceIdentity)
            else PlaybackSelection.Platform(platform, quality, resourceIdentity)
        return PlaybackSourceOption(requireNotNull(sourceName), choice, PlaybackResourceFacts(
            platform, source, toDetectedQuality(), mime, bytes, null, verifiedQuality = quality,
            requestedQuality = quality, requestedToken = requestedToken, sourceId = source, sourceRevision = sourceRevision,
            resourceIdentityStable = exactSelectable, resourceIdentity = resourceIdentity, matchedTrackId = matchedTrackId))
    }

    private fun option(
        sourceId: String,
        sourceName: String,
        provider: MusicProvider,
        quality: AudioQuality,
        identity: String,
    ) = DownloadProbeOption(
        quality = quality,
        sourceId = sourceId,
        sourceName = sourceName,
        provider = provider,
        sourceRevision = "rev-1",
        matchedTrackId = "track-1",
        requestedToken = quality.wire,
        resourceIdentity = identity,
        exactSelectable = true,
    )
}
