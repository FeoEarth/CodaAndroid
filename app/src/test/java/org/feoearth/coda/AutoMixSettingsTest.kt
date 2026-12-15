// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [26, 35], qualifiers = "w360dp-h800dp-port-mdpi")
class AutoMixSettingsTest : CodaSettingsComposeFixture() {
    @Test fun selectsModeAndRestoresDefaultsWithoutChangingVolumeOrMaster() {
        val prefs = Library(RuntimeEnvironment.getApplication()).preferences
        prefs.edit().putBoolean(MIX_ENABLED, true).putBoolean(MIX_NORMALIZE, true).commit()
        render(false, content = {
            Column(Modifier.verticalScroll(rememberScrollState())) { AutoMixSettings() }
        }) {
            awaitLabel("最低分析置信度")
            awaitLabel("42%")
            assertFalse(nodes().any { "交叉淡化时长" in it.labels })
            choose("混音方式", "固定交叉淡化")
            awaitLabel("交叉淡化时长")
            assertEquals(MixMethod.Crossfade, MixOptions.read(prefs).method)
            assertFalse(nodes().any { "速度匹配" in it.labels })
            awaitLabel("恢复默认设置").press()
            awaitLabel("速度匹配")
            assertEquals(MixOptions(), MixOptions.read(prefs))
            assertTrue(prefs.getBoolean(MIX_ENABLED, false))
            assertTrue(prefs.getBoolean(MIX_NORMALIZE, false))
        }
    }
}
