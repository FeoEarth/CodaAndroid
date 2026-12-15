// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda.transfer

import org.feoearth.coda.*
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = android.app.Application::class, sdk = [35])
class TransferSelectionTest {
    @get:org.junit.Rule
    val registry: org.junit.rules.TestRule = RegisteredPlatforms()

    private fun entry(id: Long) = CatalogEntry(id, "歌单", "", null, CatalogKind.Playlists, MusicProvider.Kugou)

    @Test fun filteringPreservesHiddenPlaylistsAndExplicitBindings() {
        val current = mapOf(1L to 0L, 2L to 42L, 3L to null)
        val links = (1L..4L).associateWith { Link(targetId = 100 + it) }
        val shown = listOf(entry(1), entry(3), entry(4))
        val checked = selectPlaylists(current, shown, links, true)
        assertEquals(current + (4L to 104L), checked)
        assertEquals(mapOf(2L to 42L), selectPlaylists(checked, shown, links, false))
    }

    @Test fun excludingRecordingsPreservesReadBackPositionsAndManualCorrections() {
        val route = TransferRoute(MusicRequestContext(MusicProvider.Kugou, "source"),
            MusicRequestContext(MusicProvider.Netease, "target"), append = true)
        val one = Track("1", "第一首", "歌手")
        val two = Track("2", "第二首", "歌手")
        val original = TransferRow(one, "first", Resolution(manual = one), Change.Add)
        val rows = listOf(original, original.copy(change = Change.Duplicate),
            TransferRow(two, "second", Resolution(manual = two), Change.Add))
        val plan = TransferPlan(route, entry(5), null, "歌单", Link(), emptyList(), rows)
        val filtered = plan.excluding(setOf("first"))
        assertEquals(rows.map { it.key }, filtered.rows.map { it.key })
        assertEquals(listOf(Change.Skipped, Change.Duplicate, Change.Add), filtered.rows.map { it.change })
        assertEquals(one, filtered.rows.first().match.manual)
        assertEquals(listOf(two), filtered.projected())
        assertEquals(listOf(one, two), plan.additions)
        val preview = TransferPreview(route, listOf(plan.excluding(setOf("first", "second"))))
        assertEquals(0, preview.total)
        assertEquals(0, preview.newLists)
        assertFalse(preview.canSave)
    }
}
