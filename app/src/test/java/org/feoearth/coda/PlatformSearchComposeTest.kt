// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w320dp-h720dp-port-mdpi")
class PlatformSearchComposeTest : CodaSettingsComposeFixture() {
    @Test fun replacingPluginMetadataKeepsSelectedSourceAndRemeasuresItsLabel() {
        val provider = MusicProvider.of("dynamic-source")
        var style by mutableStateOf(PlatformStyle("平台", null, null))
        var selected by mutableStateOf<MusicProvider?>(null)
        render(false, content = {
            CompositionLocalProvider(LocalPlatformStyles provides mapOf(provider.sourceId to style)) {
                SearchScopePicker(listOf(provider), selected, Modifier) { selected = it }
            }
        }) {
            val first = awaitLabel("平台")
            assertFalse(first.config[SemanticsProperties.Selected])
            val height = first.boundsInRoot.height
            assertTrue(height >= 48f)
            first.press()
            assertEquals(provider, selected)
            style = PlatformStyle("Updated source", null, null)
            val refreshed = awaitLabel("Updated source")
            assertTrue(refreshed.config[SemanticsProperties.Selected])
            assertEquals(height, refreshed.boundsInRoot.height, 1f)
            awaitLabel("综合").press()
            assertNull(selected)
        }
    }
}
