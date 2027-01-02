// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun GeneralSettings(model: CodaModel) {
    val tv = LocalTvEnvironment.current
    val tvPrefs = LocalTvPreferences.current
    Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
        val appearance = LocalAppAppearance.current
        SettingsSection {
            SettingsChoice("主题", appearance.selection, AppAppearance.entries, AppAppearance::title, choose = appearance::select)
            if (tvPrefs != null) {
                SettingsDivider()
                val autoLabel = stringResource(R.string.tv_interface_auto)
                val tvLabel = stringResource(R.string.tv_interface_tv)
                val stdLabel = stringResource(R.string.tv_interface_standard)
                SettingsChoice(
                    title = stringResource(R.string.tv_interface_mode),
                    selected = tvPrefs.interfaceMode,
                    options = InterfaceMode.entries,
                    label = {
                        when (it) {
                            InterfaceMode.Auto -> autoLabel
                            InterfaceMode.Tv -> tvLabel
                            InterfaceMode.Standard -> stdLabel
                        }
                    },
                    subtitle = stringResource(R.string.tv_interface_mode_subtitle),
                    choose = tvPrefs::selectInterfaceMode,
                )
            }
        }
        SettingsSection {
            if (!tv.active && androidx.compose.ui.platform.LocalConfiguration.current.smallestScreenWidthDp < 600) {
                ShakeToRotateOption()
                SettingsDivider()
            }
            SettingsToggle("播放页常亮", model.stayAwake, model::changeStayAwake, subtitle = "停留在播放页时屏幕不会自动锁定")
            if (!tv.active) {
                SettingsDivider()
                SettingsToggle("播放页沉浸模式", model.hidePlayerSystemBars, model::changeHidePlayerSystemBars,
                    subtitle = "进入播放页时隐藏状态栏和导航条，从屏幕边缘滑动可临时呼出系统栏")
            }
            SettingsDivider()
            SettingsToggle("允许与其他应用同时播放", model.mixAudio, model::changeMixAudio)
        }
        PlayerAppearanceSettings()
    }
}

@Composable
internal fun PlayerAppearanceSettings() {
    val context = LocalContext.current.applicationContext
    val tv = LocalTvEnvironment.current
    val settings = LocalFluidBackgroundSettings.current ?: remember(context) { FluidBackgroundSettings(context) }
    val paused = RuntimeSafety.mode.simpleGraphics
    if (!tv.active) {
        SettingsSection("实验性功能", footer = "仅用于手机竖屏播放页。开启后会将歌曲、歌手和专辑名称发送给 Apple Music 匹配封面，使用流量并在本机缓存视频。") {
            SettingsToggle("动态封面", settings.motionCover, settings::selectMotionCover,
                subtitle = if (paused) PAUSED_SETTING else null)
        }
    }
    val controller = LocalGlassController.current
    val saved = controller?.configuration ?: remember(context) { GlassPreferences(context) }
    val runtime = controller?.runtime
    val choosing = rememberCodaMenuState()
    SettingsSection("外观") {
        Box {
            SettingsLine("Liquid Glass", saved.mode.title, kind = SettingsRowKind.Menu, action = { choosing.open() })
            CodaMenu(choosing, "Liquid Glass", width = 206.dp) {
                for (mode in GlassMode.entries) CodaMenuItem(mode.title, selected = saved.mode == mode) {
                    choosing.dismiss()
                    controller?.setMode(mode) ?: saved.select(mode)
                }
            }
        }
        SettingsDivider()
        if (paused) SettingsLine(PAUSED_SETTING, subtitle = "退出图形或完整安全模式并重启后使用已保存的外观设置。")
        else if (runtime != null) SettingsLine(runtime.tier.title, subtitle = runtime.reason)
        SettingsDivider()
        SettingsToggle("减少透明度", saved.reduceTransparency, { controller?.setReduceTransparency(it) ?: saved.reduce(it) })
        if (!tv.active) {
            SettingsDivider()
            WidgetSettingsEntry()
        }
        settings.let { fluid ->
            val choosingBackground = rememberCodaMenuState()
            SettingsDivider()
            Box {
                SettingsLine("播放器动态背景", fluid.mode.title, subtitle = if (paused) PAUSED_SETTING else null, kind = SettingsRowKind.Menu, action = { choosingBackground.open() })
                CodaMenu(choosingBackground, "播放器动态背景", width = 206.dp) {
                    for (mode in FluidBackgroundMode.entries) CodaMenuItem(mode.title, selected = fluid.mode == mode) {
                        choosingBackground.dismiss()
                        fluid.select(mode)
                    }
                }
            }
        }
    }
}
