// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [26, 35], qualifiers = "w320dp-h720dp-port-mdpi")
class SceneShelfComposeTest : CodaSettingsComposeFixture() {
    @Test fun blockedModesFitOneRowThenRebindToFourRowsAndTheRealSelection() {
        var scenes by mutableStateOf(emptyList<ListeningScene>())
        var picked: ListeningScene? = null
        render(false, content = {
            ListeningScenesModule(scenes, false, null, null, { false }, 20.dp, enabled = scenes.isNotEmpty()) {
                picked = it
            }
        }) {
            val cards = ListeningScene.preferences.map { awaitLabel(it.title) }
            assertTrue(cards.all { it.config.contains(SemanticsProperties.Disabled) })
            assertEquals(1, cards.map { it.boundsInRoot.top }.distinct().size)
            assertEquals(20f, cards.first().boundsInRoot.left, 1f)
            assertTrue(cards.zipWithNext().all { (a, b) -> b.boundsInRoot.left >= a.boundsInRoot.right + 9f })
            assertTrue(cards.last().boundsInRoot.right <= 300f)
            scenes = List(8) { ListeningScene("Mode$it", "live-$it", it) }
            val first = awaitLabel("Mode0")
            val fourth = awaitLabel("Mode3")
            val fifth = awaitLabel("Mode4")
            assertTrue(fourth.boundsInRoot.top > first.boundsInRoot.bottom)
            assertEquals(first.boundsInRoot.top, fifth.boundsInRoot.top, 1f)
            assertTrue(fifth.boundsInRoot.left > first.boundsInRoot.right)
            fifth.press()
            assertEquals(scenes[4], picked)
        }
    }
}
