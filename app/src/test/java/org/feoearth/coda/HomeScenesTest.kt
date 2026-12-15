// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HomeScenesTest {
    @get:Rule val files = TemporaryFolder()
    private val home = ProviderHomeData(MusicProvider.of("test-radio"), "user", 7,
        sceneShelf = HomeScenes(), scriptRevision = "installation:digest:2")

    @Test fun emptyResultsKeepLastGoodModesForOneAccountAndPackage() {
        val cache = HomeSceneCache(files.newFolder())
        val modes = listOf(ListeningScene("静听", "peace", 7), ListeningScene.default)
        cache.save(home, modes)
        cache.save(home, emptyList())
        assertEquals(modes, cache.load(home.copy(scriptRevision = "installation:digest:3")))
        assertTrue(cache.load(home.copy(accountId = null)).isEmpty())
        assertTrue(cache.load(home.copy(accountId = "another")).isEmpty())
        assertTrue(cache.load(home.copy(scriptRevision = "new:digest:2")).isEmpty())
        assertTrue(cache.load(home.copy(provider = MusicProvider.QQ)).isEmpty())
    }

    @Test fun emptyShelfStillRendersAndSignerFailureIsNotAnAvailableFeed() {
        val shelf = buildAggregateHomeSections(listOf(home.provider), mapOf(home.provider to home), emptySet())
            .filterIsInstance<AggregateHomeSection.ListeningScenes>().single().shelf
        assertTrue(shelf.copy(refreshing = true).loading)
        assertFalse(shelf.copy(refreshing = true, modes = listOf(ListeningScene.default)).loading)
        val blocked = shelf.copy(issue = PluginFailure("signer-account", "").sceneIssue(), attemptedAt = 1)
        assertTrue(blocked.blocked)
        assertFalse(blocked.due(1_000_000, 900_000, false))
        assertEquals(listOf("default", "familiar", "fresh"), ListeningScene.preferences.map { it.mode })
    }

    @Test fun fallbackAndShortShelvesUseOneRowAndLongerShelvesUseFour() {
        for (size in 0..3) assertEquals(1, sceneRowCount(size))
        for (size in listOf(4, 5, 9, 512)) assertEquals(4, sceneRowCount(size))
        assertEquals(1, sceneRowCount(ListeningScene.preferences.size))
    }

    @Test fun compactSceneCardsFitBothInsetsAtFractionalDensity() {
        for (width in listOf(320, 354, 360, 384)) for (density in listOf(1f, 2.625f, 3f)) {
            fun px(dp: Int) = Math.round(dp * density)
            val available = px(width) - 2 * px(20)
            val side = sceneSidePx(3, available, px(10), px(104), false)
            assertTrue(3 * side + 2 * px(10) <= available)
            assertTrue(side >= px(85))
            assertEquals(px(104), sceneSidePx(4, available, px(10), px(104), false))
            assertEquals(px(140), sceneSidePx(3, available, px(10), px(140), true))
        }
    }

    @Test fun knownAuthorizationFailuresWaitForAnEditAndKeepCachedCards() {
        val cases = listOf("signer-token-required", "signer-token-rejected", "signer-account", "signer-permission")
        assertEquals(cases.size, cases.map(::sceneServiceLabel).distinct().size)
        for (code in cases) {
            val failed = HomeScenes(ListeningScene.preferences, issue = SceneIssue.Service, attemptedAt = 1L,
                failureCode = code)
            assertFalse(failed.due(1_000, 900_000, true))
            assertFalse(failed.mayRetry)
            val edited = failed.rebind(affected = true)
            assertFalse(edited.blocked)
            assertEquals(failed.modes, edited.modes)
            assertTrue(edited.due(1_000, 900_000, false))
        }
        assertTrue(HomeScenes(issue = SceneIssue.Retry).mayRetry)
    }

    @Test fun independentNetworkErrorAndSceneSignerFailureHaveSeparateRecoveryActions() {
        val provider = home.provider
        val shelf = HomeScenes(issue = PluginFailure("signer-token-required", "").sceneIssue())
        assertTrue(shelf.blocked)
        assertEquals(SceneIssue.Service, shelf.displayIssue(SceneIssue.Retry))
        assertEquals(SceneIssue.Permission, PluginFailure("permission-denied", "").sceneIssue())
        assertEquals(SceneIssue.Retry, PluginFailure("signer-unavailable", "").sceneIssue())
        val duplicate = listOf(provider to SettingsPage.PluginService)
        assertFalse(PlatformArea.Search.includesOperation("radio · coda.home@1.getListeningScenes"))
        assertFalse(PlatformArea.Library.includesOperation("radio · search@1.searchSongs"))
        assertTrue(PlatformArea.Search.includesOperation("radio · search@1.searchSongs"))
        assertNull(homeAction(duplicate, setOf("radio")) { "radio" })
        val failures = duplicate + (provider to "network".homeRecovery())
        assertEquals(HomeAction(SettingsPage.NetworkStatus, null), homeAction(failures, setOf("radio")) { "radio" })
        assertEquals(HomeAction(SettingsPage.PluginService, "other"), homeAction(failures, setOf("radio")) { "other" })
    }

    @Test fun changingSignerOnlyRetriesAffectedFailuresAndPreservesSuccessfulShelves() {
        val revision = ServiceRevision("installation:digest:2", "installation:digest:3", true)
        val data = home.copy(sceneShelf = HomeScenes(ListeningScene.preferences, issue = SceneIssue.Service),
            daily = DiscoveryState(tracks = listOf(Track("12", "歌曲", "歌手"))),
            blocks = listOf(ScriptBlock("playlists", "推荐歌单", DiscoveryState(error = "失败", failureCode = "network"))))
        val updated = data.afterServiceEdit(revision, null)
        assertNull(updated.unfinished)
        assertSame(data.daily, updated.daily)
        assertSame(data.blocks, updated.blocks)
        assertEquals(data.sceneShelf?.modes, updated.sceneShelf?.modes)
        assertEquals(revision.current, updated.scriptRevision)
        val failed = data.copy(artists = CatalogPageState(error = true, failureCode = "signer-account"))
        assertEquals(setOf(HomeStage.Artists), failed.afterServiceEdit(revision, null).unfinished?.stages)
        assertNull(failed.afterServiceEdit(revision.copy(affected = false), null).unfinished)
        val tail = HomeLoad(false, false, null, HomeStage.Likes)
        assertEquals(setOf(HomeStage.Artists, HomeStage.Likes), failed.afterServiceEdit(revision, tail).unfinished?.stages)
    }

    @Test fun serviceEditCannotBypassOtherRevisionChanges() {
        val manifest = PluginManifest.parse(org.json.JSONObject("""
            {"coda":1,"id":"atlas","version":"1.0.0","name":"Atlas","main":"test.js","permissions":["net"],
             "hosts":["*.example.org"],"sources":[{"id":"radio","name":"R","requires":["search@1"]}],
             "android":{"services":[{"id":"first","protocol":"http-signature@1","source":"radio",
               "route":"https://origin.example.org/sign","target":"https://api.example.org/search"}]}}
        """))
        val before = PluginRecord(manifest, "digest", null, "local", null, true, true,
            mapOf("radio" to SourceMode.Enabled), PluginGrants())
        val spec = manifest.services.single()
        val after = before.copy(revision = 2, services = mapOf(spec.id to
            ServiceBinding(spec, "digest", "https://gate.example.org/sign", null)))
        fun changes(next: PluginRecord) = serviceRevisions(listOf(before), listOf(next))
        assertTrue(changes(after).getValue(MusicProvider.of("radio")).affected)
        assertTrue(changes(after.copy(selected = mapOf("radio" to "123"))).isEmpty())
        assertTrue(changes(after.copy(digest = "updated")).isEmpty())
        assertTrue(changes(after.copy(enabled = false)).isEmpty())
        assertTrue(changes(after.copy(revision = 3)).isEmpty())
        assertTrue(changes(after.copy(grants = PluginGrants(permissions = setOf("net")))).isEmpty())
    }
}
