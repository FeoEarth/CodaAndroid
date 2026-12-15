// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Exercise the production Compose semantics and state transitions without a second UI test stack. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class DeviceSettingsComposeTest : CodaSettingsComposeFixture() {
    @Test @Config(sdk = [35], qualifiers = "w320dp-h720dp-port-notnight-mdpi")
    fun vehiclePlaybackAndPauseRemainIndependentAndOptIn() {
        var choices by mutableStateOf(VehicleActions())
        render(wide = false, content = { VehicleOptions("汽车", choices) { choices = it } }) {
            awaitLabel("上车自动播放").press()
            assertEquals(VehicleActions(resume = true), choices)
            awaitLabel("断开后暂停播放").press()
            assertEquals(VehicleActions(resume = true, pause = true), choices)
            awaitLabel("上车自动播放").press()
            assertEquals(VehicleActions(pause = true), choices)
        }
    }

    private fun prepareLogs(name: String) {
        // Robolectric may reuse the same SDK sandbox across Application instances. Drain the
        // earlier startup job and clear queued records as well as this test's private directory.
        val dir = RuntimeEnvironment.getApplication().cacheDir.resolve(name)
        runBlocking {
            CodaLogger.awaitReady()
            CodaLogger.initializeStorage(dir, LogConfig())
            CodaLogger.setMode(LogMode.STANDARD)
            CodaLogger.clear()
        }
    }

    @Test @Config(sdk = [35], qualifiers = "w900dp-h720dp-land-notnight-mdpi")
    fun carMenuPersistsQualityWhileHidingOneTab() {
        val preferences = Library(RuntimeEnvironment.getApplication()).preferences
        render(wide = true, content = {
            SettingsList(Modifier, 24.dp, 0.dp) { item { AndroidAutoSettingsContent() } }
        }) {
            awaitLabel("跟随全局")
            choose("车载音质", "无损")
            awaitLabel("推荐").press()
            val updated = AndroidAutoSettings.read(preferences)
            assertEquals(AudioQuality.Lossless, updated.quality)
            assertEquals(setOf(CAR_HOME), updated.hidden)
        }
    }

    @Test @Config(sdk = [35], qualifiers = "w320dp-h720dp-port-night-mdpi")
    fun compactModeMenuArmsTimedRecoveryAndStopsLogging() {
        prepareLogs("menu")
        render(wide = false, content = {
            DiagnosticsSettings(Modifier, 20.dp, 0.dp) {}
        }) {
            awaitLabel("标准（默认）")
            choose("记录模式", "详细诊断")
            awaitLabel("定时恢复")
            val detailed = CodaLogger.config.value
            assertTrue(detailed.untilMs > System.currentTimeMillis())
            assertEquals(LogMode.STANDARD, detailed.previous)
            choose("记录模式", "关闭")
            awaitLabel("已停止记录")
            assertEquals(LogMode.OFF, CodaLogger.config.value.mode)
        }
    }

    @Test @Config(sdk = [26], qualifiers = "w320dp-h720dp-port-notnight-mdpi")
    fun compactDevicePageOpensBluetoothAndChangesOnlyTheOptIn() {
        var page by mutableStateOf(SettingsPage.Devices)
        render(wide = false, content = {
            SettingsList(Modifier, 20.dp, 0.dp) {
                item {
                    if (page == SettingsPage.Devices) DeviceSettings { page = it }
                    else BluetoothLyricsSettingsContent()
                }
            }
        }) {
            awaitLabel("车载")
            awaitLabel("蓝牙歌词").press()
            assertEquals(SettingsPage.BluetoothLyrics, page)
            awaitLabel("默认偏好") { BluetoothLyrics.loaded.value }
            val prior = BluetoothLyrics.state.value
            awaitLabel("蓝牙歌词").press()
            assertEquals(prior.copy(enabled = !prior.enabled), BluetoothLyrics.state.value)
            awaitLabel("蓝牙歌词").press()
            assertEquals(prior, BluetoothLyrics.state.value)
        }
    }

    @Test @Config(sdk = [26, 35], qualifiers = "w320dp-h720dp-port-night-mdpi")
    fun deviceLyricMenusAndAccessibleSlidersEditOnlyTheChosenProfile() {
        val defaults = BluetoothLyricProfile()
        var profile by mutableStateOf(defaults.copy(titleLimit = 30, artistLimit = 12, lyricLimit = 18))
        render(wide = false, content = {
            SettingsList(Modifier, 20.dp, 0.dp) {
                item { androidx.compose.foundation.layout.Column {
                    LyricProfileSettings(profile, device = true) { profile = it(profile) }
                } }
            }
        }) {
            awaitLabel("设备偏好")
            choose("更新模式", "智能逐词")
            assertEquals(BluetoothLyricTiming.Smart, profile.timing)
            choose("计量方式", "估算显示宽度")
            assertEquals(BluetoothLyricLengthUnit.Width, profile.lengthUnit)
            awaitLabel("18 显示单位")
            withOverlay("歌曲标题") { rows ->
                val input = rows().firstNotNullOf { it.config.getOrNull(SemanticsActions.SetText)?.action }
                assertTrue(input(AnnotatedString("513")))
                assertTrue(rows().single { "完成" in it.labels }.config.contains(SemanticsProperties.Disabled))
                assertTrue(input(AnnotatedString("24")))
                rows().single { "完成" in it.labels }.press()
            }
            awaitLabel("24 显示单位")
            fun slide(end: Float, value: Float) {
                val slider = nodes().single {
                    it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo)?.range?.endInclusive == end
                }
                assertTrue(slider.config[SemanticsActions.SetProgress].action?.invoke(value) == true)
            }
            slide(1000f, 700f)
            awaitLabel("700 ms")
            slide(5000f, -1300f)
            awaitLabel("延后 1300 ms")
            assertEquals(700, profile.refreshMs)
            assertEquals(-1300, profile.offsetMs)
            assertEquals(24, profile.titleLimit)
            assertEquals(12, profile.artistLimit)
            assertEquals(18, profile.lyricLimit)
            awaitLabel("允许在此设备显示").press()
            assertEquals(false, profile.enabled)
            assertEquals(BluetoothLyricProfile(), defaults)
        }
    }

    @Test @Config(sdk = [35], qualifiers = "w900dp-h720dp-land-night-mdpi")
    fun wideLiveViewerFreezesExpandedRecordAndDropsItOnClear() {
        prepareLogs("viewer")
        CodaLogger.event(LogModule.IPC, "preview.request", value = 2048L, elapsedMs = 73L)
        render(wide = true, content = {
            LogViewer(SettingsPage.LiveLogs, Modifier, 24.dp, 0.dp)
        }) {
            awaitLabel("1 条")
            scrollTo(2)
            val record = awaitLabel("preview.request")
            assertTrue(record.labels.any { it.contains("耗时 73 ms") })
            assertTrue(record.labels.contains("2048"))
            record.press()
            awaitLabel("复制记录")
            scrollTo(0)
            awaitLabel("已暂停")
            runBlocking { CodaLogger.clear() }
            awaitLabel("暂无匹配记录")
            assertTrue(nodes().flatMap { it.labels }.none { it.contains("preview.request") || it.contains("复制记录") })
        }
    }
}
