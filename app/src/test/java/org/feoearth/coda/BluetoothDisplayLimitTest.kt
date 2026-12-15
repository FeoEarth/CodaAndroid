// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.media.AudioDeviceInfo
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [26, 35], qualifiers = "w360dp-h800dp-port-mdpi")
class BluetoothDisplayLimitTest : CodaSettingsComposeFixture() {
    private fun ComposeView.enter(label: String, text: String, ime: Boolean = false, cancel: Boolean = false) {
        withOverlay(label) { rows ->
            val change = rows().firstNotNullOf { it.config.getOrNull(SemanticsActions.SetText)?.action }
            assertTrue(change(AnnotatedString(text)))
            if (ime) assertTrue(rows().firstNotNullOf { it.config.getOrNull(SemanticsActions.OnImeAction)?.action }())
            else rows().first { (if (cancel) "取消" else "完成") in it.labels }.press()
        }
    }

    @Test fun saveDirectlyFromUnlimitedAndReplaceValidLengthsWithoutAnInvalidIntermediateValue() {
        render(false, content = {
            SettingsList(Modifier, 20.dp, 0.dp) { item { BluetoothLyricsSettingsContent() } }
        }) {
            awaitLabel("默认偏好") { BluetoothLyrics.loaded.value }
            BluetoothLyrics.resetRoute()
            BluetoothLyrics.update { BluetoothLyricSettings(enabled = true) }
            try {
                awaitLabel("歌曲标题")
                enter("歌曲标题", "24")
                assertEquals(24, BluetoothLyrics.state.value.defaults.titleLimit)
                awaitLabel("24 字符")
                enter("歌曲标题", "12")
                assertEquals(12, BluetoothLyrics.state.value.defaults.titleLimit)
                awaitLabel("12 字符")
                enter("歌手", "9", ime = true)
                awaitLabel("9 字符")
                enter("歌词", "16")
                awaitLabel("16 字符")
                choose("间奏显示", "保留上一句歌词")
                val defaults = BluetoothLyricProfile(titleLimit = 12, artistLimit = 9, lyricLimit = 16,
                    interlude = BluetoothLyricInterlude.PreviousLine)
                assertEquals(defaults, BluetoothLyrics.state.value.defaults)
                val route = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP).build()
                val port = ReflectionHelpers.getField<Any>(route, "mPort")
                ReflectionHelpers.setField(port, "mRole", 2)
                ReflectionHelpers.setField(port, "mName", "Device")
                ReflectionHelpers.setField(port, "mAddress", "12:34:56:78:AB:CD")
                BluetoothLyrics.routedTo(listOf(route))
                awaitLabel("为此设备单独设置").press()
                awaitLabel("设备偏好")
                choose("间奏显示", "显示间奏提示")
                choose("计量方式", "估算显示宽度")
                enter("歌词", "36")
                awaitLabel("36 显示单位")
                val device = requireNotNull(BluetoothLyrics.route.value)
                val saved = BluetoothLyrics.state.value
                assertEquals(defaults, saved.defaults)
                assertEquals(36, saved.active(device)?.lyricLimit)
                assertEquals(BluetoothLyricInterlude.Indicator, saved.active(device)?.interlude)
                val restored = BluetoothLyricCodec.decode(BluetoothLyricCodec.encode(saved))
                assertEquals(defaults, restored.defaults)
                if (device.persistent) assertEquals(saved, restored)
                enter("歌词", "17", cancel = true)
                assertEquals(saved, BluetoothLyrics.state.value)
                enter("歌词", "")
                assertEquals(0, BluetoothLyrics.state.value.active(device)?.lyricLimit)
                awaitLabel("设置歌词长度后生效")
                enter("歌手", "0", ime = true)
                assertEquals(0, BluetoothLyrics.state.value.active(device)?.artistLimit)
                assertEquals(defaults, BluetoothLyrics.state.value.defaults)
            } finally {
                BluetoothLyrics.resetRoute()
                BluetoothLyrics.update { BluetoothLyricSettings() }
            }
        }
    }
}
