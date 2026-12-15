// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import androidx.compose.runtime.mutableStateMapOf
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w320dp-h720dp-port-mdpi")
class DeviceSyncSettingsTest : CodaSettingsComposeFixture() {
    private fun label(id: Int) = RuntimeEnvironment.getApplication().getString(id)

    @Test fun credentialsRequireExplicitConsentAndCanBeTurnedOffDirectly() {
        val choices = mutableStateMapOf<SyncDomain, Boolean>()
        render(false, content = {
            SyncChoices(true, { choices[it] ?: it.defaultOn }) { domain, value -> choices[domain] = value }
        }) {
            withOverlay(label(R.string.device_sync_accounts)) { dialog ->
                val nodes = dialog()
                assertTrue(nodes.any { label(R.string.device_sync_accounts_warning) in it.labels })
                assertTrue(choices.isEmpty())
                nodes.first { label(R.string.device_sync_cancel) in it.labels }.press()
            }
            assertTrue(choices.isEmpty())
            choose(label(R.string.device_sync_accounts), label(R.string.device_sync_accounts_allow))
            assertEquals(mapOf(SyncDomain.Accounts to true), choices.toMap())
            awaitLabel(label(R.string.device_sync_accounts)).press()
            assertEquals(false, choices[SyncDomain.Accounts])
        }
    }

    @Test fun pluginTrustIsSeparateFromPlaybackAndAccounts() {
        val choices = mutableStateMapOf<SyncDomain, Boolean>()
        render(false, content = {
            SyncChoices(true, { choices[it] == true }) { domain, value -> choices[domain] = value }
        }) {
            awaitLabel(label(R.string.device_sync_playback)).press()
            withOverlay(label(R.string.device_sync_plugins)) { dialog ->
                val nodes = dialog()
                assertTrue(nodes.any { label(R.string.device_sync_plugins_warning) in it.labels })
                assertEquals(mapOf(SyncDomain.Playback to true), choices.toMap())
                nodes.first { label(R.string.device_sync_plugins_allow) in it.labels }.press()
            }
            assertEquals(mapOf(SyncDomain.Playback to true, SyncDomain.Plugins to true), choices.toMap())
        }
    }

    @Test fun cloudPickerOnlyNavigatesAbsoluteChildAndParentPaths() {
        assertEquals("/Music", cloudChildPath("/", "Music"))
        assertEquals("/Music/共享", cloudChildPath("/Music", "共享"))
        assertEquals("/Music", cloudParentPath("/Music/共享"))
        assertEquals("/", cloudParentPath("/Music"))
        assertEquals("/", cloudParentPath("/"))
        for (name in listOf("", ".", "..", "/other", "a/b", "a\\b", "bad\nname")) {
            assertNull(cloudChildPath("/Music", name))
        }
        assertNull(cloudChildPath("Music", "Coda"))
    }
}
