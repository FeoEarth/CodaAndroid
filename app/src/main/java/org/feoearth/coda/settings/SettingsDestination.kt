// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import org.feoearth.coda.transfer.TransferSettings

internal enum class SettingsPage(val title: String, val parent: SettingsPage? = null) {
    Overview("设置"),
    TvDisplay("电视显示与遥控"),
    General("通用"), Playback("播放与音质"), AutoMix("AutoMix"), Lyrics("歌词"),
    Sources("自定义源管理"), Plugins("插件"), Network("网络"),
    NetworkPermissions("网络权限管理", Network), NetworkStatus("网络诊断", Network),
    Storage("存储与下载"), Transfer("歌单迁移与同步"), Sync("跨设备接续"),
    Devices("设备与连接"), Diagnostics("日志与诊断"), About("关于"),

    PluginIndexes("插件源", Plugins), PluginDetail("插件详情", Plugins),
    PluginPermissions("权限管理", PluginDetail), PluginEnable("确认启用", PluginDetail),
    PluginService("服务配置", PluginDetail),
    PluginInformation("插件信息", PluginDetail), PluginDiagnostics("运行诊断", PluginDetail),
    PluginLogs("插件日志", PluginDiagnostics),
    PluginCatalog("选择插件", Plugins), PluginReview("安装审核", Plugins),
    Licenses("开源许可与致谢", About),
    Vehicle("车载", Devices), BluetoothLyrics("蓝牙歌词", Devices), TvConnect("电视互联与遥控", Devices),
    TvDevice("电视详情", TvConnect), TvRemotePreferences("遥控器偏好", TvConnect),
    TvAccounts("电视账号与登录", TvDevice), TvAccess("已授权设备", TvDevice), TvLogs("电视诊断与日志", TvDevice),
    LiveLogs("实时日志", Diagnostics), HistoryLogs("历史日志", Diagnostics),
    Errors("异常记录", Diagnostics), Traces("链路追踪", Diagnostics), Performance("性能诊断", Diagnostics);

    val backPage get() = parent ?: Overview
    val pluginDetail get() = this == PluginDetail || parent == PluginDetail || this == PluginLogs
    val requiresExtensions get() = this == NetworkPermissions || this == Sources || this == Plugins || parent == Plugins || pluginDetail
}

@Composable
internal fun SettingsPage.displayTitle(): String = when (this) {
    SettingsPage.Sync -> stringResource(R.string.device_sync_title)
    SettingsPage.Network -> stringResource(R.string.network_title)
    SettingsPage.NetworkPermissions -> stringResource(R.string.network_manage)
    SettingsPage.NetworkStatus -> stringResource(R.string.network_diagnostics)
    SettingsPage.PluginPermissions -> stringResource(R.string.network_permission_review)
    SettingsPage.PluginService -> stringResource(R.string.signing_title)
    SettingsPage.Plugins -> stringResource(R.string.network_plugins)
    SettingsPage.Sources -> stringResource(R.string.network_sources)
    else -> title
}

@Composable
internal fun SettingsDestination(
    model: CodaModel, page: SettingsPage, modifier: Modifier, inset: Dp, bottom: Dp,
    openDownloads: () -> Unit, plugins: PluginWorkspace, navigate: (SettingsPage) -> Unit,
) {
    @Composable
    fun Form(content: @Composable () -> Unit) {
        SettingsList(modifier, inset, bottom) { item { content() } }
    }
    if (page.requiresExtensions && !RuntimeSafety.mode.extensions) {
        Form { PausedExtensionSettings(page, model.customSources) }
        return
    }
    when (page) {
        SettingsPage.Overview -> SettingsAccountPresenter(model, { navigate(SettingsPage.Plugins) }) { accounts ->
            SettingsHome(modifier, inset, bottom, accounts, navigate, sync = {
                SyncLink(model.sync.connected, model.sync.status?.failed == true, navigate)
            })
        }
        SettingsPage.TvDisplay -> Form { TvDisplaySettingsPage(navigate) }
        SettingsPage.General -> Form { GeneralSettings(model) }
        SettingsPage.Playback -> PlaybackSettings(model, modifier, inset, bottom)
        SettingsPage.AutoMix -> Form { AutoMixSettings() }
        SettingsPage.Lyrics -> Form { LyricsSettings(model) }
        SettingsPage.Network -> Form { GlobalNetworkSettings(navigate) }
        SettingsPage.NetworkPermissions -> Form { NetworkPermissions(model.customSources, plugins) }
        SettingsPage.NetworkStatus -> Form { NetworkDiagnostics() }
        SettingsPage.Sources -> Form { CustomSourcesSection(model.customSources, plugins.intake) }
        SettingsPage.Plugins -> Form { PluginSettings(plugins) { navigate(SettingsPage.PluginIndexes) } }
        SettingsPage.PluginIndexes -> Form { PluginIndexSettings(plugins.intake) }
        SettingsPage.PluginDetail, SettingsPage.PluginPermissions, SettingsPage.PluginEnable,
        SettingsPage.PluginService, SettingsPage.PluginDiagnostics,
        SettingsPage.PluginInformation -> PluginDestination(page, plugins, model, modifier, inset, bottom, navigate)
        SettingsPage.PluginLogs -> plugins.id?.let { LogViewer(page, modifier, inset, bottom, pluginId = it) }
        SettingsPage.PluginCatalog -> plugins.intake.catalog?.let { PluginCatalog(it, modifier, inset, bottom) }
        SettingsPage.PluginReview -> plugins.intake.batch?.let { PluginBatchPage(it, modifier, inset, bottom) }
        SettingsPage.Storage -> Form { StorageSettingsSection(openDownloads) }
        SettingsPage.Transfer -> TransferSettings(model.musicAccounts, modifier, inset, bottom,
            libraryBusy = { model.cloudLibraryUpdating },
            refreshLibrary = { provider -> model.refreshProviderAccount(provider) })
        SettingsPage.Sync -> Form { HandoffSettingsContent(model.sync) }
        SettingsPage.Devices -> Form { DeviceSettings(navigate) }
        SettingsPage.Vehicle -> Form { VehicleSettings() }
        SettingsPage.BluetoothLyrics -> Form { BluetoothLyricsSettingsContent() }
        SettingsPage.TvConnect, SettingsPage.TvDevice, SettingsPage.TvAccounts, SettingsPage.TvAccess,
        SettingsPage.TvLogs -> Form { TvConnectSettingsPage(model, page, navigate) }
        SettingsPage.TvRemotePreferences -> Form { RemotePreferences() }
        SettingsPage.Diagnostics -> DiagnosticsSettings(modifier, inset, bottom, navigate)
        SettingsPage.LiveLogs, SettingsPage.HistoryLogs, SettingsPage.Errors,
        SettingsPage.Traces, SettingsPage.Performance -> LogViewer(page, modifier, inset, bottom)
        SettingsPage.About -> Form { AboutSettings(model) { navigate(SettingsPage.Licenses) } }
        SettingsPage.Licenses -> Form { SettingsLicenses() }
    }
}
